package br.com.songplus.companion.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import br.com.songplus.companion.R
import br.com.songplus.companion.camera.AvmCameraBackend
import br.com.songplus.companion.camera.AvmFrameCropper
import br.com.songplus.companion.camera.AvmLivePreviewView
import br.com.songplus.companion.camera.AvmRecordingPipeline
import br.com.songplus.companion.camera.CameraLiveTelemetry
import br.com.songplus.companion.camera.ClipItem
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.camera.Mp4Validator
import br.com.songplus.companion.camera.RecordingOverlayRenderer
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.databinding.ActivitySentryBinding
import br.com.songplus.companion.launcher.OfficialHomeManager
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.CompanionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Dedicated top-level **Câmeras & Dashcam** HMI screen for full-bleed OpenGL ES 2.0 4-camera
 * live viewing, automatic D → P continuous full-trip recording with optional mic audio, and
 * maximized MP4 playback with collapsible slide-over controls.
 *
 * Intentionally **never** gated on Park (P): live cameras work in P, R, N, and D.
 */
class SentryActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySentryBinding
    private lateinit var prefs: AppPrefs
    private lateinit var profileRepo: DriverProfileRepository
    private lateinit var uiPrefs: android.content.SharedPreferences
    private lateinit var localDashcamManager: DashcamSentryManager
    private lateinit var audioManager: AudioManager

    private var companionService: CompanionService? = null
    private var bound = false
    private val localStateStore = VehicleStateStore()

    private var activeTheme: CockpitTheme = CockpitTheme.OCEAN_SPATIAL
    private var scaleMode: AvmLivePreviewView.ScaleMode = AvmLivePreviewView.ScaleMode.FIT_CENTER
    private var showingRecordings = false
    private var chromeVisible = true
    private var activeDrawer: DrawerKind = DrawerKind.NONE
    private var focusedCameraIndex = 0 // 0 = 2x2 grid, 1..4 = single camera focus
    private var previewUserPaused = false
    private var previewHeldByActivity = false
    private var hasLiveVideo = false
    private var clipFilter = 0 // 0 = All, 1 = Protected, 2 = Loop
    private var selectedClip: ClipItem? = null
    private var syncingSwitches = false
    private var cachedClipsCount = 0
    private var cachedClips: List<ClipItem> = emptyList()
    private var refreshClipsJob: Job? = null

    // Audio / mic live state
    private var engineAudioActive = false
    private var engineAudioNote: String? = null

    // MediaPlayer + TextureView state
    private var mediaPlayer: MediaPlayer? = null
    private var playerSurface: Surface? = null
    private var playerGen = 0
    private var playerPrepared = false
    private var playerIsPlaying = false
    private var playerMuted = false
    private var playerDucked = false
    private var clipHasAudioTrack = false
    private var isSeekingPlayer = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var pendingPlayClip: ClipItem? = null
    private var pendingForcePlay = false
    private var lastClipHadValidationFailure = false
    private var audioFocusRequest: AudioFocusRequest? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ptBr = Locale("pt", "BR")
    private val dateTimeFmt = SimpleDateFormat("dd/MM HH:mm", ptBr)

    private var vehicleStateJob: Job? = null
    private var cameraStatusJob: Job? = null
    private var cameraTelemetryJob: Job? = null
    private var recordingFlagJob: Job? = null
    private var audioRecordingJob: Job? = null
    private var audioNoteJob: Job? = null

    private enum class DrawerKind { NONE, SETTINGS, RECORDINGS }

    private val rawFrameListener = AvmRecordingPipeline.RawFrameListener { data, size, stripW, height, camCount, _ ->
        binding.avmLivePreview.submitNv21Frame(data, size, stripW, height, camCount)
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            binding.cameraPermissionBanner.visibility = View.GONE
            attachLivePreviewIfAllowed()
            AppToast.show(this, "Permissão de câmera concedida.")
        } else {
            showPermissionBanner("Permissão de câmera negada. Toque para permitir.")
            AppToast.show(this, "Permissão de câmera necessária para ver as câmeras.")
        }
    }

    private val dashcamMicPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            prefs.dashcamRecordAudio = true
            companionService?.dashcamEngine?.onAudioPreferenceChanged()
            updateMicUi()
            renderLiveTelemetryHud()
            AppToast.show(this, getString(R.string.sentry_mic_perm_granted))
        } else {
            prefs.dashcamRecordAudio = false
            companionService?.dashcamEngine?.onAudioPreferenceChanged()
            updateMicUi()
            renderLiveTelemetryHud()
            val permanentlyDenied = !ActivityCompat.shouldShowRequestPermissionRationale(
                this,
                Manifest.permission.RECORD_AUDIO
            )
            AppToast.show(
                this,
                if (permanentlyDenied) getString(R.string.sentry_mic_perm_denied_settings)
                else getString(R.string.sentry_mic_perm_denied)
            )
        }
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        val mp = mediaPlayer ?: return@OnAudioFocusChangeListener
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (playerPrepared && runCatching { mp.isPlaying }.getOrDefault(false)) {
                    runCatching { mp.pause() }
                    playerIsPlaying = false
                    updatePlayPauseButton()
                    cancelAutoHideChrome()
                    setChromeVisible(true)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                playerDucked = true
                applyPlayerVolume()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                playerDucked = false
                applyPlayerVolume()
            }
        }
    }

    private val playerProgressRunnable = object : Runnable {
        override fun run() {
            if (!showingRecordings || !playerPrepared || isFinishing || isDestroyed) return
            val mp = mediaPlayer ?: return
            if (!isSeekingPlayer) {
                val dur = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(0)
                val pos = runCatching { mp.currentPosition }.getOrDefault(0).coerceIn(0, dur.coerceAtLeast(1))
                if (dur > 0) {
                    binding.sbPlayerProgress.max = dur
                    binding.sbPlayerProgress.progress = pos
                    binding.tvPlayerCurrentTime.text = formatDurationMs(pos)
                    binding.tvPlayerTotalTime.text = formatDurationMs(dur)
                }
                playerIsPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
                updatePlayPauseButton()
            }
            if (playerIsPlaying) {
                mainHandler.postDelayed(this, PLAYER_PROGRESS_INTERVAL_MS)
            }
        }
    }

    private val autoHideChromeRunnable = Runnable {
        if (showingRecordings && playerIsPlaying && activeDrawer == DrawerKind.NONE && !isSeekingPlayer && !isFinishing && !isDestroyed) {
            setChromeVisible(false)
        }
    }

    private val telemetryHudRunnable = object : Runnable {
        override fun run() {
            if (showingRecordings || isFinishing || isDestroyed) return
            renderLiveTelemetryHud()
            mainHandler.postDelayed(this, TELEMETRY_HUD_INTERVAL_MS)
        }
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            playerSurface?.release()
            playerSurface = Surface(surface)
            val mp = mediaPlayer
            if (mp != null) {
                runCatching { mp.setSurface(playerSurface) }
                applyPlayerScaleTransform()
            }
            val pending = pendingPlayClip
            if (pending != null && showingRecordings) {
                val force = pendingForcePlay
                pendingPlayClip = null
                pendingForcePlay = false
                startMediaPlayer(pending, forcePlay = force)
            }
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            applyPlayerScaleTransform()
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            releaseMediaPlayer()
            playerSurface?.release()
            playerSurface = null
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? CompanionService.LocalBinder ?: return
            val svc = binder.getService()
            companionService = svc
            bound = true
            svc.onActivityForeground()
            observeServiceFlows(svc)
            val snap = activeStateStore().current
            renderVehicleBadges(snap)
            renderShellChrome(snap)
            refreshStorageAndClips()
            updateMicUi()
            renderLiveTelemetryHud()
            if (!showingRecordings) {
                attachLivePreviewIfAllowed()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            releaseLivePreviewIfHeld()
            cancelServiceJobs()
            engineAudioActive = false
            engineAudioNote = null
            companionService = null
            bound = false
            updateMicUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySentryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        profileRepo = DriverProfileRepository(this)
        uiPrefs = getSharedPreferences(SENTRY_UI_PREFS, Context.MODE_PRIVATE)
        localDashcamManager = DashcamSentryManager(this, prefs)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        activeTheme = prefs.activeCockpitTheme
        scaleMode = AvmLivePreviewView.ScaleMode.fromPref(uiPrefs.getString(KEY_SCALE_MODE, null))

        showingRecordings = wantsRecordings(intent)
        val isBack = intent?.getBooleanExtra(HmiNavigator.EXTRA_IS_BACK_NAVIGATION, false) == true

        setupBackNavigation()
        setupShellControls()
        setupLiveGpuView()
        setupTexturePlayer()
        roundCameraCards()
        setupTopAndBottomControls()
        setupDrawerControls()
        setupPlayerControls()
        applyCockpitTheme()
        applyScaleMode(scaleMode, persist = false)
        setViewMode(recordings = showingRecordings, recordHistory = !isBack)
        val initialSnap = activeStateStore().current
        renderVehicleBadges(initialSnap)
        renderShellChrome(initialSnap)
        refreshStorageAndClips()
        syncControlsFromPrefs()
        updateCameraFocusUi()
        renderLiveTelemetryHud()

        val svcIntent = Intent(this, CompanionService::class.java).apply {
            action = CompanionService.ACTION_START
        }
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, connection, BIND_AUTO_CREATE)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val wantRecordings = wantsRecordings(intent)
        val isBack = intent?.getBooleanExtra(HmiNavigator.EXTRA_IS_BACK_NAVIGATION, false) == true
        setViewMode(recordings = wantRecordings, recordHistory = !isBack)
    }

    override fun onResume() {
        super.onResume()
        SystemNavBarController.applyActivityBottomBarInsets(this, binding.root, prefs)
        val latestTheme = prefs.activeCockpitTheme
        if (latestTheme != activeTheme) {
            activeTheme = latestTheme
            applyCockpitTheme()
        }
        companionService?.onActivityForeground()
        syncControlsFromPrefs()
        updateMicUi()
        val snap = activeStateStore().current
        renderVehicleBadges(snap)
        renderShellChrome(snap)
        refreshStorageAndClips()
        if (!showingRecordings) {
            binding.avmLivePreview.visibility = View.VISIBLE
            binding.avmLivePreview.onHostResume()
            attachLivePreviewIfAllowed()
            startTelemetryHudTicker()
        } else {
            stopTelemetryHudTicker()
            if (playerPrepared && playerIsPlaying) {
                startPlayerProgressTicker()
            }
        }
    }

    override fun onPause() {
        stopTelemetryHudTicker()
        stopPlayerProgressTicker()
        cancelAutoHideChrome()
        pausePlayerIfPlaying()
        releaseLivePreviewIfHeld()
        binding.avmLivePreview.onHostPause()
        companionService?.onActivityBackground()
        super.onPause()
    }

    override fun onDestroy() {
        stopTelemetryHudTicker()
        stopPlayerProgressTicker()
        cancelAutoHideChrome()
        releaseMediaPlayer()
        playerSurface?.release()
        playerSurface = null
        releaseLivePreviewIfHeld()
        binding.avmLivePreview.release()
        cancelServiceJobs()
        if (bound) {
            runCatching { unbindService(connection) }
            bound = false
        }
        super.onDestroy()
    }

    private fun currentRoute(): HmiRoute =
        HmiRoute(HmiNavDestination.SENTRY, recordings = showingRecordings)

    private fun wantsRecordings(intent: Intent?): Boolean =
        intent?.getBooleanExtra(EXTRA_VIEW_RECORDINGS, false) == true ||
            intent?.getBooleanExtra(HmiNavigator.EXTRA_VIEW_RECORDINGS, false) == true

    private fun activeProfileCode(): String {
        val all = profileRepo.loadAll()
        val active = profileRepo.getActive(prefs)
        val idx = all.indexOfFirst { it.id == active.id }.coerceAtLeast(0)
        return "P${idx + 1}"
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleHierarchicalBack()
            }
        })
    }

    private fun handleHierarchicalBack() {
        when {
            activeDrawer != DrawerKind.NONE -> setDrawer(DrawerKind.NONE)
            !chromeVisible -> setChromeVisible(true)
            !showingRecordings && focusedCameraIndex != 0 -> setFocusedCamera(0)
            else -> {
                val handled = HmiNavigator.navigateBack(this, currentRoute()) { prev ->
                    if (prev.destination == HmiNavDestination.SENTRY) {
                        setViewMode(recordings = prev.recordings, recordHistory = false)
                        true
                    } else {
                        false
                    }
                }
                if (!handled) {
                    finish()
                }
            }
        }
    }

    private fun setupShellControls() {
        val navCallbacks = HmiShellController.NavCallbacks(
            onCockpit = { HmiNavigator.navigate(this, HmiNavDestination.COCKPIT, fromRoute = currentRoute()) },
            onWidgets = { HmiNavigator.navigate(this, HmiNavDestination.WIDGETS, fromRoute = currentRoute()) },
            onClimate = { HmiNavigator.navigate(this, HmiNavDestination.CLIMATE, fromRoute = currentRoute()) },
            onMap = { HmiNavigator.navigate(this, HmiNavDestination.MAP, fromRoute = currentRoute()) },
            onSentry = {
                if (showingRecordings) {
                    setViewMode(recordings = false)
                } else if (focusedCameraIndex != 0) {
                    setFocusedCamera(0)
                }
            },
            onSettings = { HmiNavigator.navigate(this, HmiNavDestination.SETTINGS, fromRoute = currentRoute()) },
            onCockpitLongPress = { showThemeSelectorDialog(null) },
            onCockpitLongPressAnchor = { anchor -> showThemeSelectorDialog(anchor) }
        )

        val topCallbacks = HmiShellController.TopBarCallbacks(
            nav = navCallbacks,
            onLeftPillClick = { triggerLiveTelemetrySync() },
            on12vSyncClick = { triggerLiveTelemetrySync() },
            onProfileClick = { showProfileQuickDialog() },
            onProfileAnchorClick = { anchor -> showProfileQuickDialog(anchor) },
            onVoiceClick = {
                startActivity(HmiNavigator.intentFor(this, HmiNavDestination.COCKPIT, openVoice = true))
                overridePendingTransition(R.anim.hmi_fade_in, R.anim.hmi_fade_out)
            },
            onBydHomeClick = { openBydStockHome() },
            onBackClick = { handleHierarchicalBack() }
        )

        binding.obsidianTopBar.ivObsidianHeaderIcon.setImageResource(R.drawable.ic_sentry)
        binding.obsidianTopBar.obsidianTelemetryRightGroup.visibility = View.VISIBLE
        binding.obsidianTopBar.obsidianRouteActionsGroup.visibility = View.GONE

        HmiShellController.bindOceanTopBar(binding.oceanSentryHeader, topCallbacks)
        HmiShellController.bindObsidianTopBar(this, binding.obsidianTopBar, topCallbacks)
    }

    private fun renderShellChrome(snapshot: VehicleSnapshot) {
        val code = activeProfileCode()
        HmiShellController.renderOceanTopBar(
            binding.oceanSentryHeader,
            HmiNavDestination.SENTRY,
            snapshot,
            code
        )
        HmiShellController.renderObsidianTopBar(
            binding.obsidianTopBar,
            HmiNavDestination.SENTRY,
            snapshot,
            code
        )
        binding.obsidianTopBar.ivObsidianHeaderIcon.setImageResource(R.drawable.ic_sentry)
        binding.obsidianTopBar.tvGreeting.text =
            if (showingRecordings) "Gravações da Dashcam" else "Câmeras 360° & Dashcam"
        binding.obsidianTopBar.obsidianTelemetryRightGroup.visibility = View.VISIBLE
        binding.obsidianTopBar.obsidianRouteActionsGroup.visibility = View.GONE

        val gearLabel = snapshot.gear.ifBlank { "P" }
        val recording = companionService?.dashcamEngine?.isRecording?.value == true || snapshot.dashcamRecording
        val (motionStatus, statusColor) = when {
            showingRecordings -> "$gearLabel · BIBLIOTECA · $cachedClipsCount VÍDEO(S)" to ObsidianTokens.ON_SURFACE_VARIANT
            recording -> "$gearLabel · GRAVANDO VIAGEM CONTÍNUA · 360°" to ObsidianTokens.SECONDARY
            prefs.dashcamEnabled -> "$gearLabel · DASHCAM ARMADA (D → P) · 360°" to ObsidianTokens.PRIMARY
            else -> "$gearLabel · LIVRE EM QUALQUER MARCHA · 360°" to ObsidianTokens.ON_SURFACE_VARIANT
        }
        binding.obsidianTopBar.tvLiveMotionStatus.text = motionStatus
        binding.obsidianTopBar.tvLiveMotionStatus.setTextColor(statusColor)
    }

    private fun triggerLiveTelemetrySync() {
        val svc = companionService
        if (svc == null) {
            AppToast.show(this, "Serviço inicializando…")
            return
        }
        AppToast.show(this, "Sincronizando telemetria…")
        lifecycleScope.launch {
            val r = svc.refreshLiveTelemetryNow(priority = true)
            val current = svc.stateStore.current
            renderShellChrome(current)
            renderVehicleBadges(current)
            renderLiveTelemetryHud()
            AppToast.show(
                this@SentryActivity,
                "Live: SoC ${r.socPercent ?: "--"}% · 12V ${r.battery12vVolts?.let { "%.1fV".format(ptBr, it) } ?: "--"} · ${r.gear ?: "--"}"
            )
        }
    }

    private fun showProfileQuickDialog(anchorView: View? = null) {
        VehicleQuickDialogs.showDriverProfileDialog(
            context = this,
            scope = lifecycleScope,
            prefs = prefs,
            profileRepo = profileRepo,
            companionService = companionService,
            anchorView = anchorView
        ) { _, summary ->
            renderShellChrome(activeStateStore().current)
            summary?.let { AppToast.show(this, it) }
        }
    }

    private fun openBydStockHome() {
        prefs.pauseHomeInterceptUntilMs = System.currentTimeMillis() + 20_000L
        val bydHome = OfficialHomeManager.findStockBydHomeIntent(this)
        if (bydHome != null) {
            runCatching { startActivity(bydHome) }.onFailure {
                AppToast.show(this, "Tela BYD original não encontrada.")
            }
        } else {
            AppToast.show(this, "Tela BYD original não encontrada.")
        }
    }

    private fun setupLiveGpuView() {
        binding.avmLivePreview.setGridHalfGapPx(HmiUiUtils.dpF(this, 2f))
        applyLensMode(AvmLivePreviewView.LensMode.fromPref(prefs.avmLensMode))
        binding.avmLivePreview.onFirstFrameRendered = {
            if (!isFinishing && !isDestroyed) {
                setLiveVideoSurfaceActive(true)
            }
        }
    }

    private fun setupTexturePlayer() {
        binding.tvClipPlayer.isOpaque = false
        binding.tvClipPlayer.alpha = 0f
        binding.tvClipPlayer.surfaceTextureListener = surfaceTextureListener
        binding.sentryRecordingsArea.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) {
                applyPlayerScaleTransform()
            }
        }
        binding.sentryRecordingsArea.setOnClickListener {
            if (activeDrawer != DrawerKind.NONE) {
                setDrawer(DrawerKind.NONE)
                return@setOnClickListener
            }
            if (chromeVisible && playerIsPlaying) {
                cancelAutoHideChrome()
                setChromeVisible(false)
            } else {
                setChromeVisible(true)
                scheduleAutoHideChromeIfPlaying()
            }
        }
    }

    private fun applyLensMode(mode: AvmLivePreviewView.LensMode) {
        prefs.avmLensMode = mode.prefValue
        binding.avmLivePreview.setLensMode(mode)
        binding.btnLensMode.text = "Lente: ${mode.labelPt}"
    }

    private fun applyScaleMode(mode: AvmLivePreviewView.ScaleMode, persist: Boolean = true) {
        scaleMode = mode
        if (persist) {
            uiPrefs.edit().putString(KEY_SCALE_MODE, mode.prefValue).apply()
        }
        binding.avmLivePreview.setScaleMode(mode)
        binding.btnScaleMode.text = mode.labelPt
        applyPlayerScaleTransform()
    }

    private fun applyPlayerScaleTransform() {
        val tv = binding.tvClipPlayer
        val viewW = tv.width.toFloat()
        val viewH = tv.height.toFloat()
        if (viewW <= 1f || viewH <= 1f || videoWidth <= 0 || videoHeight <= 0) {
            tv.setTransform(null)
            return
        }
        val viewAspect = viewW / viewH
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (scaleMode == AvmLivePreviewView.ScaleMode.COVER_CROP) {
            if (viewAspect > videoAspect) {
                scaleX = 1f
                scaleY = viewAspect / videoAspect
            } else {
                scaleX = videoAspect / viewAspect
                scaleY = 1f
            }
        } else {
            if (viewAspect > videoAspect) {
                scaleX = videoAspect / viewAspect
                scaleY = 1f
            } else {
                scaleX = 1f
                scaleY = viewAspect / videoAspect
            }
        }
        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewW * 0.5f, viewH * 0.5f)
        tv.setTransform(matrix)
    }

    private fun setLiveVideoSurfaceActive(live: Boolean) {
        hasLiveVideo = live
        val empties = listOf(binding.camEmpty1, binding.camEmpty2, binding.camEmpty3, binding.camEmpty4)
        val cards = listOf(binding.camCard1, binding.camCard2, binding.camCard3, binding.camCard4)
        if (live) {
            empties.forEach { it.visibility = View.GONE }
            binding.tvCamFocusEmpty.visibility = View.GONE
            cards.forEach { it.background = transparentCameraBorder() }
            binding.cameraFocusContainer.background = transparentCameraBorder()
        } else {
            empties.forEach { it.visibility = View.VISIBLE }
            binding.tvCamFocusEmpty.visibility = View.VISIBLE
            cards.forEach { it.setBackgroundResource(R.drawable.bg_sentry_viewport) }
            binding.cameraFocusContainer.setBackgroundResource(R.drawable.bg_sentry_viewport)
        }
    }

    private fun transparentCameraBorder(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = HmiUiUtils.dpF(this@SentryActivity, 6f)
        setColor(Color.TRANSPARENT)
        setStroke(HmiUiUtils.dp(this@SentryActivity, 1), 0x2694D2FF)
    }

    private fun activeStateStore(): VehicleStateStore = companionService?.stateStore ?: localStateStore
    private fun activeManager(): DashcamSentryManager = companionService?.dashcamManager ?: localDashcamManager
    private fun isOceanTheme(): Boolean = activeTheme == CockpitTheme.OCEAN_SPATIAL

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasRecordAudioPermission(): Boolean =
        companionService?.dashcamEngine?.hasAudioPermission()
            ?: (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)

    private fun isMicAudioActuallyOn(): Boolean = engineAudioActive

    private fun cancelServiceJobs() {
        vehicleStateJob?.cancel()
        cameraStatusJob?.cancel()
        cameraTelemetryJob?.cancel()
        recordingFlagJob?.cancel()
        audioRecordingJob?.cancel()
        audioNoteJob?.cancel()
    }

    private fun observeServiceFlows(svc: CompanionService) {
        cancelServiceJobs()
        vehicleStateJob = lifecycleScope.launch {
            svc.stateStore.state.collectLatest { snap ->
                renderVehicleBadges(snap)
                renderShellChrome(snap)
                renderLiveTelemetryHud()
            }
        }
        cameraStatusJob = lifecycleScope.launch {
            svc.dashcamEngine.status.collectLatest { status ->
                binding.tvSentryStatusStrip.text = status
                binding.tvStageDiagnostics.text = status
                updateDashcamStateBadge()
            }
        }
        cameraTelemetryJob = lifecycleScope.launch {
            svc.dashcamEngine.telemetry.collectLatest { tel ->
                renderTelemetry(tel)
            }
        }
        recordingFlagJob = lifecycleScope.launch {
            svc.dashcamEngine.isRecording.collectLatest {
                updateDashcamStateBadge()
                renderShellChrome(activeStateStore().current)
                refreshStorageAndClips()
                renderLiveTelemetryHud()
            }
        }
        audioRecordingJob = lifecycleScope.launch {
            svc.dashcamEngine.isAudioRecording.collectLatest { active ->
                engineAudioActive = active
                updateMicUi()
                renderLiveTelemetryHud()
            }
        }
        audioNoteJob = lifecycleScope.launch {
            svc.dashcamEngine.audioStatusNote.collectLatest { note ->
                engineAudioNote = note
                updateMicUi()
            }
        }
    }

    private fun attachLivePreviewIfAllowed() {
        if (previewUserPaused) {
            updatePreviewToggleButton()
            return
        }
        if (!hasCameraPermission()) {
            showPermissionBanner("Permissão de câmera pendente para visualização ao vivo.")
            updatePreviewToggleButton()
            return
        }
        binding.cameraPermissionBanner.visibility = View.GONE
        val engine = companionService?.dashcamEngine ?: return
        engine.setRawFrameListener(rawFrameListener)
        if (!previewHeldByActivity) {
            previewHeldByActivity = true
            val (_, msg) = engine.setLivePreviewActive(true)
            binding.tvSentryStatusStrip.text = msg
        }
        updatePreviewToggleButton()
    }

    private fun releaseLivePreviewIfHeld() {
        companionService?.dashcamEngine?.setRawFrameListener(null)
        if (previewHeldByActivity) {
            previewHeldByActivity = false
            companionService?.dashcamEngine?.setLivePreviewActive(false)
        }
        updatePreviewToggleButton()
    }

    private fun showPermissionBanner(message: String) {
        binding.tvCameraPermissionMessage.text = message
        binding.cameraPermissionBanner.visibility = View.VISIBLE
    }

    private fun updatePreviewToggleButton() {
        binding.btnTogglePreviewStream.text = if (previewUserPaused) "Retomar" else "Pausar"
    }

    // ------------------------------------------------------------------
    // Live Telemetry HUD (synced 1:1 with MP4 burned-in overlay)
    // ------------------------------------------------------------------

    private fun startTelemetryHudTicker() {
        mainHandler.removeCallbacks(telemetryHudRunnable)
        mainHandler.post(telemetryHudRunnable)
    }

    private fun stopTelemetryHudTicker() {
        mainHandler.removeCallbacks(telemetryHudRunnable)
    }

    private fun renderLiveTelemetryHud() {
        if (showingRecordings) {
            binding.tvTelemetryHud.visibility = View.GONE
            return
        }
        binding.tvTelemetryHud.visibility = View.VISIBLE
        val snapshot = activeStateStore().current
        val tel = RecordingOverlayRenderer.fromVehicleSnapshot(
            snapshot = snapshot,
            timestampMs = System.currentTimeMillis(),
            hasAudio = isMicAudioActuallyOn()
        )
        binding.tvTelemetryHud.text = RecordingOverlayRenderer.formatHudText(tel)
    }

    // ------------------------------------------------------------------
    // Dual Theme Styling (Oceano Translúcido / Obsidian Graphite)
    // ------------------------------------------------------------------

    private fun applyCockpitTheme() {
        val isOcean = isOceanTheme()
        val p = ObsidianTokens.palette(activeTheme)

        binding.sentryRoot.setBackgroundColor(p.stageBg)
        HmiNavigator.applyWindowBackground(this, p.stageBg)

        binding.ivOceanSentryBackdrop.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.vOceanSentryScrim.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.oceanTopBar.visibility = if (chromeVisible && isOcean) View.VISIBLE else View.GONE
        binding.obsidianTopBar.root.visibility = if (chromeVisible && !isOcean) View.VISIBLE else View.GONE
        binding.obsidianTopDivider.visibility = if (chromeVisible && !isOcean) View.VISIBLE else View.GONE

        val floatingBarBg = if (isOcean) R.drawable.bg_sentry_floating_bar_ocean else R.drawable.bg_sentry_floating_bar_obsidian
        val drawerBg = if (isOcean) R.drawable.bg_sentry_drawer_ocean else R.drawable.bg_sentry_drawer_obsidian
        binding.floatingTopBar.setBackgroundResource(floatingBarBg)
        binding.floatingLiveBottomBar.setBackgroundResource(floatingBarBg)
        binding.floatingPlayerBottomBar.setBackgroundResource(floatingBarBg)
        binding.drawerSettings.setBackgroundResource(drawerBg)
        binding.drawerRecordings.setBackgroundResource(drawerBg)

        binding.cardSentryModes.setBackgroundResource(p.cardDrawableRes)
        binding.cardDashcamConfig.setBackgroundResource(p.cardDrawableRes)

        val badgeBg = if (isOcean) R.drawable.bg_ocean_pill_mint else R.drawable.bg_shortcut_tile_active
        val badgeFg = if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.PRIMARY
        binding.tvGearUnrestrictedBadge.setBackgroundResource(badgeBg)
        binding.tvGearUnrestrictedBadge.setTextColor(badgeFg)

        binding.btnSentrySaveEvent.setBackgroundResource(p.primaryBtnDrawableRes)
        binding.btnSentrySaveEvent.setTextColor(p.onPrimary)
        binding.btnPlayerPlayPause.setBackgroundResource(p.primaryBtnDrawableRes)
        binding.btnPlayerPlayPause.setTextColor(p.onPrimary)
        binding.btnBackToGrid.setBackgroundResource(p.primaryBtnDrawableRes)
        binding.btnBackToGrid.setTextColor(p.onPrimary)
        binding.btnGrantCameraPermission.setBackgroundResource(p.primaryBtnDrawableRes)
        binding.btnGrantCameraPermission.setTextColor(p.onPrimary)
        binding.btnPlayerRetry.setBackgroundResource(p.primaryBtnDrawableRes)
        binding.btnPlayerRetry.setTextColor(p.onPrimary)

        listOf(
            binding.btnBackToCockpit,
            binding.btnScaleMode,
            binding.btnToggleDrawer,
            binding.btnLensMode,
            binding.btnCamSource,
            binding.btnTogglePreviewStream,
            binding.btnSentryQuickClips,
            binding.btnSegmentMinutes,
            binding.btnStorageQuota,
            binding.btnDrawerThemeSwitch,
            binding.btnDeleteAllClipsLive,
            binding.btnDeleteAllClipsLibrary,
            binding.btnPlayerRewind,
            binding.btnPlayerForward,
            binding.btnPlayerMute,
            binding.btnClipProtect,
            binding.btnClipShare,
            binding.btnClipExternal,
            binding.btnClipDelete,
            binding.btnPruneLoops,
            binding.btnRefreshClips,
            binding.btnPlayerErrorExternal,
            binding.btnPlayerErrorDelete
        ).forEach { btn ->
            btn.setBackgroundResource(p.secondaryBtnDrawableRes)
        }

        binding.btnToggleFullscreen.setBackgroundResource(p.secondaryBtnDrawableRes)
        binding.btnCloseSettingsDrawer.setBackgroundResource(p.secondaryBtnDrawableRes)
        binding.btnCloseRecordingsDrawer.setBackgroundResource(p.secondaryBtnDrawableRes)
        binding.btnToggleFullscreen.imageTintList = ColorStateList.valueOf(p.onSurface)
        binding.btnRestoreChrome.imageTintList = ColorStateList.valueOf(p.onSurface)
        binding.btnCloseSettingsDrawer.imageTintList = ColorStateList.valueOf(p.onSurface)
        binding.btnCloseRecordingsDrawer.imageTintList = ColorStateList.valueOf(p.onSurface)
        TextViewCompat.setCompoundDrawableTintList(binding.btnBackToCockpit, ColorStateList.valueOf(p.onSurface))
        TextViewCompat.setCompoundDrawableTintList(binding.btnToggleDrawer, ColorStateList.valueOf(p.onSurface))

        binding.btnBackToCockpit.setTextColor(p.onSurface)
        binding.btnScaleMode.setTextColor(p.onSurface)
        binding.btnToggleDrawer.setTextColor(p.onSurface)
        binding.tvSentryStatusStrip.setTextColor(p.onSurfaceVariant)
        binding.tvStageFps.setTextColor(if (isOcean) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.EV_CYAN)

        styleViewSwitch()
        styleCameraModeButtons()
        updateFilterPills()
        updateMicUi()
        updateMuteButtonUi()
        updateDashcamStateBadge()
        renderShellChrome(activeStateStore().current)
    }

    private fun renderVehicleBadges(snapshot: VehicleSnapshot) {
        val gearLabel = snapshot.gear.ifBlank { "P" }
        binding.tvGearUnrestrictedBadge.text = "$gearLabel · Livre em qualquer marcha"
        updateDashcamStateBadge()
    }

    // ------------------------------------------------------------------
    // View Mode, Drawers & Auto-Hiding Chrome
    // ------------------------------------------------------------------

    private fun setViewMode(recordings: Boolean, recordHistory: Boolean = true) {
        showingRecordings = recordings
        if (recordHistory) {
            HmiNavigator.recordCurrent(currentRoute())
        }
        setDrawer(DrawerKind.NONE)
        cancelAutoHideChrome()
        setChromeVisible(true)

        binding.sentryLiveArea.visibility = if (recordings) View.GONE else View.VISIBLE
        binding.sentryRecordingsArea.visibility = if (recordings) View.VISIBLE else View.GONE
        binding.floatingLiveBottomBar.visibility = if (recordings) View.GONE else View.VISIBLE
        binding.floatingPlayerBottomBar.visibility = if (recordings) View.VISIBLE else View.GONE
        binding.tvTelemetryHud.visibility = if (recordings) View.GONE else View.VISIBLE
        if (recordings) {
            binding.cameraPermissionBanner.visibility = View.GONE
        }

        styleViewSwitch()
        updateDrawerToggleButton()
        renderShellChrome(activeStateStore().current)

        if (recordings) {
            stopTelemetryHudTicker()
            // Pause & hide GLSurfaceView to avoid surface/EGL overhead behind video playback
            releaseLivePreviewIfHeld()
            binding.avmLivePreview.onHostPause()
            binding.avmLivePreview.visibility = View.GONE
            refreshStorageAndClips()
            val sel = selectedClip
            if (sel == null || !File(sel.path).exists()) {
                clearPlayer()
                setDrawer(DrawerKind.RECORDINGS)
            } else {
                scheduleAutoHideChromeIfPlaying()
            }
        } else {
            stopPlayerProgressTicker()
            pausePlayerIfPlaying()
            binding.avmLivePreview.visibility = View.VISIBLE
            binding.avmLivePreview.onHostResume()
            attachLivePreviewIfAllowed()
            renderLiveTelemetryHud()
            startTelemetryHudTicker()
        }
    }

    private fun setDrawer(kind: DrawerKind) {
        activeDrawer = kind
        binding.drawerScrim.visibility = if (kind == DrawerKind.NONE) View.GONE else View.VISIBLE
        binding.drawerSettings.visibility = if (kind == DrawerKind.SETTINGS) View.VISIBLE else View.GONE
        binding.drawerRecordings.visibility = if (kind == DrawerKind.RECORDINGS) View.VISIBLE else View.GONE
        binding.playerEmptyState.translationX =
            if (kind == DrawerKind.RECORDINGS) -HmiUiUtils.dpF(this, 214f) else 0f
        if (kind != DrawerKind.NONE) {
            cancelAutoHideChrome()
            setChromeVisible(true)
        } else {
            scheduleAutoHideChromeIfPlaying()
        }
        updateDrawerToggleButton()
    }

    private fun updateDrawerToggleButton() {
        if (showingRecordings) {
            binding.btnToggleDrawer.text = "Lista ($cachedClipsCount)"
            binding.btnToggleDrawer.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_widgets, 0, 0, 0)
        } else {
            binding.btnToggleDrawer.text = getString(R.string.sentry_btn_settings)
            binding.btnToggleDrawer.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_settings, 0, 0, 0)
        }
        TextViewCompat.setCompoundDrawableTintList(
            binding.btnToggleDrawer,
            ColorStateList.valueOf(ObsidianTokens.palette(activeTheme).onSurface)
        )
    }

    private fun setChromeVisible(visible: Boolean) {
        chromeVisible = visible
        val isOcean = isOceanTheme()
        binding.oceanTopBar.visibility = if (visible && isOcean) View.VISIBLE else View.GONE
        binding.obsidianTopBar.root.visibility = if (visible && !isOcean) View.VISIBLE else View.GONE
        binding.obsidianTopDivider.visibility = if (visible && !isOcean) View.VISIBLE else View.GONE
        binding.floatingTopBar.visibility = if (visible) View.VISIBLE else View.GONE
        binding.floatingLiveBottomBar.visibility = if (visible && !showingRecordings) View.VISIBLE else View.GONE
        binding.floatingPlayerBottomBar.visibility = if (visible && showingRecordings) View.VISIBLE else View.GONE
        binding.btnRestoreChrome.visibility = if (!visible && !showingRecordings) View.VISIBLE else View.GONE
        if (visible && !showingRecordings && !hasCameraPermission()) {
            binding.cameraPermissionBanner.visibility = View.VISIBLE
        } else if (!visible) {
            binding.cameraPermissionBanner.visibility = View.GONE
        }
        adjustStageOverlayInsets(visible)
    }

    private fun adjustStageOverlayInsets(visible: Boolean) {
        val topLabelMargin = HmiUiUtils.dp(this, if (visible) 62 else 12)
        val focusTopMargin = HmiUiUtils.dp(this, if (visible) 64 else 14)
        val focusBottomMargin = HmiUiUtils.dp(this, if (visible) 96 else 48)
        val hudBottomMargin = HmiUiUtils.dp(this, if (visible) 66 else 10)

        (binding.tvCamLabel1.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
            it.topMargin = topLabelMargin
            binding.tvCamLabel1.layoutParams = it
        }
        (binding.tvCamLabel2.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
            it.topMargin = topLabelMargin
            binding.tvCamLabel2.layoutParams = it
        }
        (binding.tvCamFocusLabel.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
            it.topMargin = focusTopMargin
            binding.tvCamFocusLabel.layoutParams = it
        }
        (binding.btnBackToGrid.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
            it.topMargin = focusTopMargin
            binding.btnBackToGrid.layoutParams = it
        }
        (binding.tvCamFocusTelemetry.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
            it.bottomMargin = focusBottomMargin
            binding.tvCamFocusTelemetry.layoutParams = it
        }
        (binding.tvTelemetryHud.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
            it.bottomMargin = hudBottomMargin
            binding.tvTelemetryHud.layoutParams = it
        }
    }

    private fun scheduleAutoHideChromeIfPlaying() {
        cancelAutoHideChrome()
        if (showingRecordings && playerIsPlaying && activeDrawer == DrawerKind.NONE && !isSeekingPlayer) {
            mainHandler.postDelayed(autoHideChromeRunnable, AUTO_HIDE_CHROME_DELAY_MS)
        }
    }

    private fun cancelAutoHideChrome() {
        mainHandler.removeCallbacks(autoHideChromeRunnable)
    }

    private fun styleViewSwitch() {
        val isOcean = isOceanTheme()
        val p = ObsidianTokens.palette(activeTheme)
        fun styleTab(tv: TextView, selected: Boolean) {
            if (selected) {
                tv.setBackgroundResource(if (isOcean) R.drawable.bg_ocean_pill_cyan else R.drawable.bg_seg_active)
                tv.setTextColor(if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.ON_PRIMARY)
                tv.typeface = HmiFonts.SANS_BOLD
            } else {
                tv.setBackgroundResource(if (isOcean) R.drawable.bg_ocean_pill_ghost else R.drawable.bg_seg_inactive)
                tv.setTextColor(p.onSurfaceVariant)
                tv.typeface = HmiFonts.SANS_REGULAR
            }
        }
        styleTab(binding.btnViewLive, !showingRecordings)
        styleTab(binding.btnViewRecordings, showingRecordings)
    }

    // ------------------------------------------------------------------
    // Top & Bottom Floating Bar Controls + Mic Toggle UX
    // ------------------------------------------------------------------

    private fun setupTopAndBottomControls() {
        binding.btnBackToCockpit.setOnClickListener {
            handleHierarchicalBack()
        }
        binding.btnViewLive.setOnClickListener { setViewMode(recordings = false) }
        binding.btnViewRecordings.setOnClickListener { setViewMode(recordings = true) }

        binding.btnMicToggle.setOnClickListener {
            handleMicToggleRequested(!prefs.dashcamRecordAudio)
        }

        binding.btnScaleMode.setOnClickListener {
            val next = scaleMode.next()
            applyScaleMode(next)
            AppToast.show(
                this,
                if (next == AvmLivePreviewView.ScaleMode.COVER_CROP) "Preencher tela inteira"
                else "Ajustar imagem (FOV completo)"
            )
            scheduleAutoHideChromeIfPlaying()
        }

        binding.btnToggleDrawer.setOnClickListener {
            val target = if (showingRecordings) DrawerKind.RECORDINGS else DrawerKind.SETTINGS
            setDrawer(if (activeDrawer == target) DrawerKind.NONE else target)
        }

        binding.btnToggleFullscreen.setOnClickListener {
            setChromeVisible(!chromeVisible)
            cancelAutoHideChrome()
        }
        binding.btnRestoreChrome.setOnClickListener {
            setChromeVisible(true)
        }

        binding.btnCamModeGrid.setOnClickListener { setFocusedCamera(0) }
        binding.btnCamModeFront.setOnClickListener { setFocusedCamera(1) }
        binding.btnCamModeRear.setOnClickListener { setFocusedCamera(2) }
        binding.btnCamModeLeft.setOnClickListener { setFocusedCamera(3) }
        binding.btnCamModeRight.setOnClickListener { setFocusedCamera(4) }
        binding.btnBackToGrid.setOnClickListener { setFocusedCamera(0) }

        listOf(
            binding.camCard1 to 1,
            binding.camCard2 to 2,
            binding.camCard3 to 3,
            binding.camCard4 to 4
        ).forEach { (card, idx) ->
            card.setOnClickListener { setFocusedCamera(idx) }
        }
        binding.cameraFocusContainer.setOnClickListener { setFocusedCamera(0) }

        binding.btnLensMode.setOnClickListener {
            val next = AvmLivePreviewView.LensMode.fromPref(prefs.avmLensMode).next()
            applyLensMode(next)
            val desc = when (next) {
                AvmLivePreviewView.LensMode.ORIGINAL -> "Original (sem correção de lente)"
                AvmLivePreviewView.LensMode.NORMAL -> "Normal (reduz efeito lupa)"
                AvmLivePreviewView.LensMode.LINEAR -> "Linear (correção forte)"
            }
            AppToast.show(this, "Lente: $desc")
        }
        binding.btnCamSource.setOnClickListener { showCameraSourceDialog() }
        binding.btnTogglePreviewStream.setOnClickListener {
            previewUserPaused = !previewUserPaused
            if (previewUserPaused) {
                releaseLivePreviewIfHeld()
                binding.avmLivePreview.resetFrameState()
                setLiveVideoSurfaceActive(false)
                AppToast.show(this, "Visualização ao vivo pausada.")
            } else {
                attachLivePreviewIfAllowed()
                AppToast.show(this, "Visualização ao vivo retomada.")
            }
            updatePreviewToggleButton()
        }
        binding.btnGrantCameraPermission.setOnClickListener {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
        binding.btnSentrySaveEvent.setOnClickListener {
            val engine = companionService?.dashcamEngine
            if (engine == null) {
                AppToast.show(this, "Serviço de câmeras ainda inicializando…")
                return@setOnClickListener
            }
            binding.btnSentrySaveEvent.isEnabled = false
            engine.recordManualSentryClipAsync { _, msg ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    binding.btnSentrySaveEvent.isEnabled = true
                    AppToast.show(this, msg)
                    refreshStorageAndClips()
                }
            }
        }
    }

    private fun setupDrawerControls() {
        binding.drawerScrim.setOnClickListener { setDrawer(DrawerKind.NONE) }
        binding.btnCloseSettingsDrawer.setOnClickListener { setDrawer(DrawerKind.NONE) }
        binding.btnCloseRecordingsDrawer.setOnClickListener { setDrawer(DrawerKind.NONE) }

        binding.switchDashcamLoop.setOnCheckedChangeListener { _, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            prefs.dashcamEnabled = checked
            reconcileEngineAfterToggle()
        }

        binding.switchDashcamAudio.setOnCheckedChangeListener { _, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            handleMicToggleRequested(checked)
        }

        binding.btnSentryQuickClips.setOnClickListener { setViewMode(recordings = true) }
        binding.btnSegmentMinutes.visibility = View.GONE
        binding.btnStorageQuota.setOnClickListener { showStorageQuotaDialog() }
        binding.btnDrawerThemeSwitch.setOnClickListener { showThemeSelectorDialog(binding.btnDrawerThemeSwitch) }
        binding.btnDeleteAllClipsLive.setOnClickListener { confirmDeleteAllClips() }
        binding.btnDeleteAllClipsLibrary.setOnClickListener { confirmDeleteAllClips() }
    }

    private fun handleMicToggleRequested(enable: Boolean) {
        if (!enable) {
            prefs.dashcamRecordAudio = false
            companionService?.dashcamEngine?.onAudioPreferenceChanged()
            updateMicUi()
            renderLiveTelemetryHud()
            AppToast.show(this, getString(R.string.sentry_mic_hint_off))
            return
        }
        if (hasRecordAudioPermission()) {
            prefs.dashcamRecordAudio = true
            companionService?.dashcamEngine?.onAudioPreferenceChanged()
            updateMicUi()
            renderLiveTelemetryHud()
            AppToast.show(this, getString(R.string.sentry_mic_perm_granted))
        } else {
            // Keep switch OFF until permission is actually granted
            updateMicUi()
            dashcamMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun updateMicUi() {
        val wantAudio = prefs.dashcamRecordAudio
        val hasPerm = hasRecordAudioPermission()
        val isOcean = isOceanTheme()
        val p = ObsidianTokens.palette(activeTheme)

        syncingSwitches = true
        try {
            binding.switchDashcamAudio.isChecked = wantAudio && hasPerm
        } finally {
            syncingSwitches = false
        }

        when {
            wantAudio && !hasPerm -> {
                binding.btnMicToggle.setBackgroundResource(R.drawable.bg_sentry_pill_warn)
                binding.btnMicToggle.setTextColor(ObsidianTokens.WARNING)
                binding.btnMicToggle.text = getString(R.string.sentry_mic_no_perm)
                binding.btnMicToggle.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_sentry_mic_off, 0, 0, 0)
                TextViewCompat.setCompoundDrawableTintList(binding.btnMicToggle, ColorStateList.valueOf(ObsidianTokens.WARNING))
                binding.tvDashcamAudioHint.text = engineAudioNote?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.sentry_mic_hint_perm)
                binding.tvDashcamAudioHint.setTextColor(ObsidianTokens.WARNING)
            }
            wantAudio && hasPerm -> {
                val activeBg = if (isOcean) R.drawable.bg_ocean_pill_mint else R.drawable.bg_seg_active
                val activeFg = if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.ON_PRIMARY
                binding.btnMicToggle.setBackgroundResource(activeBg)
                binding.btnMicToggle.setTextColor(activeFg)
                binding.btnMicToggle.text = if (engineAudioActive) "● ${getString(R.string.sentry_mic_on)}" else getString(R.string.sentry_mic_on)
                binding.btnMicToggle.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_mic, 0, 0, 0)
                TextViewCompat.setCompoundDrawableTintList(binding.btnMicToggle, ColorStateList.valueOf(activeFg))
                binding.tvDashcamAudioHint.text = engineAudioNote?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.sentry_mic_hint_on)
                binding.tvDashcamAudioHint.setTextColor(p.mint)
            }
            else -> {
                binding.btnMicToggle.setBackgroundResource(p.secondaryBtnDrawableRes)
                binding.btnMicToggle.setTextColor(p.onSurfaceVariant)
                binding.btnMicToggle.text = getString(R.string.sentry_mic_off)
                binding.btnMicToggle.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_sentry_mic_off, 0, 0, 0)
                TextViewCompat.setCompoundDrawableTintList(binding.btnMicToggle, ColorStateList.valueOf(p.onSurfaceVariant))
                binding.tvDashcamAudioHint.text = engineAudioNote?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.sentry_mic_hint_off)
                binding.tvDashcamAudioHint.setTextColor(p.onSurfaceVariant)
            }
        }
    }

    private fun reconcileEngineAfterToggle() {
        val svc = companionService ?: return
        if (prefs.dashcamEnabled && !hasCameraPermission()) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        val (_, msg) = svc.dashcamEngine.syncFromPrefs()
        binding.tvSentryStatusStrip.text = msg
        updateDashcamStateBadge()
        renderVehicleBadges(svc.stateStore.current)
        renderShellChrome(svc.stateStore.current)
        AppToast.show(this, msg)
    }

    private fun syncControlsFromPrefs() {
        syncingSwitches = true
        try {
            binding.switchDashcamLoop.isChecked = prefs.dashcamEnabled
        } finally {
            syncingSwitches = false
        }
        applyLensMode(AvmLivePreviewView.LensMode.fromPref(prefs.avmLensMode))
        binding.btnSegmentMinutes.visibility = View.GONE
        binding.btnStorageQuota.text = "Limite: ${formatQuotaLabel(prefs.dashcamMaxStorageMb)}"
        updateMicUi()
    }

    private fun formatQuotaLabel(mb: Int): String =
        if (mb >= 1024 && mb % 1024 == 0) "${mb / 1024} GB" else "$mb MB"

    private fun setFocusedCamera(index: Int) {
        focusedCameraIndex = index.coerceIn(0, 4)
        binding.avmLivePreview.setFocusedCamera(focusedCameraIndex)
        updateCameraFocusUi()
        styleCameraModeButtons()
    }

    private fun updateCameraFocusUi() {
        val isFocus = focusedCameraIndex in 1..4
        binding.cameraGridContainer.visibility = if (isFocus) View.GONE else View.VISIBLE
        binding.cameraFocusContainer.visibility = if (isFocus) View.VISIBLE else View.GONE
        if (isFocus) {
            val label = AvmFrameCropper.DEFAULT_CAMERA_LABELS.getOrElse(focusedCameraIndex - 1) { "Câmera $focusedCameraIndex" }
            binding.tvCamFocusLabel.text = "● ${label.uppercase(ptBr)}"
            binding.tvCamFocusEmpty.visibility = if (hasLiveVideo) View.GONE else View.VISIBLE
        }
    }

    private fun styleCameraModeButtons() {
        val isOcean = isOceanTheme()
        val p = ObsidianTokens.palette(activeTheme)
        val buttons = listOf(
            binding.btnCamModeGrid to 0,
            binding.btnCamModeFront to 1,
            binding.btnCamModeRear to 2,
            binding.btnCamModeLeft to 3,
            binding.btnCamModeRight to 4
        )
        buttons.forEach { (btn, idx) ->
            val selected = focusedCameraIndex == idx
            if (selected) {
                btn.setBackgroundResource(if (isOcean) R.drawable.bg_ocean_pill_cyan else R.drawable.bg_seg_active)
                btn.setTextColor(if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.ON_PRIMARY)
                btn.typeface = HmiFonts.SANS_BOLD
            } else {
                btn.setBackgroundResource(p.secondaryBtnDrawableRes)
                btn.setTextColor(p.onSurfaceVariant)
                btn.typeface = HmiFonts.SANS_REGULAR
            }
        }
    }

    private fun updateDashcamStateBadge() {
        val engine = companionService?.dashcamEngine
        val recording = engine?.isRecording?.value == true
        val streaming = engine?.telemetry?.value?.isStreaming == true
        val armed = prefs.dashcamEnabled
        val gear = activeStateStore().current.gear.ifBlank { "P" }
        val (label, bgRes, fgColor) = when {
            recording -> Triple("GRAVANDO ($gear)", R.drawable.bg_seg_warm_active, ObsidianTokens.ON_SECONDARY)
            armed -> Triple("ARMADA ($gear → D)", if (isOceanTheme()) R.drawable.bg_ocean_pill_mint else R.drawable.bg_seg_active, if (isOceanTheme()) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.ON_PRIMARY)
            streaming -> Triple("AO VIVO", if (isOceanTheme()) R.drawable.bg_ocean_pill_cyan else R.drawable.bg_shortcut_tile_active, if (isOceanTheme()) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.PRIMARY)
            else -> Triple("STANDBY", if (isOceanTheme()) R.drawable.bg_ocean_pill_ghost else R.drawable.bg_seg_container, ObsidianTokens.palette(activeTheme).onSurfaceVariant)
        }
        binding.tvSentryStateBadge.text = label
        binding.tvSentryStateBadge.setBackgroundResource(bgRes)
        binding.tvSentryStateBadge.setTextColor(fgColor)
    }

    private fun renderTelemetry(tel: CameraLiveTelemetry) {
        val renderFps = binding.avmLivePreview.renderedFps
        val shownFps = if (renderFps > 0.5f) renderFps else tel.fps
        binding.tvStageFps.text = "${"%.1f".format(ptBr, shownFps)} fps"
        if (focusedCameraIndex in 1..4) {
            val resTxt = if (tel.frameWidth > 0 && tel.cameraCount > 0) {
                "${tel.frameWidth / tel.cameraCount}×${tel.frameHeight}"
            } else {
                "AVM"
            }
            binding.tvCamFocusTelemetry.text =
                "$resTxt · ${"%.1f".format(ptBr, shownFps)} fps · toque na imagem para voltar"
        }
        if (!tel.isStreaming && hasLiveVideo) {
            setLiveVideoSurfaceActive(false)
        }
        updateDashcamStateBadge()
    }

    private fun showCameraSourceDialog() {
        val mgr = activeManager()
        val descs = mgr.describeCameras()
        if (descs.isEmpty()) {
            AppToast.show(this, "Nenhuma câmera encontrada. ${AvmCameraBackend.probeSummary()}")
            return
        }
        val currentCamId = prefs.dashcamCameraId
        val options = buildList {
            add(
                ObsidianDialogs.Option(
                    title = "Automático (4 câmeras 360°)",
                    subtitle = "AVM 360° BYD → Externa → Traseira → Frontal",
                    badge = if (currentCamId.isBlank()) "ATIVA" else null,
                    selected = currentCamId.isBlank()
                )
            )
            descs.forEach { cam ->
                add(
                    ObsidianDialogs.Option(
                        title = cam.displayLabel(),
                        subtitle = if (cam.lensFacing == DashcamSentryManager.LENS_AVM) "Câmera 360° BYD (AVM)" else "Camera2 ID: ${cam.id}",
                        badge = if (currentCamId == cam.id) "ATIVA" else null,
                        selected = currentCamId == cam.id
                    )
                )
            }
        }
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Fonte de Câmera",
            subtitle = "Usada pela gravação em loop e visualização ao vivo",
            options = options,
            cancelText = "Fechar"
        ) { which ->
            prefs.dashcamCameraId = if (which == 0) "" else descs[which - 1].id
            companionService?.dashcamEngine?.syncFromPrefs()
            AppToast.show(this, if (which == 0) "Fonte automática selecionada." else "Câmera ${descs[which - 1].id} selecionada.")
        }
    }

    private fun showStorageQuotaDialog() {
        val values = listOf(2048, 4096, 8192, 16384, 32768)
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Limite de armazenamento da Dashcam",
            subtitle = "Grava viagens completas em arquivo contínuo e remove as gravações mais antigas ao atingir o limite",
            options = values.map { mb ->
                val maxFile = DashcamSentryManager.formatFileLimitGb(mb)
                ObsidianDialogs.Option(
                    title = formatQuotaLabel(mb),
                    subtitle = if (mb == 4096) "Recomendado para viagens longas · máx. $maxFile/arq." else "Máximo reservado · até $maxFile/arq.",
                    selected = prefs.dashcamMaxStorageMb == mb
                )
            },
            cancelText = "Fechar"
        ) { idx ->
            prefs.dashcamMaxStorageMb = values[idx]
            syncControlsFromPrefs()
            refreshStorageAndClips()
        }
    }

    private fun showThemeSelectorDialog(anchorView: View? = binding.btnDrawerThemeSwitch) {
        VehicleQuickDialogs.showCockpitThemeDialog(
            context = this,
            prefs = prefs,
            anchorView = anchorView,
            onThemeSelected = { chosen ->
                activeTheme = chosen
                applyCockpitTheme()
                val snap = activeStateStore().current
                renderVehicleBadges(snap)
                renderShellChrome(snap)
                AppToast.show(this, "Tema ativado: ${chosen.titlePt}")
            }
        )
    }

    private fun confirmDeleteAllClips() {
        val mgr = activeManager()
        val clips = cachedClips.ifEmpty { mgr.listClips() }
        if (clips.isEmpty()) {
            AppToast.show(this, "Não há vídeos salvos para apagar.")
            return
        }
        val usedMb = clips.sumOf { it.sizeBytes } / (1024.0 * 1024.0)
        ObsidianDialogs.showConfirm(
            context = this,
            title = "Apagar todos os vídeos?",
            message = "Remover permanentemente ${clips.size} vídeo(s) (${"%.1f".format(ptBr, usedMb)} MB), incluindo clipes de loop e protegidos?",
            positiveText = "Apagar tudo",
            negativeText = "Cancelar",
            destructive = true
        ) {
            clearPlayer()
            lifecycleScope.launch {
                val (deleted, freedBytes) = withContext(Dispatchers.IO) {
                    companionService?.dashcamEngine?.deleteAllClipsSafely()
                        ?: mgr.deleteAllClips()
                }
                val freedMb = freedBytes / (1024.0 * 1024.0)
                refreshStorageAndClips()
                AppToast.show(this@SentryActivity, "$deleted vídeo(s) apagado(s) (${"%.1f".format(ptBr, freedMb)} MB liberados).")
            }
        }
    }

    // ------------------------------------------------------------------
    // Recordings Library & Reliable Maximized MP4 Player (TextureView)
    // ------------------------------------------------------------------

    private fun setupPlayerControls() {
        listOf(binding.pillFilterAll to 0, binding.pillFilterSentry to 1, binding.pillFilterLoop to 2).forEach { (pill, idx) ->
            pill.setOnClickListener {
                clipFilter = idx
                updateFilterPills()
                renderClipsList(cachedClips)
            }
        }
        binding.btnRefreshClips.setOnClickListener { refreshStorageAndClips() }
        binding.btnPruneLoops.setOnClickListener {
            lifecycleScope.launch {
                val pruned = withContext(Dispatchers.IO) {
                    activeManager().pruneOldClips()
                }
                refreshStorageAndClips()
                AppToast.show(
                    this@SentryActivity,
                    if (pruned > 0) "$pruned clipe(s) de loop removido(s) (protegidos mantidos)."
                    else "Dentro da quota (${formatQuotaLabel(prefs.dashcamMaxStorageMb)})."
                )
            }
        }

        binding.btnPlayerPlayPause.setOnClickListener {
            togglePlayPause()
            scheduleAutoHideChromeIfPlaying()
        }
        binding.btnPlayerRewind.setOnClickListener {
            seekByMs(-5_000)
            scheduleAutoHideChromeIfPlaying()
        }
        binding.btnPlayerForward.setOnClickListener {
            seekByMs(5_000)
            scheduleAutoHideChromeIfPlaying()
        }
        binding.btnPlayerMute.setOnClickListener {
            if (playerPrepared && !clipHasAudioTrack) {
                AppToast.show(this, "Esta gravação não possui faixa de áudio.")
                return@setOnClickListener
            }
            playerMuted = !playerMuted
            applyPlayerVolume()
            updateMuteButtonUi()
            scheduleAutoHideChromeIfPlaying()
        }

        binding.btnPlayerRetry.setOnClickListener {
            val clip = selectedClip ?: return@setOnClickListener
            selectAndLoadClip(clip, autoPlay = true, forcePlay = lastClipHadValidationFailure)
        }
        binding.btnPlayerErrorExternal.setOnClickListener { openSelectedClipExternal() }
        binding.btnPlayerErrorDelete.setOnClickListener { confirmDeleteSelectedClip() }

        binding.sbPlayerProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && playerPrepared) {
                    binding.tvPlayerCurrentTime.text = formatDurationMs(progress)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeekingPlayer = true
                cancelAutoHideChrome()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                if (playerPrepared && seekBar != null) {
                    runCatching { mediaPlayer?.seekTo(seekBar.progress) }
                }
                isSeekingPlayer = false
                scheduleAutoHideChromeIfPlaying()
            }
        })

        binding.btnClipProtect.setOnClickListener {
            val clip = selectedClip ?: return@setOnClickListener
            if (clip.isSentry) {
                AppToast.show(this, "Este clipe já está protegido.")
                return@setOnClickListener
            }
            binding.btnClipProtect.isEnabled = false
            lifecycleScope.launch {
                val promoted = withContext(Dispatchers.IO) {
                    activeManager().promoteClipToSentry(File(clip.path), label = "protected")
                }
                binding.btnClipProtect.isEnabled = true
                if (promoted != null) {
                    AppToast.show(this@SentryActivity, "Protegido: ${promoted.name}")
                    refreshStorageAndClips()
                } else {
                    AppToast.show(this@SentryActivity, "Erro ao proteger clipe.")
                }
            }
        }
        binding.btnClipShare.setOnClickListener { shareSelectedClip() }
        binding.btnClipExternal.setOnClickListener { openSelectedClipExternal() }
        binding.btnClipDelete.setOnClickListener { confirmDeleteSelectedClip() }
    }

    private fun shareSelectedClip() {
        val clip = selectedClip ?: return
        val file = File(clip.path)
        if (!file.exists() || file.length() <= 0L) {
            AppToast.show(this, "Arquivo indisponível ou vazio.")
            return
        }
        val uri = runCatching {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        }.getOrElse {
            AppToast.show(this, "Não foi possível gerar link seguro para compartilhar.")
            return
        }
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(share, "Compartilhar gravação")) }.onFailure {
            AppToast.show(this, "Salvo em: ${file.absolutePath}")
        }
    }

    private fun openSelectedClipExternal() {
        val clip = selectedClip ?: return
        val file = File(clip.path)
        if (!file.exists() || file.length() <= 0L) {
            AppToast.show(this, "Arquivo indisponível ou vazio.")
            return
        }
        val uri = runCatching {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        }.getOrElse {
            AppToast.show(this, "Erro ao preparar arquivo para player externo.")
            return
        }
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(view) }.onFailure {
            AppToast.show(this, "Nenhum player MP4 externo instalado na central.")
        }
    }

    private fun confirmDeleteSelectedClip() {
        val clip = selectedClip ?: return
        ObsidianDialogs.showConfirm(
            context = this,
            title = "Excluir gravação?",
            message = "Remover permanentemente ${clip.name} (${clip.formattedSize()})?",
            positiveText = "Excluir",
            negativeText = "Cancelar",
            destructive = true
        ) {
            lifecycleScope.launch {
                val deleted = withContext(Dispatchers.IO) {
                    activeManager().deleteClip(clip.path)
                }
                if (deleted) {
                    clearPlayer()
                    AppToast.show(this@SentryActivity, "Gravação excluída.")
                    refreshStorageAndClips()
                } else {
                    AppToast.show(this@SentryActivity, "Erro ao excluir gravação.")
                }
            }
        }
    }

    private fun refreshStorageAndClips() {
        refreshClipsJob?.cancel()
        refreshClipsJob = lifecycleScope.launch {
            val mgr = activeManager()
            val clips = withContext(Dispatchers.IO) { mgr.listClips() }
            if (isFinishing || isDestroyed) return@launch
            cachedClips = clips
            cachedClipsCount = clips.size
            val invalidCount = clips.count { !it.isValidMp4 }
            val usedMb = clips.sumOf { it.sizeBytes } / (1024.0 * 1024.0)
            val quota = prefs.dashcamMaxStorageMb
            val pct = ((usedMb / quota.coerceAtLeast(1)) * 100.0).roundToInt().coerceIn(0, 100)
            val overFlag = if (usedMb > quota) " ⚠" else ""
            val invalidNote = if (invalidCount > 0) " · $invalidCount inválido(s)" else ""

            binding.pbStorageUsage.progress = pct
            binding.tvStorageSummary.text =
                "${"%.1f".format(ptBr, usedMb)} / $quota MB$overFlag · Viagem contínua (máx. ${DashcamSentryManager.formatFileLimitGb(quota)}/arq.)"
            binding.btnSentryQuickClips.text = "Abrir gravações (${clips.size})"
            binding.btnViewRecordings.text = if (clips.isNotEmpty()) "Gravações (${clips.size})" else getString(R.string.sentry_tab_recordings)
            binding.tvLibraryHeader.text = "Gravações (${clips.size})"
            binding.tvLibraryStorage.text = "Uso: ${"%.1f".format(ptBr, usedMb)} / $quota MB$overFlag$invalidNote"
            updateDrawerToggleButton()
            renderShellChrome(activeStateStore().current)

            updateFilterPills()
            renderClipsList(clips)
        }
    }

    private fun updateFilterPills() {
        val isOcean = isOceanTheme()
        val p = ObsidianTokens.palette(activeTheme)
        listOf(binding.pillFilterAll to 0, binding.pillFilterSentry to 1, binding.pillFilterLoop to 2).forEach { (pill, idx) ->
            val active = clipFilter == idx
            if (active) {
                pill.setBackgroundResource(if (isOcean) R.drawable.bg_ocean_pill_cyan else R.drawable.bg_seg_active)
                pill.setTextColor(if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.ON_PRIMARY)
            } else {
                pill.setBackgroundResource(p.secondaryBtnDrawableRes)
                pill.setTextColor(p.onSurfaceVariant)
            }
        }
    }

    private fun renderClipsList(allClips: List<ClipItem>) {
        val container = binding.clipsListContainer
        container.removeAllViews()
        val filtered = when (clipFilter) {
            1 -> allClips.filter { it.isSentry }
            2 -> allClips.filter { !it.isSentry }
            else -> allClips
        }
        val p = ObsidianTokens.palette(activeTheme)
        if (filtered.isEmpty()) {
            container.addView(TextView(this).apply {
                text = when (clipFilter) {
                    1 -> "Nenhum clipe protegido salvo ainda."
                    2 -> "Nenhum clipe de loop gravado ainda."
                    else -> "Nenhuma gravação ainda. Ative 'Gravar ao dirigir (D → P)' e dirija, ou toque em '● Proteger'."
                }
                setTextColor(p.onSurfaceVariant)
                textSize = 12.5f
                setPadding(
                    HmiUiUtils.dp(this@SentryActivity, 8),
                    HmiUiUtils.dp(this@SentryActivity, 20),
                    HmiUiUtils.dp(this@SentryActivity, 8),
                    HmiUiUtils.dp(this@SentryActivity, 20)
                )
            })
            return
        }

        filtered.forEach { clip ->
            val isSelected = selectedClip?.path == clip.path
            val badge = if (clip.isSentry) "PROTEGIDO" else "LOOP"
            val badgeColor = when {
                !clip.isValidMp4 -> ObsidianTokens.ERROR
                clip.isSentry -> ObsidianTokens.SECONDARY
                isOceanTheme() -> ObsidianTokens.OCEAN_CYAN
                else -> ObsidianTokens.EV_CYAN
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                alpha = if (clip.isValidMp4) 1f else 0.78f
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = HmiUiUtils.dpF(this@SentryActivity, if (isOceanTheme()) 12f else 8f)
                    setColor(
                        when {
                            isSelected && isOceanTheme() -> 0x3322D3EE
                            isSelected -> 0x224EDEA3
                            !clip.isValidMp4 -> 0x2493000A
                            isOceanTheme() -> 0x20FFFFFF
                            else -> ObsidianTokens.SURFACE_LOW
                        }
                    )
                    setStroke(
                        HmiUiUtils.dp(this@SentryActivity, if (isSelected) 2 else 1),
                        if (isSelected) badgeColor
                        else if (!clip.isValidMp4) 0x66FFB4AB
                        else if (isOceanTheme()) 0x2694D2FF
                        else ObsidianTokens.OUTLINE_VARIANT
                    )
                }
                setPadding(
                    HmiUiUtils.dp(this@SentryActivity, 12),
                    HmiUiUtils.dp(this@SentryActivity, 10),
                    HmiUiUtils.dp(this@SentryActivity, 12),
                    HmiUiUtils.dp(this@SentryActivity, 10)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = HmiUiUtils.dp(this@SentryActivity, 8) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    // Collapse the drawer so the selected video immediately plays maximized
                    setDrawer(DrawerKind.NONE)
                    selectAndLoadClip(clip, autoPlay = true)
                }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this).apply {
                text = badge
                setTextColor(if (clip.isSentry) ObsidianTokens.SECONDARY else if (isOceanTheme()) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.EV_CYAN)
                textSize = 10f
                typeface = HmiFonts.SANS_BOLD
            })
            if (clip.hasAudio) {
                topRow.addView(TextView(this).apply {
                    text = " · ${getString(R.string.sentry_badge_audio)}"
                    setTextColor(p.mint)
                    textSize = 10f
                    typeface = HmiFonts.SANS_BOLD
                })
            }
            if (!clip.isValidMp4) {
                topRow.addView(TextView(this).apply {
                    text = " · ${getString(R.string.sentry_badge_invalid)}"
                    setTextColor(ObsidianTokens.ERROR)
                    textSize = 10f
                    typeface = HmiFonts.SANS_BOLD
                })
            }
            val durSuffix = if (clip.durationMs > 0L) " · ${formatDurationMs(clip.durationMs.toInt())}" else ""
            topRow.addView(TextView(this).apply {
                text = " · ${dateTimeFmt.format(Date(clip.timestampMs))}$durSuffix · ${clip.formattedSize()}"
                setTextColor(p.onSurfaceVariant)
                textSize = 10.5f
                typeface = HmiFonts.MONO_REGULAR
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            card.addView(topRow)

            card.addView(TextView(this).apply {
                text = clip.name
                setTextColor(p.onSurface)
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, HmiUiUtils.dp(this@SentryActivity, 4), 0, 0)
            })

            container.addView(card)
        }
    }

    private fun selectAndLoadClip(clip: ClipItem, autoPlay: Boolean, forcePlay: Boolean = false) {
        selectedClip = clip
        clipHasAudioTrack = clip.hasAudio
        lastClipHadValidationFailure = false
        releaseMediaPlayer()
        pendingPlayClip = null
        pendingForcePlay = false

        binding.tvPlayerClipTitle.text = clip.name
        val audioTag = if (clip.hasAudio) " · Áudio" else ""
        binding.tvPlayerClipMeta.text = "${dateTimeFmt.format(Date(clip.timestampMs))} · ${clip.formattedSize()}$audioTag"
        binding.tvPlayerBadge.text = when {
            !clip.isValidMp4 -> getString(R.string.sentry_badge_invalid)
            clip.isSentry -> "PROTEGIDO"
            else -> "LOOP"
        }
        binding.tvPlayerBadge.setTextColor(
            when {
                !clip.isValidMp4 -> ObsidianTokens.ERROR
                clip.isSentry -> ObsidianTokens.SECONDARY
                isOceanTheme() -> ObsidianTokens.OCEAN_CYAN
                else -> ObsidianTokens.EV_CYAN
            }
        )
        binding.btnClipProtect.visibility = if (clip.isSentry) View.GONE else View.VISIBLE
        binding.sbPlayerProgress.progress = 0
        binding.tvPlayerCurrentTime.text = "00:00"
        binding.tvPlayerTotalTime.text = if (clip.durationMs > 0L) formatDurationMs(clip.durationMs.toInt()) else "00:00"
        updateMuteButtonUi()

        val file = File(clip.path)
        if (!file.exists() || file.length() <= 0L) {
            showPlayerState(
                message = "Arquivo indisponível ou vazio.",
                detail = clip.name,
                loading = false,
                showActions = true,
                retryLabel = getString(R.string.sentry_player_retry)
            )
            renderClipsList(cachedClips)
            return
        }

        if (autoPlay) {
            startMediaPlayer(clip, forcePlay = forcePlay)
        }
        renderClipsList(cachedClips)
    }

    private fun startMediaPlayer(clip: ClipItem, forcePlay: Boolean) {
        val file = File(clip.path)
        if (!forcePlay) {
            showPlayerState(
                message = "Validando gravação…",
                detail = clip.name,
                loading = true,
                showActions = false
            )
            val requestedPath = clip.path
            lifecycleScope.launch {
                val info = withContext(Dispatchers.IO) { Mp4Validator.inspect(file) }
                if (isFinishing || isDestroyed || selectedClip?.path != requestedPath) return@launch
                if (!info.isValid) {
                    lastClipHadValidationFailure = true
                    showPlayerState(
                        message = "Gravação inválida ou legado não suportado.",
                        detail = "${info.reason.ifBlank { "cabeçalho MP4 ausente/corrompido" }} · ${clip.formattedSize()}",
                        loading = false,
                        showActions = true,
                        retryLabel = getString(R.string.sentry_player_force_try)
                    )
                    return@launch
                }
                clipHasAudioTrack = info.hasAudio
                updateMuteButtonUi()
                startMediaPlayerValidated(clip, file, forcePlay = false)
            }
            return
        }
        startMediaPlayerValidated(clip, file, forcePlay = true)
    }

    private fun startMediaPlayerValidated(clip: ClipItem, file: File, forcePlay: Boolean) {
        val surface = playerSurface
        if (surface == null) {
            if (!binding.tvClipPlayer.isAvailable) {
                pendingPlayClip = clip
                pendingForcePlay = forcePlay
                showPlayerState(
                    message = "Preparando tela de vídeo…",
                    detail = null,
                    loading = true,
                    showActions = false
                )
                return
            }
            val st = binding.tvClipPlayer.surfaceTexture ?: return
            playerSurface = Surface(st)
        }

        showPlayerState(
            message = "Carregando gravação…",
            detail = clip.name,
            loading = true,
            showActions = false
        )

        val gen = ++playerGen
        val mp = MediaPlayer()
        mediaPlayer = mp
        val preparedOk = runCatching {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            val fdSet = runCatching {
                FileInputStream(file).use { fis ->
                    mp.setDataSource(fis.fd)
                }
            }.isSuccess
            if (!fdSet) {
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                mp.setDataSource(this, uri)
            }
            playerSurface?.let { mp.setSurface(it) }
            mp.isLooping = false

            mp.setOnVideoSizeChangedListener { _, w, h ->
                if (gen != playerGen) return@setOnVideoSizeChangedListener
                if (w > 0 && h > 0) {
                    videoWidth = w
                    videoHeight = h
                    applyPlayerScaleTransform()
                }
            }
            mp.setOnInfoListener { _, what, _ ->
                if (gen != playerGen) return@setOnInfoListener false
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> binding.pbPlayerLoading.visibility = View.VISIBLE
                    MediaPlayer.MEDIA_INFO_BUFFERING_END,
                    MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                        binding.pbPlayerLoading.visibility = View.GONE
                        binding.playerEmptyState.visibility = View.GONE
                        binding.vPlayerBackdrop.visibility = View.GONE
                        binding.tvClipPlayer.alpha = 1f
                    }
                }
                false
            }
            mp.setOnPreparedListener { readyMp ->
                if (gen != playerGen || isFinishing || isDestroyed) return@setOnPreparedListener
                playerPrepared = true
                videoWidth = readyMp.videoWidth.coerceAtLeast(videoWidth)
                videoHeight = readyMp.videoHeight.coerceAtLeast(videoHeight)
                applyPlayerScaleTransform()

                clipHasAudioTrack = detectAudioTrack(readyMp, clip.hasAudio)
                updateMuteButtonUi()
                applyPlayerVolume()

                val dur = runCatching { readyMp.duration }.getOrDefault(0).coerceAtLeast(0)
                if (dur > 0) {
                    binding.sbPlayerProgress.max = dur
                    binding.tvPlayerTotalTime.text = formatDurationMs(dur)
                }
                binding.tvClipPlayer.alpha = 1f
                binding.vPlayerBackdrop.visibility = View.GONE
                binding.playerEmptyState.visibility = View.GONE
                binding.pbPlayerLoading.visibility = View.GONE

                requestPlaybackAudioFocus()
                runCatching { readyMp.start() }
                playerIsPlaying = runCatching { readyMp.isPlaying }.getOrDefault(false)
                updatePlayPauseButton()
                startPlayerProgressTicker()
                scheduleAutoHideChromeIfPlaying()
            }
            mp.setOnCompletionListener {
                if (gen != playerGen) return@setOnCompletionListener
                playerIsPlaying = false
                stopPlayerProgressTicker()
                cancelAutoHideChrome()
                val dur = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(binding.sbPlayerProgress.max)
                if (dur > 0) {
                    binding.sbPlayerProgress.max = dur
                    binding.sbPlayerProgress.progress = dur
                    binding.tvPlayerCurrentTime.text = formatDurationMs(dur)
                    binding.tvPlayerTotalTime.text = formatDurationMs(dur)
                }
                setChromeVisible(true)
                updatePlayPauseButton()
                abandonPlaybackAudioFocus()
            }
            mp.setOnErrorListener { _, what, extra ->
                if (gen != playerGen) return@setOnErrorListener true
                val detail = describeMediaError(what, extra)
                releaseMediaPlayer()
                lastClipHadValidationFailure = false
                showPlayerState(
                    message = "Não foi possível reproduzir este vídeo aqui.",
                    detail = detail,
                    loading = false,
                    showActions = true,
                    retryLabel = getString(R.string.sentry_player_retry)
                )
                setChromeVisible(true)
                true
            }
            mp.prepareAsync()
        }

        if (preparedOk.isFailure) {
            val errMsg = preparedOk.exceptionOrNull()?.message ?: "erro ao abrir arquivo"
            releaseMediaPlayer()
            showPlayerState(
                message = "Falha ao abrir o vídeo.",
                detail = errMsg,
                loading = false,
                showActions = true,
                retryLabel = getString(R.string.sentry_player_retry)
            )
            setChromeVisible(true)
        }
    }

    private fun detectAudioTrack(mp: MediaPlayer, fallbackHasAudio: Boolean): Boolean {
        val tracks = runCatching { mp.trackInfo }.getOrNull() ?: return fallbackHasAudio
        return tracks.any { it.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO } || fallbackHasAudio
    }

    private fun describeMediaError(what: Int, extra: Int): String {
        val wLabel = when (what) {
            MediaPlayer.MEDIA_ERROR_SERVER_DIED -> "servidor de mídia reiniciou"
            MediaPlayer.MEDIA_ERROR_UNKNOWN -> "erro de decodificação"
            else -> "erro $what"
        }
        val eLabel = when (extra) {
            MediaPlayer.MEDIA_ERROR_IO -> "falha de leitura do arquivo"
            MediaPlayer.MEDIA_ERROR_MALFORMED -> "MP4 corrompido ou incompleto"
            MediaPlayer.MEDIA_ERROR_UNSUPPORTED -> "codec ou formato não suportado"
            MediaPlayer.MEDIA_ERROR_TIMED_OUT -> "tempo esgotado"
            else -> "detalhe $extra"
        }
        return "$wLabel · $eLabel (what=$what, extra=$extra)"
    }

    private fun showPlayerState(
        message: String,
        detail: String?,
        loading: Boolean,
        showActions: Boolean,
        retryLabel: String = getString(R.string.sentry_player_retry)
    ) {
        binding.tvClipPlayer.alpha = 0f
        binding.vPlayerBackdrop.visibility = View.VISIBLE
        binding.playerEmptyState.visibility = View.VISIBLE
        binding.pbPlayerLoading.visibility = if (loading) View.VISIBLE else View.GONE
        binding.ivPlayerEmptyIcon.visibility = if (loading) View.GONE else View.VISIBLE
        binding.tvPlayerEmptyText.text = message
        if (!detail.isNullOrBlank()) {
            binding.tvPlayerErrorDetail.text = detail
            binding.tvPlayerErrorDetail.visibility = View.VISIBLE
        } else {
            binding.tvPlayerErrorDetail.visibility = View.GONE
        }
        binding.playerErrorActions.visibility = if (showActions) View.VISIBLE else View.GONE
        binding.btnPlayerRetry.text = retryLabel
    }

    private fun releaseMediaPlayer() {
        playerGen++
        stopPlayerProgressTicker()
        cancelAutoHideChrome()
        binding.tvClipPlayer.alpha = 0f
        binding.vPlayerBackdrop.visibility = View.VISIBLE
        val mp = mediaPlayer
        mediaPlayer = null
        playerPrepared = false
        playerIsPlaying = false
        playerDucked = false
        videoWidth = 0
        videoHeight = 0
        if (mp != null) {
            runCatching { mp.setOnPreparedListener(null) }
            runCatching { mp.setOnCompletionListener(null) }
            runCatching { mp.setOnErrorListener(null) }
            runCatching { mp.setOnInfoListener(null) }
            runCatching { mp.setOnVideoSizeChangedListener(null) }
            // Offload potentially blocking stop/reset/release from the UI thread.
            Thread({
                runCatching { if (mp.isPlaying) mp.stop() }
                runCatching { mp.reset() }
                runCatching { mp.release() }
            }, "SentryPlayerRelease").apply {
                isDaemon = true
                start()
            }
        }
        abandonPlaybackAudioFocus()
        updatePlayPauseButton()
    }

    private fun clearPlayer() {
        selectedClip = null
        pendingPlayClip = null
        pendingForcePlay = false
        clipHasAudioTrack = false
        releaseMediaPlayer()
        binding.tvClipPlayer.setTransform(null)
        showPlayerState(
            message = getString(R.string.sentry_player_empty),
            detail = null,
            loading = false,
            showActions = false
        )
        binding.tvPlayerClipTitle.text = "Nenhuma gravação selecionada"
        binding.tvPlayerClipMeta.text = ""
        binding.tvPlayerBadge.text = "PLAYER MP4"
        binding.sbPlayerProgress.progress = 0
        binding.tvPlayerCurrentTime.text = "00:00"
        binding.tvPlayerTotalTime.text = "00:00"
        binding.btnClipProtect.visibility = View.VISIBLE
        updateMuteButtonUi()
        updatePlayPauseButton()
    }

    private fun togglePlayPause() {
        val clip = selectedClip
        if (clip == null) {
            val first = cachedClips.firstOrNull()
            if (first != null) {
                setDrawer(DrawerKind.NONE)
                selectAndLoadClip(first, autoPlay = true)
            } else {
                AppToast.show(this, "Nenhuma gravação disponível.")
            }
            return
        }
        val mp = mediaPlayer
        if (!playerPrepared || mp == null) {
            selectAndLoadClip(clip, autoPlay = true, forcePlay = false)
            return
        }
        if (runCatching { mp.isPlaying }.getOrDefault(false)) {
            runCatching { mp.pause() }
            playerIsPlaying = false
            stopPlayerProgressTicker()
            cancelAutoHideChrome()
            abandonPlaybackAudioFocus()
        } else {
            requestPlaybackAudioFocus()
            applyPlayerVolume()
            runCatching { mp.start() }
            playerIsPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
            startPlayerProgressTicker()
            scheduleAutoHideChromeIfPlaying()
        }
        updatePlayPauseButton()
    }

    private fun pausePlayerIfPlaying() {
        val mp = mediaPlayer ?: return
        if (playerPrepared && runCatching { mp.isPlaying }.getOrDefault(false)) {
            runCatching { mp.pause() }
            playerIsPlaying = false
            stopPlayerProgressTicker()
            abandonPlaybackAudioFocus()
            updatePlayPauseButton()
        }
    }

    private fun seekByMs(deltaMs: Int) {
        val mp = mediaPlayer ?: return
        if (!playerPrepared) return
        val dur = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(0)
        val next = (runCatching { mp.currentPosition }.getOrDefault(0) + deltaMs).coerceIn(0, dur)
        runCatching { mp.seekTo(next) }
        binding.sbPlayerProgress.progress = next
        binding.tvPlayerCurrentTime.text = formatDurationMs(next)
    }

    private fun applyPlayerVolume() {
        val mp = mediaPlayer ?: return
        val gain = when {
            playerMuted || !clipHasAudioTrack -> 0f
            playerDucked -> 0.25f
            else -> 1f
        }
        runCatching { mp.setVolume(gain, gain) }
    }

    private fun updateMuteButtonUi() {
        val p = ObsidianTokens.palette(activeTheme)
        when {
            playerPrepared && !clipHasAudioTrack -> {
                binding.btnPlayerMute.text = getString(R.string.sentry_player_no_audio)
                binding.btnPlayerMute.setTextColor(p.onSurfaceVariant)
                binding.btnPlayerMute.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_sentry_volume_off, 0, 0, 0)
                TextViewCompat.setCompoundDrawableTintList(binding.btnPlayerMute, ColorStateList.valueOf(p.onSurfaceVariant))
            }
            playerMuted -> {
                binding.btnPlayerMute.text = getString(R.string.sentry_player_mute)
                binding.btnPlayerMute.setTextColor(ObsidianTokens.WARNING)
                binding.btnPlayerMute.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_sentry_volume_off, 0, 0, 0)
                TextViewCompat.setCompoundDrawableTintList(binding.btnPlayerMute, ColorStateList.valueOf(ObsidianTokens.WARNING))
            }
            else -> {
                binding.btnPlayerMute.text = getString(R.string.sentry_player_unmute)
                binding.btnPlayerMute.setTextColor(p.onSurface)
                binding.btnPlayerMute.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_nav_vol_up, 0, 0, 0)
                TextViewCompat.setCompoundDrawableTintList(binding.btnPlayerMute, ColorStateList.valueOf(p.onSurface))
            }
        }
    }

    private fun requestPlaybackAudioFocus() {
        if (!clipHasAudioTrack || playerMuted) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Unified AUDIOFOCUS_GAIN policy matching mobile ClipPlayerActivity.
                val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(audioFocusListener)
                    .build()
                    .also { audioFocusRequest = it }
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    audioFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }
        }
    }

    private fun abandonPlaybackAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(audioFocusListener)
            }
        }
    }

    private fun startPlayerProgressTicker() {
        mainHandler.removeCallbacks(playerProgressRunnable)
        mainHandler.post(playerProgressRunnable)
    }

    private fun stopPlayerProgressTicker() {
        mainHandler.removeCallbacks(playerProgressRunnable)
    }

    private fun updatePlayPauseButton() {
        binding.btnPlayerPlayPause.text = if (playerIsPlaying) "⏸ Pausar" else "▶ Reproduzir"
    }

    private fun formatDurationMs(ms: Int): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val m = totalSec / 60
        val s = totalSec % 60
        return "%02d:%02d".format(m, s)
    }

    private fun roundCameraCards() {
        val radius = HmiUiUtils.dpF(this, 6f)
        val provider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        listOf(
            binding.camCard1,
            binding.camCard2,
            binding.camCard3,
            binding.camCard4
        ).forEach { v ->
            v.outlineProvider = provider
            v.clipToOutline = true
        }
    }

    companion object {
        const val EXTRA_VIEW_RECORDINGS = HmiNavigator.EXTRA_VIEW_RECORDINGS
        private const val SENTRY_UI_PREFS = "sentry_ui_prefs"
        private const val KEY_SCALE_MODE = "scale_mode"
        private const val PLAYER_PROGRESS_INTERVAL_MS = 350L
        private const val TELEMETRY_HUD_INTERVAL_MS = 1_000L
        private const val AUTO_HIDE_CHROME_DELAY_MS = 4_000L
    }
}
