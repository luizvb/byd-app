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
 * Dashcam + Sentry + live snapshot pipeline on top of [AvmCameraBackend] (BYD 360° cameras).
 *
 * View selection ([AppPrefs.dashcamCameraId]): `avm:grid` (default, all 4 cameras in a 2×2 clip),
 * or `avm:1`..`avm:4` for a single camera (Frontal, Traseira, Esquerda, Direita).
 *
 * All heavy work runs on a dedicated [HandlerThread]; the vendor callback only copies the latest frame.
 */
class AvmRecordingPipeline(
    private val prefs: AppPrefs,
    private val manager: DashcamSentryManager,
    private val getSocPercent: () -> Int,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onStatus(message: String)
        fun onRecording(recording: Boolean)
        fun onMonitoring(monitoring: Boolean)
        fun onSnapshot(jpeg: ByteArray, timestampMs: Long, cameraId: String)
        fun onAlert(message: String)
        fun onCameraSnapshot(cameraIndex1Based: Int, jpeg: ByteArray, timestampMs: Long) {}
        fun onTelemetry(telemetry: CameraLiveTelemetry) {}
        fun onMotionEvent(event: SentryMotionEvent) {}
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

    // worker-thread state
    private var writer: AvmMp4Writer? = null
    private var writerFile: File? = null
    private var writerIsSentry = false
    private var writerStartMs = 0L
    private var writerMaxMs = 0L
    private var lastWriteMs = 0L
    private var lastSnapshotMs = 0L
    private var lastPerCamSnapshotMs = 0L
    private var lastAnalysisMs = 0L
    private var lastMotionMs = 0L
    private var lastTelemetryMs = 0L
    private var fpsWindowStartMs = 0L
    private var fpsWindowFrames = 0
    private var currentFps = 0f
    private var prevLuma: ByteArray? = null
    private val prevCameraLumas = arrayOfNulls<ByteArray>(4)
    private val lastCameraMotion = FloatArray(4)
    private var lastMotionTimestampMs = 0L
    private var lastMotionCameraLabel = ""
    private var lastMotionPercent = 0f
    private var lastAlertMessage = ""
    private var viewBuf: ByteArray? = null
    private var camBuf: ByteArray? = null
    private var lastViewW = 0
    private var lastViewH = 0
    private var lastNv21: ByteArray? = null
    private var segmentCounter = 0
    private var firstFrameSeen = false
    private var frames = 0L

    @Volatile var wantDashcam = false
    @Volatile var wantSentry = false
    @Volatile var wantLivePreview = false
    @Volatile private var started = false

    val isStarted: Boolean get() = started

    @Synchronized
    fun start(dashcam: Boolean, sentry: Boolean, livePreview: Boolean = false) {
        wantDashcam = dashcam
        wantSentry = sentry
        wantLivePreview = livePreview
        if (started) return
        started = true
        val t = HandlerThread("AvmPipeline").apply { start() }
        thread = t
        handler = Handler(t.looper)
        firstFrameSeen = false
        frames = 0L
        fpsWindowStartMs = System.currentTimeMillis()
        fpsWindowFrames = 0
        currentFps = 0f
        callbacks.onStatus("Abrindo câmeras AVM 360°…")
        backend.start(object : AvmCameraBackend.Listener {
            override fun onFrame(data: ByteArray, dataSize: Int, width: Int, height: Int, timestamp: Long) {
                submit(data, dataSize, width, height)
            }

            override fun onState(message: String) {
                if (!firstFrameSeen) callbacks.onStatus(message)
                if (!backend.isRunning && started) {
                    // Backend gave up (open failed); reflect it
                    callbacks.onRecording(false)
                    callbacks.onMonitoring(false)
                    callbacks.onTelemetry(
                        CameraLiveTelemetry(
                            isAvm = true,
                            isStreaming = false,
                            isPreviewOnly = wantLivePreview && !wantDashcam && !wantSentry,
                            lastAlertMessage = message
                        )
                    )
                }
            }
        })
        // Watchdog: if no frame in 12s, report clear diagnostics
        handler?.postDelayed({
            if (started && !firstFrameSeen) {
                callbacks.onStatus("AVM sem frames após 12s. ${backend.lastDiagnostics}")
            }
        }, 12_000L)
    }

    /** Update desired modes while running (e.g. user toggled dashcam/sentry/live preview). */
    fun updateModes(dashcam: Boolean, sentry: Boolean, livePreview: Boolean = wantLivePreview) {
        wantDashcam = dashcam
        wantSentry = sentry
        wantLivePreview = livePreview
        handler?.post {
            if (!dashcam && writer != null && !writerIsSentry) finishWriter("Dashcam desligada")
            callbacks.onMonitoring(sentry || dashcam)
            if (!dashcam && !sentry && livePreview && firstFrameSeen) {
                callbacks.onStatus("Visualização ao vivo ativa (sem gravação em disco)")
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
                prevLuma = null
                for (i in prevCameraLumas.indices) prevCameraLumas[i] = null
                lastCameraMotion.fill(0f)
                lastNv21 = null
                done.countDown()
            }
            runCatching { done.await(3, java.util.concurrent.TimeUnit.SECONDS) }
            t.quitSafely()
        }
        callbacks.onRecording(false)
        callbacks.onMonitoring(false)
        callbacks.onTelemetry(CameraLiveTelemetry(isAvm = true, isStreaming = false))
        callbacks.onStatus(reason)
    }

    private fun submit(data: ByteArray, size: Int, w: Int, h: Int) {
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
                    processLatest()
                } catch (t: Throwable) {
                    callbacks.onStatus("Erro no pipeline AVM: ${t.message}")
                } finally {
                    processing.set(false)
                }
            }
        }
    }

    private data class Geometry(val stripW: Int, val h: Int, val camCount: Int)

    private fun geometryOf(size: Int, w: Int, h: Int): Geometry? {
        if (size >= 5120 * 960 * 3 / 2) return Geometry(5120, 960, 4)
        if (w > 0 && h > 0 && size >= w * h * 3 / 2) {
            return if (w >= h * 5 / 2 && w % 8 == 0) Geometry(w, h, 4) else Geometry(w, h, 1)
        }
        if (size >= 1280 * 960 * 3 / 2) return Geometry(1280, 960, 1)
        return null
    }

    private fun processLatest() {
        val frame: ByteArray
        val geo: Geometry
        synchronized(frameLock) {
            frame = pending ?: return
            geo = geometryOf(pendingSize, pendingW, pendingH) ?: return
        }
        if (!started) return
        val now = System.currentTimeMillis()
        if (!firstFrameSeen) {
            firstFrameSeen = true
            callbacks.onMonitoring(wantSentry || wantDashcam)
            callbacks.onStatus(
                if (wantDashcam || wantSentry) "AVM 360° ativa (${geo.stripW}×${geo.h}, ${geo.camCount} câm)"
                else "AVM 360° ao vivo (${geo.stripW}×${geo.h}, ${geo.camCount} câm)"
            )
        }
        frames++
        fpsWindowFrames++
        if (fpsWindowStartMs == 0L) fpsWindowStartMs = now
        val elapsedFps = now - fpsWindowStartMs
        if (elapsedFps >= 1_000L) {
            currentFps = (fpsWindowFrames * 1000f) / elapsedFps.toFloat()
            fpsWindowFrames = 0
            fpsWindowStartMs = now
        }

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
        lastNv21 = nv21
        lastViewW = vw
        lastViewH = vh

        // Live snapshot (~4 fps) for in-car viewer / web dashboard / phone app
        if (now - lastSnapshotMs >= SNAPSHOT_INTERVAL_MS) {
            lastSnapshotMs = now
            encodeJpeg(nv21, vw, vh)?.let { callbacks.onSnapshot(it, now, viewId) }
        }

        // Individual 4-camera live snapshots when the Sentry tab is open
        if (wantLivePreview && now - lastPerCamSnapshotMs >= PER_CAM_SNAPSHOT_INTERVAL_MS) {
            lastPerCamSnapshotMs = now
            val count = minOf(4, geo.camCount)
            val camW = geo.stripW / geo.camCount
            for (camIdx in 0 until count) {
                val extracted = AvmFrameCropper.extractCamera(frame, geo.stripW, geo.h, geo.camCount, camIdx, camBuf)
                camBuf = extracted
                encodeJpeg(extracted, camW, geo.h, quality = 62)?.let { jpeg ->
                    callbacks.onCameraSnapshot(camIdx + 1, jpeg, now)
                }
            }
        }

        val soc = getSocPercent()
        val sentryPaused = !wantDashcam && manager.shouldPauseForLowBattery(soc)
        if (wantSentry && sentryPaused) {
            val pauseMsg = "Sentinela pausado: bateria em $soc% (limite ${prefs.sentryMinBatteryPercent}%)."
            lastAlertMessage = pauseMsg
            callbacks.onAlert(pauseMsg)
            callbacks.onMonitoring(false)
            finishWriter("Sentinela pausado (bateria baixa)")
            if (!wantLivePreview) return
        }

        // Segment rotation / sentry clip end
        writer?.let {
            if (now - writerStartMs >= writerMaxMs) {
                finishWriter(null)
            }
        }

        // Start loop recording
        if (wantDashcam && writer == null) {
            startWriter(vw, vh, isSentry = false, now)
        }

        // Per-camera motion analysis (for Sentry recording AND real-time live analysis)
        if ((wantSentry || wantLivePreview) && now - lastAnalysisMs >= ANALYSIS_INTERVAL_MS) {
            lastAnalysisMs = now
            val count = minOf(4, geo.camCount)
            var maxDiff = 0f
            var maxCamIdx = 0
            for (camIdx in 0 until count) {
                val sample = AvmFrameCropper.sampleCameraLuma(frame, geo.stripW, geo.h, geo.camCount, camIdx, step = 16)
                val prev = prevCameraLumas[camIdx]
                prevCameraLumas[camIdx] = sample
                if (prev != null) {
                    val diff = MotionDetector.computeFrameDiffPercent(prev, sample)
                    lastCameraMotion[camIdx] = diff
                    if (diff >= maxDiff) {
                        maxDiff = diff
                        maxCamIdx = camIdx
                    }
                }
            }
            // Keep overall fallback sample in sync for single-cam setups
            if (count == 1) {
                val sample = AvmFrameCropper.sampleLuma(nv21, vw, vh, 16)
                val prev = prevLuma
                prevLuma = sample
                if (prev != null) {
                    maxDiff = MotionDetector.computeFrameDiffPercent(prev, sample)
                    lastCameraMotion[0] = maxDiff
                }
            }

            if (MotionDetector.isMotionTriggered(maxDiff, prefs.sentryMotionThresholdPercent) &&
                now - lastMotionMs >= if (wantSentry && !sentryPaused) 25_000L else 4_000L
            ) {
                lastMotionMs = now
                val label = AvmFrameCropper.DEFAULT_CAMERA_LABELS.getOrElse(maxCamIdx) { "Câm ${maxCamIdx + 1}" }
                val diffStr = "%.1f".format(java.util.Locale("pt", "BR"), maxDiff)
                lastMotionTimestampMs = now
                lastMotionCameraLabel = label
                lastMotionPercent = maxDiff
                val msg = if (wantSentry && !sentryPaused) {
                    "Sentinela: movimento em $label ($diffStr%)!"
                } else {
                    "Movimento detectado em $label ($diffStr%)"
                }
                lastAlertMessage = msg
                var clipName: String? = null
                if (wantSentry && !sentryPaused) {
                    callbacks.onAlert(msg)
                    if (wantDashcam) {
                        clipName = manager.latestLoopClip()?.let { manager.promoteClipToSentry(it, "motion") }?.name
                    } else if (writer == null || !writerIsSentry) {
                        finishWriter(null)
                        startWriter(vw, vh, isSentry = true, now)
                        clipName = writerFile?.name
                    }
                }
                callbacks.onMotionEvent(
                    SentryMotionEvent(
                        timestampMs = now,
                        cameraIndex = maxCamIdx + 1,
                        cameraLabel = label,
                        diffPercent = maxDiff,
                        message = msg,
                        clipName = clipName
                    )
                )
            }
        }

        // Emit periodic telemetry snapshot for the Sentry tab
        if (now - lastTelemetryMs >= TELEMETRY_INTERVAL_MS) {
            lastTelemetryMs = now
            val motionSnapshot = List(4) { idx -> if (idx < geo.camCount) lastCameraMotion[idx] else 0f }
            callbacks.onTelemetry(
                CameraLiveTelemetry(
                    isAvm = true,
                    isStreaming = true,
                    isPreviewOnly = wantLivePreview && !wantDashcam && !wantSentry,
                    frameWidth = geo.stripW,
                    frameHeight = geo.h,
                    cameraCount = geo.camCount,
                    fps = currentFps,
                    frameCount = frames,
                    lastFrameTimestampMs = now,
                    perCameraMotionPercent = motionSnapshot,
                    overallMotionPercent = motionSnapshot.maxOrNull() ?: 0f,
                    lastMotionTimestampMs = lastMotionTimestampMs,
                    lastMotionCameraLabel = lastMotionCameraLabel,
                    lastMotionPercent = lastMotionPercent,
                    lastAlertMessage = lastAlertMessage
                )
            )
        }

        // Feed the encoder at ≤ TARGET_FPS
        val w = writer
        if (w != null && now - lastWriteMs >= 1000L / TARGET_FPS) {
            lastWriteMs = now
            if (!w.writeFrame(nv21, now)) {
                callbacks.onStatus("Falha ao codificar frame – reiniciando segmento")
                finishWriter(null)
            }
        }
    }

    private fun startWriter(w: Int, h: Int, isSentry: Boolean, now: Long) {
        val label = if (isSentry) "avm_motion" else "avm"
        val file = manager.allocateClipFile(isSentry, label)
        val bitrate = if (w * h >= 1_000_000) 4_000_000 else 2_500_000
        val wr = AvmMp4Writer(file, w and 1.inv(), h and 1.inv(), TARGET_FPS, bitrate)
        val res = wr.start()
        if (res.isFailure) {
            callbacks.onStatus("Erro no encoder H.264: ${res.exceptionOrNull()?.message}")
            runCatching { file.delete() }
            // avoid hammering the codec each frame
            lastWriteMs = now + 5_000L
            return
        }
        writer = wr
        writerFile = file
        writerIsSentry = isSentry
        writerStartMs = now
        writerMaxMs = if (isSentry) prefs.sentryClipSeconds * 1000L else prefs.dashcamSegmentMinutes * 60_000L
        segmentCounter++
        lastWriteMs = 0L
        callbacks.onRecording(true)
        callbacks.onStatus(
            if (isSentry) "SENTINELA gravando evento · AVM (${w}×${h})"
            else "Gravando seg #$segmentCounter · AVM 360° (${w}×${h})"
        )
    }

    private fun finishWriter(note: String?) {
        val wr = writer ?: return
        val file = writerFile
        writer = null
        writerFile = null
        val ok = wr.finish()
        callbacks.onRecording(false)
        if (ok && file != null) {
            val pruned = manager.pruneOldClips()
            val extra = if (pruned > 0) " ($pruned antigo(s) removido(s))" else ""
            callbacks.onStatus(note ?: "Clipe salvo: ${file.name}$extra")
        } else if (note != null) {
            callbacks.onStatus(note)
        }
    }

    /** Protects the clip being recorded (finalised first) or the latest loop clip as a Sentry event. */
    fun saveManualEvent(): File? {
        val h = handler ?: return manager.latestLoopClip()?.let { manager.promoteClipToSentry(it, "manual") }
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: File? = null
        h.post {
            val current = writerFile
            if (writer != null && !writerIsSentry && current != null) {
                finishWriter(null)
                result = current.takeIf { it.exists() && it.length() > 0 }?.let { manager.promoteClipToSentry(it, "manual") }
            } else {
                result = manager.latestLoopClip()?.let { manager.promoteClipToSentry(it, "manual") }
            }
            latch.countDown()
        }
        runCatching { latch.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        return result
    }

    /** Starts an immediate manual Sentry MP4 event clip using the live stream. */
    fun startManualSentryRecording(): Pair<Boolean, String> {
        val h = handler ?: return false to "Câmera AVM ainda não inicializada."
        val latch = java.util.concurrent.CountDownLatch(1)
        var result = false to "Aguardando frame da câmera AVM…"
        h.post {
            val now = System.currentTimeMillis()
            if (writer != null && writerIsSentry) {
                result = true to "Evento Sentinela já está gravando: ${writerFile?.name ?: ""}"
            } else if (lastViewW > 0 && lastViewH > 0) {
                if (writer != null && !writerIsSentry) {
                    val current = writerFile
                    finishWriter(null)
                    val promoted = current?.takeIf { it.exists() && it.length() > 0 }?.let {
                        manager.promoteClipToSentry(it, "manual")
                    }
                    result = if (promoted != null) {
                        true to "Evento salvo em Sentinela: ${promoted.name}"
                    } else {
                        startWriter(lastViewW, lastViewH, isSentry = true, now)
                        (writer != null) to (if (writer != null) "Gravando evento Sentinela (${prefs.sentryClipSeconds}s)" else "Falha ao iniciar gravação")
                    }
                } else {
                    startWriter(lastViewW, lastViewH, isSentry = true, now)
                    result = (writer != null) to (if (writer != null) "Gravando evento Sentinela (${prefs.sentryClipSeconds}s)" else "Falha ao iniciar gravação")
                }
            }
            latch.countDown()
        }
        runCatching { latch.await(4, java.util.concurrent.TimeUnit.SECONDS) }
        return result
    }

    private fun encodeJpeg(nv21: ByteArray, w: Int, h: Int, quality: Int = 70): ByteArray? = runCatching {
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)
        out.toByteArray()
    }.getOrNull()

    companion object {
        const val TARGET_FPS = 15
        const val SNAPSHOT_INTERVAL_MS = 250L
        const val PER_CAM_SNAPSHOT_INTERVAL_MS = 333L
        const val ANALYSIS_INTERVAL_MS = 600L
        const val TELEMETRY_INTERVAL_MS = 500L
    }
}
