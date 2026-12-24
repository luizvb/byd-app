package br.com.songplus.companion.ai

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * Separates the microphone (TX) and speaker (RX) channels in half-duplex mode
 * so loudspeaker playback on DiLink 3.0 never loops back into Gemini Live.
 *
 * Uses exact PCM byte duration (24 kHz mono PCM16 = 48 bytes/ms) plus an
 * acoustic echo-tail cooldown after the last queued sample finishes playing.
 */
class AudioChannelGate(
    private val echoTailMs: Long = ECHO_TAIL_COOLDOWN_MS,
    private val interruptTailMs: Long = INTERRUPT_TAIL_COOLDOWN_MS,
    private val turnSafetyTimeoutMs: Long = TURN_GATE_SAFETY_TIMEOUT_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    companion object {
        const val OUTPUT_BYTES_PER_MS = (GeminiLiveAudioEngine.OUTPUT_SAMPLE_RATE * 2) / 1000 // 48 bytes/ms
        const val ECHO_TAIL_COOLDOWN_MS = 650L
        const val INTERRUPT_TAIL_COOLDOWN_MS = 250L
        const val TURN_GATE_SAFETY_TIMEOUT_MS = 4_000L
    }

    private val lock = Any()
    private var turnPlaybackActive = false
    private var lastAudioChunkMs = 0L
    private var estimatedPlaybackEndMs = 0L
    private var gateOpenAfterMs = 0L
    private var manualMuted = false

    /**
     * Marks output audio as scheduled for playback.
     * Returns `true` when this chunk transitions the mic channel from open to gated.
     */
    fun onOutputPcmQueued(byteCount: Int): Boolean = synchronized(lock) {
        val now = clockMs()
        val wasGated = isGatedLocked(now)
        val durationMs = if (byteCount <= 0) {
            0L
        } else {
            (byteCount.toLong() + OUTPUT_BYTES_PER_MS - 1L) / OUTPUT_BYTES_PER_MS
        }
        turnPlaybackActive = true
        lastAudioChunkMs = now
        val startMs = maxOf(now, estimatedPlaybackEndMs)
        estimatedPlaybackEndMs = startMs + durationMs
        gateOpenAfterMs = estimatedPlaybackEndMs + echoTailMs
        !wasGated
    }

    /**
     * Marks the server turn complete while keeping the mic gated until all
     * buffered PCM audio plus the cabin echo tail finishes draining.
     * Returns remaining cooldown time in milliseconds.
     */
    fun onTurnComplete(): Long = synchronized(lock) {
        val now = clockMs()
        turnPlaybackActive = false
        (gateOpenAfterMs - now).coerceAtLeast(0L)
    }

    /**
     * Clears queued playback timing after an interrupt and keeps a brief tail
     * guard to suppress speaker cut-off clicks.
     * Returns remaining cooldown time in milliseconds.
     */
    fun onPlaybackInterrupted(): Long = synchronized(lock) {
        val now = clockMs()
        turnPlaybackActive = false
        estimatedPlaybackEndMs = now
        gateOpenAfterMs = now + interruptTailMs
        interruptTailMs
    }

    fun setManualMute(muted: Boolean) = synchronized(lock) {
        manualMuted = muted
    }

    fun reset() = synchronized(lock) {
        turnPlaybackActive = false
        lastAudioChunkMs = 0L
        estimatedPlaybackEndMs = 0L
        gateOpenAfterMs = 0L
        manualMuted = false
    }

    fun isMicGated(): Boolean = synchronized(lock) {
        isGatedLocked(clockMs())
    }

    fun remainingGateMs(): Long = synchronized(lock) {
        val now = clockMs()
        if (manualMuted) return@synchronized Long.MAX_VALUE
        if (turnPlaybackActive && (now - lastAudioChunkMs) < turnSafetyTimeoutMs) {
            return@synchronized maxOf(gateOpenAfterMs - now, echoTailMs).coerceAtLeast(0L)
        }
        (gateOpenAfterMs - now).coerceAtLeast(0L)
    }

    private fun isGatedLocked(now: Long): Boolean {
        if (manualMuted) return true
        if (turnPlaybackActive) {
            if ((now - lastAudioChunkMs) < turnSafetyTimeoutMs) {
                return true
            }
            // Safety valve if the server dropped turnComplete
            turnPlaybackActive = false
        }
        return now < gateOpenAfterMs
    }
}

/**
 * Half-duplex echo-gated PCM audio engine for Gemini Live on BYD DiLink 3.0 (Android 10 / API 29).
 *
 * - Input (TX):  16 kHz, mono, 16-bit PCM (~100 ms chunks -> 3200 bytes Base64)
 * - Output (RX): 24 kHz, mono, 16-bit PCM streamed via `AudioTrack(MODE_STREAM)`
 * - Channel separation: [AudioChannelGate] drops mic frames captured while output audio
 *   is active or within the cabin echo-tail cooldown, while keeping `AudioRecord` draining
 *   continuously so no stale speaker audio accumulates in the hardware buffer.
 * - Echo cancellation: tries `VOICE_COMMUNICATION` + AEC + NoiseSuppressor with fallback to `MIC`
 * - Interrupt: `interruptPlayback()` pauses & flushes buffered output immediately
 */
