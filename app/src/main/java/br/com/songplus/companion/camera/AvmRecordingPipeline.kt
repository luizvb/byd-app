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
    private var lastAnalysisMs = 0L
    private var lastMotionMs = 0L
    private var prevLuma: ByteArray? = null
    private var viewBuf: ByteArray? = null
    private var segmentCounter = 0
    private var firstFrameSeen = false
    private var frames = 0L

    @Volatile var wantDashcam = false
    @Volatile var wantSentry = false
    @Volatile private var started = false

    val isStarted: Boolean get() = started

    @Synchronized
    fun start(dashcam: Boolean, sentry: Boolean) {
        wantDashcam = dashcam
        wantSentry = sentry
        if (started) return
        started = true
        val t = HandlerThread("AvmPipeline").also { it.start() }
        thread = t
        handler = Handler(t.looper)
        firstFrameSeen = false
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

    /** Update desired modes while running (e.g. user toggled dashcam/sentry). */
    fun updateModes(dashcam: Boolean, sentry: Boolean) {
        wantDashcam = dashcam
        wantSentry = sentry
        handler?.post {
            if (!dashcam && writer != null && !writerIsSentry) finishWriter("Dashcam desligada")
            if (!dashcam && !sentry) callbacks.onMonitoring(false)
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
                done.countDown()
            }
            runCatching { done.await(3, java.util.concurrent.TimeUnit.SECONDS) }
            t.quitSafely()
        }
        callbacks.onRecording(false)
        callbacks.onMonitoring(false)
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
            callbacks.onStatus("AVM 360° ativa (${geo.stripW}×${geo.h}, ${geo.camCount} câm)")
        }
        frames++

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

        // Live snapshot (~4 fps) for in-car viewer / web dashboard / phone app
        if (now - lastSnapshotMs >= SNAPSHOT_INTERVAL_MS) {
            lastSnapshotMs = now
            encodeJpeg(nv21, vw, vh)?.let { callbacks.onSnapshot(it, now, viewId) }
        }

        val soc = getSocPercent()
        val sentryPaused = !wantDashcam && manager.shouldPauseForLowBattery(soc)
        if (wantSentry && sentryPaused) {
            callbacks.onAlert("Sentinela pausado: bateria em $soc% (limite ${prefs.sentryMinBatteryPercent}%).")
            callbacks.onMonitoring(false)
            finishWriter("Sentinela pausado (bateria baixa)")
            return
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

        // Motion detection
        if (wantSentry && now - lastAnalysisMs >= 800L) {
            lastAnalysisMs = now
            val sample = AvmFrameCropper.sampleLuma(nv21, vw, vh, 16)
            val prev = prevLuma
            prevLuma = sample
            if (prev != null) {
                val diff = MotionDetector.computeFrameDiffPercent(prev, sample)
                if (MotionDetector.isMotionTriggered(diff, prefs.sentryMotionThresholdPercent) &&
                    now - lastMotionMs >= 25_000L
                ) {
                    lastMotionMs = now
                    val msg = "Sentinela: movimento detectado (${"%.1f".format(diff)}%)!"
                    callbacks.onAlert(msg)
                    if (wantDashcam) {
                        manager.latestLoopClip()?.let { manager.promoteClipToSentry(it, "motion") }
                    } else if (writer == null || !writerIsSentry) {
                        finishWriter(null)
                        startWriter(vw, vh, isSentry = true, now)
                    }
                }
            }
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

    private fun encodeJpeg(nv21: ByteArray, w: Int, h: Int, quality: Int = 70): ByteArray? = runCatching {
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)
        out.toByteArray()
    }.getOrNull()

    companion object {
        const val TARGET_FPS = 15
        const val SNAPSHOT_INTERVAL_MS = 250L
    }
}
