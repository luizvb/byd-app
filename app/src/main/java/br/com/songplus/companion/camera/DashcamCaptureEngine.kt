package br.com.songplus.companion.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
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
import br.com.songplus.companion.data.VehicleSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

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
    val lastAlertMessage: String = "",
    val isAudioRecording: Boolean = false,
    val audioStatusNote: String = ""
)

/**
 * Pure D → P driving-session state machine for automatic dashcam loop recording:
 *   - Shifting into `D` activates the driving recording session.
 *   - Shifting into `P` ends the driving recording session and finalizes the active clip.
 *   - Intermediate `R` / `N` shifts preserve the current driving session state (maneuvering
 *     mid-drive stays recording until `P`; reversing out of `P` stays idle until shifting into `D`).
 */
class DrivingLoopGate(initialGear: String = "P") {
    var currentGear: String = normalize(initialGear) ?: "P"
        private set

    var isDrivingSessionActive: Boolean = (currentGear == "D")
        private set

    /** Updates gear and returns true if [isDrivingSessionActive] changed. */
    fun onGear(rawGear: String?): Boolean {
        val g = normalize(rawGear) ?: return false
        currentGear = g
        val prev = isDrivingSessionActive
        when (g) {
            "D" -> isDrivingSessionActive = true
            "P" -> isDrivingSessionActive = false
        }
        return isDrivingSessionActive != prev
    }

    fun shouldRecord(dashcamLoopEnabled: Boolean): Boolean =
        dashcamLoopEnabled && isDrivingSessionActive

    companion object {
        fun normalize(raw: String?): String? {
            val g = raw?.trim()?.uppercase() ?: return null
            return if (g in setOf("P", "R", "N", "D")) g else null
        }
    }
}

/**
 * Driving-only Dashcam & low-latency live 360° camera engine for BYD DiLink 3.0.
 *
 * Modes:
 *   - **Automatic Driving Loop (D → P):** When [AppPrefs.dashcamEnabled] is ON, starts recording
 *     rotating MP4 segments into `filesDir/dashcam_clips/loop/` as soon as the car shifts into `D`,
 *     and finalizes/stops recording cleanly as soon as the car shifts into `P`.
 *   - **Live 360° Preview (zero-JPEG GPU path):** Streams raw NV21 frames directly to an attached
 *     [AvmRecordingPipeline.RawFrameListener] (OpenGL ES 2.0) in ANY gear (P, R, N, D) at native
 *     camera FPS without software JPEG compression/decoding.
 *   - Parked Sentry mode has been retired so the car only records while driving.
 */
