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
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Separates the microphone (TX) and speaker (RX) channels so loudspeaker playback
 * on DiLink 3.0 never loops back into Gemini Live.
 *
 * Uses exact PCM byte duration (24 kHz mono PCM16 = 48 bytes/ms) plus an
 * acoustic echo-tail cooldown (reduced automatically when hardware AEC is active)
 * and optional drift correction via `AudioTrack.getPlaybackHeadPosition()`.
 */
class AudioChannelGate(
    echoTailMs: Long = ECHO_TAIL_COOLDOWN_MS,
    private val interruptTailMs: Long = INTERRUPT_TAIL_COOLDOWN_MS,
    private val turnSafetyTimeoutMs: Long = TURN_GATE_SAFETY_TIMEOUT_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    companion object {
        const val OUTPUT_BYTES_PER_MS = (GeminiLiveAudioEngine.OUTPUT_SAMPLE_RATE * 2) / 1000 // 48 bytes/ms
        const val ECHO_TAIL_COOLDOWN_MS = 650L
        const val AEC_ECHO_TAIL_COOLDOWN_MS = 240L
        const val INTERRUPT_TAIL_COOLDOWN_MS = 250L
        const val TURN_GATE_SAFETY_TIMEOUT_MS = 4_000L
    }

    private val lock = Any()
    private var activeEchoTailMs: Long = echoTailMs.coerceAtLeast(0L)
    private var turnPlaybackActive = false
    private var lastAudioChunkMs = 0L
    private var estimatedPlaybackEndMs = 0L
    private var gateOpenAfterMs = 0L
    private var manualMuted = false

    fun setEchoTailMs(ms: Long) = synchronized(lock) {
        activeEchoTailMs = ms.coerceAtLeast(0L)
    }

    /**
     * Adjusts the estimated playback end using real `AudioTrack` head remaining time
     * so long turns do not accumulate wall-clock drift.
     */
    fun syncPlaybackRemainingMs(remainingPlaybackMs: Long) = synchronized(lock) {
        val now = clockMs()
        val safeRem = remainingPlaybackMs.coerceAtLeast(0L)
        if (turnPlaybackActive || safeRem > 0L) {
            estimatedPlaybackEndMs = now + safeRem
            gateOpenAfterMs = estimatedPlaybackEndMs + activeEchoTailMs
        }
    }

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
        gateOpenAfterMs = estimatedPlaybackEndMs + activeEchoTailMs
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
            return@synchronized maxOf(gateOpenAfterMs - now, activeEchoTailMs).coerceAtLeast(0L)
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
 * Low-latency echo-gated PCM audio engine for Gemini Live on BYD DiLink 3.0 (Android 10 / API 29).
 *
 * - Input (TX):  16 kHz, mono, 16-bit PCM (40 ms chunks -> 1280 bytes Base64) with RMS pre-TX gate + pre-roll
 * - Output (RX): 24 kHz, mono, 16-bit PCM fed via dedicated coroutine `Channel` + `epoch` using
 *   `AudioTrack.WRITE_NON_BLOCKING` in 20 ms slices (960 bytes) — never blocks OkHttp's reader thread
 *   and never deadlocks `interruptPlayback()` on the UI thread.
 * - Echo cancellation: `VOICE_COMMUNICATION` + AEC + NS + AGC when available, with opt-in
 *   `USAGE_VOICE_COMMUNICATION` / `MODE_IN_COMMUNICATION`.
 * - AudioFocus: acquired per speaking turn with reactive loss listener.
 */
class GeminiLiveAudioEngine(
    context: Context,
    private val onAudioChunkBase64: (String) -> Unit,
    private val onMicLevel: (Float) -> Unit,
    private val channelGate: AudioChannelGate = AudioChannelGate(),
    private val useVoiceCommunication: Boolean = false,
    private val onMicSessionChanged: ((Boolean) -> Unit)? = null,
    private val energyGateEnabled: Boolean = true,
    private val energyGateThreshold: Float = ENERGY_GATE_RMS_THRESHOLD,
    private val onAudioFocusLost: (() -> Unit)? = null
) {
    companion object {
        private const val TAG = "GeminiLiveAudio"
        const val INPUT_SAMPLE_RATE = 16_000
        const val OUTPUT_SAMPLE_RATE = 24_000
        const val INPUT_CHUNK_BYTES = 1_280 // 40 ms @ 16 kHz PCM16 mono
        const val OUTPUT_SLICE_BYTES = 960 // 20 ms @ 24 kHz PCM16 mono
        const val SPEECH_RMS_THRESHOLD = 0.045f
        const val ENERGY_GATE_RMS_THRESHOLD = 0.015f
        private const val ENERGY_HANGOVER_CHUNKS = 12 // ~480 ms tail after speech drops
        private const val MAX_QUEUED_CHUNKS = 512
    }

    private data class PlaybackItem(val epoch: Long, val pcm: ByteArray)

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Volatile
    private var voiceCommEnabled: Boolean = useVoiceCommunication

    @Volatile
    private var previousAudioMode: Int? = null

    @Volatile
    var hasHardwareAec: Boolean = false
        private set

    @Volatile
    var hasHardwareNs: Boolean = false
        private set

    @Volatile
    var hasHardwareAgc: Boolean = false
        private set

    @Volatile
    var activeAudioSourceLabel: String = ""
        private set

    private fun buildSpeechAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(
            if (voiceCommEnabled) AudioAttributes.USAGE_VOICE_COMMUNICATION
            else AudioAttributes.USAGE_ASSISTANT
        )
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusLock = Any()
    private var activeFocusRequest: AudioFocusRequest? = null

    @Volatile
    private var hasFocus = false

    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var recordJob: Job? = null
    private var micSessionActive = false

    private var audioTrack: AudioTrack? = null
    private val trackLock = Any() // only held briefly for state/non-blocking writes
    private val playbackEpoch = AtomicLong(0L)
    private val totalFramesWritten = AtomicLong(0L)
    private val queuedChunkCount = AtomicInteger(0)
    private val playbackChannel = Channel<PlaybackItem>(capacity = Channel.UNLIMITED)
    private var playbackScope: CoroutineScope? = null
    private var playbackJob: Job? = null
    private var abandonFocusJob: Job? = null

    @Volatile
    private var playbackActive = false

    @Volatile
    private var duckedByExternalFocus = false

    fun setUseVoiceCommunication(enabled: Boolean) {
        voiceCommEnabled = enabled
    }

    fun startOutput() {
        synchronized(trackLock) {
            if (audioTrack == null) {
                val minBuf = AudioTrack.getMinBufferSize(
                    OUTPUT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(OUTPUT_SLICE_BYTES * 8)
                val targetBuf = (minBuf * 2).coerceIn(OUTPUT_SLICE_BYTES * 10, OUTPUT_SAMPLE_RATE * 2)
                val attrs = buildSpeechAttributes()
                val track = runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(OUTPUT_SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(targetBuf)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                }.getOrNull()
                totalFramesWritten.set(0L)
                track?.setVolume(if (duckedByExternalFocus) 0.35f else 1.0f)
                track?.play()
                audioTrack = track
                playbackActive = track != null
            }
            if (playbackScope == null) {
                playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            }
            if (playbackJob == null || playbackJob?.isActive != true) {
                startPlaybackConsumerLocked(playbackScope!!)
            }
        }
        if (voiceCommEnabled) {
            enterCommunicationModeIfNeeded()
        }
    }

    private fun startPlaybackConsumerLocked(scope: CoroutineScope) {
        playbackJob = scope.launch {
            while (isActive) {
                val item = playbackChannel.receiveCatching().getOrNull() ?: break
                queuedChunkCount.decrementAndGet().coerceAtLeast(0)
                if (item.epoch != playbackEpoch.get()) continue
                writeSlicesNonBlocking(item.epoch, item.pcm)
            }
        }
    }

    private suspend fun writeSlicesNonBlocking(itemEpoch: Long, pcmBytes: ByteArray) {
        var offset = 0
        while (offset < pcmBytes.size && itemEpoch == playbackEpoch.get()) {
            val sliceLen = minOf(OUTPUT_SLICE_BYTES, pcmBytes.size - offset)
            val written = synchronized(trackLock) {
                val track = audioTrack ?: return
                if (itemEpoch != playbackEpoch.get()) return
                if (!playbackActive) {
                    runCatching { track.play() }
                    playbackActive = true
                }
                track.write(pcmBytes, offset, sliceLen, AudioTrack.WRITE_NON_BLOCKING)
            }
            when {
                written > 0 -> {
                    offset += written
                    val frames = totalFramesWritten.addAndGet((written / 2).toLong())
                    updateGateFromPlaybackHead(frames)
                }
                written == 0 -> delay(5L)
                else -> {
                    Log.w(TAG, "AudioTrack.write returned error=$written")
                    return
                }
            }
        }
    }

    private fun updateGateFromPlaybackHead(writtenFrames: Long) {
        val headFrames = synchronized(trackLock) {
            audioTrack?.playbackHeadPosition?.toLong()?.and(0xFFFFFFFFL) ?: return
        }
        val queuedFrames = (writtenFrames - headFrames).coerceAtLeast(0L)
        val remainingMs = (queuedFrames * 1000L) / OUTPUT_SAMPLE_RATE
        channelGate.syncPlaybackRemainingMs(remainingMs)
    }

    @SuppressLint("MissingPermission")
    fun startCapture(scope: CoroutineScope): Result<String> = runCatching {
        stopCapture()
        val minBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(INPUT_CHUNK_BYTES * 4)

        val (recorder, sourceLabel) = createBestRecorder(minBuf)
            ?: error("Não foi possível inicializar o microfone nesta central.")

        audioRecord = recorder
        activeAudioSourceLabel = sourceLabel
        attachAudioEffects(recorder.audioSessionId)
        if (hasHardwareAec) {
            channelGate.setEchoTailMs(AudioChannelGate.AEC_ECHO_TAIL_COOLDOWN_MS)
        } else {
            channelGate.setEchoTailMs(AudioChannelGate.ECHO_TAIL_COOLDOWN_MS)
        }

        recorder.startRecording()
        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            releaseRecorder()
            error("AudioRecord não entrou em modo de gravação.")
        }
        notifyMicSession(true)

        recordJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(INPUT_CHUNK_BYTES)
            var preRollChunk: ByteArray? = null
            var hangoverRemaining = 0
            var lastReportedGated = false
            while (isActive && recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                val gatedBefore = channelGate.isMicGated()
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val gatedAfter = channelGate.isMicGated()
                    if (gatedBefore || gatedAfter) {
                        preRollChunk = null
                        hangoverRemaining = 0
                        if (!lastReportedGated) {
                            onMicLevel(0f)
                            lastReportedGated = true
                        }
                        continue
                    }
                    lastReportedGated = false
                    val rms = computeNormalizedRms(buffer, read)
                    onMicLevel(rms)

                    if (!energyGateEnabled) {
                        onAudioChunkBase64(Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP))
                        continue
                    }

                    val speechLikely = rms >= energyGateThreshold
                    if (speechLikely) {
                        // Send 1 pre-roll frame so the initial consonant is never clipped
                        preRollChunk?.let { prev ->
                            onAudioChunkBase64(Base64.encodeToString(prev, 0, prev.size, Base64.NO_WRAP))
                            preRollChunk = null
                        }
                        hangoverRemaining = ENERGY_HANGOVER_CHUNKS
                        onAudioChunkBase64(Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP))
                    } else if (hangoverRemaining > 0) {
                        hangoverRemaining--
                        onAudioChunkBase64(Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP))
                    } else {
                        preRollChunk = buffer.copyOf(read)
                    }
                }
            }
        }
        Log.i(
            TAG,
            "Capture ready: source=$sourceLabel sessionId=${recorder.audioSessionId} aec=$hasHardwareAec ns=$hasHardwareNs agc=$hasHardwareAgc voiceComm=$voiceCommEnabled chunkBytes=$INPUT_CHUNK_BYTES"
        )
        sourceLabel
    }

    private fun createBestRecorder(minBuf: Int): Pair<AudioRecord, String>? {
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) return null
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
                    minBuf.coerceAtLeast(INPUT_CHUNK_BYTES * 6)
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
        hasHardwareAec = false
        hasHardwareNs = false
        hasHardwareAgc = false
        if (sessionId <= 0) return
        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching {
                AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
            hasHardwareAec = aec?.enabled == true
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = runCatching {
                NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
            hasHardwareNs = ns?.enabled == true
        }
        if (AutomaticGainControl.isAvailable()) {
            agc = runCatching {
                AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
            hasHardwareAgc = agc?.enabled == true
        }
    }

    fun isMicGated(): Boolean = channelGate.isMicGated()

    fun remainingGateMs(): Long = channelGate.remainingGateMs()

    fun onTurnComplete(): Long {
        val remainingMs = channelGate.onTurnComplete()
        scheduleAbandonFocusAfterDrain(remainingMs)
        return remainingMs
    }

    /**
     * Enqueues 24 kHz mono PCM16 output for asynchronous non-blocking playback and closes the TX gate.
     * Returns `true` when the mic gate transitioned from open to gated on this chunk.
     */
    fun writePcmOutput(pcm24kBytes: ByteArray): Boolean {
        if (pcm24kBytes.isEmpty()) return false
        startOutput()
        abandonFocusJob?.cancel()
        requestAudioFocus()
        val gateJustClosed = channelGate.onOutputPcmQueued(pcm24kBytes.size)
        if (gateJustClosed) onMicLevel(0f)

        val currentEpoch = playbackEpoch.get()
        if (queuedChunkCount.get() >= MAX_QUEUED_CHUNKS) {
            playbackChannel.tryReceive()
            queuedChunkCount.decrementAndGet().coerceAtLeast(0)
        }
        val sent = playbackChannel.trySend(PlaybackItem(currentEpoch, pcm24kBytes))
        if (sent.isSuccess) {
            queuedChunkCount.incrementAndGet()
        }
        return gateJustClosed
    }

    /**
     * Bumps playback epoch, drains queued PCM, and pauses/flushes the track immediately
     * without blocking on any `track.write` call.
     */
    fun interruptPlayback(): Long {
        val tailMs = channelGate.onPlaybackInterrupted()
        playbackEpoch.incrementAndGet()
        drainPlaybackQueue()
        synchronized(trackLock) {
            val track = audioTrack
            totalFramesWritten.set(0L)
            if (track != null) {
                runCatching {
                    track.pause()
                    track.flush()
                    track.play()
                    playbackActive = true
                }
            }
        }
        scheduleAbandonFocusAfterDrain(tailMs)
        return tailMs
    }

    private fun drainPlaybackQueue() {
        while (playbackChannel.tryReceive().isSuccess) {
            queuedChunkCount.decrementAndGet().coerceAtLeast(0)
        }
        queuedChunkCount.set(0)
    }

    fun stopCapture() {
        recordJob?.cancel()
        recordJob = null
        releaseRecorder()
        notifyMicSession(false)
        onMicLevel(0f)
    }

    private fun releaseRecorder() {
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        runCatching { agc?.release() }
        agc = null
        hasHardwareAec = false
        hasHardwareNs = false
        hasHardwareAgc = false
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

    fun stopAll() {
        channelGate.reset()
        abandonFocusJob?.cancel()
        abandonFocusJob = null
        playbackEpoch.incrementAndGet()
        drainPlaybackQueue()
        stopCapture()
        playbackJob?.cancel()
        playbackJob = null
        playbackScope?.cancel()
        playbackScope = null
        synchronized(trackLock) {
            playbackActive = false
            totalFramesWritten.set(0L)
            runCatching { audioTrack?.pause() }
            runCatching { audioTrack?.flush() }
            runCatching { audioTrack?.stop() }
            runCatching { audioTrack?.release() }
            audioTrack = null
        }
        restoreCommunicationModeIfNeeded()
        abandonAudioFocus()
    }

    private fun notifyMicSession(active: Boolean) {
        if (micSessionActive == active) return
        micSessionActive = active
        onMicSessionChanged?.invoke(active)
    }

    private fun scheduleAbandonFocusAfterDrain(delayMs: Long) {
        abandonFocusJob?.cancel()
        val pScope = playbackScope ?: return
        abandonFocusJob = pScope.launch {
            if (delayMs > 0L) delay(delayMs + 120L)
            if (!channelGate.isMicGated() && queuedChunkCount.get() == 0) {
                abandonAudioFocus()
            }
        }
    }

    private fun enterCommunicationModeIfNeeded() {
        val am = audioManager ?: return
        if (previousAudioMode == null) {
            runCatching {
                previousAudioMode = am.mode
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            }
        }
    }

    private fun restoreCommunicationModeIfNeeded() {
        val prev = previousAudioMode ?: return
        previousAudioMode = null
        runCatching { audioManager?.mode = prev }
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        synchronized(focusLock) {
            if (hasFocus) return
            val req = activeFocusRequest ?: runCatching {
                AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(buildSpeechAttributes())
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { change ->
                        when (change) {
                            AudioManager.AUDIOFOCUS_LOSS,
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                                hasFocus = false
                                interruptPlayback()
                                onAudioFocusLost?.invoke()
                            }
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                                duckedByExternalFocus = true
                                synchronized(trackLock) {
                                    runCatching { audioTrack?.setVolume(0.35f) }
                                }
                            }
                            AudioManager.AUDIOFOCUS_GAIN -> {
                                duckedByExternalFocus = false
                                synchronized(trackLock) {
                                    runCatching { audioTrack?.setVolume(1.0f) }
                                }
                            }
                        }
                    }
                    .build()
            }.getOrNull()?.also { activeFocusRequest = it } ?: return
            val res = runCatching { am.requestAudioFocus(req) }.getOrNull()
            hasFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        synchronized(focusLock) {
            val req = activeFocusRequest ?: return
            if (!hasFocus) return
            runCatching { am.abandonAudioFocusRequest(req) }
            hasFocus = false
            duckedByExternalFocus = false
        }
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
