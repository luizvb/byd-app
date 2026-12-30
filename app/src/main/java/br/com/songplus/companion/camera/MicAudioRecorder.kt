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
    private var worker: Thread? = null
    @Volatile private var stoppedLatch: CountDownLatch? = null
    @Volatile private var activeSampleRate: Int = 0
    @Volatile private var formatEmitted = false

    val sampleRateHz: Int get() = activeSampleRate
    val isRunning: Boolean get() = running.get()

    @Synchronized
    fun start(startNanoTimeNs: Long): Boolean {
        if (running.get()) return true
        val config = probeAudioRecord()
        if (config == null) {
            callbacks.onUnavailable("Microfone indisponível nesta central · gravando sem áudio")
            return false
        }
        val audioRecord = config.record
        val codec = createAacEncoder(config.sampleRate, config.bitrate, config.readBufferBytes)
        if (codec == null) {
            runCatching { audioRecord.release() }
            callbacks.onUnavailable("Encoder AAC indisponível · gravando sem áudio")
            return false
        }

        val recordingStarted = runCatching {
            audioRecord.startRecording()
            audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)
        if (!recordingStarted) {
            runCatching { audioRecord.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            callbacks.onUnavailable("Microfone em uso ou sem permissão · gravando sem áudio")
            return false
        }

        activeSampleRate = config.sampleRate
        formatEmitted = false
        val latch = CountDownLatch(1)
        stoppedLatch = latch
        running.set(true)

        worker = Thread({
            captureLoop(audioRecord, codec, config.sampleRate, config.readBufferBytes, startNanoTimeNs, latch)
        }, "AvmMicAudio").apply {
            isDaemon = true
            start()
        }
        return true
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

    private fun captureLoop(
        audioRecord: AudioRecord,
        codec: MediaCodec,
        sampleRate: Int,
        readBufferBytes: Int,
        startNanoTimeNs: Long,
        latch: CountDownLatch
    ) {
        val info = MediaCodec.BufferInfo()
        val pcmBuf = ByteArray(readBufferBytes)
        var anchorPtsUs = -1L
        var totalSamples = 0L
        var lastInputPtsUs = -1L
        var lastOutputPtsUs = -1L
        var fatalBeforeFormat = false
        var unavailableReason: String? = null

        try {
            while (running.get()) {
                val read = audioRecord.read(pcmBuf, 0, pcmBuf.size)
                when {
                    read > 0 -> {
                        // Ensure even byte count for 16-bit PCM frames
                        val validBytes = read and 1.inv()
                        if (validBytes <= 0) continue
                        val clockPtsUs = ((System.nanoTime() - startNanoTimeNs) / 1000L).coerceAtLeast(0L)
                        if (anchorPtsUs < 0L) anchorPtsUs = clockPtsUs
                        var rawPtsUs = anchorPtsUs + (totalSamples * 1_000_000L) / sampleRate
                        // Re-anchor only on severe stalls to preserve smooth audio cadence without jitter
                        if (abs(rawPtsUs - clockPtsUs) > 500_000L) {
                            anchorPtsUs = clockPtsUs
                            totalSamples = 0L
                            rawPtsUs = clockPtsUs
                        }
                        var offset = 0
                        while (offset < validBytes && running.get()) {
                            val idx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                            if (idx >= 0) {
                                val input = codec.getInputBuffer(idx)
                                if (input != null) {
                                    input.clear()
                                    val chunk = minOf(validBytes - offset, input.remaining()) and 1.inv()
                                    if (chunk > 0) {
                                        input.put(pcmBuf, offset, chunk)
                                        val ptsUs = if (lastInputPtsUs >= 0L) {
                                            maxOf(lastInputPtsUs + 1L, rawPtsUs)
                                        } else {
                                            rawPtsUs
                                        }
                                        codec.queueInputBuffer(idx, 0, chunk, ptsUs, 0)
                                        lastInputPtsUs = ptsUs
                                        val chunkSamples = chunk / 2L
                                        totalSamples += chunkSamples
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
                                lastOutputPtsUs = drainOutput(codec, info, endOfStream = false, lastOutputPtsUs)
                            }
                        }
                        lastOutputPtsUs = drainOutput(codec, info, endOfStream = false, lastOutputPtsUs)
                    }
                    read == AudioRecord.ERROR_DEAD_OBJECT || read == AudioRecord.ERROR_INVALID_OPERATION -> {
                        if (!formatEmitted) {
                            fatalBeforeFormat = true
                            unavailableReason = "Falha de leitura do microfone ($read) · gravando sem áudio"
                        }
                        break
                    }
                    read < 0 -> {
                        // Brief error; retry until stopped or repeated failure
                        lastOutputPtsUs = drainOutput(codec, info, endOfStream = false, lastOutputPtsUs)
                        Thread.sleep(10L)
                    }
                }
            }

            // Queue EOS to flush the AAC encoder cleanly
            val eosPtsUs = (lastInputPtsUs + 1_000L).coerceAtLeast(0L)
            var eosQueued = false
            for (attempt in 0 until 10) {
                val idx = codec.dequeueInputBuffer(25_000L)
                if (idx >= 0) {
                    codec.queueInputBuffer(idx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eosQueued = true
                    break
                }
                lastOutputPtsUs = drainOutput(codec, info, endOfStream = false, lastOutputPtsUs)
            }
            if (eosQueued) {
                drainOutput(codec, info, endOfStream = true, lastOutputPtsUs)
            }
        } catch (t: Throwable) {
            if (!formatEmitted) {
                fatalBeforeFormat = true
                unavailableReason = "Erro no microfone (${t.message ?: t.javaClass.simpleName}) · gravando sem áudio"
            }
        } finally {
            running.set(false)
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            if (fatalBeforeFormat || !formatEmitted) {
                callbacks.onUnavailable(unavailableReason ?: "Microfone sem amostras · gravando sem áudio")
            }
            latch.countDown()
        }
    }

    private fun drainOutput(
        codec: MediaCodec,
        info: MediaCodec.BufferInfo,
        endOfStream: Boolean,
        initialLastPtsUs: Long
    ): Long {
        var lastPtsUs = initialLastPtsUs
        var spins = 0
        val timeoutUs = if (endOfStream) 20_000L else 0L
        while (true) {
            val out = codec.dequeueOutputBuffer(info, timeoutUs)
            when {
                out == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return lastPtsUs
                    if (++spins > 40) return lastPtsUs
                }
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    formatEmitted = true
                    callbacks.onFormatChanged(codec.outputFormat)
                }
                out >= 0 -> {
                    val data = codec.getOutputBuffer(out)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (data != null && info.size > 0 && !isConfig) {
                        val safePts = if (lastPtsUs >= 0L) {
                            maxOf(lastPtsUs + 1L, info.presentationTimeUs.coerceAtLeast(0L))
                        } else {
                            info.presentationTimeUs.coerceAtLeast(0L)
                        }
                        info.presentationTimeUs = safePts
                        lastPtsUs = safePts
                        data.position(info.offset)
                        data.limit(info.offset + info.size)
                        callbacks.onSample(data, info)
                    }
                    codec.releaseOutputBuffer(out, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return lastPtsUs
                }
                else -> return lastPtsUs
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
        private val SAMPLE_RATES = intArrayOf(44_100, 48_000, 16_000)
        private val AUDIO_SOURCES = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER
        )
        private const val INPUT_TIMEOUT_US = 10_000L

        /** Utility to align arbitrary monotonic clock readings onto a strictly non-decreasing sequence. */
        fun clampMonotonicPtsUs(rawPtsUs: Long, lastPtsUs: Long): Long {
            val nonNeg = rawPtsUs.coerceAtLeast(0L)
            return if (lastPtsUs >= 0L) maxOf(lastPtsUs + 1L, nonNeg) else nonNeg
        }
    }
}
