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
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * Full-duplex PCM audio engine for Gemini Live on BYD DiLink 3.0 (Android 10 / API 29).
 *
 * - Input:  16 kHz, mono, 16-bit PCM (~100 ms chunks -> 3200 bytes Base64)
 * - Output: 24 kHz, mono, 16-bit PCM streamed via `AudioTrack(MODE_STREAM)`
 * - Echo cancellation: tries `VOICE_COMMUNICATION` + AEC + NoiseSuppressor with automatic fallback to `MIC`
 * - Barge-in: `interruptPlayback()` pauses & flushes buffered output immediately
 */
class GeminiLiveAudioEngine(
    context: Context,
    private val onAudioChunkBase64: (String) -> Unit,
    private val onMicLevel: (Float) -> Unit
) {
    companion object {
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
            while (isActive && recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val rms = computeNormalizedRms(buffer, read)
                    onMicLevel(rms)
                    val encoded = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                    onAudioChunkBase64(encoded)
                }
            }
        }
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

    fun writePcmOutput(pcm24kBytes: ByteArray) {
        if (pcm24kBytes.isEmpty()) return
        synchronized(trackLock) {
            val track = audioTrack ?: return
            if (!playbackActive) {
                runCatching { track.play() }
                playbackActive = true
            }
            runCatching { track.write(pcm24kBytes, 0, pcm24kBytes.size) }
        }
    }

    fun interruptPlayback() {
        synchronized(trackLock) {
            val track = audioTrack ?: return
            runCatching {
                track.pause()
                track.flush()
                track.play()
                playbackActive = true
            }
        }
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
