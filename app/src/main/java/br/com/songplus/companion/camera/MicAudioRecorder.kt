package br.com.songplus.companion.camera

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Captures mono 16-bit PCM from the vehicle microphone and encodes it to AAC-LC via [MediaCodec].
 * Timestamps are aligned monotonically to the video writer's `startNanoTimeNs` timeline.
 *
 * Gracefully reports unavailability instead of throwing if the microphone is missing, denied, or busy.
 */
class MicAudioRecorder(
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onFormatChanged(format: MediaFormat)
        fun onSample(data: ByteBuffer, info: MediaCodec.BufferInfo)
        fun onUnavailable(reason: String)
    }

    private val running = AtomicBoolean(false)
    private val pausedForVoice = AtomicBoolean(false)
    private var worker: Thread? = null
    @Volatile private var stoppedLatch: CountDownLatch? = null
    @Volatile private var activeSampleRate: Int = 0
    @Volatile private var formatEmitted = false
    private var loopLastOutputPtsUs: Long = -1L

    val sampleRateHz: Int get() = activeSampleRate
    val isRunning: Boolean get() = running.get()
    val isPausedForVoice: Boolean get() = pausedForVoice.get()

    /**
     * Launches audio probe + capture asynchronously on a dedicated daemon thread so video encoding
     * start is never blocked waiting on AudioRecord initialization.
     */
    @Synchronized
    fun start(startNanoTimeNs: Long): Boolean {
        if (running.get()) return true
        pausedForVoice.set(false)
        formatEmitted = false
        loopLastOutputPtsUs = -1L
        val latch = CountDownLatch(1)
        stoppedLatch = latch
        running.set(true)

        worker = Thread({
            initAndCaptureLoop(startNanoTimeNs, latch)
        }, "AvmMicAudio").apply {
            isDaemon = true
            start()
        }
        return true
    }

    /** Temporarily releases AudioRecord so Gemini Live / voice input can capture exclusively. */
    fun pauseForVoice() {
        pausedForVoice.set(true)
    }

    /** Resumes microphone capture after a voice session ends (feeds silence seamlessly in the meantime). */
    fun resumeAfterVoice() {
        pausedForVoice.set(false)
    }

    /** Non-blocking stop signal safe to invoke from within [Callbacks]. */
    fun requestStop() {
        running.set(false)
    }

    fun stop(waitMs: Long = 1_500L) {
        val wasRunning = running.getAndSet(false)
        val latch = stoppedLatch
        if (wasRunning || latch != null) {
            runCatching { latch?.await(waitMs, TimeUnit.MILLISECONDS) }
        }
        worker = null
    }

    private fun initAndCaptureLoop(startNanoTimeNs: Long, latch: CountDownLatch) {
        var audioRecord: AudioRecord? = null
        var codec: MediaCodec? = null
        var fatalBeforeFormat = false
        var unavailableReason: String? = null

        try {
            if (!running.get()) return
            // If a voice session is active when recording starts, delay hardware open until resumed
            // while still initializing the AAC encoder using the preferred 48 kHz rate.
            val config: RecordConfig? = if (!pausedForVoice.get()) {
                probeAudioRecord()
            } else {
                null
            }
            val sampleRate = config?.sampleRate ?: DEFAULT_FALLBACK_RATE_HZ
            val bitrate = config?.bitrate ?: 96_000
            val readBufferBytes = config?.readBufferBytes ?: 4096

            if (config == null && !pausedForVoice.get()) {
                fatalBeforeFormat = true
                unavailableReason = "Microfone indisponível nesta central · gravando sem áudio"
                return
            }

            audioRecord = config?.record
            codec = createAacEncoder(sampleRate, bitrate, readBufferBytes)
            if (codec == null) {
                fatalBeforeFormat = true
                unavailableReason = "Encoder AAC indisponível · gravando sem áudio"
                return
            }

            if (audioRecord != null) {
                val recordingStarted = runCatching {
                    audioRecord!!.startRecording()
                    audioRecord!!.recordingState == AudioRecord.RECORDSTATE_RECORDING
                }.getOrDefault(false)
                if (!recordingStarted) {
                    fatalBeforeFormat = true
                    unavailableReason = "Microfone em uso ou sem permissão · gravando sem áudio"
                    return
                }
            }

            activeSampleRate = sampleRate
            audioRecord = captureLoop(
                initialRecord = audioRecord,
                codec = codec,
                sampleRate = sampleRate,
                readBufferBytes = readBufferBytes,
                startNanoTimeNs = startNanoTimeNs
            )
        } catch (t: Throwable) {
            if (!formatEmitted) {
                fatalBeforeFormat = true
                unavailableReason = "Erro no microfone (${t.message ?: t.javaClass.simpleName}) · gravando sem áudio"
            }
        } finally {
            running.set(false)
            runCatching { audioRecord?.stop() }
            runCatching { audioRecord?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            if (fatalBeforeFormat || !formatEmitted) {
                callbacks.onUnavailable(unavailableReason ?: "Microfone sem amostras · gravando sem áudio")
            }
            latch.countDown()
        }
    }

    private fun captureLoop(
        initialRecord: AudioRecord?,
        codec: MediaCodec,
        sampleRate: Int,
        readBufferBytes: Int,
        startNanoTimeNs: Long
    ): AudioRecord? {
        var audioRecord = initialRecord
        val info = MediaCodec.BufferInfo()
        val pcmBuf = ByteArray(readBufferBytes)
        val silenceBytes = ((sampleRate * 2) / 50) and 1.inv() // ~20 ms mono PCM-16 silence
        val silenceBuf = ByteArray(maxOf(silenceBytes, 640))
        var anchorPtsUs = -1L
        var totalSamples = 0L
        var lastInputPtsUs = -1L
        var lastReopenAttemptMs = 0L

        while (running.get()) {
            // Release AudioRecord cleanly during voice/Gemini Live turns and feed silence to keep A/V locked.
            if (pausedForVoice.get()) {
                if (audioRecord != null) {
                    runCatching { audioRecord!!.stop() }
                    runCatching { audioRecord!!.release() }
                    audioRecord = null
                }
                val clockPtsUs = ((System.nanoTime() - startNanoTimeNs) / 1000L).coerceAtLeast(0L)
                if (anchorPtsUs < 0L) anchorPtsUs = clockPtsUs
                val expectedPtsUs = anchorPtsUs + (totalSamples * 1_000_000L) / sampleRate
                if (clockPtsUs >= expectedPtsUs) {
                    val queued = feedPcmToEncoder(codec, silenceBuf, silenceBuf.size, expectedPtsUs, sampleRate, lastInputPtsUs, info)
                    lastInputPtsUs = queued.first
                    totalSamples += queued.second
                    drainOutput(codec, info, endOfStream = false)
                } else {
                    Thread.sleep(10L)
                }
                continue
            }

            // Re-open AudioRecord after voice session finishes.
            if (audioRecord == null) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastReopenAttemptMs >= 500L) {
                    lastReopenAttemptMs = nowMs
                    val reopened = probeAudioRecordForRate(sampleRate)
                    if (reopened != null) {
                        val ok = runCatching {
                            reopened.startRecording()
                            reopened.recordingState == AudioRecord.RECORDSTATE_RECORDING
                        }.getOrDefault(false)
                        if (ok) {
                            audioRecord = reopened
                        } else {
                            runCatching { reopened.release() }
                        }
                    }
                }
                if (audioRecord == null) {
                    val clockPtsUs = ((System.nanoTime() - startNanoTimeNs) / 1000L).coerceAtLeast(0L)
                    if (anchorPtsUs < 0L) anchorPtsUs = clockPtsUs
                    val expectedPtsUs = anchorPtsUs + (totalSamples * 1_000_000L) / sampleRate
                    val queued = feedPcmToEncoder(codec, silenceBuf, silenceBuf.size, expectedPtsUs, sampleRate, lastInputPtsUs, info)
                    lastInputPtsUs = queued.first
                    totalSamples += queued.second
                    drainOutput(codec, info, endOfStream = false)
                    Thread.sleep(15L)
                    continue
                }
            }

            val read = audioRecord.read(pcmBuf, 0, pcmBuf.size)
            when {
                read > 0 -> {
                    val validBytes = read and 1.inv()
                    if (validBytes <= 0) continue
                    val clockPtsUs = ((System.nanoTime() - startNanoTimeNs) / 1000L).coerceAtLeast(0L)
                    if (anchorPtsUs < 0L) anchorPtsUs = clockPtsUs
                    var rawPtsUs = anchorPtsUs + (totalSamples * 1_000_000L) / sampleRate

                    // Compensate severe stalls (>500 ms) by injecting bounded silence instead of jumping timeline.
                    val lagUs = clockPtsUs - rawPtsUs
                    if (lagUs > STALL_COMPENSATION_THRESHOLD_US) {
                        val gapUs = minOf(lagUs, MAX_SILENCE_FILL_US)
                        var remainingSamples = (gapUs * sampleRate) / 1_000_000L
                        val silenceChunkSamples = silenceBuf.size / 2L
                        while (remainingSamples > 0L && running.get() && !pausedForVoice.get()) {
                            val bytesToWrite = (minOf(remainingSamples, silenceChunkSamples) * 2L).toInt() and 1.inv()
                            if (bytesToWrite <= 0) break
                            val res = feedPcmToEncoder(codec, silenceBuf, bytesToWrite, rawPtsUs, sampleRate, lastInputPtsUs, info)
                            lastInputPtsUs = res.first
                            totalSamples += res.second
                            remainingSamples -= res.second
                            rawPtsUs = anchorPtsUs + (totalSamples * 1_000_000L) / sampleRate
                            drainOutput(codec, info, endOfStream = false)
                        }
                        if (lagUs > MAX_SILENCE_FILL_US) {
                            anchorPtsUs = clockPtsUs
                            totalSamples = 0L
                            rawPtsUs = clockPtsUs
                        }
                    } else if (lagUs < -STALL_COMPENSATION_THRESHOLD_US) {
                        anchorPtsUs = clockPtsUs
                        totalSamples = 0L
                        rawPtsUs = clockPtsUs
                    }

                    val res = feedPcmToEncoder(codec, pcmBuf, validBytes, rawPtsUs, sampleRate, lastInputPtsUs, info)
                    lastInputPtsUs = res.first
                    totalSamples += res.second
                    drainOutput(codec, info, endOfStream = false)
                }
                read == AudioRecord.ERROR_DEAD_OBJECT || read == AudioRecord.ERROR_INVALID_OPERATION -> {
                    val rec = audioRecord
                    runCatching { rec?.release() }
                    audioRecord = null
                    if (!formatEmitted) {
                        throw IllegalStateException("Falha de leitura do microfone ($read)")
                    }
                    Thread.sleep(50L)
                }
                read < 0 -> {
                    drainOutput(codec, info, endOfStream = false)
                    Thread.sleep(10L)
                }
            }
        }

        // Queue EOS to flush the AAC encoder cleanly.
        val eosPtsUs = (lastInputPtsUs + 1_000L).coerceAtLeast(0L)
        var eosQueued = false
        for (attempt in 0 until 10) {
            val idx = codec.dequeueInputBuffer(25_000L)
            if (idx >= 0) {
                codec.queueInputBuffer(idx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                eosQueued = true
                break
            }
            drainOutput(codec, info, endOfStream = false)
        }
        if (eosQueued) {
            drainOutput(codec, info, endOfStream = true)
        }
        return audioRecord
    }

    /** Feeds PCM bytes to encoder and returns `(updatedLastInputPtsUs, samplesQueued)`. */
    private fun feedPcmToEncoder(
        codec: MediaCodec,
        src: ByteArray,
        validBytes: Int,
        initialPtsUs: Long,
        sampleRate: Int,
        initialLastInputPtsUs: Long,
        info: MediaCodec.BufferInfo
    ): Pair<Long, Long> {
        var offset = 0
        var rawPtsUs = initialPtsUs
        var lastInputPtsUs = initialLastInputPtsUs
        var queuedSamples = 0L
        while (offset < validBytes && running.get()) {
            val idx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (idx >= 0) {
                val input = codec.getInputBuffer(idx)
                if (input != null) {
                    input.clear()
                    val chunk = minOf(validBytes - offset, input.remaining()) and 1.inv()
                    if (chunk > 0) {
                        input.put(src, offset, chunk)
                        val ptsUs = clampMonotonicPtsUs(rawPtsUs, lastInputPtsUs)
                        codec.queueInputBuffer(idx, 0, chunk, ptsUs, 0)
                        lastInputPtsUs = ptsUs
                        val chunkSamples = chunk / 2L
                        queuedSamples += chunkSamples
                        rawPtsUs += (chunkSamples * 1_000_000L) / sampleRate
                        offset += chunk
                    } else {
                        codec.queueInputBuffer(idx, 0, 0, 0L, 0)
                        break
                    }
                } else {
                    codec.queueInputBuffer(idx, 0, 0, 0L, 0)
                    break
                }
            } else {
                drainOutput(codec, info, endOfStream = false)
            }
        }
        return lastInputPtsUs to queuedSamples
    }

    private fun drainOutput(
        codec: MediaCodec,
        info: MediaCodec.BufferInfo,
        endOfStream: Boolean
    ) {
        var spins = 0
        val timeoutUs = if (endOfStream) 20_000L else 0L
        while (true) {
            val out = codec.dequeueOutputBuffer(info, timeoutUs)
            when {
                out == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    if (++spins > 40) return
                }
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    formatEmitted = true
                    callbacks.onFormatChanged(codec.outputFormat)
                }
                out >= 0 -> {
                    val data = codec.getOutputBuffer(out)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (data != null && info.size > 0 && !isConfig) {
                        val safePts = clampMonotonicPtsUs(info.presentationTimeUs, loopLastOutputPtsUs)
                        info.presentationTimeUs = safePts
                        loopLastOutputPtsUs = safePts
                        data.position(info.offset)
                        data.limit(info.offset + info.size)
                        callbacks.onSample(data, info)
                    }
                    codec.releaseOutputBuffer(out, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
                else -> return
            }
        }
    }

    private data class RecordConfig(
        val record: AudioRecord,
        val sampleRate: Int,
        val bitrate: Int,
        val readBufferBytes: Int
    )

    @SuppressLint("MissingPermission")
    private fun probeAudioRecordForRate(rate: Int): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null
        val bufBytes = maxOf(minBuf * 2, 4096) and 1.inv()
        for (source in AUDIO_SOURCES) {
            val rec = runCatching {
                AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
            }.getOrNull() ?: continue
            if (rec.state == AudioRecord.STATE_INITIALIZED) return rec
            runCatching { rec.release() }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun probeAudioRecord(): RecordConfig? {
        for (source in AUDIO_SOURCES) {
            for (rate in SAMPLE_RATES) {
                val minBuf = AudioRecord.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) continue
                val bufBytes = maxOf(minBuf * 2, 4096) and 1.inv()
                val rec = runCatching {
                    AudioRecord(
                        source,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufBytes
                    )
                }.getOrNull() ?: continue
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    val bitrate = if (rate >= 44_100) 96_000 else 64_000
                    return RecordConfig(rec, rate, bitrate, minOf(maxOf(minBuf, 2048), 8192) and 1.inv())
                }
                runCatching { rec.release() }
            }
        }
        return null
    }

    private fun createAacEncoder(sampleRate: Int, bitrate: Int, readBufferBytes: Int): MediaCodec? =
        runCatching {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(readBufferBytes * 2, 16_384))
                setInteger(MediaFormat.KEY_CHANNEL_COUNT, 1)
                setInteger(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
            }
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
        }.getOrNull()

    companion object {
        // Prioritize 48 kHz (native Qualcomm/DiLink AudioFlinger rate) to avoid unnecessary resampling.
        private val SAMPLE_RATES = intArrayOf(48_000, 44_100, 16_000)
        private const val DEFAULT_FALLBACK_RATE_HZ = 48_000
        private val AUDIO_SOURCES = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER
        )
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val STALL_COMPENSATION_THRESHOLD_US = 500_000L
        private const val MAX_SILENCE_FILL_US = 5_000_000L

        /** Utility to align arbitrary monotonic clock readings onto a strictly non-decreasing sequence. */
        fun clampMonotonicPtsUs(rawPtsUs: Long, lastPtsUs: Long): Long {
            val nonNeg = rawPtsUs.coerceAtLeast(0L)
            return if (lastPtsUs >= 0L) maxOf(lastPtsUs + 1L, nonNeg) else nonNeg
        }
    }
}
