package br.com.songplus.companion.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import java.io.ByteArrayOutputStream
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

data class SentryMotionEvent(
    val timestampMs: Long,
    val cameraIndex: Int, // 0 = general/grid, 1..4 = Frontal/Traseira/Esquerda/Direita
    val cameraLabel: String,
    val diffPercent: Float,
    val message: String,
    val clipName: String? = null
)

data class CameraLiveTelemetry(
    val isAvm: Boolean = false,
    val isStreaming: Boolean = false,
    val isPreviewOnly: Boolean = false,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val cameraCount: Int = 0,
    val fps: Float = 0f,
    val frameCount: Long = 0L,
    val lastFrameTimestampMs: Long = 0L,
    val perCameraMotionPercent: List<Float> = listOf(0f, 0f, 0f, 0f),
    val overallMotionPercent: Float = 0f,
    val lastMotionTimestampMs: Long = 0L,
    val lastMotionCameraLabel: String = "",
    val lastMotionPercent: Float = 0f,
    val lastAlertMessage: String = ""
)

/**
 * Headless real-time Camera2 + MediaRecorder capture engine for BYD DiLink 3.0.
 *
 * Modes:
 *   - Dashcam continuous loop: records rotating MP4 segments into `filesDir/dashcam_clips/loop/`
 *     and prunes oldest unlocked clips when quota (`dashcamMaxStorageMb`) is exceeded.
 *   - Sentry mode: monitors a lightweight YUV_420_888 `ImageReader` luma stream via [MotionDetector];
 *     auto-pauses when SoC <= `sentryMinBatteryPercent`. On motion:
 *       * if loop recording is already active -> protects a copy in `sentry/`
 *       * if only Sentry is active -> opens MediaRecorder for `sentryClipSeconds` into `sentry/`
 *   - Live preview (Sentry tab): streams all 4 AVM surround cameras (or Camera2) and computes
 *     live per-camera motion telemetry in ANY gear (P, R, N, D) without requiring Park.
 *
 * Runs with zero UI preview surface required so it keeps recording with Waze/YouTube open.
 */
