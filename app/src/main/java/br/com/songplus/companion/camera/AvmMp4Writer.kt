package br.com.songplus.companion.camera

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * H.264 (+ optional AAC-LC microphone audio) → MP4 writer fed with raw NV21 frames (no Surface needed),
 * used for the BYD AVM cameras which deliver CPU buffers instead of a Camera2 surface.
 *
 * Guarantees:
 *  - Probes encoder capabilities for color format (SemiPlanar / Planar / Flexible) and respects stride/sliceHeight.
 *  - Prefers Baseline profile (no B-frames) for universal playback compatibility.
 *  - Enforces even dimensions and independent strictly-monotonic microsecond PTS from a shared `System.nanoTime()` baseline.
 *  - Prevents muxer deadlock when audio is enabled (waits bounded window for audio format + first sample,
 *    never drops initial IDR keyframe, never adds an empty audio track, falls back seamlessly to video-only).
 *  - Writes atomically to `<name>.mp4.tmp`, checks `muxer.stop()` success and `Mp4Validator.isPlayableMp4()`,
 *    and renames to [file] only when valid.
 *
 * Video calls ([start], [writeFrame], [finish]) must be made from the same worker thread.
 * Audio callbacks execute on [MicAudioRecorder]'s daemon thread and synchronize on [muxerLock].
 */