class GeminiLiveAudioEngine(
    context: Context,
    private val onAudioChunkBase64: (String) -> Unit,
    private val onMicLevel: (Float) -> Unit,
    private val channelGate: AudioChannelGate = AudioChannelGate()
) {
    companion object {
        private const val TAG = "GeminiLiveAudio"
        const val INPUT_SAMPLE_RATE = 16_000
        const val OUTPUT_SAMPLE_RATE = 24_000
        const val INPUT_CHUNK_BYTES = 3_200 // 100 ms @ 16 kHz PCM16 mono
        const val SPEECH_RMS_THRESHOLD = 0.045f
    }

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusRequest: AudioFocusRequest? = runCatching {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { }
            .build()
    }.getOrNull()

    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var recordJob: Job? = null

    private var audioTrack: AudioTrack? = null
    private val trackLock = Any()

    @Volatile
    private var playbackActive = false

    @Volatile
    private var hasFocus = false

    fun startOutput() {
        requestAudioFocus()
        synchronized(trackLock) {
            if (audioTrack != null) return
            val minBuf = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(OUTPUT_SAMPLE_RATE)
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(speechAttributes)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(OUTPUT_SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull()
            track?.play()
            audioTrack = track
            playbackActive = track != null
        }
    }

    @SuppressLint("MissingPermission")
    fun startCapture(scope: CoroutineScope): Result<String> = runCatching {
        stopCapture()
        val minBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(INPUT_CHUNK_BYTES * 2)

        val (recorder, sourceLabel) = createBestRecorder(minBuf)
            ?: error("Não foi possível inicializar o microfone nesta central.")

        audioRecord = recorder
        attachAudioEffects(recorder.audioSessionId)
        recorder.startRecording()
        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            releaseRecorder()
            error("AudioRecord não entrou em modo de gravação.")
        }

        recordJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(INPUT_CHUNK_BYTES)
            var lastReportedGated = false
            while (isActive && recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                val gatedBefore = channelGate.isMicGated()
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    // Discard the entire chunk if either its start or end overlapped speaker output/tail
                    val gatedAfter = channelGate.isMicGated()
                    if (gatedBefore || gatedAfter) {
                        if (!lastReportedGated) {
                            onMicLevel(0f)
                            lastReportedGated = true
                        }
                        continue
                    }
                    lastReportedGated = false
                    val rms = computeNormalizedRms(buffer, read)
                    onMicLevel(rms)
                    val encoded = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                    onAudioChunkBase64(encoded)
                }
            }
        }
        Log.i(
            TAG,
            "Capture ready: source=$sourceLabel sessionId=${recorder.audioSessionId} aec=${aec?.enabled == true} ns=${ns?.enabled == true} mode=half-duplex"
        )
        sourceLabel
    }

    private fun createBestRecorder(minBuf: Int): Pair<AudioRecord, String>? {
        val candidates = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
            MediaRecorder.AudioSource.MIC to "MIC"
        )
        for ((src, label) in candidates) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    INPUT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf.coerceAtLeast(INPUT_CHUNK_BYTES * 4)
                )
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec to label
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun attachAudioEffects(sessionId: Int) {
        if (sessionId <= 0) return
        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching {
                AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = runCatching {
                NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
        }
    }

    fun isMicGated(): Boolean = channelGate.isMicGated()

    fun remainingGateMs(): Long = channelGate.remainingGateMs()

    fun onTurnComplete(): Long = channelGate.onTurnComplete()

    /**
     * Schedules 24 kHz mono PCM16 output for playback and closes the TX mic gate.
     * Returns `true` when the mic gate transitioned from open to gated on this chunk.
     */
    fun writePcmOutput(pcm24kBytes: ByteArray): Boolean {
        if (pcm24kBytes.isEmpty()) return false
        val track = synchronized(trackLock) { audioTrack } ?: return false
        val gateJustClosed = channelGate.onOutputPcmQueued(pcm24kBytes.size)
        if (gateJustClosed) onMicLevel(0f)
        synchronized(trackLock) {
            if (audioTrack !== track) return gateJustClosed
            if (!playbackActive) {
                runCatching { track.play() }
                playbackActive = true
            }
            runCatching { track.write(pcm24kBytes, 0, pcm24kBytes.size) }
        }
        return gateJustClosed
    }

    /**
     * Pauses and flushes queued speaker output immediately.
     * Returns the brief residual tail guard (ms) before the mic channel should reopen.
     */
    fun interruptPlayback(): Long {
        val tailMs = channelGate.onPlaybackInterrupted()
        synchronized(trackLock) {
            val track = audioTrack ?: return tailMs
            runCatching {
                track.pause()
                track.flush()
                track.play()
                playbackActive = true
            }
        }
        return tailMs
    }

    fun stopCapture() {
        recordJob?.cancel()
        recordJob = null
        releaseRecorder()
        onMicLevel(0f)
    }

    private fun releaseRecorder() {
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

    fun stopAll() {
        channelGate.reset()
        stopCapture()
        synchronized(trackLock) {
            playbackActive = false
            runCatching { audioTrack?.pause() }
            runCatching { audioTrack?.flush() }
            runCatching { audioTrack?.stop() }
            runCatching { audioTrack?.release() }
            audioTrack = null
        }
        abandonAudioFocus()
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        val req = focusRequest ?: return
        if (hasFocus) return
        val res = runCatching { am.requestAudioFocus(req) }.getOrNull()
        hasFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        val req = focusRequest ?: return
        if (!hasFocus) return
        runCatching { am.abandonAudioFocusRequest(req) }
        hasFocus = false
    }

    private fun computeNormalizedRms(pcm16: ByteArray, length: Int): Float {
        val sampleCount = length / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm16[i].toInt() and 0xFF
            val hi = pcm16[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
            sumSq += sample * sample
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount).toFloat()
        return (rms * 4.5f).coerceIn(0f, 1f)
    }
}