class DashcamCaptureEngine(
    private val context: Context,
    private val prefs: AppPrefs,
    private val manager: DashcamSentryManager,
    private val getCurrentSocPercent: () -> Int,
    private val onSentryAlert: ((String) -> Unit)? = null
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private val _status = MutableStateFlow("Câmera parada")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _isSentryMonitoring = MutableStateFlow(false)
    val isSentryMonitoring: StateFlow<Boolean> = _isSentryMonitoring.asStateFlow()

    private val _isLivePreviewActive = MutableStateFlow(false)
    val isLivePreviewActive: StateFlow<Boolean> = _isLivePreviewActive.asStateFlow()

    private val _telemetry = MutableStateFlow(CameraLiveTelemetry())
    val telemetry: StateFlow<CameraLiveTelemetry> = _telemetry.asStateFlow()

    private val _motionEvents = MutableStateFlow<List<SentryMotionEvent>>(emptyList())
    val motionEvents: StateFlow<List<SentryMotionEvent>> = _motionEvents.asStateFlow()

    private val perCameraSnapshots = arrayOfNulls<Pair<ByteArray, Long>>(4)
    private var livePreviewClients: Int = 0
    private var cam2FpsWindowStartMs: Long = 0L
    private var cam2FpsWindowFrames: Int = 0
    private var cam2CurrentFps: Float = 0f
    private var cam2FrameCount: Long = 0L
    private var cam2LastMotionTs: Long = 0L
    private var cam2LastMotionPct: Float = 0f
    private var cam2LastAlert: String = ""

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null
    private var activeClipFile: File? = null
    private var activeClipIsSentry: Boolean = false
    private var activeCameraDesc: CameraDescriptor? = null
    private var sessionModeIsRecording: Boolean = false
    private var segmentCounter: Int = 0

    private var prevLumaSample: ByteArray? = null
    private var lastAnalysisMs: Long = 0L
    private var lastMotionEventMs: Long = 0L
    private var lastSnapshotCaptureMs: Long = 0L
    private val isBusy = AtomicBoolean(false)

    // --- BYD AVM (360°) pipeline: the only way to reach the 4 surround cameras on DiLink 3/4 ---
    private var avmPipeline: AvmRecordingPipeline? = null
    private val avmCallbacks = object : AvmRecordingPipeline.Callbacks {
        override fun onStatus(message: String) { _status.value = message }
        override fun onRecording(recording: Boolean) { _isRecording.value = recording }
        override fun onMonitoring(monitoring: Boolean) { _isSentryMonitoring.value = monitoring }
        override fun onSnapshot(jpeg: ByteArray, timestampMs: Long, cameraId: String) {
            latestSnapshotJpeg = jpeg
            latestSnapshotTimestampMs = timestampMs
            latestSnapshotCameraId = cameraId
        }
        override fun onCameraSnapshot(cameraIndex1Based: Int, jpeg: ByteArray, timestampMs: Long) {
            val idx = cameraIndex1Based - 1
            if (idx in perCameraSnapshots.indices) {
                perCameraSnapshots[idx] = jpeg to timestampMs
            }
        }
        override fun onTelemetry(telemetry: CameraLiveTelemetry) {
            _telemetry.value = telemetry
        }
        override fun onMotionEvent(event: SentryMotionEvent) {
            appendMotionEvent(event)
        }
        override fun onAlert(message: String) { onSentryAlert?.invoke(message) }
    }

    private fun appendMotionEvent(event: SentryMotionEvent) {
        val current = _motionEvents.value
        _motionEvents.value = (listOf(event) + current).take(MAX_MOTION_EVENTS)
    }

    fun clearMotionEvents() {
        _motionEvents.value = emptyList()
    }

    /** Returns the latest JPEG for camera 1..4 (or 0 for grid/combined snapshot). */
    fun getLatestCameraSnapshot(cameraIndex1Based: Int): Pair<ByteArray, Long>? {
        if (cameraIndex1Based in 1..4) {
            perCameraSnapshots[cameraIndex1Based - 1]?.let { return it }
        }
        val combined = latestSnapshotJpeg
        return if (combined != null && combined.isNotEmpty()) combined to latestSnapshotTimestampMs else null
    }

    /**
     * Reference-counted live preview toggle used by the Sentry tab.
     * Works in ANY gear (P, R, N, D) — never blocked on Park.
     * When neither Dashcam nor Sentry recording is enabled, leaving the tab stops preview-only capture.
     */
    @Synchronized
    fun setLivePreviewActive(active: Boolean): Pair<Boolean, String> {
        livePreviewClients = if (active) (livePreviewClients + 1) else (livePreviewClients - 1).coerceAtLeast(0)
        _isLivePreviewActive.value = livePreviewClients > 0
        return syncFromPrefs()
    }

    /** True when the car exposes AVMCamera and the user did not pin a Camera2 id. */
    fun shouldUseAvm(): Boolean {
        val id = prefs.dashcamCameraId
        val pinnedCamera2 = id.isNotBlank() && AvmFrameCropper.parseViewId(id) == null
        return !pinnedCamera2 && AvmCameraBackend.isSupported()
    }

    val isAvmActive: Boolean get() = avmPipeline?.isStarted == true

    @Volatile
    private var latestSnapshotJpeg: ByteArray? = null

    @Volatile
    private var latestSnapshotTimestampMs: Long = 0L

    @Volatile
    private var latestSnapshotCameraId: String? = null

    /**
     * Returns the latest cached JPEG frame from the active Camera2 stream:
     * (jpegBytes, timestampMs, cameraId), or null if no frame has been captured yet.
     */
    fun getLatestSnapshot(): Triple<ByteArray, Long, String?>? {
        val bytes = latestSnapshotJpeg ?: return null
        return if (bytes.isNotEmpty()) Triple(bytes, latestSnapshotTimestampMs, latestSnapshotCameraId) else null
    }

    private val segmentRotateRunnable = Runnable {
        onSegmentFinished()
    }

    private val sentryStopClipRunnable = Runnable {
        finishCurrentSegmentAndMaybeRestart(startNextLoop = prefs.dashcamEnabled)
    }

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Reconciles live camera hardware state with current [AppPrefs.dashcamEnabled],
     * [AppPrefs.sentryEnabled], permissions, and battery SoC safety cutoff.
     */
    @Synchronized
    fun syncFromPrefs(): Pair<Boolean, String> {
        val wantDashcam = prefs.dashcamEnabled
        val wantSentry = prefs.sentryEnabled
        val wantPreview = livePreviewClients > 0

        if (!wantDashcam && !wantSentry && !wantPreview) {
            stopAll("Câmera parada")
            return true to "Dashcam/Sentinela desligados."
        }

        if (!hasCameraPermission()) {
            stopAll("Permissão de Câmera pendente")
            return false to "Conceda a permissão de Câmera para ativar a visualização/gravação."
        }

        if (wantSentry && !wantDashcam && !wantPreview && manager.shouldPauseForLowBattery(getCurrentSocPercent())) {
            val msg = "Sentinela pausado: bateria em ${getCurrentSocPercent()}% (limite ${prefs.sentryMinBatteryPercent}%)."
            stopAll(msg)
            return false to msg
        }

        if (shouldUseAvm()) {
            val effectiveSentry = wantSentry && (wantDashcam || !manager.shouldPauseForLowBattery(getCurrentSocPercent()))
            if (wantSentry && !wantDashcam && !effectiveSentry && !wantPreview) {
                val msg = "Sentinela pausado: bateria em ${getCurrentSocPercent()}% (limite ${prefs.sentryMinBatteryPercent}%)."
                stopAll(msg)
                return false to msg
            }
            val pipeline = avmPipeline ?: AvmRecordingPipeline(prefs, manager, getCurrentSocPercent, avmCallbacks)
                .also { avmPipeline = it }
            closeCamera2Only()
            if (pipeline.isStarted) {
                pipeline.updateModes(wantDashcam, wantSentry, wantPreview)
            } else {
                pipeline.start(wantDashcam, wantSentry, wantPreview)
            }
            return true to _status.value
        } else {
            avmPipeline?.stop("Câmera parada")
        }

        val descriptors = manager.describeCameras()
        val chosen = manager.resolvePreferredCamera(descriptors)
        if (chosen == null || cameraManager == null) {
            val msg = "Nenhuma câmera Camera2 exposta nesta central. ${AvmCameraBackend.probeSummary()}"
            stopAll(msg)
            return false to msg
        }

        // If camera already open with same ID, reconfigure session only if needed
        if (cameraDevice != null && activeCameraDesc?.id == chosen.id) {
            if (wantDashcam && !sessionModeIsRecording) {
                startRecordingSession(isSentryEvent = false)
            } else if (!wantDashcam && (wantSentry || wantPreview) && sessionModeIsRecording && !activeClipIsSentry) {
                startSentryMonitorSession()
            } else if (!wantDashcam && wantSentry && !sessionModeIsRecording) {
                _isSentryMonitoring.value = true
                _status.value = "Sentinela ativo · Câm ${chosen.id} (${chosen.analysisWidth}×${chosen.analysisHeight})"
            }
            return true to _status.value
        }

        stopAll("Abrindo câmera ${chosen.id}...")
        activeCameraDesc = chosen
        ensureThread()
        openCamera(chosen, wantDashcam, wantSentry || wantPreview)
        return true to _status.value
    }

    /**
     * Checks battery cutoff periodically (called from CompanionService telemetry loop).
     */
    @Synchronized
    fun onBatterySocUpdated(socPercent: Int) {
        if (!prefs.sentryEnabled || prefs.dashcamEnabled) return
        if (livePreviewClients > 0) {
            // Keep live preview streaming when the Sentry tab is open; only pause Sentry alerts/recording.
            if (manager.shouldPauseForLowBattery(socPercent) && avmPipeline?.isStarted == true) {
                avmPipeline?.updateModes(dashcam = false, sentry = false, livePreview = true)
            }
            return
        }
        if (avmPipeline?.isStarted == true) {
            if (manager.shouldPauseForLowBattery(socPercent)) {
                val msg = "Sentinela pausado: bateria em $socPercent% (limite ${prefs.sentryMinBatteryPercent}%)."
                stopAll(msg)
                onSentryAlert?.invoke(msg)
            }
            return
        }
        if (manager.shouldPauseForLowBattery(socPercent)) {
            if (_isSentryMonitoring.value || _isRecording.value) {
                val msg = "Sentinela pausado: bateria em $socPercent% (limite ${prefs.sentryMinBatteryPercent}%)."
                stopAll(msg)
                onSentryAlert?.invoke(msg)
            }
        }
    }

    /**
     * Protects the latest clip or immediately records a Sentry event MP4 if live preview is active.
     */
    @Synchronized
    fun recordManualSentryClip(): Pair<Boolean, String> {
        avmPipeline?.takeIf { it.isStarted }?.let { p ->
            val res = p.startManualSentryRecording()
            if (res.first) {
                _status.value = res.second
                onSentryAlert?.invoke(res.second)
            }
            return res
        }
        if (_isRecording.value && !activeClipIsSentry) {
            val saved = saveManualEventClip()
            return if (saved != null) true to "Evento salvo: ${saved.name}" else false to "Falha ao salvar evento."
        }
        if (cameraDevice != null && !sessionModeIsRecording) {
            startRecordingSession(isSentryEvent = true)
            return true to "Gravando evento Sentinela (${prefs.sentryClipSeconds}s)"
        }
        val promoted = saveManualEventClip()
        return if (promoted != null) {
            true to "Evento salvo: ${promoted.name}"
        } else {
            false to "Nenhum clipe ou câmera ativa para gravar evento."
        }
    }

    /**
     * Protects the latest recorded loop clip (or rotates active segment first) into `sentry/`.
     */
    @Synchronized
    fun saveManualEventClip(): File? {
        avmPipeline?.takeIf { it.isStarted }?.let { p ->
            val saved = p.saveManualEvent()
            if (saved != null) {
                _status.value = "Evento salvo em Sentinela: ${saved.name}"
                onSentryAlert?.invoke("Evento manual protegido: ${saved.name}")
            }
            return saved
        }
        if (_isRecording.value && !activeClipIsSentry) {
            val current = activeClipFile
            // Rotate so the current MP4 header/moov atom is finalized cleanly before copying
            finalizeMediaRecorder()
            val saved = current?.takeIf { it.exists() && it.length() > 0L }?.let {
                manager.promoteClipToSentry(it, label = "manual")
            }
            if (prefs.dashcamEnabled && cameraDevice != null) {
                startRecordingSession(isSentryEvent = false)
            }
            if (saved != null) {
                _status.value = "Evento salvo em Sentinela: ${saved.name}"
                onSentryAlert?.invoke("Evento manual protegido: ${saved.name}")
            }
            return saved
        }
        val latest = manager.latestLoopClip() ?: return null
        val saved = manager.promoteClipToSentry(latest, label = "manual")
        if (saved != null) {
            _status.value = "Clipe protegido: ${saved.name}"
        }
        return saved
    }

    @Synchronized
    fun stopAll(reason: String = "Câmera parada") {
        avmPipeline?.stop(reason)
        cameraHandler?.removeCallbacks(segmentRotateRunnable)
        cameraHandler?.removeCallbacks(sentryStopClipRunnable)
        closeSession()
        finalizeMediaRecorder()
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        activeCameraDesc = null
        prevLumaSample = null
        sessionModeIsRecording = false
        _isRecording.value = false
        _isSentryMonitoring.value = false
        _telemetry.value = CameraLiveTelemetry()
        _status.value = reason
        stopThread()
    }

    /** Closes only the Camera2 objects (used when handing over to the AVM pipeline). */
    @Synchronized
    private fun closeCamera2Only() {
        if (cameraDevice == null && captureSession == null && mediaRecorder == null) return
        cameraHandler?.removeCallbacks(segmentRotateRunnable)
        cameraHandler?.removeCallbacks(sentryStopClipRunnable)
        closeSession()
        finalizeMediaRecorder()
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        activeCameraDesc = null
        sessionModeIsRecording = false
        stopThread()
    }

    fun release() {
        stopAll("Câmera encerrada")
    }

    private fun ensureThread() {
        if (cameraThread == null) {
            val t = HandlerThread("DashcamCameraThread").apply { start() }
            cameraThread = t
            cameraHandler = Handler(t.looper)
        }
    }

    private fun stopThread() {
        val t = cameraThread ?: return
        cameraThread = null
        cameraHandler = null
        runCatching { t.quitSafely() }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(desc: CameraDescriptor, wantDashcam: Boolean, wantSentry: Boolean) {
        val cm = cameraManager ?: return
        val handler = cameraHandler ?: return
        if (isBusy.getAndSet(true)) return

        runCatching {
            cm.openCamera(
                desc.id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        isBusy.set(false)
                        cameraDevice = camera
                        setupImageReader(desc)
                        when {
                            wantDashcam -> startRecordingSession(isSentryEvent = false)
                            wantSentry -> startSentryMonitorSession()
                            else -> stopAll("Câmera parada")
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        isBusy.set(false)
                        runCatching { camera.close() }
                        if (cameraDevice == camera) cameraDevice = null
                        stopAll("Câmera ${desc.id} desconectada (em uso pelo sistema?)")
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        isBusy.set(false)
                        runCatching { camera.close() }
                        if (cameraDevice == camera) cameraDevice = null
                        stopAll("Erro Camera2 (código $error) na câm ${desc.id}")
                    }
                },
                handler
            )
        }.onFailure { e ->
            isBusy.set(false)
            stopAll("Falha ao abrir câmera ${desc.id}: ${e.message ?: "indisponível"}")
        }
    }

    private fun setupImageReader(desc: CameraDescriptor) {
        runCatching { imageReader?.close() }
        val reader = ImageReader.newInstance(
            desc.analysisWidth.coerceAtLeast(160),
            desc.analysisHeight.coerceAtLeast(120),
            ImageFormat.YUV_420_888,
            2
        )
        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                handleMotionImage(img)
            } finally {
                runCatching { img.close() }
            }
        }, cameraHandler)
        imageReader = reader
    }

    @Suppress("DEPRECATION")
    private fun startRecordingSession(isSentryEvent: Boolean) {
        val device = cameraDevice ?: return
        val desc = activeCameraDesc ?: return
        val handler = cameraHandler ?: return

        closeSession()
        finalizeMediaRecorder()

        val clipFile = manager.allocateClipFile(
            isSentry = isSentryEvent,
            label = if (isSentryEvent) "motion_c${desc.id}" else "c${desc.id}"
        )
        val recordAudio = prefs.dashcamRecordAudio && hasAudioPermission()
        val width = desc.bestVideoWidth.coerceAtLeast(320)
        val height = desc.bestVideoHeight.coerceAtLeast(240)
        val bitrate = if (width >= 1280) 4_000_000 else 1_800_000
        val maxDurationMs = if (isSentryEvent) {
            prefs.sentryClipSeconds * 1000
        } else {
            prefs.dashcamSegmentMinutes * 60 * 1000
        }

        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            MediaRecorder()
        }

        val prepared = runCatching {
            if (recordAudio) {
                recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setOutputFile(clipFile.absolutePath)
            recorder.setVideoEncodingBitRate(bitrate)
            recorder.setVideoFrameRate(24)
            recorder.setVideoSize(width, height)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (recordAudio) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioEncodingBitRate(96_000)
                recorder.setAudioSamplingRate(44_100)
            }
            recorder.setMaxDuration(maxDurationMs)
            recorder.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                    handler.post {
                        if (isSentryEvent) {
                            sentryStopClipRunnable.run()
                        } else {
                            onSegmentFinished()
                        }
                    }
                }
            }
            recorder.prepare()
            true
        }.getOrElse { e ->
            runCatching { recorder.release() }
            _status.value = "Erro ao preparar MediaRecorder: ${e.message}"
            false
        }

        if (!prepared) {
            runCatching { clipFile.delete() }
            return
        }

        mediaRecorder = recorder
        activeClipFile = clipFile
        activeClipIsSentry = isSentryEvent

        val targets = mutableListOf<Surface>()
        val recSurface = recorder.surface
        targets.add(recSurface)

        val attachMotionReader = (prefs.sentryEnabled || livePreviewClients > 0 || prefs.webServerEnabled || prefs.cloudSyncEnabled) && imageReader != null
        val readerSurface = if (attachMotionReader) imageReader?.surface else null
        if (readerSurface != null) {
            targets.add(readerSurface)
        }

        runCatching {
            val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(recSurface)
                if (readerSurface != null) addTarget(readerSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }

            device.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(requestBuilder.build(), null, handler)
                            recorder.start()
                            segmentCounter++
                            sessionModeIsRecording = true
                            _isRecording.value = true
                            _isSentryMonitoring.value = attachMotionReader
                            val kind = if (isSentryEvent) "SENTINELA gravando evento" else "Gravando seg #$segmentCounter"
                            _status.value = "$kind · Câm ${desc.id} (${width}×${height})"

                            handler.removeCallbacks(segmentRotateRunnable)
                            handler.removeCallbacks(sentryStopClipRunnable)
                            // Fallback timer in case vendor HAL doesn't fire MAX_DURATION_REACHED
                            val timerMs = maxDurationMs.toLong() + 1_500L
                            if (isSentryEvent) {
                                handler.postDelayed(sentryStopClipRunnable, timerMs)
                            } else {
                                handler.postDelayed(segmentRotateRunnable, timerMs)
                            }
                        }.onFailure { e ->
                            _status.value = "Erro ao iniciar gravação: ${e.message}"
                            finalizeMediaRecorder()
                            runCatching { clipFile.delete() }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        _status.value = "Falha ao configurar sessão Camera2 (câm ${desc.id})."
                        finalizeMediaRecorder()
                        runCatching { clipFile.delete() }
                    }
                },
                handler
            )
        }.onFailure { e ->
            _status.value = "Erro na sessão de vídeo: ${e.message}"
            finalizeMediaRecorder()
            runCatching { clipFile.delete() }
        }
    }

    @Suppress("DEPRECATION")
    private fun startSentryMonitorSession() {
        val device = cameraDevice ?: return
        val desc = activeCameraDesc ?: return
        val handler = cameraHandler ?: return
        val reader = imageReader ?: return

        closeSession()
        finalizeMediaRecorder()

        val readerSurface = reader.surface
        runCatching {
            val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(readerSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            device.createCaptureSession(
                listOf(readerSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(requestBuilder.build(), null, handler)
                            sessionModeIsRecording = false
                            _isRecording.value = false
                            _isSentryMonitoring.value = true
                            _status.value = "Sentinela vigiando · Câm ${desc.id} (${desc.analysisWidth}×${desc.analysisHeight})"
                        }.onFailure { e ->
                            _status.value = "Erro no Sentinela: ${e.message}"
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        _status.value = "Falha ao iniciar monitoramento Sentinela (câm ${desc.id})."
                    }
                },
                handler
            )
        }.onFailure { e ->
            _status.value = "Erro Sentinela Camera2: ${e.message}"
        }
    }

    private fun onSegmentFinished() {
        finishCurrentSegmentAndMaybeRestart(startNextLoop = prefs.dashcamEnabled)
    }

    @Synchronized
    private fun finishCurrentSegmentAndMaybeRestart(startNextLoop: Boolean) {
        cameraHandler?.removeCallbacks(segmentRotateRunnable)
        cameraHandler?.removeCallbacks(sentryStopClipRunnable)
        val finishedFile = activeClipFile
        closeSession()
        finalizeMediaRecorder()
        val pruned = manager.pruneOldClips()
        if (finishedFile != null && finishedFile.exists() && finishedFile.length() > 0L) {
            val pruneNote = if (pruned > 0) " ($pruned antigo(s) removido(s))" else ""
            _status.value = "Clipe salvo: ${finishedFile.name}$pruneNote"
        }
        when {
            startNextLoop && cameraDevice != null -> startRecordingSession(isSentryEvent = false)
            prefs.sentryEnabled && cameraDevice != null && !manager.shouldPauseForLowBattery(getCurrentSocPercent()) -> {
                startSentryMonitorSession()
            }
            else -> stopAll("Gravação encerrada")
        }
    }

    private fun handleMotionImage(image: Image) {
        val now = System.currentTimeMillis()
        cam2FrameCount++
        cam2FpsWindowFrames++
        if (cam2FpsWindowStartMs == 0L) cam2FpsWindowStartMs = now
        val elapsedFps = now - cam2FpsWindowStartMs
        if (elapsedFps >= 1_000L) {
            cam2CurrentFps = (cam2FpsWindowFrames * 1000f) / elapsedFps.toFloat()
            cam2FpsWindowFrames = 0
            cam2FpsWindowStartMs = now
        }

        val snapInterval = if (livePreviewClients > 0) 300L else 4_000L
        if ((livePreviewClients > 0 || prefs.webServerEnabled || prefs.cloudSyncEnabled) && now - lastSnapshotCaptureMs >= snapInterval) {
            lastSnapshotCaptureMs = now
            val jpeg = encodeYuvImageToJpeg(image, quality = 68)
            if (jpeg != null && jpeg.isNotEmpty()) {
                latestSnapshotJpeg = jpeg
                latestSnapshotTimestampMs = now
                latestSnapshotCameraId = activeCameraDesc?.id
                perCameraSnapshots[0] = jpeg to now
            }
        }
        if (!prefs.sentryEnabled && livePreviewClients == 0) return
        if (now - lastAnalysisMs < 600L) return
        lastAnalysisMs = now

        val soc = getCurrentSocPercent()
        val sentryPaused = prefs.sentryEnabled && !prefs.dashcamEnabled && manager.shouldPauseForLowBattery(soc)
        if (sentryPaused && livePreviewClients == 0) {
            val msg = "Sentinela pausado: bateria em $soc% (limite ${prefs.sentryMinBatteryPercent}%)."
            cameraHandler?.post { stopAll(msg) }
            onSentryAlert?.invoke(msg)
            return
        }

        val currSample = extractSubsampledLuma(image) ?: return
        val prev = prevLumaSample
        prevLumaSample = currSample
        if (prev == null) return

        val diff = MotionDetector.computeFrameDiffPercent(prev, currSample)
        _telemetry.value = CameraLiveTelemetry(
            isAvm = false,
            isStreaming = true,
            isPreviewOnly = livePreviewClients > 0 && !prefs.dashcamEnabled && !prefs.sentryEnabled,
            frameWidth = image.width,
            frameHeight = image.height,
            cameraCount = 1,
            fps = cam2CurrentFps,
            frameCount = cam2FrameCount,
            lastFrameTimestampMs = now,
            perCameraMotionPercent = listOf(diff, 0f, 0f, 0f),
            overallMotionPercent = diff,
            lastMotionTimestampMs = cam2LastMotionTs,
            lastMotionCameraLabel = activeCameraDesc?.facingLabel ?: "Câmera",
            lastMotionPercent = cam2LastMotionPct,
            lastAlertMessage = cam2LastAlert
        )
        if (!MotionDetector.isMotionTriggered(diff, prefs.sentryMotionThresholdPercent)) return

        // Cooldown of 25s for Sentry event triggers, 4s for live preview events
        val cooldownMs = if (prefs.sentryEnabled && !sentryPaused) 25_000L else 4_000L
        if (now - lastMotionEventMs < cooldownMs) return
        lastMotionEventMs = now

        val diffStr = "%.1f".format(java.util.Locale("pt", "BR"), diff)
        val camLabel = activeCameraDesc?.facingLabel ?: "Câm ${activeCameraDesc?.id ?: "0"}"
        val alertMsg = if (prefs.sentryEnabled && !sentryPaused) {
            "Sentinela: movimento detectado ($diffStr%)!"
        } else {
            "Movimento detectado ($diffStr%)"
        }
        cam2LastMotionTs = now
        cam2LastMotionPct = diff
        cam2LastAlert = alertMsg

        var clipName: String? = null
        if (prefs.sentryEnabled && !sentryPaused) {
            onSentryAlert?.invoke(alertMsg)
            if (sessionModeIsRecording) {
                if (!activeClipIsSentry) {
                    clipName = manager.latestLoopClip()?.let { manager.promoteClipToSentry(it, label = "motion") }?.name
                    _status.value = "$alertMsg Clipe anterior protegido."
                }
            } else {
                cameraHandler?.post {
                    if (cameraDevice != null && !sessionModeIsRecording && prefs.sentryEnabled) {
                        startRecordingSession(isSentryEvent = true)
                    }
                }
            }
        }
        appendMotionEvent(
            SentryMotionEvent(
                timestampMs = now,
                cameraIndex = 1,
                cameraLabel = camLabel,
                diffPercent = diff,
                message = alertMsg,
                clipName = clipName
            )
        )
    }

    private fun encodeYuvImageToJpeg(image: Image, quality: Int = 68): ByteArray? = runCatching {
        if (image.planes.size < 3) return@runCatching null
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = ySize / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var dstPos = 0
        for (row in 0 until height) {
            val rowOffset = row * yRowStride
            if (yPixelStride == 1 && rowOffset + width <= yBuf.limit()) {
                yBuf.position(rowOffset)
                yBuf.get(nv21, dstPos, width)
                dstPos += width
            } else {
                for (col in 0 until width) {
                    val srcPos = rowOffset + col * yPixelStride
                    nv21[dstPos++] = if (srcPos < yBuf.limit()) yBuf.get(srcPos) else 0
                }
            }
        }

        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uvHeight = height / 2
        val uvWidth = width / 2
        for (row in 0 until uvHeight) {
            for (col in 0 until uvWidth) {
                val vPos = row * vPlane.rowStride + col * vPlane.pixelStride
                val uPos = row * uPlane.rowStride + col * uPlane.pixelStride
                if (dstPos + 1 >= nv21.size) break
                nv21[dstPos++] = if (vPos < vBuf.limit()) vBuf.get(vPos) else 128.toByte()
                nv21[dstPos++] = if (uPos < uBuf.limit()) uBuf.get(uPos) else 128.toByte()
            }
        }

        val out = ByteArrayOutputStream()
        val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        yuv.compressToJpeg(Rect(0, 0, width, height), quality.coerceIn(20, 95), out)
        out.toByteArray()
    }.getOrNull()

    private fun extractSubsampledLuma(image: Image, strideStep: Int = 8): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = image.width
        val h = image.height
        val cols = (w + strideStep - 1) / strideStep
        val rows = (h + strideStep - 1) / strideStep
        val out = ByteArray(cols * rows)
        var idx = 0
        for (y in 0 until h step strideStep) {
            val rowOffset = y * rowStride
            for (x in 0 until w step strideStep) {
                val pos = rowOffset + x * pixelStride
                if (pos >= 0 && pos < buffer.limit() && idx < out.size) {
                    out[idx++] = buffer.get(pos)
                }
            }
        }
        return if (idx == out.size) out else out.copyOf(idx)
    }

    private fun closeSession() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
    }

    private fun finalizeMediaRecorder() {
        val rec = mediaRecorder ?: return
        mediaRecorder = null
        val file = activeClipFile
        activeClipFile = null
        activeClipIsSentry = false
        _isRecording.value = false
        runCatching { rec.stop() }.onFailure {
            // Empty/unfinalized MP4 can fail stop() if interrupted within <1s
            if (file != null && file.length() < 1024L) {
                runCatching { file.delete() }
            }
        }
        runCatching { rec.reset() }
        runCatching { rec.release() }
    }

    companion object {
        const val MAX_MOTION_EVENTS = 30
    }
}
