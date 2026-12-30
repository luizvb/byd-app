package br.com.songplus.companion.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Handler
import android.os.HandlerThread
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

    private val frameLock = Any()
    private var pending: ByteArray? = null
    private var pendingSize = 0
    private var pendingW = 0
    private var pendingH = 0
    private val processing = AtomicBoolean(false)

    // Producer-side (camera callback) counters for true incoming camera FPS
    @Volatile private var rawFrameListener: RawFrameListener? = null
    @Volatile private var incomingFps = 0f
    @Volatile private var totalFrames = 0L
    private var fpsWindowStartMs = 0L
    private var fpsWindowFrames = 0
    private var lastWorkerDispatchMs = 0L
    private var lastTelemetryDispatchMs = 0L
    private var lastRemoteSnapshotDispatchMs = 0L

    // Worker-thread state (MP4 recording & optional remote web/cloud JPEG snapshot)
    private var writer: AvmMp4Writer? = null
    private var writerFile: File? = null
    private var writerIsProtected = false
    @Volatile private var writerActive = false
    @Volatile private var writerAudioActive = false
    @Volatile private var writerAudioNote: String? = null
    private var writerStartMs = 0L
    private var writerMaxMs = 0L
    private var retryAfterMs = 0L
    private var lastSnapshotMs = 0L
    private var viewBuf: ByteArray? = null
    private var lastViewW = 0
    private var lastViewH = 0
    @Volatile private var lastGeoStripW = 0
    @Volatile private var lastGeoH = 0
    @Volatile private var lastGeoCamCount = 0
    private var segmentCounter = 0
    @Volatile private var firstFrameSeen = false
    private val overlayRenderer = RecordingOverlayRenderer()

    @Volatile var wantRecordLoop = false
    @Volatile var wantLivePreview = false
    @Volatile private var started = false

    val isStarted: Boolean get() = started

    fun setRawFrameListener(listener: RawFrameListener?) {
        rawFrameListener = listener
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
        firstFrameSeen = false
        totalFrames = 0L
        fpsWindowStartMs = System.currentTimeMillis()
        fpsWindowFrames = 0
        incomingFps = 0f
        lastWorkerDispatchMs = 0L
        lastTelemetryDispatchMs = 0L
        lastRemoteSnapshotDispatchMs = 0L
        callbacks.onStatus("Abrindo câmeras AVM 360°…")
        handler?.post {
            manager.cleanupStaleTempFiles(
                excludePaths = writer?.tempFile?.absolutePath?.let { setOf(it) }.orEmpty()
            )
        }
        backend.start(object : AvmCameraBackend.Listener {
            override fun onFrame(data: ByteArray, dataSize: Int, width: Int, height: Int, timestamp: Long) {
                submit(data, dataSize, width, height)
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
        handler?.postDelayed({
            if (started && !firstFrameSeen) {
                callbacks.onStatus("AVM sem frames após 12s. ${backend.lastDiagnostics}")
            }
        }, 12_000L)
    }

    /** Updates desired modes while running (e.g. gear shifted D↔P or live preview opened/closed). */
    fun updateModes(recordLoop: Boolean, livePreview: Boolean = wantLivePreview, stopNote: String? = null) {
        wantRecordLoop = recordLoop
        wantLivePreview = livePreview
        handler?.post {
            if (!recordLoop && writer != null && !writerIsProtected) {
                finishWriter(stopNote ?: "Gravação em loop encerrada")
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
                finishWriter("Reiniciando segmento com nova configuração de áudio…")
            }
        }
    }

    @Synchronized
    fun stop(reason: String) {
        if (!started) return
        started = false
        backend.stop()
        val h = handler
        val t = thread
        handler = null
        thread = null
        if (h != null && t != null) {
            val done = java.util.concurrent.CountDownLatch(1)
            h.post {
                finishWriter(null)
                overlayRenderer.release()
                viewBuf = null
                done.countDown()
            }
            runCatching { done.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            t.quitSafely()
        }
        writerAudioActive = false
        writerAudioNote = null
        callbacks.onAudioState(false, null)
        callbacks.onRecording(false)
        callbacks.onTelemetry(CameraLiveTelemetry(isAvm = true, isStreaming = false))
        callbacks.onStatus(reason)
    }

    private fun submit(data: ByteArray, size: Int, w: Int, h: Int) {
        if (!started) return
        val geo = geometryOf(size, w, h) ?: return
        val now = System.currentTimeMillis()
        lastGeoStripW = geo.stripW
        lastGeoH = geo.h
        lastGeoCamCount = geo.camCount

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

        // 3. Only copy the 7MB strip to the worker thread when MP4 recording or remote JPEG is due!
        val minIntervalMs = (1000L / TARGET_FPS - 5L).coerceAtLeast(10L)
        val recordDue = (wantRecordLoop || writerActive) && (now - lastWorkerDispatchMs >= minIntervalMs)
        val remoteSnapDue = (prefs.webServerEnabled || prefs.cloudSyncEnabled) &&
            (now - lastRemoteSnapshotDispatchMs >= REMOTE_SNAPSHOT_INTERVAL_MS)
        if (!recordDue && !remoteSnapDue) return

        if (recordDue) lastWorkerDispatchMs = now
        if (remoteSnapDue) lastRemoteSnapshotDispatchMs = now

        synchronized(frameLock) {
            val buf = pending?.takeIf { it.size >= size } ?: ByteArray(size)
            System.arraycopy(data, 0, buf, 0, size)
            pending = buf
            pendingSize = size
            pendingW = w
            pendingH = h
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
        synchronized(frameLock) {
            frame = pending ?: return
            geo = geometryOf(pendingSize, pendingW, pendingH) ?: return
        }
        if (!started) return
        val now = System.currentTimeMillis()

        val needRemoteSnap = (prefs.webServerEnabled || prefs.cloudSyncEnabled) &&
            (now - lastSnapshotMs >= REMOTE_SNAPSHOT_INTERVAL_MS)
        val needEncode = wantRecordLoop || writer != null
        if (!needEncode && !needRemoteSnap) return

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

        // Optional low-frequency JPEG snapshot ONLY when Web Dashboard or Cloud Sync is enabled
        if (needRemoteSnap) {
            lastSnapshotMs = now
            encodeJpeg(nv21, vw, vh, quality = 65)?.let { callbacks.onSnapshot(it, now, viewId) }
        }

        // Segment rotation / resolution change / protected manual clip completion
        writer?.let { existing ->
            val dimChanged = existing.encodedWidth != (vw and 1.inv()).coerceAtLeast(16) ||
                existing.encodedHeight != (vh and 1.inv()).coerceAtLeast(16)
            if (dimChanged || now - writerStartMs >= writerMaxMs) {
                finishWriter(if (dimChanged) "Ajustando resolução da câmera…" else null)
            }
        }

        // Start loop recording automatically while driving (D → P)
        if (wantRecordLoop && writer == null) {
            if (now >= retryAfterMs) {
                startWriter(vw, vh, isProtected = false, now)
            }
        } else if (!wantRecordLoop && writer != null && !writerIsProtected) {
            finishWriter("Gravação encerrada (marcha P)")
            return
        }

        // Feed the H.264 encoder with burned-in telemetry overlay & monotonic microsecond PTS
        val w = writer
        if (w != null) {
            val telemetry = telemetryProvider().copy(
                timestampMs = now,
                hasAudio = w.isAudioActive
            )
            overlayRenderer.applyToNv21(nv21, vw, vh, telemetry)
            val monoTimeUs = System.nanoTime() / 1000L
            if (!w.writeFrame(nv21, monoTimeUs)) {
                callbacks.onStatus("Falha ao codificar frame – reiniciando segmento")
                finishWriter(null)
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
        writer = wr
        writerFile = file
        writerIsProtected = isProtected
        writerActive = true
        writerStartMs = now
        writerMaxMs = if (isProtected) prefs.sentryClipSeconds * 1000L else prefs.dashcamSegmentMinutes * 60_000L
        segmentCounter++
        retryAfterMs = 0L
        callbacks.onRecording(true)
        val audioSuffix = when {
            enableAudio -> " · áudio AAC"
            wantAudio && !audioPermitted -> " · sem permissão mic"
            else -> ""
        }
        callbacks.onStatus(
            if (isProtected) "Salvando clipe protegido · AVM (${w}×${h})$audioSuffix"
            else "Gravando loop (D → P) · seg #$segmentCounter (${w}×${h})$audioSuffix"
        )
    }

    private fun finishWriter(note: String?) {
        val wr = writer ?: return
        val file = writerFile
        writer = null
        writerFile = null
        writerIsProtected = false
        writerActive = false
        writerAudioActive = false
        writerAudioNote = null
        val ok = wr.finish()
        callbacks.onAudioState(false, null)
        callbacks.onRecording(false)
        if (ok && file != null) {
            val pruned = manager.pruneOldClips()
            val extra = if (pruned > 0) " ($pruned antigo(s) removido(s))" else ""
            callbacks.onStatus(note ?: "Clipe salvo: ${file.name}$extra")
        } else if (note != null) {
            callbacks.onStatus(note)
        } else {
            callbacks.onStatus("Segmento descartado (sem vídeo válido)")
        }
    }

    /** Protects the clip being recorded (finalised first) or the latest loop clip from overwrite. */
    fun saveManualEvent(): File? {
        val h = handler ?: return manager.latestLoopClip()?.let { manager.promoteClipToSentry(it, "manual") }
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: File? = null
        h.post {
            val current = writerFile
            if (writer != null && !writerIsProtected && current != null) {
                finishWriter(null)
                result = current.takeIf { it.isFile && manager.isValidPlayableMp4(it) }?.let {
                    manager.promoteClipToSentry(it, "manual")
                }
            } else {
                result = manager.latestLoopClip()?.let { manager.promoteClipToSentry(it, "manual") }
            }
            latch.countDown()
        }
        runCatching { latch.await(6, java.util.concurrent.TimeUnit.SECONDS) }
        return result
    }

    /** Protects the current driving clip or records an immediate protected clip from the live feed. */
    fun startManualProtectedRecording(): Pair<Boolean, String> {
        val h = handler ?: return false to "Câmera AVM ainda não inicializada."
        val latch = java.util.concurrent.CountDownLatch(1)
        var result = false to "Aguardando frame da câmera AVM…"
        h.post {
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
            if (writer != null && writerIsProtected) {
                result = true to "Clipe protegido já está gravando: ${writerFile?.name ?: ""}"
            } else if (writer != null && !writerIsProtected) {
                val current = writerFile
                finishWriter(null)
                val promoted = current?.takeIf { it.isFile && manager.isValidPlayableMp4(it) }?.let {
                    manager.promoteClipToSentry(it, "manual")
                }
                result = if (promoted != null) {
                    true to "Clipe protegido: ${promoted.name}"
                } else if (targetDims != null) {
                    startWriter(targetDims.first, targetDims.second, isProtected = true, now)
                    (writer != null) to (if (writer != null) "Gravando clipe protegido (${prefs.sentryClipSeconds}s)" else "Falha ao iniciar gravação")
                } else {
                    false to "Aguardando frame da câmera AVM…"
                }
            } else {
                val latest = manager.latestLoopClip()
                if (latest != null && !wantLivePreview) {
                    val promoted = manager.promoteClipToSentry(latest, "manual")
                    result = if (promoted != null) true to "Clipe protegido: ${promoted.name}" else false to "Falha ao proteger clipe."
                } else if (targetDims != null) {
                    startWriter(targetDims.first, targetDims.second, isProtected = true, now)
                    result = (writer != null) to (if (writer != null) "Gravando clipe protegido (${prefs.sentryClipSeconds}s)" else "Falha ao iniciar gravação")
                } else if (latest != null) {
                    val promoted = manager.promoteClipToSentry(latest, "manual")
                    result = if (promoted != null) true to "Clipe protegido: ${promoted.name}" else false to "Falha ao proteger clipe."
                }
            }
            latch.countDown()
        }
        runCatching { latch.await(6, java.util.concurrent.TimeUnit.SECONDS) }
        return result
    }

    private fun encodeJpeg(nv21: ByteArray, w: Int, h: Int, quality: Int = 65): ByteArray? = runCatching {
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)
        out.toByteArray()
    }.getOrNull()

    companion object {
        const val TARGET_FPS = 20
        const val REMOTE_SNAPSHOT_INTERVAL_MS = 2_000L
        const val TELEMETRY_INTERVAL_MS = 500L
    }
}