class DashcamCaptureEngine(
    private val context: Context,
    private val prefs: AppPrefs,
    private val manager: DashcamSentryManager,
    private val getCurrentSocPercent: () -> Int = { 100 },
    private val getCurrentGear: () -> String = { "P" },
    private val getTelemetrySnapshot: () -> VehicleSnapshot? = { null },
    private val onSentryAlert: ((String) -> Unit)? = null
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val drivingGate = DrivingLoopGate(getCurrentGear())

    @Volatile
    private var telemetrySnapshotProvider: (() -> VehicleSnapshot?)? = getTelemetrySnapshot

    private val _status = MutableStateFlow(
        if (prefs.dashcamEnabled) "Loop armado · inicia ao colocar em D" else "Câmera parada"
    )
    val status: StateFlow<String> = _status.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _isAudioRecording = MutableStateFlow(false)
    val isAudioRecording: StateFlow<Boolean> = _isAudioRecording.asStateFlow()

    private val _audioStatusNote = MutableStateFlow<String?>(null)
    val audioStatusNote: StateFlow<String?> = _audioStatusNote.asStateFlow()

    @Deprecated("Parked Sentry mode retired in commit 625b738; always false for sync payload compatibility.")
    private val _isSentryMonitoring = MutableStateFlow(false)
    val isSentryMonitoring: StateFlow<Boolean> = _isSentryMonitoring.asStateFlow()

    private val _isLivePreviewActive = MutableStateFlow(false)
    val isLivePreviewActive: StateFlow<Boolean> = _isLivePreviewActive.asStateFlow()

    private val _telemetry = MutableStateFlow(CameraLiveTelemetry())
    val telemetry: StateFlow<CameraLiveTelemetry> = _telemetry.asStateFlow()

    val isDrivingSessionActive: Boolean get() = drivingGate.isDrivingSessionActive
    val currentGear: String get() = drivingGate.currentGear

    @Volatile
    private var rawFrameListener: AvmRecordingPipeline.RawFrameListener? = null

    private var livePreviewClients: Int = 0
    private var cam2FpsWindowStartMs: Long = 0L
    private var cam2FpsWindowFrames: Int = 0
    private var cam2CurrentFps: Float = 0f
    private var cam2FrameCount: Long = 0L
    private var cam2LastTelemetryMs: Long = 0L
    private var cam2Nv21Scratch: ByteArray? = null

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null
    private var activeClipFile: File? = null
    private var activeTempClipFile: File? = null
    private var activeClipIsProtected: Boolean = false
    private var activeCameraDesc: CameraDescriptor? = null
    private var sessionModeIsRecording: Boolean = false
    private var segmentCounter: Int = 0

    private var lastSnapshotCaptureMs: Long = 0L
    private val isBusy = AtomicBoolean(false)

    // --- BYD AVM (360°) pipeline: the only way to reach the 4 surround cameras on DiLink 3/4 ---
    private var avmPipeline: AvmRecordingPipeline? = null
    private val avmCallbacks = object : AvmRecordingPipeline.Callbacks {
        override fun onStatus(message: String) { _status.value = message }
        override fun onRecording(recording: Boolean) { _isRecording.value = recording }
        override fun onSnapshot(jpeg: ByteArray, timestampMs: Long, cameraId: String) {
            latestSnapshotJpeg = jpeg
            latestSnapshotTimestampMs = timestampMs
            latestSnapshotCameraId = cameraId
            latestSnapshotSeq++
        }
        override fun onTelemetry(telemetry: CameraLiveTelemetry) {
            _telemetry.value = telemetry
        }
        override fun onAudioState(active: Boolean, note: String?) {
            _isAudioRecording.value = active
            _audioStatusNote.value = note
        }
    }

    /** Attaches or clears the vehicle telemetry snapshot supplier used for burned-in overlays. */
    fun setTelemetrySnapshotProvider(provider: (() -> VehicleSnapshot?)?) {
        telemetrySnapshotProvider = provider ?: getTelemetrySnapshot
    }

    /** Attaches or detaches the direct zero-JPEG GPU live preview consumer. */
    fun setRawFrameListener(listener: AvmRecordingPipeline.RawFrameListener?) {
        rawFrameListener = listener
        avmPipeline?.setRawFrameListener(listener)
    }

    /** Temporarily pauses dashcam microphone capture so Gemini Live can hold AudioRecord exclusively. */
    fun pauseMicForVoice() {
        avmPipeline?.pauseMicForVoice()
    }

    /** Resumes dashcam microphone capture after a Gemini Live / voice session finishes. */
    fun resumeMicAfterVoice() {
        avmPipeline?.resumeMicAfterVoice()
    }

    /** Emergency shutdown flush hook (`ACTION_SHUTDOWN`): finalizes active segment quickly and recovers fMP4 `.tmp` files. */
    fun finalizeAndFlushQuickly() {
        val pipeline = avmPipeline
        if (pipeline != null && pipeline.isStarted) {
            pipeline.finalizeAndFlushQuickly()
        } else {
            manager.finalizeAndFlushQuickly(
                excludePaths = activeTempClipFile?.absolutePath?.let { setOf(it) }.orEmpty()
            )
        }
    }

    /**
     * Reference-counted live preview toggle used by the Cameras screen.
     * Works in ANY gear (P, R, N, D) — never blocked on Park.
     * When not actively recording in Drive, leaving the tab stops preview-only capture.
     */
    @Synchronized
    fun setLivePreviewActive(active: Boolean): Pair<Boolean, String> {
        livePreviewClients = if (active) (livePreviewClients + 1) else (livePreviewClients - 1).coerceAtLeast(0)
        _isLivePreviewActive.value = livePreviewClients > 0
        return syncFromPrefs()
    }

    /**
     * Called whenever vehicle gear changes (`P`, `R`, `N`, `D`).
     * Automatically starts loop recording on `D` and finalizes/stops it cleanly on `P`.
     */
    @Synchronized
    fun onGearChanged(rawGear: String?): Pair<Boolean, String> {
        val changed = drivingGate.onGear(rawGear)
        if (!changed) return true to _status.value
        if (!drivingGate.isDrivingSessionActive) {
            segmentCounter = 0
        }
        val stopNote = if (!drivingGate.isDrivingSessionActive && prefs.dashcamEnabled) {
            "Gravação encerrada (marcha P) · armada para D"
        } else {
            null
        }
        return syncFromPrefs(stopNote = stopNote)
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

    @Volatile
    private var latestSnapshotSeq: Long = 0L

    /**
     * Returns the latest cached JPEG frame for Web Dashboard / Cloud Sync:
     * (jpegBytes, timestampMs, cameraId), or null if none captured yet.
     */
    fun getLatestSnapshot(): Triple<ByteArray, Long, String?>? {
        val bytes = avmPipeline?.latestJpegBytes ?: latestSnapshotJpeg ?: return null
        val ts = avmPipeline?.latestJpegTimestampMs?.takeIf { it > 0L } ?: latestSnapshotTimestampMs
        return if (bytes.isNotEmpty()) Triple(bytes, ts, latestSnapshotCameraId) else null
    }

    /** Returns `(monotonicSeq, jpegBytes)` for `/api/cameras/mjpeg` consumers. */
    fun getLatestJpegWithSeq(): Pair<Long, ByteArray>? {
        avmPipeline?.getLatestJpegWithSeq()?.let { return it }
        val bytes = latestSnapshotJpeg ?: return null
        val seq = latestSnapshotSeq
        return if (bytes.isNotEmpty() && seq > 0L) seq to bytes else null
    }

    private val protectedStopClipRunnable = Runnable {
        finishCurrentSegmentAndMaybeRestart(startNextLoop = drivingGate.shouldRecord(prefs.dashcamEnabled))
    }

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Applies changes to [AppPrefs.dashcamRecordAudio] immediately by rotating an active unlocked segment
     * and updating audio status feedback if microphone permission is still pending.
     */
    @Synchronized
    fun onAudioPreferenceChanged() {
        val wantAudio = prefs.dashcamRecordAudio
        if (wantAudio && !hasAudioPermission()) {
            _isAudioRecording.value = false
            _audioStatusNote.value = "Microfone sem permissão · gravando sem áudio"
        } else if (!wantAudio) {
            _isAudioRecording.value = false
            _audioStatusNote.value = null
        }
        avmPipeline?.takeIf { it.isStarted }?.let { pipeline ->
            pipeline.rotateForAudioChange()
            return
        }
        val h = cameraHandler
        if (cameraDevice != null && sessionModeIsRecording && !activeClipIsProtected && h != null) {
            h.post {
                synchronized(this@DashcamCaptureEngine) {
                    if (cameraDevice != null && sessionModeIsRecording && !activeClipIsProtected) {
                        startRecordingSession(isProtectedEvent = false)
                    }
                }
            }
        }
    }

    /**
     * Reconciles live camera hardware state with [AppPrefs.dashcamEnabled], driving gear (D → P),
     * live preview state, and permissions. Parked Sentry mode is always disabled.
     */
    @Synchronized
    fun syncFromPrefs(stopNote: String? = null): Pair<Boolean, String> {
        if (prefs.sentryEnabled) {
            prefs.sentryEnabled = false
        }
        _isSentryMonitoring.value = false
        drivingGate.onGear(getCurrentGear())

        val loopArmed = prefs.dashcamEnabled
        val wantRecord = drivingGate.shouldRecord(loopArmed)
        val wantPreview = livePreviewClients > 0

        if (!wantRecord && !wantPreview) {
            val idleStatus = stopNote ?: if (loopArmed) {
                "Loop armado · inicia ao colocar em D"
            } else {
                "Dashcam desligada"
            }
            stopAll(idleStatus)
            return true to idleStatus
        }

        if (!hasCameraPermission()) {
            stopAll("Permissão de Câmera pendente")
            return false to "Conceda a permissão de Câmera para ativar a visualização/gravação."
        }

        if (shouldUseAvm()) {
            val pipeline = avmPipeline ?: AvmRecordingPipeline(
                prefs = prefs,
                manager = manager,
                callbacks = avmCallbacks,
                hasAudioPermission = { hasAudioPermission() },
                telemetryProvider = {
                    RecordingOverlayRenderer.fromVehicleSnapshot(
                        snapshot = telemetrySnapshotProvider?.invoke(),
                        fallbackSocPercent = getCurrentSocPercent()
                    )
                }
            ).also {
                it.setRawFrameListener(rawFrameListener)
                avmPipeline = it
            }
            pipeline.setRawFrameListener(rawFrameListener)
            closeCamera2Only()
            if (pipeline.isStarted) {
                pipeline.updateModes(recordLoop = wantRecord, livePreview = wantPreview, stopNote = stopNote)
            } else {
                pipeline.start(recordLoop = wantRecord, livePreview = wantPreview)
            }
            return true to _status.value
        } else {
            avmPipeline?.stop("Câmera parada")
        }

        manager.cleanupStaleTempFiles(
            excludePaths = activeTempClipFile?.absolutePath?.let { setOf(it) }.orEmpty()
        )

        val descriptors = manager.describeCameras()
        val chosen = manager.resolvePreferredCamera(descriptors)
        if (chosen == null || cameraManager == null) {
            val msg = "Nenhuma câmera Camera2 exposta nesta central. ${AvmCameraBackend.probeSummary()}"
            stopAll(msg)
            return false to msg
        }

        // If camera already open with same ID, reconfigure session only if recording state changed
        if (cameraDevice != null && activeCameraDesc?.id == chosen.id) {
            if (wantRecord && !sessionModeIsRecording) {
                startRecordingSession(isProtectedEvent = false)
            } else if (!wantRecord && wantPreview && sessionModeIsRecording && !activeClipIsProtected) {
                startPreviewOnlySession(stopNote)
            }
            return true to _status.value
        }

        stopAll("Abrindo câmera ${chosen.id}...")
        activeCameraDesc = chosen
        ensureThread()
        openCamera(chosen, wantRecord, wantPreview)
        return true to _status.value
    }

    /**
     * Safely stops any in-progress recording, deletes all loop and protected videos,
     * and resumes preview/recording if still driving in D or viewing live cameras.
     */
    @Synchronized
    fun deleteAllClipsSafely(): Pair<Int, Long> {
        val wasRecording = _isRecording.value
        if (wasRecording) {
            stopAll("Apagando vídeos…")
        }
        val result = manager.deleteAllClips()
        if (wasRecording || livePreviewClients > 0 || prefs.dashcamEnabled) {
            syncFromPrefs()
        } else {
            _status.value = "Todos os vídeos removidos"
        }
        return result
    }

    /**
     * Non-blocking wrapper for UI callers (avoids main-thread waits while finishing active segment).
     */
    fun recordManualSentryClipAsync(onDone: (Boolean, String) -> Unit) {
        val avm = avmPipeline?.takeIf { it.isStarted }
        if (avm != null) {
            avm.startManualProtectedRecordingAsync { ok, msg ->
                if (ok) {
                    _status.value = msg
                    onSentryAlert?.invoke(msg)
                }
                onDone(ok, msg)
            }
            return
        }
        Thread({
            val (ok, msg) = recordManualSentryClip()
            onDone(ok, msg)
        }, "DashcamProtectAsync").start()
    }

    /**
     * Protects the active/latest driving clip or records an immediate protected clip from live stream.
     */
    @Synchronized
    fun recordManualSentryClip(): Pair<Boolean, String> {
        avmPipeline?.takeIf { it.isStarted }?.let { p ->
            val res = p.startManualProtectedRecording()
            if (res.first) {
                _status.value = res.second
                onSentryAlert?.invoke(res.second)
            }
            return res
        }
        if (_isRecording.value && !activeClipIsProtected) {
            val saved = saveManualEventClip()
            return if (saved != null) true to "Clipe protegido: ${saved.name}" else false to "Falha ao proteger clipe."
        }
        if (cameraDevice != null && !sessionModeIsRecording) {
            startRecordingSession(isProtectedEvent = true)
            return true to "Gravando clipe protegido (${prefs.protectedClipSeconds}s)"
        }
        val promoted = saveManualEventClip()
        return if (promoted != null) {
            true to "Clipe protegido: ${promoted.name}"
        } else {
            false to "Nenhum clipe ou câmera ativa para proteger."
        }
    }

    /**
     * Protects the latest recorded loop clip (or rotates active segment first) against loop overwrite.
     */
    @Synchronized
    fun saveManualEventClip(): File? {
        avmPipeline?.takeIf { it.isStarted }?.let { p ->
            val saved = p.saveManualEvent()
            if (saved != null) {
                _status.value = "Clipe protegido: ${saved.name}"
                onSentryAlert?.invoke("Clipe protegido: ${saved.name}")
            }
            return saved
        }
        if (_isRecording.value && !activeClipIsProtected) {
            val current = activeClipFile
            finalizeMediaRecorder()
            val saved = current?.takeIf { it.isFile && manager.isValidPlayableMp4(it) }?.let {
                manager.promoteClipToSentry(it, label = "manual")
            }
            if (drivingGate.shouldRecord(prefs.dashcamEnabled) && cameraDevice != null) {
                startRecordingSession(isProtectedEvent = false)
            }
            if (saved != null) {
                _status.value = "Clipe protegido: ${saved.name}"
                onSentryAlert?.invoke("Clipe protegido: ${saved.name}")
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
        cameraHandler?.removeCallbacks(protectedStopClipRunnable)
        closeSession()
        finalizeMediaRecorder()
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        activeCameraDesc = null
        sessionModeIsRecording = false
        segmentCounter = 0
        _isRecording.value = false
        _isAudioRecording.value = false
        _audioStatusNote.value = null
        _isSentryMonitoring.value = false
        _telemetry.value = CameraLiveTelemetry()
        _status.value = reason
        stopThread()
    }

    /** Closes only the Camera2 objects (used when handing over to the AVM pipeline). */
    @Synchronized
    private fun closeCamera2Only() {
        if (cameraDevice == null && captureSession == null && mediaRecorder == null) return
        cameraHandler?.removeCallbacks(protectedStopClipRunnable)
        closeSession()
        finalizeMediaRecorder()
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        activeCameraDesc = null
        sessionModeIsRecording = false
        segmentCounter = 0
        stopThread()
    }

    fun release() {
        setRawFrameListener(null)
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
    private fun openCamera(desc: CameraDescriptor, wantRecord: Boolean, wantPreview: Boolean) {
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
                            wantRecord -> startRecordingSession(isProtectedEvent = false)
                            wantPreview -> startPreviewOnlySession(null)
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
        val w = desc.bestVideoWidth.coerceIn(320, 1280)
        val h = desc.bestVideoHeight.coerceIn(240, 720)
        val reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 2)
        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                handleCamera2PreviewImage(img)
            } finally {
                runCatching { img.close() }
            }
        }, cameraHandler)
        imageReader = reader
    }

    @Suppress("DEPRECATION")
    private fun startRecordingSession(isProtectedEvent: Boolean) {
        val device = cameraDevice ?: return
        val desc = activeCameraDesc ?: return
        val handler = cameraHandler ?: return

        closeSession()
        finalizeMediaRecorder()

        val clipFile = manager.allocateClipFile(
            isSentry = isProtectedEvent,
            label = if (isProtectedEvent) "saved_c${desc.id}" else "c${desc.id}"
        )
        val tmpFile = Mp4Validator.tempFileFor(clipFile)
        val wantAudio = prefs.dashcamRecordAudio
        val audioPermitted = hasAudioPermission()
        var recordAudio = wantAudio && audioPermitted
        val width = desc.bestVideoWidth.coerceAtLeast(320) and 1.inv()
        val height = desc.bestVideoHeight.coerceAtLeast(240) and 1.inv()
        val bitrate = if (width >= 1280) 4_000_000 else 1_800_000
        val maxFileBytes = AvmRecordingPipeline.computeEffectiveMaxFileBytes(
            maxStorageMb = prefs.dashcamMaxStorageMb,
            freeDiskBytes = runCatching { clipFile.parentFile?.takeIf { it.exists() }?.usableSpace }.getOrNull()
        )
        val protectedMaxDurationMs = prefs.protectedClipSeconds * 1000

        if (wantAudio && !audioPermitted) {
            _audioStatusNote.value = "Microfone sem permissão · gravando sem áudio"
        }

        fun buildAndPrepare(withAudio: Boolean): MediaRecorder? {
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                MediaRecorder()
            }
            return runCatching {
                runCatching { tmpFile.delete() }
                if (withAudio) {
                    rec.setAudioSource(MediaRecorder.AudioSource.MIC)
                }
                rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                rec.setOutputFile(tmpFile.absolutePath)
                rec.setVideoEncodingBitRate(bitrate)
                rec.setVideoFrameRate(30)
                rec.setVideoSize(width, height)
                rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                if (withAudio) {
                    rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    rec.setAudioEncodingBitRate(96_000)
                    rec.setAudioSamplingRate(44_100)
                }
                rec.setMaxFileSize(maxFileBytes)
                if (isProtectedEvent) {
                    rec.setMaxDuration(protectedMaxDurationMs)
                }
                rec.setOnInfoListener { mr, what, _ ->
                    when (what) {
                        MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED -> {
                            if (isProtectedEvent) {
                                handler.post {
                                    if (mediaRecorder === mr) {
                                        protectedStopClipRunnable.run()
                                    }
                                }
                            }
                        }
                        MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED -> {
                            handler.post {
                                if (mediaRecorder === mr) {
                                    if (isProtectedEvent) {
                                        protectedStopClipRunnable.run()
                                    } else {
                                        _status.value = "Limite máximo do arquivo atingido — continuando gravação…"
                                        onSegmentFinished()
                                    }
                                }
                            }
                        }
                    }
                }
                rec.setOnErrorListener { _, what, extra ->
                    handler.post {
                        _status.value = "Erro MediaRecorder ($what/$extra) – reiniciando"
                        finishCurrentSegmentAndMaybeRestart(startNextLoop = drivingGate.shouldRecord(prefs.dashcamEnabled))
                    }
                }
                rec.prepare()
                rec
            }.getOrElse { e ->
                runCatching { rec.reset() }
                runCatching { rec.release() }
                if (!withAudio) {
                    _status.value = "Erro ao preparar MediaRecorder: ${e.message}"
                }
                null
            }
        }

        var recorder = buildAndPrepare(recordAudio)
        if (recorder == null && recordAudio) {
            recordAudio = false
            _isAudioRecording.value = false
            _audioStatusNote.value = "Microfone indisponível · gravando sem áudio"
            recorder = buildAndPrepare(false)
        }
        if (recorder == null) {
            runCatching { tmpFile.delete() }
            return
        }

        mediaRecorder = recorder
        activeClipFile = clipFile
        activeTempClipFile = tmpFile
        activeClipIsProtected = isProtectedEvent
        val activeAudioFlag = recordAudio

        val targets = mutableListOf<Surface>()
        val recSurface = recorder.surface
        targets.add(recSurface)

        val attachReader = (livePreviewClients > 0 || prefs.webServerEnabled || prefs.cloudSyncEnabled) && imageReader != null
        val readerSurface = if (attachReader) imageReader?.surface else null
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
                            if (!isProtectedEvent) {
                                segmentCounter++
                            }
                            sessionModeIsRecording = true
                            _isRecording.value = true
                            _isAudioRecording.value = activeAudioFlag
                            if (activeAudioFlag) {
                                _audioStatusNote.value = "Áudio ativo (AAC)"
                            }
                            val kind = when {
                                isProtectedEvent -> "Gravando clipe protegido"
                                segmentCounter <= 1 -> "Gravando viagem completa (D → P)"
                                else -> "Gravando viagem contínua · parte #$segmentCounter"
                            }
                            val audioTag = if (activeAudioFlag) " · áudio AAC" else ""
                            _status.value = "$kind · Câm ${desc.id} (${width}×${height})$audioTag"

                            handler.removeCallbacks(protectedStopClipRunnable)
                            if (isProtectedEvent) {
                                val timerMs = protectedMaxDurationMs.toLong() + 1_500L
                                handler.postDelayed(protectedStopClipRunnable, timerMs)
                            }
                        }.onFailure { e ->
                            _status.value = "Erro ao iniciar gravação: ${e.message}"
                            finalizeMediaRecorder()
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        _status.value = "Falha ao configurar sessão Camera2 (câm ${desc.id})."
                        finalizeMediaRecorder()
                    }
                },
                handler
            )
        }.onFailure { e ->
            _status.value = "Erro na sessão de vídeo: ${e.message}"
            finalizeMediaRecorder()
        }
    }

    @Suppress("DEPRECATION")
    private fun startPreviewOnlySession(note: String?) {
        val device = cameraDevice ?: return
        val desc = activeCameraDesc ?: return
        val handler = cameraHandler ?: return
        val reader = imageReader ?: return

        closeSession()
        finalizeMediaRecorder()
        segmentCounter = 0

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
                            _status.value = note ?: if (prefs.dashcamEnabled) {
                                "Ao vivo · gravação em loop inicia em D"
                            } else {
                                "Câm ${desc.id} ao vivo"
                            }
                        }.onFailure { e ->
                            _status.value = "Erro na visualização ao vivo: ${e.message}"
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        _status.value = "Falha ao iniciar visualização (câm ${desc.id})."
                    }
                },
                handler
            )
        }.onFailure { e ->
            _status.value = "Erro Camera2 ao vivo: ${e.message}"
        }
    }

    private fun onSegmentFinished() {
        finishCurrentSegmentAndMaybeRestart(startNextLoop = drivingGate.shouldRecord(prefs.dashcamEnabled))
    }

    @Synchronized
    private fun finishCurrentSegmentAndMaybeRestart(startNextLoop: Boolean) {
        cameraHandler?.removeCallbacks(protectedStopClipRunnable)
        val finishedFile = activeClipFile
        closeSession()
        finalizeMediaRecorder()
        val pruned = manager.pruneOldClips(
            excludePaths = finishedFile?.absolutePath?.let { setOf(it) }.orEmpty()
        )
        if (finishedFile != null && finishedFile.isFile && manager.isValidPlayableMp4(finishedFile)) {
            val pruneNote = if (pruned > 0) " ($pruned antigo(s) removido(s))" else ""
            _status.value = "Clipe salvo: ${finishedFile.name}$pruneNote"
        }
        if (!startNextLoop) {
            segmentCounter = 0
        }
        when {
            startNextLoop && cameraDevice != null -> startRecordingSession(isProtectedEvent = false)
            livePreviewClients > 0 && cameraDevice != null -> startPreviewOnlySession(null)
            else -> stopAll(
                if (prefs.dashcamEnabled) "Loop armado · inicia ao colocar em D" else "Gravação encerrada"
            )
        }
    }

    private fun handleCamera2PreviewImage(image: Image) {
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

        val listener = rawFrameListener
        val needRemoteSnap = (prefs.webServerEnabled || prefs.cloudSyncEnabled) &&
            (now - lastSnapshotCaptureMs >= REMOTE_SNAPSHOT_INTERVAL_MS)

        if (listener != null || needRemoteSnap) {
            val nv21 = yuvImageToNv21(image)
            if (nv21 != null) {
                listener?.onRawNv21Frame(nv21, nv21.size, image.width, image.height, 1, now)
                if (needRemoteSnap) {
                    lastSnapshotCaptureMs = now
                    val jpeg = runCatching {
                        val out = ByteArrayOutputStream()
                        YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
                            .compressToJpeg(Rect(0, 0, image.width, image.height), 65, out)
                        out.toByteArray()
                    }.getOrNull()
                    if (jpeg != null && jpeg.isNotEmpty()) {
                        latestSnapshotJpeg = jpeg
                        latestSnapshotTimestampMs = now
                        latestSnapshotCameraId = activeCameraDesc?.id
                        latestSnapshotSeq++
                    }
                }
            }
        }

        if (now - cam2LastTelemetryMs >= 500L) {
            cam2LastTelemetryMs = now
            _telemetry.value = CameraLiveTelemetry(
                isAvm = false,
                isStreaming = true,
                isPreviewOnly = livePreviewClients > 0 && !_isRecording.value,
                frameWidth = image.width,
                frameHeight = image.height,
                cameraCount = 1,
                fps = cam2CurrentFps,
                frameCount = cam2FrameCount,
                lastFrameTimestampMs = now,
                isAudioRecording = _isAudioRecording.value,
                audioStatusNote = _audioStatusNote.value.orEmpty()
            )
        }
    }

    private fun yuvImageToNv21(image: Image): ByteArray? = runCatching {
        if (image.planes.size < 3) return@runCatching null
        val width = image.width
        val height = image.height
        val ySize = width * height
        val needed = ySize + ySize / 2
        val nv21 = cam2Nv21Scratch?.takeIf { it.size >= needed } ?: ByteArray(needed).also { cam2Nv21Scratch = it }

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
        nv21
    }.getOrNull()

    private fun closeSession() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
    }

    private fun finalizeMediaRecorder() {
        val rec = mediaRecorder ?: return
        mediaRecorder = null
        val file = activeClipFile
        val tmpFile = activeTempClipFile
        activeClipFile = null
        activeTempClipFile = null
        activeClipIsProtected = false
        sessionModeIsRecording = false
        _isRecording.value = false
        _isAudioRecording.value = false
        _audioStatusNote.value = null
        val stopOk = runCatching {
            rec.stop()
            true
        }.getOrDefault(false)
        runCatching { rec.reset() }
        runCatching { rec.release() }
        if (tmpFile != null && file != null) {
            if (stopOk) {
                Mp4Validator.commitTempFile(tmpFile, file)
            } else {
                runCatching { tmpFile.delete() }
            }
        } else if (!stopOk && file != null && !Mp4Validator.isPlayableMp4(file)) {
            runCatching { file.delete() }
        }
    }

    companion object {
        private const val REMOTE_SNAPSHOT_INTERVAL_MS = 1_000L
    }
}
