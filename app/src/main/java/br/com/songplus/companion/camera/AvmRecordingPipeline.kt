package br.com.songplus.companion.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import br.com.songplus.companion.data.AppPrefs
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency live preview + driving loop MP4 recording pipeline on top of [AvmCameraBackend]
 * (BYD 360° surround cameras).
 *
 * Live preview path:
 *   - Incoming raw NV21 frames are forwarded immediately to [rawFrameListener] (OpenGL ES 2.0
 *     direct YUV shader) at native camera FPS with zero JPEG encoding and zero UI-thread decoding.
 *
 * Recording path (active ONLY while driving, D → P):
 *   - Runs decoupled on a dedicated [HandlerThread] at [TARGET_FPS], building the 2×2 grid (or
 *     selected single camera) only when an MP4 frame is actually due so recording never stalls
 *     the live preview.
 */
class AvmRecordingPipeline(
    private val prefs: AppPrefs,
    private val manager: DashcamSentryManager,
    private val callbacks: Callbacks,
    private val hasAudioPermission: () -> Boolean = { false },
    private val telemetryProvider: () -> RecordingTelemetry = { RecordingTelemetry() }
) {
    fun interface RawFrameListener {
        fun onRawNv21Frame(
            data: ByteArray,
            size: Int,
            stripW: Int,
            height: Int,
            camCount: Int,
            timestampMs: Long
        )
    }

    interface Callbacks {
        fun onStatus(message: String)
        fun onRecording(recording: Boolean)
        fun onSnapshot(jpeg: ByteArray, timestampMs: Long, cameraId: String)
        fun onTelemetry(telemetry: CameraLiveTelemetry) {}
        fun onAudioState(active: Boolean, note: String?) {}
    }

    private val backend = AvmCameraBackend()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var snapshotThread: HandlerThread? = null
    private var snapshotHandler: Handler? = null

    private val frameLock = Any()
    private var pending: ByteArray? = null
    private var pendingSize = 0
    private var pendingW = 0
    private var pendingH = 0
    private var pendingHalTs: Long = 0L
    private var pendingNeedEncode = false
    private var pendingNeedSnap = false
    private val processing = AtomicBoolean(false)

    private val snapLock = Any()
    private var pendingSnapNv21: ByteArray? = null
    private var pendingSnapW = 0
    private var pendingSnapH = 0
    private var pendingSnapCamId = AvmFrameCropper.VIEW_GRID
    private val snapProcessing = AtomicBoolean(false)
    private val snapBaos = ByteArrayOutputStream(64 * 1024)

    // Latest encoded JPEG snapshot + monotonic sequence (consumed by WebDashboardServer /api/cameras/mjpeg)
    @Volatile var latestJpegBytes: ByteArray? = null
        private set
    @Volatile var latestJpegSeq: Long = 0L
        private set
    @Volatile var latestJpegTimestampMs: Long = 0L
        private set

    fun getLatestJpegWithSeq(): Pair<Long, ByteArray>? {
        val bytes = latestJpegBytes ?: return null
        val seq = latestJpegSeq
        return if (bytes.isNotEmpty() && seq > 0L) seq to bytes else null
    }

    // Producer-side (camera callback) counters for true incoming camera FPS
    @Volatile private var rawFrameListener: RawFrameListener? = null
    @Volatile private var incomingFps = 0f
    @Volatile private var totalFrames = 0L
    @Volatile private var lastFrameArrivalMs = 0L
    private var fpsWindowStartMs = 0L
    private var fpsWindowFrames = 0
    private var lastTelemetryDispatchMs = 0L
    private var lastRemoteSnapshotDispatchMs = 0L

    // HAL timestamp anchor mapped onto System.nanoTime() so video and mic share one clock domain
    private var halTsAnchorRaw: Long = Long.MIN_VALUE
    private var halTsAnchorMonoNs: Long = 0L
    private var halTsScaleToNs: Long = 1L
    private val cadenceGate = CaptureCadenceGate(targetFps = TARGET_FPS)
    private val frozenDetector = FrozenFeedDetector(
        listener = object : FrozenFeedDetector.Listener {
            override fun onFrozenFeed(identicalSamples: Int, frozenForMs: Long) {
                callbacks.onStatus("AVM congelada (${frozenForMs / 1000L}s) · reconectando…")
                triggerReopen("feed congelado")
            }

            override fun onFeedRecovered(totalFrozenMs: Long) {
                reopenBackoffMs = INITIAL_REOPEN_BACKOFF_MS
                callbacks.onStatus("AVM normalizada após ${totalFrozenMs / 1000L}s")
            }
        }
    )
    private var reopenBackoffMs: Long = INITIAL_REOPEN_BACKOFF_MS
    private var lastReopenAttemptMs: Long = 0L

    // Worker-thread state (MP4 recording & optional remote web/cloud JPEG snapshot)
    private var writer: AvmMp4Writer? = null
    private var writerFile: File? = null
    private var writerIsProtected = false
    @Volatile private var writerActive = false
    @Volatile private var writerAudioActive = false
    @Volatile private var writerAudioNote: String? = null
    private var writerStartElapsedMs = 0L
    private var writerProtectedMaxMs = 0L
    private var writerMaxFileBytes = AvmMp4Writer.SAFE_MP4_MAX_FILE_BYTES
    private var retryAfterMs = 0L
    private var viewBuf: ByteArray? = null
    private var lastViewW = 0
    private var lastViewH = 0
    @Volatile private var lastGeoStripW = 0
    @Volatile private var lastGeoH = 0
    @Volatile private var lastGeoCamCount = 0
    private var segmentCounter = 0
    @Volatile private var firstFrameSeen = false
    @Volatile private var micPausedForVoice = false
    private val overlayRenderer = RecordingOverlayRenderer()

    @Volatile var wantRecordLoop = false
    @Volatile var wantLivePreview = false
    @Volatile private var started = false

    val isStarted: Boolean get() = started

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            val now = System.currentTimeMillis()
            val last = lastFrameArrivalMs
            if (!backend.isRunning) {
                // OEM 360° camera may have released the HAL; retry periodically with backoff.
                triggerReopen("aguardando câmera AVM")
            } else if (firstFrameSeen && last > 0L && (now - last) >= STALL_REOPEN_MS) {
                callbacks.onStatus("Sem frames AVM há ${(now - last) / 1000L}s · reconectando…")
                triggerReopen("stall")
            }
            handler?.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    fun setRawFrameListener(listener: RawFrameListener?) {
        rawFrameListener = listener
    }

    fun pauseMicForVoice() {
        micPausedForVoice = true
        writer?.pauseAudioForVoice()
    }

    fun resumeMicAfterVoice() {
        micPausedForVoice = false
        writer?.resumeAudioAfterVoice()
    }

    @Synchronized
    fun start(recordLoop: Boolean, livePreview: Boolean = false) {
        wantRecordLoop = recordLoop
        wantLivePreview = livePreview
        if (started) return
        started = true
        val t = HandlerThread("AvmPipeline").apply { start() }
        thread = t
        handler = Handler(t.looper)
        val st = HandlerThread("AvmSnapshot").apply {
            priority = Thread.MIN_PRIORITY
            start()
        }
        snapshotThread = st
        snapshotHandler = Handler(st.looper)

        firstFrameSeen = false
        totalFrames = 0L
        lastFrameArrivalMs = System.currentTimeMillis()
        fpsWindowStartMs = lastFrameArrivalMs
        fpsWindowFrames = 0
        incomingFps = 0f
        lastTelemetryDispatchMs = 0L
        lastRemoteSnapshotDispatchMs = 0L
        synchronized(frameLock) {
            pendingNeedEncode = false
            pendingNeedSnap = false
        }
        halTsAnchorRaw = Long.MIN_VALUE
        halTsAnchorMonoNs = 0L
        halTsScaleToNs = 1L
        reopenBackoffMs = INITIAL_REOPEN_BACKOFF_MS
        lastReopenAttemptMs = 0L
        segmentCounter = 0
        cadenceGate.reset()
        frozenDetector.reset()

        callbacks.onStatus("Abrindo câmeras AVM 360°…")
        handler?.post {
            val (recovered, deleted) = manager.recoverOrCleanupTempFiles(
                excludePaths = writer?.tempFile?.absolutePath?.let { setOf(it) }.orEmpty()
            )
            if (recovered > 0) {
                callbacks.onStatus("$recovered gravação(ões) fMP4 recuperada(s) após desligamento.")
            } else if (deleted > 0) {
                callbacks.onStatus("$deleted arquivo(s) temporário(s) antigo(s) removido(s).")
            }
        }
        openBackend()
        handler?.postDelayed({
            if (started && !firstFrameSeen) {
                callbacks.onStatus("AVM sem frames após 12s. ${backend.lastDiagnostics}")
            }
        }, 12_000L)
        handler?.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
    }

    private fun openBackend() {
        backend.start(object : AvmCameraBackend.Listener {
            override fun onFrame(data: ByteArray, dataSize: Int, width: Int, height: Int, timestamp: Long) {
                submit(data, dataSize, width, height, timestamp)
            }

            override fun onState(message: String) {
                if (!firstFrameSeen) callbacks.onStatus(message)
                if (!backend.isRunning && started) {
                    callbacks.onRecording(false)
                    callbacks.onTelemetry(
                        CameraLiveTelemetry(
                            isAvm = true,
                            isStreaming = false,
                            isPreviewOnly = wantLivePreview && !wantRecordLoop,
                            lastAlertMessage = message
                        )
                    )
                }
            }
        })
    }

    private fun triggerReopen(reason: String) {
        if (!started) return
        val now = System.currentTimeMillis()
        if (now - lastReopenAttemptMs < reopenBackoffMs) return
        lastReopenAttemptMs = now
        reopenBackoffMs = (reopenBackoffMs * 2L).coerceAtMost(MAX_REOPEN_BACKOFF_MS)
        handler?.post {
            if (!started) return@post
            android.util.Log.i("AvmRecordingPipeline", "Reopening AVM camera ($reason)")
            backend.stop()
            frozenDetector.reset()
            halTsAnchorRaw = Long.MIN_VALUE
            cadenceGate.reset()
            lastFrameArrivalMs = System.currentTimeMillis()
            openBackend()
        }
    }

    /** Updates desired modes while running (e.g. gear shifted D↔P or live preview opened/closed). */
    fun updateModes(recordLoop: Boolean, livePreview: Boolean = wantLivePreview, stopNote: String? = null) {
        wantRecordLoop = recordLoop
        wantLivePreview = livePreview
        handler?.post {
            if (!recordLoop && writer != null && !writerIsProtected) {
                finishWriter(stopNote ?: "Gravação em loop encerrada")
            }
            if (!wantRecordLoop && writer == null) {
                segmentCounter = 0
            }
            if (!recordLoop && livePreview && firstFrameSeen) {
                callbacks.onStatus(
                    if (prefs.dashcamEnabled) "Ao vivo · gravação em loop inicia em D"
                    else "Visualização ao vivo (sem gravação em disco)"
                )
            }
        }
    }

    /** Rotates the active recording segment cleanly when mic recording preference changes. */
    fun rotateForAudioChange() {
        handler?.post {
            if (writer != null) {
                finishWriter("Reiniciando gravação com nova configuração de áudio…")
            }
        }
    }

    /** Emergency flush hook for `ACTION_SHUTDOWN`: stops capture and commits/recovers quickly. */
    @Synchronized
    fun finalizeAndFlushQuickly() {
        if (!started) {
            manager.finalizeAndFlushQuickly()
            return
        }
        started = false
        backend.stop()
        val h = handler
        val t = thread
        val sh = snapshotHandler
        val st = snapshotThread
        handler = null
        thread = null
        snapshotHandler = null
        snapshotThread = null
        if (h != null && t != null) {
            h.removeCallbacks(watchdogRunnable)
            val done = java.util.concurrent.CountDownLatch(1)
            h.post {
                finishWriter(null, quick = true)
                segmentCounter = 0
                overlayRenderer.release()
                viewBuf = null
                done.countDown()
            }
            runCatching { done.await(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS) }
            t.quitSafely()
        }
        sh?.removeCallbacksAndMessages(null)
        st?.quitSafely()
        manager.finalizeAndFlushQuickly()
    }

    @Synchronized
    fun stop(reason: String) {
        if (!started) return
        started = false
        backend.stop()
        val h = handler
        val t = thread
        val sh = snapshotHandler
        val st = snapshotThread
        handler = null
        thread = null
        snapshotHandler = null
        snapshotThread = null
        if (h != null && t != null) {
            h.removeCallbacks(watchdogRunnable)
            val done = java.util.concurrent.CountDownLatch(1)
            h.post {
                finishWriter(null, quick = false)
                segmentCounter = 0
                overlayRenderer.release()
                viewBuf = null
                done.countDown()
            }
            runCatching { done.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            t.quitSafely()
        }
        sh?.removeCallbacksAndMessages(null)
        st?.quitSafely()
        writerAudioActive = false
        writerAudioNote = null
        callbacks.onAudioState(false, null)
        callbacks.onRecording(false)
        callbacks.onTelemetry(CameraLiveTelemetry(isAvm = true, isStreaming = false))
        callbacks.onStatus(reason)
    }

    private fun mapHalTimestampToMonoNs(rawTs: Long): Long {
        val nowMonoNs = System.nanoTime()
        if (rawTs <= 0L) return nowMonoNs
        if (halTsAnchorRaw == Long.MIN_VALUE || rawTs < halTsAnchorRaw) {
            halTsAnchorRaw = rawTs
            halTsAnchorMonoNs = nowMonoNs
            // Detect whether HAL supplies milliseconds, microseconds, or nanoseconds.
            halTsScaleToNs = when {
                rawTs > 1_000_000_000_000_000L -> 1L // ns
                rawTs > 1_000_000_000_000L -> 1_000L // us
                else -> 1_000_000L // ms
            }
            return nowMonoNs
        }
        val deltaNs = (rawTs - halTsAnchorRaw) * halTsScaleToNs
        val mapped = halTsAnchorMonoNs + deltaNs
        // Re-anchor if HAL clock drifts more than 2 seconds from System.nanoTime().
        val diff = mapped - nowMonoNs
        if (diff > 2_000_000_000L || diff < -2_000_000_000L) {
            halTsAnchorRaw = rawTs
            halTsAnchorMonoNs = nowMonoNs
            return nowMonoNs
        }
        return mapped
    }

    private fun submit(data: ByteArray, size: Int, w: Int, h: Int, halTimestamp: Long = 0L) {
        if (!started) return
        val geo = geometryOf(size, w, h) ?: return
        val now = System.currentTimeMillis()
        lastFrameArrivalMs = now
        reopenBackoffMs = INITIAL_REOPEN_BACKOFF_MS
        lastGeoStripW = geo.stripW
        lastGeoH = geo.h
        lastGeoCamCount = geo.camCount

        // Observe repeated/frozen buffers with zero allocations (~every 2s).
        frozenDetector.observe(data, size, now)

        // Measure true incoming camera FPS on arrival (independent of recording cadence)
        totalFrames++
        fpsWindowFrames++
        if (fpsWindowStartMs == 0L) fpsWindowStartMs = now
        val elapsedFps = now - fpsWindowStartMs
        if (elapsedFps >= 1_000L) {
            incomingFps = (fpsWindowFrames * 1000f) / elapsedFps.toFloat()
            fpsWindowFrames = 0
            fpsWindowStartMs = now
        }

        // 1. Direct zero-JPEG GPU preview path (runs every camera frame, zero stall!)
        rawFrameListener?.onRawNv21Frame(data, size, geo.stripW, geo.h, geo.camCount, now)

        // 2. First-frame status & lightweight periodic telemetry (no frame copy needed!)
        if (!firstFrameSeen) {
            firstFrameSeen = true
            val hnd = handler
            hnd?.post {
                callbacks.onStatus(
                    when {
                        wantRecordLoop -> "AVM 360° gravando (${geo.stripW}×${geo.h}, ${geo.camCount} câm)"
                        prefs.dashcamEnabled -> "Ao vivo · gravação em loop inicia em D"
                        else -> "AVM 360° ao vivo (${geo.stripW}×${geo.h}, ${geo.camCount} câm)"
                    }
                )
            }
        }
        if (now - lastTelemetryDispatchMs >= TELEMETRY_INTERVAL_MS) {
            lastTelemetryDispatchMs = now
            val snapFps = incomingFps
            val snapFrames = totalFrames
            val previewOnly = wantLivePreview && !wantRecordLoop && !writerActive
            val snapAudio = writerAudioActive
            val snapAudioNote = writerAudioNote.orEmpty()
            handler?.post {
                callbacks.onTelemetry(
                    CameraLiveTelemetry(
                        isAvm = true,
                        isStreaming = true,
                        isPreviewOnly = previewOnly,
                        frameWidth = geo.stripW,
                        frameHeight = geo.h,
                        cameraCount = geo.camCount,
                        fps = snapFps,
                        frameCount = snapFrames,
                        lastFrameTimestampMs = now,
                        isAudioRecording = snapAudio,
                        audioStatusNote = snapAudioNote
                    )
                )
            }
        }

        // 3. Uniform decimation by HAL monotonic timestamp for smooth recording cadence (e.g. 15 fps from 30 fps)
        val monoNs = mapHalTimestampToMonoNs(halTimestamp)
        val needEncode = wantRecordLoop || writerActive
        val recordDue = needEncode && cadenceGate.shouldAccept(monoNs)
        val remoteSnapDue = (prefs.webServerEnabled || prefs.cloudSyncEnabled) &&
            (now - lastRemoteSnapshotDispatchMs >= REMOTE_SNAPSHOT_INTERVAL_MS)
        if (!recordDue && !remoteSnapDue) return

        if (remoteSnapDue) lastRemoteSnapshotDispatchMs = now

        synchronized(frameLock) {
            val buf = pending?.takeIf { it.size >= size } ?: ByteArray(size)
            System.arraycopy(data, 0, buf, 0, size)
            pending = buf
            pendingSize = size
            pendingW = w
            pendingH = h
            pendingHalTs = monoNs
            if (recordDue) pendingNeedEncode = true
            if (remoteSnapDue) pendingNeedSnap = true
        }
        if (processing.compareAndSet(false, true)) {
            val hnd = handler
            if (hnd == null) {
                processing.set(false)
                return
            }
            hnd.post {
                try {
                    processWorkerFrame()
                } catch (t: Throwable) {
                    callbacks.onStatus("Erro no pipeline AVM: ${t.message}")
                } finally {
                    processing.set(false)
                }
            }
        }
    }

    internal data class Geometry(val stripW: Int, val h: Int, val camCount: Int)

    internal fun geometryOf(size: Int, w: Int, h: Int): Geometry? {
        if (w > 0 && h > 0 && size >= w * h * 3 / 2) {
            if (w >= h * 5 / 2 && w % 8 == 0) return Geometry(w, h, 4)
        }
        if (size >= 5120 * 960 * 3 / 2) return Geometry(5120, 960, 4)
        if (w > 0 && h > 0 && size >= w * h * 3 / 2) {
            return Geometry(w, h, 1)
        }
        if (size >= 1280 * 960 * 3 / 2) return Geometry(1280, 960, 1)
        return null
    }

    private fun processWorkerFrame() {
        val frame: ByteArray
        val geo: Geometry
        val frameMonoNs: Long
        val shouldEncode: Boolean
        val shouldSnap: Boolean
        synchronized(frameLock) {
            frame = pending ?: return
            geo = geometryOf(pendingSize, pendingW, pendingH) ?: return
            frameMonoNs = pendingHalTs
            shouldEncode = pendingNeedEncode
            shouldSnap = pendingNeedSnap
            pendingNeedEncode = false
            pendingNeedSnap = false
        }
        if (!started) return
        val now = System.currentTimeMillis()

        val needEncode = shouldEncode && (wantRecordLoop || writer != null)
        val needSnap = shouldSnap && (prefs.webServerEnabled || prefs.cloudSyncEnabled)
        if (!needEncode && !needSnap) return

        val viewId = prefs.dashcamCameraId.takeIf { AvmFrameCropper.parseViewId(it) != null } ?: AvmFrameCropper.VIEW_GRID
        val view = AvmFrameCropper.parseViewId(viewId) ?: 0
        val (vw, vh, nv21) = if (view == 0 || geo.camCount < 2) {
            val (gw, gh) = AvmFrameCropper.gridSize(geo.stripW, geo.h, geo.camCount)
            val out = AvmFrameCropper.buildGrid(frame, geo.stripW, geo.h, geo.camCount, viewBuf)
            viewBuf = out
            Triple(gw, gh, out)
        } else {
            val idx = (view - 1).coerceIn(0, geo.camCount - 1)
            val out = AvmFrameCropper.extractCamera(frame, geo.stripW, geo.h, geo.camCount, idx, viewBuf)
            viewBuf = out
            Triple(geo.stripW / geo.camCount, geo.h, out)
        }
        lastViewW = vw
        lastViewH = vh

        // Offload JPEG compression to the dedicated low-priority snapshot thread so MP4 encoding never stalls.
        if (needSnap) {
            dispatchSnapshotAsync(nv21, vw, vh, viewId)
        }

        if (!needEncode) return

        // Continuous full-trip recording (D → P): rotate ONLY on resolution change, max safe file size,
        // or protected manual clip duration completion (never split driving trips by elapsed minutes).
        writer?.let { existing ->
            val dimChanged = existing.encodedWidth != (vw and 1.inv()).coerceAtLeast(16) ||
                existing.encodedHeight != (vh and 1.inv()).coerceAtLeast(16)
            val elapsedMs = (SystemClock.elapsedRealtime() - writerStartElapsedMs).coerceAtLeast(0L)
            val currentFileBytes = existing.currentFileSizeBytes()
            val hitMaxSize = existing.hasReachedMaxFileSize(writerMaxFileBytes)
            val effectiveCurrentBytes = if (hitMaxSize) maxOf(currentFileBytes, writerMaxFileBytes) else currentFileBytes
            if (shouldRotateWriter(
                    isProtected = writerIsProtected,
                    dimChanged = dimChanged,
                    elapsedMs = elapsedMs,
                    protectedMaxMs = writerProtectedMaxMs,
                    currentFileBytes = effectiveCurrentBytes,
                    maxFileBytes = writerMaxFileBytes
                )
            ) {
                val note = when {
                    dimChanged -> "Ajustando resolução da câmera…"
                    hitMaxSize -> "Limite máximo do arquivo atingido — continuando gravação…"
                    else -> null
                }
                finishWriter(note)
            }
        }

        // Start continuous full-trip recording automatically while driving (D → P)
        if (wantRecordLoop && writer == null) {
            if (now >= retryAfterMs) {
                startWriter(vw, vh, isProtected = false, now)
            }
        } else if (!wantRecordLoop && writer != null && !writerIsProtected) {
            finishWriter("Gravação encerrada (marcha P)")
            segmentCounter = 0
            return
        } else if (!wantRecordLoop && writer == null) {
            segmentCounter = 0
        }

        // Feed the H.264 encoder with burned-in telemetry overlay & HAL-anchored monotonic microsecond PTS
        val w = writer
        if (w != null) {
            val telemetry = telemetryProvider().copy(
                timestampMs = now,
                hasAudio = w.isAudioActive
            )
            overlayRenderer.applyToNv21(nv21, vw, vh, telemetry)
            val monoTimeUs = if (frameMonoNs > 0L) frameMonoNs / 1000L else System.nanoTime() / 1000L
            if (!w.writeFrame(nv21, monoTimeUs)) {
                callbacks.onStatus("Falha ao codificar frame – reiniciando gravação")
                finishWriter(null)
            }
        }
    }

    private fun dispatchSnapshotAsync(nv21: ByteArray, vw: Int, vh: Int, viewId: String) {
        val sh = snapshotHandler ?: return
        val needed = AvmFrameCropper.nv21Size(vw, vh)
        if (nv21.size < needed) return
        synchronized(snapLock) {
            val dst = pendingSnapNv21?.takeIf { it.size >= needed } ?: ByteArray(needed)
            System.arraycopy(nv21, 0, dst, 0, needed)
            pendingSnapNv21 = dst
            pendingSnapW = vw
            pendingSnapH = vh
            pendingSnapCamId = viewId
        }
        if (snapProcessing.compareAndSet(false, true)) {
            sh.post {
                try {
                    val buf: ByteArray
                    val sw: Int
                    val shPx: Int
                    val camId: String
                    synchronized(snapLock) {
                        buf = pendingSnapNv21 ?: return@post
                        sw = pendingSnapW
                        shPx = pendingSnapH
                        camId = pendingSnapCamId
                    }
                    val ts = System.currentTimeMillis()
                    encodeJpeg(buf, sw, shPx, quality = 65)?.let { jpeg ->
                        latestJpegBytes = jpeg
                        latestJpegTimestampMs = ts
                        latestJpegSeq++
                        callbacks.onSnapshot(jpeg, ts, camId)
                    }
                } finally {
                    snapProcessing.set(false)
                }
            }
        }
    }

    private fun startWriter(w: Int, h: Int, isProtected: Boolean, now: Long) {
        val label = if (isProtected) "avm_saved" else "avm"
        val file = manager.allocateClipFile(isProtected, label)
        val bitrate = if (w * h >= 1_000_000) 4_000_000 else 2_500_000
        val wantAudio = prefs.dashcamRecordAudio
        val audioPermitted = hasAudioPermission()
        val enableAudio = wantAudio && audioPermitted

        writerAudioActive = false
        writerAudioNote = when {
            wantAudio && !audioPermitted -> "Microfone sem permissão · gravando sem áudio"
            else -> null
        }
        if (wantAudio && !audioPermitted) {
            callbacks.onAudioState(false, writerAudioNote)
        }

        val wr = AvmMp4Writer(
            file = file,
            width = w and 1.inv(),
            height = h and 1.inv(),
            fps = TARGET_FPS,
            bitrate = bitrate,
            enableAudio = enableAudio,
            onAudioStateChanged = { active, note ->
                writerAudioActive = active
                writerAudioNote = note
                callbacks.onAudioState(active, note)
            }
        )
        val res = wr.start()
        if (res.isFailure) {
            callbacks.onStatus("Erro no encoder H.264: ${res.exceptionOrNull()?.message}")
            writerAudioActive = false
            writerAudioNote = null
            callbacks.onAudioState(false, null)
            retryAfterMs = now + 5_000L
            return
        }
        if (micPausedForVoice) {
            wr.pauseAudioForVoice()
        }
        writer = wr
        writerFile = file
        writerIsProtected = isProtected
        writerActive = true
        writerStartElapsedMs = SystemClock.elapsedRealtime()
        writerProtectedMaxMs = if (isProtected) prefs.protectedClipSeconds * 1000L else 0L
        writerMaxFileBytes = computeEffectiveMaxFileBytes(
            maxStorageMb = prefs.dashcamMaxStorageMb,
            freeDiskBytes = runCatching { file.parentFile?.takeIf { it.exists() }?.usableSpace }.getOrNull()
        )
        if (!isProtected) {
            segmentCounter++
        }
        retryAfterMs = 0L
        callbacks.onRecording(true)
        val audioSuffix = when {
            enableAudio -> " · áudio AAC"
            wantAudio && !audioPermitted -> " · sem permissão mic"
            else -> ""
        }
        callbacks.onStatus(
            when {
                isProtected -> "Salvando clipe protegido · AVM (${w}×${h})$audioSuffix"
                segmentCounter <= 1 -> "Gravando viagem completa (D → P) · (${w}×${h})$audioSuffix"
                else -> "Gravando viagem contínua · parte #$segmentCounter (${w}×${h})$audioSuffix"
            }
        )
    }

    private fun finishWriter(note: String?, quick: Boolean = false) {
        val wr = writer ?: return
        val file = writerFile
        writer = null
        writerFile = null
        writerIsProtected = false
        writerActive = false
        writerAudioActive = false
        writerAudioNote = null
        val ok = if (quick) wr.finalizeQuickly() else wr.finish()
        callbacks.onAudioState(false, null)
        callbacks.onRecording(false)
        if (ok && file != null) {
            manager.invalidateCache(file.absolutePath)
            val pruned = if (quick) 0 else manager.pruneOldClips(excludePaths = setOf(file.absolutePath))
            val extra = if (pruned > 0) " ($pruned antigo(s) removido(s))" else ""
            callbacks.onStatus(note ?: "Clipe salvo: ${file.name}$extra")
        } else if (note != null) {
            callbacks.onStatus(note)
        } else {
            callbacks.onStatus("Gravação descartada (sem vídeo válido)")
        }
    }

    /** Non-blocking event protection for UI callers (avoids blocking main thread). */
    fun saveManualEventAsync(onDone: (File?) -> Unit) {
        val h = handler
        if (h == null) {
            Thread({
                val saved = manager.latestLoopClip()?.let { manager.promoteClipToSentry(it, "manual") }
                onDone(saved)
            }, "AvmSaveManual").start()
            return
        }
        h.post {
            onDone(saveManualEventOnWorker())
        }
    }

    /** Non-blocking manual protected recording trigger for UI callers. */
    fun startManualProtectedRecordingAsync(onDone: (Boolean, String) -> Unit) {
        val h = handler
        if (h == null) {
            onDone(false, "Câmera AVM ainda não inicializada.")
            return
        }
        h.post {
            val (ok, msg) = startManualProtectedRecordingOnWorker()
            onDone(ok, msg)
        }
    }

    /** Protects the clip being recorded (finalised first) or the latest loop clip from overwrite. */
    fun saveManualEvent(): File? {
        val h = handler ?: return manager.latestLoopClip()?.let { manager.promoteClipToSentry(it, "manual") }
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: File? = null
        h.post {
            result = saveManualEventOnWorker()
            latch.countDown()
        }
        runCatching { latch.await(6, java.util.concurrent.TimeUnit.SECONDS) }
        return result
    }

    private fun saveManualEventOnWorker(): File? {
        val current = writerFile
        return if (writer != null && !writerIsProtected && current != null) {
            finishWriter(null)
            current.takeIf { it.isFile && manager.isValidPlayableMp4(it) }?.let {
                manager.promoteClipToSentry(it, "manual")
            }
        } else {
            manager.latestLoopClip()?.let { manager.promoteClipToSentry(it, "manual") }
        }
    }

    /** Protects the current driving clip or records an immediate protected clip from the live feed. */
    fun startManualProtectedRecording(): Pair<Boolean, String> {
        val h = handler ?: return false to "Câmera AVM ainda não inicializada."
        val latch = java.util.concurrent.CountDownLatch(1)
        var result = false to "Aguardando frame da câmera AVM…"
        h.post {
            result = startManualProtectedRecordingOnWorker()
            latch.countDown()
        }
        runCatching { latch.await(6, java.util.concurrent.TimeUnit.SECONDS) }
        return result
    }

    private fun startManualProtectedRecordingOnWorker(): Pair<Boolean, String> {
        val now = System.currentTimeMillis()
        val targetDims: Pair<Int, Int>? = when {
            lastViewW > 0 && lastViewH > 0 -> lastViewW to lastViewH
            lastGeoStripW > 0 && lastGeoH > 0 && lastGeoCamCount > 0 -> {
                val viewId = prefs.dashcamCameraId.takeIf { AvmFrameCropper.parseViewId(it) != null } ?: AvmFrameCropper.VIEW_GRID
                val view = AvmFrameCropper.parseViewId(viewId) ?: 0
                if (view == 0 || lastGeoCamCount < 2) {
                    AvmFrameCropper.gridSize(lastGeoStripW, lastGeoH, lastGeoCamCount)
                } else {
                    (lastGeoStripW / lastGeoCamCount) to lastGeoH
                }
            }
            else -> null
        }
        return if (writer != null && writerIsProtected) {
            true to "Clipe protegido já está gravando: ${writerFile?.name ?: ""}"
        } else if (writer != null && !writerIsProtected) {
            val current = writerFile
            finishWriter(null)
            val promoted = current?.takeIf { it.isFile && manager.isValidPlayableMp4(it) }?.let {
                manager.promoteClipToSentry(it, "manual")
            }
            if (promoted != null) {
                true to "Clipe protegido: ${promoted.name}"
            } else if (targetDims != null) {
                startWriter(targetDims.first, targetDims.second, isProtected = true, now)
                (writer != null) to (if (writer != null) "Gravando clipe protegido (${prefs.protectedClipSeconds}s)" else "Falha ao iniciar gravação")
            } else {
                false to "Aguardando frame da câmera AVM…"
            }
        } else {
            val latest = manager.latestLoopClip()
            if (latest != null && !wantLivePreview) {
                val promoted = manager.promoteClipToSentry(latest, "manual")
                if (promoted != null) true to "Clipe protegido: ${promoted.name}" else false to "Falha ao proteger clipe."
            } else if (targetDims != null) {
                startWriter(targetDims.first, targetDims.second, isProtected = true, now)
                (writer != null) to (if (writer != null) "Gravando clipe protegido (${prefs.protectedClipSeconds}s)" else "Falha ao iniciar gravação")
            } else if (latest != null) {
                val promoted = manager.promoteClipToSentry(latest, "manual")
                if (promoted != null) true to "Clipe protegido: ${promoted.name}" else false to "Falha ao proteger clipe."
            } else {
                false to "Aguardando frame da câmera AVM…"
            }
        }
    }

    private fun encodeJpeg(nv21: ByteArray, w: Int, h: Int, quality: Int = 65): ByteArray? = runCatching {
        snapBaos.reset()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, snapBaos)
        snapBaos.toByteArray()
    }.getOrNull()

    companion object {
        // Uniform 15 fps decimation from BYD's 30 fps native AVM HAL avoids 33/67 ms judder.
        const val TARGET_FPS = CaptureCadenceGate.DEFAULT_TARGET_FPS
        const val REMOTE_SNAPSHOT_INTERVAL_MS = 1_000L
        const val TELEMETRY_INTERVAL_MS = 500L
        private const val BYTES_PER_MB = 1024L * 1024L
        private const val QUOTA_HEADROOM_BYTES = 64L * 1024L * 1024L
        private const val WATCHDOG_INTERVAL_MS = 2_500L
        private const val STALL_REOPEN_MS = 6_000L
        private const val INITIAL_REOPEN_BACKOFF_MS = 2_000L
        private const val MAX_REOPEN_BACKOFF_MS = 12_000L

        /**
         * Computes the maximum safe MP4 file size for a continuous trip recording, bounded by:
         *  1. [AvmMp4Writer.SAFE_MP4_MAX_FILE_BYTES] (~3.8 GiB, safely under 32-bit MP4 `stco` 4 GiB ceiling),
         *  2. the user's configured storage quota ([maxStorageMb]) with headroom so one file fits cleanly, and
         *  3. available disk space ([freeDiskBytes]) minus [AvmMp4Writer.MIN_FREE_DISK_HEADROOM_BYTES],
         * clamped at or above [AvmMp4Writer.MIN_TRIP_FILE_BYTES].
         */
        fun computeEffectiveMaxFileBytes(maxStorageMb: Int, freeDiskBytes: Long? = null): Long {
            val quotaBytes = maxStorageMb.toLong().coerceAtLeast(1L) * BYTES_PER_MB
            val quotaCap = if (maxStorageMb <= 128) {
                (quotaBytes * 85L) / 100L
            } else {
                quotaBytes - QUOTA_HEADROOM_BYTES
            }
            var limit = minOf(AvmMp4Writer.SAFE_MP4_MAX_FILE_BYTES, quotaCap)
            if (freeDiskBytes != null) {
                val diskCap = (freeDiskBytes - AvmMp4Writer.MIN_FREE_DISK_HEADROOM_BYTES)
                    .coerceAtLeast(AvmMp4Writer.MIN_TRIP_FILE_BYTES)
                limit = minOf(limit, diskCap)
            }
            return limit.coerceAtLeast(AvmMp4Writer.MIN_TRIP_FILE_BYTES)
        }

        /**
         * Pure rotation policy for [AvmMp4Writer]:
         *  - Resolution change ([dimChanged]) always rotates immediately.
         *  - Reaching [maxFileBytes] always rotates to protect MP4 container integrity & disk quota.
         *  - Protected manual clips ([isProtected]) rotate when [elapsedMs] reaches [protectedMaxMs].
         *  - Normal driving trips (`!isProtected`) NEVER rotate based on elapsed duration/minutes.
         */
        fun shouldRotateWriter(
            isProtected: Boolean,
            dimChanged: Boolean,
            elapsedMs: Long,
            protectedMaxMs: Long,
            currentFileBytes: Long,
            maxFileBytes: Long
        ): Boolean {
            if (dimChanged) return true
            if (maxFileBytes > 0L && currentFileBytes >= maxFileBytes) return true
            if (isProtected && protectedMaxMs > 0L && elapsedMs >= protectedMaxMs) return true
            return false
        }
    }
}