class AvmMp4Writer(
    private val file: File,
    width: Int,
    height: Int,
    private val fps: Int = 15,
    private val bitrate: Int = 3_000_000,
    private val enableAudio: Boolean = false,
    private val onAudioStateChanged: ((Boolean, String?) -> Unit)? = null
) {
    val encodedWidth: Int = (width and 1.inv()).coerceAtLeast(16)
    val encodedHeight: Int = (height and 1.inv()).coerceAtLeast(16)
    val tempFile: File = Mp4Validator.tempFileFor(file)

    private var codec: MediaCodec? = null
    private var selectedColorFormat: Int = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
    private var encoderStride: Int = encodedWidth
    private var encoderSliceHeight: Int = encodedHeight

    private var muxer: MediaMuxer? = null
    private val muxerLock = Any()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private var videoFormatArrivedMs = 0L
    private var videoCsdFallback: ByteArray? = null
    private var audioAbandoned = !enableAudio
    private var audioDone = !enableAudio
    private var lastReportedAudioActive: Boolean? = null
    private var lastReportedAudioNote: String? = null
    private var micRecorder: MicAudioRecorder? = null

    private data class QueuedSample(
        val bytes: ByteArray,
        val ptsUs: Long,
        val flags: Int
    )

    private val pendingVideoSamples = ArrayDeque<QueuedSample>()
    private val pendingAudioSamples = ArrayDeque<QueuedSample>()
    private var pendingVideoHasKeyframe = false
    private var firstVideoIdrPtsUs: Long = -1L

    private var startNanoTimeNs = 0L
    private var lastVideoInputPtsUs = -1L
    private var lastVideoOutputPtsUs = -1L
    private var lastAudioOutputPtsUs = -1L
    private var framesWritten = 0
    private var writtenVideoSamples = 0
    private var writtenAudioSamples = 0
    private var approxWrittenBytes = 0L
    private var lastObservedTempBytes = 0L
    private var finished = false
    private val videoInfo = MediaCodec.BufferInfo()
    private val writeVideoInfo = MediaCodec.BufferInfo()
    private val writeAudioInfo = MediaCodec.BufferInfo()
    private var convertScratch: ByteArray? = null
    private var i420UScratch: ByteArray? = null
    private var i420VScratch: ByteArray? = null

    val frameCount: Int get() = framesWritten
    val isAudioActive: Boolean get() = synchronized(muxerLock) { audioTrackIndex >= 0 && !audioAbandoned }

    /** Returns the largest known byte count written to [tempFile] (summed sample bytes vs periodic stat). */
    fun currentFileSizeBytes(): Long = synchronized(muxerLock) {
        maxOf(approxWrittenBytes, lastObservedTempBytes)
    }

    /** Returns true once the active MP4 file reaches or exceeds [maxBytes]. */
    fun hasReachedMaxFileSize(maxBytes: Long): Boolean =
        maxBytes > 0L && currentFileSizeBytes() >= maxBytes

    internal fun recordSampleBytesForTest(byteCount: Int, isVideo: Boolean = true) {
        synchronized(muxerLock) {
            onSampleWrittenLocked(byteCount, isVideo)
        }
    }

    fun start(): Result<Unit> = runCatching {
        file.parentFile?.mkdirs()
        runCatching { tempFile.delete() }
        synchronized(muxerLock) {
            approxWrittenBytes = 0L
            lastObservedTempBytes = 0L
        }

        val (c, colorFmt) = createCompatibleVideoEncoder(encodedWidth, encodedHeight, fps, bitrate)
        selectedColorFormat = colorFmt
        codec = c
        runCatching {
            val inFmt = c.inputFormat
            if (inFmt.containsKey(MediaFormat.KEY_STRIDE)) {
                encoderStride = inFmt.getInteger(MediaFormat.KEY_STRIDE).coerceAtLeast(encodedWidth)
            }
            if (inFmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) {
                encoderSliceHeight = inFmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT).coerceAtLeast(encodedHeight)
            }
        }

        muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        startNanoTimeNs = System.nanoTime()

        if (enableAudio) {
            val mic = MicAudioRecorder(object : MicAudioRecorder.Callbacks {
                override fun onFormatChanged(format: MediaFormat) {
                    onAudioFormatReady(format)
                }

                override fun onSample(data: ByteBuffer, info: MediaCodec.BufferInfo) {
                    onEncodedAudioSample(data, info)
                }

                override fun onUnavailable(reason: String) {
                    onAudioUnavailable(reason)
                }
            })
            micRecorder = mic
            val started = mic.start(startNanoTimeNs)
            if (!started) {
                micRecorder = null
                synchronized(muxerLock) {
                    audioAbandoned = true
                    audioDone = true
                }
            }
        } else {
            reportAudioState(false, null)
        }
    }.onFailure {
        releaseAll()
        runCatching { tempFile.delete() }
    }

    /**
     * Queues a raw [nv21] frame (`encodedWidth × encodedHeight` or larger even dimensions).
     * [monoTimeUs] is a monotonic timestamp in microseconds (defaults to `System.nanoTime() / 1000L`).
     * Returns `false` only on fatal encoder/muxer errors (transient buffer-busy drops return `true`).
     */
    fun writeFrame(nv21: ByteArray, monoTimeUs: Long = System.nanoTime() / 1000L): Boolean {
        val c = codec ?: return false
        if (finished) return false
        val needed = encodedWidth * encodedHeight * 3 / 2
        if (nv21.size < needed) return false

        return runCatching {
            val baseUs = startNanoTimeNs / 1000L
            val rawPtsUs = if (monoTimeUs >= baseUs) monoTimeUs - baseUs else (System.nanoTime() - startNanoTimeNs) / 1000L
            val ptsUs = nextMonotonicPtsUs(rawPtsUs, lastVideoInputPtsUs, minStepUs = 1_000L)

            val idx = c.dequeueInputBuffer(20_000L)
            if (idx >= 0) {
                val queued = fillVideoInputBuffer(c, idx, nv21, needed)
                if (queued > 0) {
                    c.queueInputBuffer(idx, 0, queued, ptsUs, 0)
                    lastVideoInputPtsUs = ptsUs
                    framesWritten++
                } else {
                    c.queueInputBuffer(idx, 0, 0, ptsUs, 0)
                }
            }
            drainVideo(endOfStream = false)
            synchronized(muxerLock) {
                maybeStartMuxerLocked(forceVideoOnly = false)
            }
            true
        }.getOrDefault(false)
    }

    /** Temporarily releases the microphone so Gemini Live can capture exclusively. */
    fun pauseAudioForVoice() {
        micRecorder?.pauseForVoice()
    }

    /** Resumes microphone capture after a voice session ends. */
    fun resumeAudioAfterVoice() {
        micRecorder?.resumeAfterVoice()
    }

    /** Fast finalization path for emergency shutdowns (bounded short waits). */
    fun finalizeQuickly(): Boolean = finishInternal(micWaitMs = 250L, maxEosAttempts = 3)

    /**
     * Stops audio, flushes video EOS, stops and releases the muxer, validates the `.tmp` MP4 container,
     * and atomically renames it to [file]. Returns `true` only when a playable MP4 was committed.
     */
    fun finish(): Boolean = finishInternal(micWaitMs = 1_200L, maxEosAttempts = 10)

    private fun finishInternal(micWaitMs: Long, maxEosAttempts: Int): Boolean {
        if (finished) return false
        finished = true

        // Stop mic capture and wait briefly for its AAC EOS drain before deciding final muxer tracks.
        val mic = micRecorder
        micRecorder = null
        mic?.stop(waitMs = micWaitMs)
        synchronized(muxerLock) {
            audioDone = true
        }

        val c = codec
        if (c != null && framesWritten > 0) {
            runCatching {
                val frameDurationUs = (1_000_000L / fps.coerceAtLeast(1)).coerceAtLeast(1_000L)
                val eosPtsUs = (lastVideoInputPtsUs + frameDurationUs).coerceAtLeast(0L)
                var eosQueued = false
                for (attempt in 0 until maxEosAttempts) {
                    val idx = c.dequeueInputBuffer(40_000L)
                    if (idx >= 0) {
                        c.queueInputBuffer(idx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                        break
                    }
                    drainVideo(endOfStream = false)
                }
                if (eosQueued) {
                    drainVideo(endOfStream = true)
                }
            }
        }

        var muxerStopOk = false
        synchronized(muxerLock) {
            if (!muxerStarted) {
                // Short clip (< audio wait window) or audio never delivered samples: start now with whatever is ready.
                maybeStartMuxerLocked(forceVideoOnly = audioFormat == null || pendingAudioSamples.isEmpty())
            }
            if (muxerStarted && writtenVideoSamples > 0) {
                muxerStopOk = runCatching {
                    muxer?.stop()
                    true
                }.getOrDefault(false)
            }
        }

        releaseAll()

        val committed = if (muxerStopOk) {
            Mp4Validator.commitTempFile(tempFile, file)
        } else {
            runCatching { tempFile.delete() }
            false
        }
        return committed
    }

    private fun fillVideoInputBuffer(codec: MediaCodec, idx: Int, nv21: ByteArray, needed: Int): Int {
        if (selectedColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) {
            val img = runCatching { codec.getInputImage(idx) }.getOrNull()
            if (img != null && img.planes.size >= 3) {
                writeNv21IntoImage(nv21, encodedWidth, encodedHeight, img)
                return needed
            }
        }

        val input = codec.getInputBuffer(idx) ?: return 0
        input.clear()
        val buf = convertScratch?.takeIf { it.size >= needed } ?: ByteArray(needed).also { convertScratch = it }
        System.arraycopy(nv21, 0, buf, 0, needed)

        val isPlanar = selectedColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        if (isPlanar) {
            nv21ToI420WithScratch(buf, encodedWidth, encodedHeight)
        } else {
            AvmFrameCropper.nv21ToNv12InPlace(buf, encodedWidth, encodedHeight)
        }

        if (encoderStride == encodedWidth && encoderSliceHeight == encodedHeight) {
            if (input.remaining() < needed) return 0
            input.put(buf, 0, needed)
            return needed
        }

        // Handle padded encoder input stride / slice-height
        return putWithStride(input, buf, encodedWidth, encodedHeight, encoderStride, encoderSliceHeight, isPlanar)
    }

    private fun nv21ToI420WithScratch(data: ByteArray, width: Int, height: Int) {
        val ySize = width * height
        val uvPairs = (ySize / 4).coerceAtMost((data.size - ySize) / 2)
        if (uvPairs <= 0) return
        val uPlane = i420UScratch?.takeIf { it.size >= uvPairs } ?: ByteArray(uvPairs).also { i420UScratch = it }
        val vPlane = i420VScratch?.takeIf { it.size >= uvPairs } ?: ByteArray(uvPairs).also { i420VScratch = it }
        var src = ySize
        for (i in 0 until uvPairs) {
            vPlane[i] = data[src]
            uPlane[i] = data[src + 1]
            src += 2
        }
        System.arraycopy(uPlane, 0, data, ySize, uvPairs)
        System.arraycopy(vPlane, 0, data, ySize + uvPairs, uvPairs)
    }

    private fun writeNv21IntoImage(nv21: ByteArray, w: Int, h: Int, image: Image) {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        for (row in 0 until h) {
            val srcRow = row * w
            val dstRow = row * yPlane.rowStride
            if (yPlane.pixelStride == 1 && dstRow + w <= yBuf.capacity()) {
                yBuf.position(dstRow)
                yBuf.put(nv21, srcRow, w)
            } else {
                for (col in 0 until w) {
                    val dstPos = dstRow + col * yPlane.pixelStride
                    if (dstPos < yBuf.capacity()) yBuf.put(dstPos, nv21[srcRow + col])
                }
            }
        }

        val uvSrcBase = w * h
        val uvH = h / 2
        val uvW = w / 2
        for (row in 0 until uvH) {
            val srcRow = uvSrcBase + row * w
            for (col in 0 until uvW) {
                val vVal = nv21[srcRow + col * 2]
                val uVal = nv21[srcRow + col * 2 + 1]
                val uPos = row * uPlane.rowStride + col * uPlane.pixelStride
                val vPos = row * vPlane.rowStride + col * vPlane.pixelStride
                if (uPos < uBuf.capacity()) uBuf.put(uPos, uVal)
                if (vPos < vBuf.capacity()) vBuf.put(vPos, vVal)
            }
        }
    }

    private fun putWithStride(
        input: ByteBuffer,
        src: ByteArray,
        w: Int,
        h: Int,
        stride: Int,
        sliceH: Int,
        isPlanar: Boolean
    ): Int {
        val safeStride = stride.coerceAtLeast(w)
        val safeSliceH = sliceH.coerceAtLeast(h)
        val requiredCap = safeStride * safeSliceH * 3 / 2
        if (input.capacity() < requiredCap) {
            val tight = minOf(src.size, input.remaining())
            input.put(src, 0, tight)
            return tight
        }
        // Y plane
        for (row in 0 until h) {
            input.position(row * safeStride)
            input.put(src, row * w, w)
        }
        val dstUvBase = safeStride * safeSliceH
        val srcUvBase = w * h
        val uvH = h / 2
        if (isPlanar) {
            val uvW = w / 2
            val uvStride = safeStride / 2
            val uvPlaneBytes = uvStride * (safeSliceH / 2)
            for (row in 0 until uvH) {
                input.position(dstUvBase + row * uvStride)
                input.put(src, srcUvBase + row * uvW, uvW)
            }
            val srcVBase = srcUvBase + uvW * uvH
            for (row in 0 until uvH) {
                input.position(dstUvBase + uvPlaneBytes + row * uvStride)
                input.put(src, srcVBase + row * uvW, uvW)
            }
        } else {
            for (row in 0 until uvH) {
                input.position(dstUvBase + row * safeStride)
                input.put(src, srcUvBase + row * w, w)
            }
        }
        input.position(0)
        return requiredCap
    }

    private fun drainVideo(endOfStream: Boolean) {
        val c = codec ?: return
        var spins = 0
        val timeoutUs = if (endOfStream) 25_000L else 0L
        while (true) {
            val out = c.dequeueOutputBuffer(videoInfo, timeoutUs)
            when {
                out == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    if (++spins > 80) return
                }
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (videoFormat == null) {
                            val fmt = c.outputFormat
                            ensureCsdAttached(fmt, videoCsdFallback)
                            videoFormat = fmt
                            videoFormatArrivedMs = System.currentTimeMillis()
                            maybeStartMuxerLocked(forceVideoOnly = false)
                        }
                    }
                }
                out >= 0 -> {
                    val data = c.getOutputBuffer(out)
                    val isConfig = (videoInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (data != null && videoInfo.size > 0) {
                        data.position(videoInfo.offset)
                        data.limit(videoInfo.offset + videoInfo.size)
                        if (isConfig) {
                            val copy = ByteArray(videoInfo.size)
                            data.get(copy)
                            videoCsdFallback = copy
                        } else {
                            synchronized(muxerLock) {
                                handleEncodedVideoSampleLocked(data, videoInfo)
                            }
                        }
                    }
                    c.releaseOutputBuffer(out, false)
                    if ((videoInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
                else -> return
            }
        }
    }

    private fun handleEncodedVideoSampleLocked(data: ByteBuffer, info: MediaCodec.BufferInfo) {
        val ptsUs = nextMonotonicPtsUs(info.presentationTimeUs, lastVideoOutputPtsUs, minStepUs = 1L)
        lastVideoOutputPtsUs = ptsUs
        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

        if (muxerStarted) {
            val m = muxer ?: return
            if (videoTrackIndex < 0) return
            writeVideoInfo.set(info.offset, info.size, ptsUs, info.flags)
            data.position(info.offset)
            data.limit(info.offset + info.size)
            runCatching {
                m.writeSampleData(videoTrackIndex, data, writeVideoInfo)
                onSampleWrittenLocked(writeVideoInfo.size, isVideo = true)
            }
            return
        }

        // Muxer not started yet (waiting briefly for optional audio track + first sample).
        if (!pendingVideoHasKeyframe && !isKey) {
            return
        }
        if (isKey && !pendingVideoHasKeyframe) {
            pendingVideoHasKeyframe = true
            firstVideoIdrPtsUs = ptsUs
        }

        if (pendingVideoSamples.size >= MAX_PENDING_VIDEO_SAMPLES) {
            // Never drop initial IDR keyframe: abandon audio wait and start video-only immediately.
            maybeStartMuxerLocked(forceVideoOnly = true)
            if (muxerStarted && videoTrackIndex >= 0) {
                val m = muxer ?: return
                writeVideoInfo.set(info.offset, info.size, ptsUs, info.flags)
                data.position(info.offset)
                data.limit(info.offset + info.size)
                runCatching {
                    m.writeSampleData(videoTrackIndex, data, writeVideoInfo)
                    onSampleWrittenLocked(writeVideoInfo.size, isVideo = true)
                }
            }
            return
        }

        val copy = ByteArray(info.size)
        data.position(info.offset)
        data.get(copy)
        pendingVideoSamples.addLast(QueuedSample(copy, ptsUs, info.flags))
        maybeStartMuxerLocked(forceVideoOnly = false)
    }

    private fun onAudioFormatReady(format: MediaFormat) {
        synchronized(muxerLock) {
            if (audioAbandoned || finished) return
            if (muxerStarted) {
                // Muxer already started video-only before audio became ready.
                audioAbandoned = true
                micRecorder?.requestStop()
                reportAudioState(false, "Áudio atrasou · gravando sem áudio")
                return
            }
            audioFormat = format
            maybeStartMuxerLocked(forceVideoOnly = false)
        }
    }

    private fun onEncodedAudioSample(data: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            if (audioAbandoned) return
            val ptsUs = nextMonotonicPtsUs(info.presentationTimeUs, lastAudioOutputPtsUs, minStepUs = 1L)
            lastAudioOutputPtsUs = ptsUs

            if (muxerStarted) {
                val m = muxer ?: return
                if (audioTrackIndex < 0) return
                // Never write audio samples earlier than the first video IDR timestamp.
                if (firstVideoIdrPtsUs >= 0L && ptsUs < firstVideoIdrPtsUs) return
                writeAudioInfo.set(info.offset, info.size, ptsUs, info.flags)
                data.position(info.offset)
                data.limit(info.offset + info.size)
                runCatching {
                    m.writeSampleData(audioTrackIndex, data, writeAudioInfo)
                    onSampleWrittenLocked(writeAudioInfo.size, isVideo = false)
                }
                return
            }

            if (pendingAudioSamples.size < MAX_PENDING_AUDIO_SAMPLES) {
                val copy = ByteArray(info.size)
                data.position(info.offset)
                data.get(copy)
                pendingAudioSamples.addLast(QueuedSample(copy, ptsUs, info.flags))
            }
            maybeStartMuxerLocked(forceVideoOnly = false)
        }
    }

    private fun onAudioUnavailable(reason: String) {
        synchronized(muxerLock) {
            if (audioAbandoned) return
            audioDone = true
            // Always surface late mic failure even if audio track already started.
            if (audioTrackIndex < 0 && pendingAudioSamples.isEmpty()) {
                audioAbandoned = true
                pendingAudioSamples.clear()
                audioFormat = null
                reportAudioState(false, reason)
                maybeStartMuxerLocked(forceVideoOnly = true)
            } else {
                reportAudioState(false, reason)
            }
        }
    }

    private fun maybeStartMuxerLocked(forceVideoOnly: Boolean) {
        if (muxerStarted) return
        val vFmt = videoFormat ?: return
        val m = muxer ?: return

        val audioReady = !audioAbandoned && audioFormat != null && pendingAudioSamples.isNotEmpty()
        val waitedLongEnough = videoFormatArrivedMs > 0L &&
            (System.currentTimeMillis() - videoFormatArrivedMs) >= AUDIO_WAIT_TIMEOUT_MS
        val shouldStartVideoOnly = forceVideoOnly || audioAbandoned || (audioDone && !audioReady) || waitedLongEnough

        if (!audioReady && !shouldStartVideoOnly) return

        val includeAudio = audioReady && !forceVideoOnly
        if (!includeAudio && !audioAbandoned) {
            audioAbandoned = true
            pendingAudioSamples.clear()
            micRecorder?.requestStop()
            reportAudioState(false, if (enableAudio) "Microfone indisponível · gravando sem áudio" else null)
        }

        val addedVideo = runCatching { m.addTrack(vFmt) }.getOrDefault(-1)
        if (addedVideo < 0) {
            runCatching { m.release() }
            runCatching { tempFile.delete() }
            muxer = runCatching {
                MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }.getOrNull()
            return
        }

        val addedAudio = if (includeAudio) {
            runCatching { m.addTrack(audioFormat!!) }.getOrDefault(-1)
        } else {
            -1
        }
        val audioAddFailed = includeAudio && addedAudio < 0
        val started = if (!audioAddFailed) {
            runCatching {
                m.start()
                true
            }.getOrDefault(false)
        } else {
            false
        }

        if (!started) {
            // Release the dirty MediaMuxer and recreate a clean instance before retrying video-only.
            runCatching { m.release() }
            runCatching { tempFile.delete() }
            val fresh = runCatching {
                MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }.getOrNull()
            muxer = fresh
            if (!includeAudio) return

            audioAbandoned = true
            pendingAudioSamples.clear()
            audioFormat = null
            micRecorder?.requestStop()
            reportAudioState(false, "Falha ao muxar áudio · gravando sem áudio")
            if (fresh == null) return

            val retryVideo = runCatching { fresh.addTrack(vFmt) }.getOrDefault(-1)
            if (retryVideo < 0) {
                runCatching { fresh.release() }
                runCatching { tempFile.delete() }
                muxer = null
                return
            }
            val retryStarted = runCatching {
                fresh.start()
                true
            }.getOrDefault(false)
            if (!retryStarted) {
                runCatching { fresh.release() }
                runCatching { tempFile.delete() }
                muxer = null
                return
            }
            videoTrackIndex = retryVideo
            audioTrackIndex = -1
            muxerStarted = true
        } else {
            videoTrackIndex = addedVideo
            audioTrackIndex = addedAudio
            muxerStarted = true
            if (audioTrackIndex >= 0) {
                reportAudioState(true, "Áudio ativo (AAC)")
            }
        }

        val targetMuxer = muxer ?: return
        // Flush buffered video and audio samples immediately in monotonic order.
        val videoStartPts = firstVideoIdrPtsUs
        while (pendingVideoSamples.isNotEmpty()) {
            val s = pendingVideoSamples.removeFirst()
            val buf = ByteBuffer.wrap(s.bytes)
            writeVideoInfo.set(0, s.bytes.size, s.ptsUs, s.flags)
            runCatching {
                targetMuxer.writeSampleData(videoTrackIndex, buf, writeVideoInfo)
                onSampleWrittenLocked(writeVideoInfo.size, isVideo = true)
            }
        }
        if (audioTrackIndex >= 0) {
            while (pendingAudioSamples.isNotEmpty()) {
                val s = pendingAudioSamples.removeFirst()
                // Drop audio captured before the initial video IDR so A/V start aligned.
                if (videoStartPts >= 0L && s.ptsUs < videoStartPts) continue
                val buf = ByteBuffer.wrap(s.bytes)
                writeAudioInfo.set(0, s.bytes.size, s.ptsUs, s.flags)
                runCatching {
                    targetMuxer.writeSampleData(audioTrackIndex, buf, writeAudioInfo)
                    onSampleWrittenLocked(writeAudioInfo.size, isVideo = false)
                }
            }
        } else {
            pendingAudioSamples.clear()
        }
    }

    private fun onSampleWrittenLocked(byteCount: Int, isVideo: Boolean) {
        approxWrittenBytes += byteCount.coerceAtLeast(0).toLong()
        if (isVideo) {
            writtenVideoSamples++
            if (writtenVideoSamples % TEMP_FILE_STAT_INTERVAL_FRAMES == 0) {
                val observed = runCatching { tempFile.length() }.getOrDefault(0L)
                if (observed > lastObservedTempBytes) {
                    lastObservedTempBytes = observed
                }
            }
        } else {
            writtenAudioSamples++
        }
    }

    private fun reportAudioState(active: Boolean, note: String?) {
        if (lastReportedAudioActive == active && lastReportedAudioNote == note) return
        lastReportedAudioActive = active
        lastReportedAudioNote = note
        onAudioStateChanged?.invoke(active, note)
    }

    private fun releaseAll() {
        val mic = micRecorder
        micRecorder = null
        mic?.stop(waitMs = 500L)

        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        synchronized(muxerLock) {
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
            videoTrackIndex = -1
            audioTrackIndex = -1
            pendingVideoSamples.clear()
            pendingAudioSamples.clear()
        }
        convertScratch = null
        i420UScratch = null
        i420VScratch = null
    }

    companion object {
        /** ~3.8 GiB — safely under Android 10 Stagefright 32-bit MP4 `stco` 4 GiB ceiling with `moov` + flush headroom. */
        const val SAFE_MP4_MAX_FILE_BYTES = 3_800L * 1024L * 1024L
        const val MIN_TRIP_FILE_BYTES = 64L * 1024L * 1024L
        const val MIN_FREE_DISK_HEADROOM_BYTES = 256L * 1024L * 1024L

        private const val TEMP_FILE_STAT_INTERVAL_FRAMES = 30
        private const val AUDIO_WAIT_TIMEOUT_MS = 1_500L
        private const val MAX_PENDING_VIDEO_SAMPLES = 45
        private const val MAX_PENDING_AUDIO_SAMPLES = 120

        private val PREFERRED_COLOR_FORMATS = intArrayOf(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        )

        /** Strictly monotonic non-negative PTS helper. */
        fun nextMonotonicPtsUs(rawPtsUs: Long, lastPtsUs: Long, minStepUs: Long = 1L): Long {
            val nonNeg = rawPtsUs.coerceAtLeast(0L)
            return if (lastPtsUs >= 0L) maxOf(lastPtsUs + minStepUs.coerceAtLeast(1L), nonNeg) else nonNeg
        }

        /** Converts NV21 (Y + interleaved VU) to I420 (Y + planar U + planar V) in place. */
        fun nv21ToI420InPlace(data: ByteArray, width: Int, height: Int) {
            val ySize = width * height
            val uvPairs = (ySize / 4).coerceAtMost((data.size - ySize) / 2)
            if (uvPairs <= 0) return
            val uPlane = ByteArray(uvPairs)
            val vPlane = ByteArray(uvPairs)
            var src = ySize
            for (i in 0 until uvPairs) {
                vPlane[i] = data[src]
                uPlane[i] = data[src + 1]
                src += 2
            }
            System.arraycopy(uPlane, 0, data, ySize, uvPairs)
            System.arraycopy(vPlane, 0, data, ySize + uvPairs, uvPairs)
        }

        /**
         * Splits Annex-B codec-config bytes (`csd-0` SPS / `csd-1` PPS) when a quirky encoder
         * emits `BUFFER_FLAG_CODEC_CONFIG` before populating `outputFormat`.
         */
        fun ensureCsdAttached(format: MediaFormat, fallbackCsd: ByteArray?) {
            if (fallbackCsd == null || fallbackCsd.isEmpty()) return
            if (format.containsKey("csd-0") && (format.getByteBuffer("csd-0")?.remaining() ?: 0) > 0) return

            val nals = splitAnnexBNalUnits(fallbackCsd)
            val sps = nals.firstOrNull { nalType(it) == 7 }
            val pps = nals.firstOrNull { nalType(it) == 8 }
            if (sps != null && pps != null) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            } else {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(fallbackCsd.copyOf()))
            }
        }

        private fun nalType(nalWithStartCode: ByteArray): Int {
            var idx = 0
            if (nalWithStartCode.size >= 4 &&
                nalWithStartCode[0] == 0.toByte() && nalWithStartCode[1] == 0.toByte() &&
                nalWithStartCode[2] == 0.toByte() && nalWithStartCode[3] == 1.toByte()
            ) {
                idx = 4
            } else if (nalWithStartCode.size >= 3 &&
                nalWithStartCode[0] == 0.toByte() && nalWithStartCode[1] == 0.toByte() &&
                nalWithStartCode[2] == 1.toByte()
            ) {
                idx = 3
            }
            return if (idx < nalWithStartCode.size) nalWithStartCode[idx].toInt() and 0x1F else -1
        }

        private fun splitAnnexBNalUnits(bytes: ByteArray): List<ByteArray> {
            val starts = mutableListOf<Int>()
            var i = 0
            while (i + 3 < bytes.size) {
                if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte()) {
                    if (bytes[i + 2] == 1.toByte()) {
                        starts.add(i)
                        i += 3
                        continue
                    } else if (i + 4 < bytes.size && bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte()) {
                        starts.add(i)
                        i += 4
                        continue
                    }
                }
                i++
            }
            if (starts.isEmpty()) return emptyList()
            val out = ArrayList<ByteArray>(starts.size)
            for (sIdx in starts.indices) {
                val start = starts[sIdx]
                val end = if (sIdx + 1 < starts.size) starts[sIdx + 1] else bytes.size
                if (end > start) {
                    val baos = ByteArrayOutputStream(end - start)
                    baos.write(bytes, start, end - start)
                    out.add(baos.toByteArray())
                }
            }
            return out
        }

        private fun createCompatibleVideoEncoder(
            width: Int,
            height: Int,
            fps: Int,
            bitrate: Int
        ): Pair<MediaCodec, Int> {
            val candidates = mutableListOf<Triple<String?, Int, Boolean>>()
            runCatching {
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                for (info in infos) {
                    if (!info.isEncoder) continue
                    val supported = info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
                    if (!supported) continue
                    val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }.getOrNull() ?: continue
                    val pickedFmt = PREFERRED_COLOR_FORMATS.firstOrNull { pref -> caps.colorFormats.contains(pref) } ?: continue
                    candidates.add(Triple(info.name, pickedFmt, info.isHardwareAccelerated))
                }
            }
            candidates.sortByDescending { it.third }
            // Fallback to default encoder selector with SemiPlanar -> Planar -> Flexible
            if (candidates.isEmpty()) {
                for (fmt in PREFERRED_COLOR_FORMATS) {
                    candidates.add(Triple(null, fmt, false))
                }
            }

            val level = if (width * height > 1280 * 720) {
                MediaCodecInfo.CodecProfileLevel.AVCLevel4
            } else {
                MediaCodecInfo.CodecProfileLevel.AVCLevel31
            }

            var lastErr: Throwable? = null
            for ((codecName, colorFmt, _) in candidates) {
                // Attempt 1: Baseline profile + safe level (no B-frames, maximum player compatibility)
                // Attempt 2: Unconstrained profile/level if device encoder rejects explicit profile
                for (useBaselineProfile in booleanArrayOf(true, false)) {
                    var c: MediaCodec? = null
                    try {
                        c = if (codecName != null) {
                            MediaCodec.createByCodecName(codecName)
                        } else {
                            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        }
                        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                            setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFmt)
                            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                            setInteger(MediaFormat.KEY_FRAME_RATE, fps.coerceAtLeast(1))
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                            if (useBaselineProfile) {
                                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                                setInteger(MediaFormat.KEY_LEVEL, level)
                            }
                        }
                        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        c.start()
                        return c to colorFmt
                    } catch (t: Throwable) {
                        lastErr = t
                        runCatching { c?.release() }
                    }
                }
            }
            throw IllegalStateException("Nenhum encoder H.264 compatível para ${width}×${height}", lastErr)
        }
    }
}
