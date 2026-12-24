package br.com.songplus.companion.camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

/**
 * Minimal H.264 → MP4 writer fed with raw NV21 frames (no Surface needed), used for the BYD AVM
 * cameras which hand us CPU buffers instead of a Camera2 surface.
 *
 * Not thread-safe: call all methods from the same worker thread.
 */
class AvmMp4Writer(
    private val file: File,
    private val width: Int,
    private val height: Int,
    private val fps: Int = 15,
    private val bitrate: Int = 3_000_000
) {
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var firstPtsUs = -1L
    private var framesWritten = 0
    private val info = MediaCodec.BufferInfo()
    private var scratch: ByteArray? = null

    val frameCount: Int get() = framesWritten

    fun start(): Result<Unit> = runCatching {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        codec = c
        file.parentFile?.mkdirs()
        muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }.onFailure { release() }

    /** [nv21] must be width×height NV21. Timestamp is wall-clock based so segments keep real time. */
    fun writeFrame(nv21: ByteArray, nowMs: Long): Boolean {
        val c = codec ?: return false
        return runCatching {
            if (firstPtsUs < 0) firstPtsUs = nowMs * 1000L
            val ptsUs = nowMs * 1000L - firstPtsUs
            val needed = width * height * 3 / 2
            val buf = scratch?.takeIf { it.size >= needed } ?: ByteArray(needed).also { scratch = it }
            System.arraycopy(nv21, 0, buf, 0, minOf(nv21.size, needed))
            AvmFrameCropper.nv21ToNv12InPlace(buf, width, height)

            val idx = c.dequeueInputBuffer(20_000L)
            if (idx >= 0) {
                val input = c.getInputBuffer(idx)!!
                input.clear()
                input.put(buf, 0, needed)
                c.queueInputBuffer(idx, 0, needed, ptsUs, 0)
                framesWritten++
            }
            drain(endOfStream = false)
            true
        }.getOrDefault(false)
    }

    /** Flushes the encoder and finalises the MP4. Returns true when a playable file was produced. */
    fun finish(): Boolean {
        val c = codec
        var ok = false
        if (c != null && framesWritten > 0) {
            runCatching {
                val idx = c.dequeueInputBuffer(50_000L)
                if (idx >= 0) {
                    c.queueInputBuffer(idx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                drain(endOfStream = true)
                ok = muxerStarted
            }
        }
        release()
        if (!ok) runCatching { file.delete() }
        return ok && file.exists() && file.length() > 0L
    }

    private fun drain(endOfStream: Boolean) {
        val c = codec ?: return
        val m = muxer ?: return
        var spins = 0
        while (true) {
            val out = c.dequeueOutputBuffer(info, if (endOfStream) 20_000L else 0L)
            when {
                out == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    if (++spins > 50) return
                }
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = m.addTrack(c.outputFormat)
                        m.start()
                        muxerStarted = true
                    }
                }
                out >= 0 -> {
                    val data = c.getOutputBuffer(out)
                    if (data != null && info.size > 0 && muxerStarted &&
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        data.position(info.offset)
                        data.limit(info.offset + info.size)
                        m.writeSampleData(trackIndex, data, info)
                    }
                    c.releaseOutputBuffer(out, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }
        }
    }

    private fun release() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { if (muxerStarted) muxer?.stop() }
        runCatching { muxer?.release() }
        muxer = null
        muxerStarted = false
    }
}
