package br.com.songplus.companion.ui

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import br.com.songplus.companion.R
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.camera.AvmCameraBackend
import br.com.songplus.companion.camera.AvmFrameCropper
import br.com.songplus.companion.camera.AvmLivePreviewView
import br.com.songplus.companion.camera.AvmRecordingPipeline
import br.com.songplus.companion.camera.CameraLiveTelemetry
import br.com.songplus.companion.camera.ClipItem
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.databinding.ActivitySentryBinding
import br.com.songplus.companion.extras.VoiceCommandResult
import br.com.songplus.companion.extras.VoiceCommandRouter
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.CompanionService
import br.com.songplus.companion.split.FreeformSplitManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Dedicated top-level **Câmeras & Dashcam** HMI tab for zero-latency OpenGL ES 2.0 4-camera
 * live viewing, automatic D → P driving loop recording, and inline MP4 playback.
 *
 * Intentionally **never** gated on Park (P): live cameras work in P, R, N, and D.
 */
class SentryActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySentryBinding
    private lateinit var prefs: AppPrefs
    private lateinit var profileRepo: DriverProfileRepository
    private lateinit var splitPresetRepo: SplitPresetRepository
    private lateinit var localDashcamManager: DashcamSentryManager

    private var companionService: CompanionService? = null
    private var bound = false
    private val localStateStore = VehicleStateStore()

    private var activeTheme: CockpitTheme = CockpitTheme.OCEAN_SPATIAL
    private var showingRecordings = false
    private var focusedCameraIndex = 0 // 0 = 2x2 grid, 1..4 = single camera focus
    private var previewUserPaused = false
    private var previewHeldByActivity = false
    private var hasLiveVideo = false
    private var clipFilter = 0 // 0 = All, 1 = Protected, 2 = Loop
    private var selectedClip: ClipItem? = null
    private var syncingSwitches = false
    private var isSeekingPlayer = false
    private var playerPrepared = false
    private var playerIsPlaying = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ptBr = Locale("pt", "BR")
    private val dateTimeFmt = SimpleDateFormat("dd/MM HH:mm", ptBr)

    private var vehicleStateJob: Job? = null
    private var cameraStatusJob: Job? = null
    private var cameraTelemetryJob: Job? = null
    private var recordingFlagJob: Job? = null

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

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (prefs.geminiLiveEnabled && companionService != null) {
                openGeminiLiveDialog()
            } else {
                startVoiceCommand()
            }
        } else {
            AppToast.show(this, "Permissão de microfone necessária para voz.")
        }
    }

    private val playerProgressRunnable = object : Runnable {
        override fun run() {
            if (showingRecordings && playerPrepared && !isSeekingPlayer && !isFinishing && !isDestroyed) {
                val vv = binding.vvClipPlayer
                val dur = runCatching { vv.duration }.getOrDefault(0).coerceAtLeast(0)
                val pos = runCatching { vv.currentPosition }.getOrDefault(0).coerceIn(0, dur.coerceAtLeast(1))
                if (dur > 0) {
                    binding.sbPlayerProgress.max = dur
                    binding.sbPlayerProgress.progress = pos
                    binding.tvPlayerCurrentTime.text = formatDurationMs(pos)
                    binding.tvPlayerTotalTime.text = formatDurationMs(dur)
                }
                playerIsPlaying = runCatching { vv.isPlaying }.getOrDefault(false)
                updatePlayPauseButton()
            }
            mainHandler.postDelayed(this, 350L)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? CompanionService.LocalBinder ?: return
            val svc = binder.getService()
            companionService = svc
            bound = true
            svc.onActivityForeground()
            observeServiceFlows(svc)
            renderShellChrome(activeStateStore().current)
            refreshStorageAndClips()
            if (!showingRecordings) {
                attachLivePreviewIfAllowed()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            releaseLivePreviewIfHeld()
            cancelServiceJobs()
            companionService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySentryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        profileRepo = DriverProfileRepository(this)
        splitPresetRepo = SplitPresetRepository(this)
        localDashcamManager = DashcamSentryManager(this, prefs)
        activeTheme = prefs.activeCockpitTheme

        intent?.getBooleanExtra(EXTRA_VIEW_RECORDINGS, false)?.let {
            showingRecordings = it
        }

        setupLiveGpuView()
        roundCameraCards()
        setupShellControls()
        setupDashcamControls()
        setupPlayerControls()
        applyCockpitTheme()
        setViewMode(recordings = showingRecordings)
        renderShellChrome(activeStateStore().current)
        refreshStorageAndClips()
        syncControlsFromPrefs()
        updateCameraFocusUi()

        val svcIntent = Intent(this, CompanionService::class.java).apply {
            action = CompanionService.ACTION_START
        }
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, connection, BIND_AUTO_CREATE)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_VIEW_RECORDINGS, false) == true) {
            setViewMode(recordings = true)
        }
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
        renderShellChrome(activeStateStore().current)
        refreshStorageAndClips()
        if (!showingRecordings) {
            binding.avmLivePreview.visibility = View.VISIBLE
            binding.avmLivePreview.onHostResume()
            attachLivePreviewIfAllowed()
        }
        mainHandler.removeCallbacks(playerProgressRunnable)
        mainHandler.post(playerProgressRunnable)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(playerProgressRunnable)
        pausePlayerIfPlaying()
        releaseLivePreviewIfHeld()
        binding.avmLivePreview.onHostPause()
        companionService?.onActivityBackground()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(playerProgressRunnable)
        runCatching { binding.vvClipPlayer.stopPlayback() }
        releaseLivePreviewIfHeld()
        binding.avmLivePreview.release()
        cancelServiceJobs()
        if (bound) {
            runCatching { unbindService(connection) }
            bound = false
        }
        super.onDestroy()
    }

    private fun setupLiveGpuView() {
        binding.avmLivePreview.setGridHalfGapPx(HmiUiUtils.dpF(this, 4f))
        applyLensMode(AvmLivePreviewView.LensMode.fromPref(prefs.avmLensMode))
        binding.avmLivePreview.onFirstFrameRendered = {
            if (!isFinishing && !isDestroyed) {
                setLiveVideoSurfaceActive(true)
            }
        }
    }

    private fun applyLensMode(mode: AvmLivePreviewView.LensMode) {
        prefs.avmLensMode = mode.prefValue
        binding.avmLivePreview.setLensMode(mode)
        binding.btnLensMode.text = "Lente: ${mode.labelPt}"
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
        cornerRadius = HmiUiUtils.dpF(this@SentryActivity, 12f)
        setColor(Color.TRANSPARENT)
        setStroke(HmiUiUtils.dp(this@SentryActivity, 1), 0x3394D2FF)
    }

    private fun activeStateStore(): VehicleStateStore = companionService?.stateStore ?: localStateStore
    private fun activeManager(): DashcamSentryManager = companionService?.dashcamManager ?: localDashcamManager
    private fun isOceanTheme(): Boolean = activeTheme == CockpitTheme.OCEAN_SPATIAL

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun cancelServiceJobs() {
        vehicleStateJob?.cancel()
        cameraStatusJob?.cancel()
        cameraTelemetryJob?.cancel()
        recordingFlagJob?.cancel()
    }

    private fun observeServiceFlows(svc: CompanionService) {
        cancelServiceJobs()
        vehicleStateJob = lifecycleScope.launch {
            svc.stateStore.state.collectLatest { snap ->
                renderShellChrome(snap)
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
                refreshStorageAndClips()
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
    // Shell chrome & Dual Theme (Oceano Translúcido / Obsidian Graphite)
    // ------------------------------------------------------------------

    private fun setupShellControls() {
        val navCallbacks = HmiShellController.NavCallbacks(
            onCockpit = { HmiNavigator.navigate(this, HmiNavDestination.COCKPIT) },
            onWidgets = { HmiNavigator.navigate(this, HmiNavDestination.WIDGETS) },
            onClimate = { HmiNavigator.navigate(this, HmiNavDestination.CLIMATE) },
            onMap = { HmiNavigator.navigate(this, HmiNavDestination.MAP) },
            onSentry = { setViewMode(recordings = false) },
            onSettings = { HmiNavigator.navigate(this, HmiNavDestination.SETTINGS) },
            onCockpitLongPress = { showThemeSelectorDialog() },
            onCockpitLongPressAnchor = { anchor -> showThemeSelectorDialog(anchor) }
        )

        val topCallbacks = HmiShellController.TopBarCallbacks(
            nav = navCallbacks,
            onLeftPillClick = { triggerLiveTelemetrySync() },
            on12vSyncClick = { triggerLiveTelemetrySync() },
            onProfileClick = { showProfileSelectorDialog() },
            onProfileAnchorClick = { anchor -> showProfileSelectorDialog(anchor) },
            onVoiceClick = {
                if (prefs.geminiLiveEnabled && companionService != null) {
                    openGeminiLiveDialog()
                } else {
                    startVoiceCommand()
                }
            },
            onVoiceLongClick = { startVoiceCommand() }
        )

        val dockCallbacks = HmiShellController.DockCallbacks(
            onWindows = { VehicleQuickDialogs.showWindowsDialog(this, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onWindowsAnchor = { anchor -> VehicleQuickDialogs.showWindowsDialog(this, anchorView = anchor, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onSunroof = { VehicleQuickDialogs.showSunroofDialog(this, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onSunroofAnchor = { anchor -> VehicleQuickDialogs.showSunroofDialog(this, anchorView = anchor, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onTrunk = { runVehicleAction(VehicleAction.TRUNK_TOGGLE) },
            onLocks = {
                val locked = activeStateStore().current.doorsLocked
                runVehicleAction(if (locked) VehicleAction.DOORS_UNLOCK else VehicleAction.DOORS_LOCK)
            },
            onWaze = { launchPackage("com.waze") },
            onWazeLongClick = { openSplitComposer() },
            onYouTube = { launchPackage(FreeformSplitManager.resolveBestYouTubePackage(this)) },
            onToggleBassEq = {
                val next = !prefs.eqEnabled
                prefs.eqEnabled = next
                companionService?.audioManager?.setEnabled(next)
                renderShellChrome(activeStateStore().current)
                AppToast.show(this, if (next) "Bass Booster & EQ ATIVO" else "Bass Booster & EQ DESATIVADO")
            },
            onSplit = { openSplitComposer() }
        )

        HmiShellController.bindOceanTopBar(binding.oceanSentryHeader, topCallbacks)
        HmiShellController.bindObsidianTopBar(this, binding.obsidianTopBar, topCallbacks)
        HmiShellController.bindOceanFloatingDock(binding.oceanBottomDock, dockCallbacks)
        HmiShellController.bindObsidianFooterBar(this, binding.obsidianFooterBar, dockCallbacks)
    }

    private fun applyCockpitTheme() {
        val isOcean = isOceanTheme()
        val p = ObsidianTokens.palette(activeTheme)

        binding.sentryRoot.setBackgroundColor(p.stageBg)
        HmiNavigator.applyWindowBackground(this, p.stageBg)

        binding.ivOceanSentryBackdrop.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.vOceanSentryScrim.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.oceanTopBar.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.oceanFooterBar.visibility = if (isOcean) View.VISIBLE else View.GONE

        binding.obsidianTopBar.root.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianTopDivider.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianFooterBar.root.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianTopBar.obsidianTelemetryRightGroup.visibility = View.VISIBLE
        binding.obsidianTopBar.obsidianRouteActionsGroup.visibility = View.GONE

        listOf(
            binding.cameraStageCard,
            binding.cardSentryModes,
            binding.cardDashcamConfig,
            binding.cardClipPlayer,
            binding.cardClipsLibrary
        ).forEach { card ->
            card.setBackgroundResource(p.cardDrawableRes)
        }

        val badgeBg = if (isOcean) R.drawable.bg_ocean_pill_mint else R.drawable.bg_shortcut_tile_active
        val badgeFg = if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.PRIMARY
        binding.tvGearUnrestrictedBadge.setBackgroundResource(badgeBg)
        binding.tvGearUnrestrictedBadge.setTextColor(badgeFg)

        binding.tvSentryStatusStrip.setBackgroundResource(if (isOcean) R.drawable.bg_ocean_pill_ghost else R.drawable.bg_seg_container)
        binding.tvSentryStatusStrip.setTextColor(p.onSurfaceVariant)

        binding.btnSentrySaveEvent.setBackgroundResource(p.primaryBtnDrawableRes)
        binding.btnSentrySaveEvent.setTextColor(p.onPrimary)
        binding.btnPlayerPlayPause.setBackgroundResource(p.primaryBtnDrawableRes)
        binding.btnPlayerPlayPause.setTextColor(p.onPrimary)
        binding.btnBackToGrid.setBackgroundResource(p.primaryBtnDrawableRes)
        binding.btnBackToGrid.setTextColor(p.onPrimary)
        binding.btnGrantCameraPermission.setBackgroundResource(p.primaryBtnDrawableRes)
        binding.btnGrantCameraPermission.setTextColor(p.onPrimary)

        listOf(
            binding.btnLensMode,
            binding.btnCamSource,
            binding.btnTogglePreviewStream,
            binding.btnSentryQuickClips,
            binding.btnSegmentMinutes,
            binding.btnStorageQuota,
            binding.btnDeleteAllClipsLive,
            binding.btnDeleteAllClipsLibrary,
            binding.btnPlayerRewind,
            binding.btnPlayerForward,
            binding.btnClipProtect,
            binding.btnClipShare,
            binding.btnClipExternal,
            binding.btnClipDelete,
            binding.btnPruneLoops,
            binding.btnRefreshClips
        ).forEach { btn ->
            btn.setBackgroundResource(p.secondaryBtnDrawableRes)
        }

        styleViewSwitch()
        styleCameraModeButtons()
        updateFilterPills()
    }

    private fun activeProfileCode(): String {
        val all = profileRepo.loadAll()
        val active = profileRepo.getActive(prefs)
        val idx = all.indexOfFirst { it.id == active.id }.coerceAtLeast(0)
        return "P${idx + 1}"
    }

    private fun renderShellChrome(snapshot: VehicleSnapshot) {
        val code = activeProfileCode()
        HmiShellController.renderOceanTopBar(binding.oceanSentryHeader, HmiNavDestination.SENTRY, snapshot, code)
        HmiShellController.renderObsidianTopBar(binding.obsidianTopBar, HmiNavDestination.SENTRY, snapshot, code)
        HmiShellController.renderOceanFloatingDock(binding.oceanBottomDock, snapshot, prefs)
        HmiShellController.renderObsidianFooterBar(binding.obsidianFooterBar, prefs)

        val gearLabel = snapshot.gear.ifBlank { "P" }
        binding.tvGearUnrestrictedBadge.text = "$gearLabel · Livre em qualquer marcha"
        binding.obsidianTopBar.tvGreeting.text = "Câmeras 360° & Dashcam"
        binding.obsidianTopBar.tvLiveMotionStatus.text = "$gearLabel · GRAVAÇÃO LOOP EM D → P"

        updateDashcamStateBadge()
    }

    private fun setViewMode(recordings: Boolean) {
        showingRecordings = recordings
        binding.sentryLiveArea.visibility = if (recordings) View.GONE else View.VISIBLE
        binding.sentryRecordingsArea.visibility = if (recordings) View.VISIBLE else View.GONE
        styleViewSwitch()
        if (recordings) {
            // Pause & hide GLSurfaceView so it never z-fights with VideoView's SurfaceView
            releaseLivePreviewIfHeld()
            binding.avmLivePreview.onHostPause()
            binding.avmLivePreview.visibility = View.GONE
            refreshStorageAndClips()
        } else {
            pausePlayerIfPlaying()
            binding.avmLivePreview.visibility = View.VISIBLE
            binding.avmLivePreview.onHostResume()
            attachLivePreviewIfAllowed()
        }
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
    // Live Cameras & Driving Dashcam (D → P) Controls
    // ------------------------------------------------------------------

    private fun setupDashcamControls() {
        binding.btnViewLive.setOnClickListener { setViewMode(recordings = false) }
        binding.btnViewRecordings.setOnClickListener { setViewMode(recordings = true) }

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

        binding.switchDashcamLoop.setOnCheckedChangeListener { _, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            prefs.dashcamEnabled = checked
            reconcileEngineAfterToggle()
        }

        binding.btnSentrySaveEvent.setOnClickListener {
            val engine = companionService?.dashcamEngine
            if (engine == null) {
                AppToast.show(this, "Serviço de câmeras ainda inicializando…")
                return@setOnClickListener
            }
            val (_, msg) = engine.recordManualSentryClip()
            AppToast.show(this, msg)
            refreshStorageAndClips()
        }
        binding.btnSentryQuickClips.setOnClickListener { setViewMode(recordings = true) }

        binding.btnSegmentMinutes.setOnClickListener { showSegmentDurationDialog() }
        binding.btnStorageQuota.setOnClickListener { showStorageQuotaDialog() }
        binding.btnDeleteAllClipsLive.setOnClickListener { confirmDeleteAllClips() }
        binding.btnDeleteAllClipsLibrary.setOnClickListener { confirmDeleteAllClips() }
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
        binding.btnSegmentMinutes.text = "Segmento: ${prefs.dashcamSegmentMinutes} min"
        binding.btnStorageQuota.text = "Limite: ${formatQuotaLabel(prefs.dashcamMaxStorageMb)}"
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

    private fun showSegmentDurationDialog() {
        val values = listOf(1, 2, 3, 5)
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Duração de cada vídeo (loop)",
            subtitle = "Tamanho de cada segmento MP4 gravado ao dirigir",
            options = values.map { min ->
                ObsidianDialogs.Option(
                    title = "$min minuto${if (min > 1) "s" else ""}",
                    subtitle = if (min == 3) "Recomendado" else "Rotaciona a cada $min min em D",
                    selected = prefs.dashcamSegmentMinutes == min
                )
            },
            cancelText = "Fechar"
        ) { idx ->
            prefs.dashcamSegmentMinutes = values[idx]
            syncControlsFromPrefs()
            refreshStorageAndClips()
        }
    }

    private fun showStorageQuotaDialog() {
        val values = listOf(512, 1024, 2048, 4096, 8192)
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Limite de armazenamento do loop",
            subtitle = "Apaga os vídeos de loop mais antigos automaticamente ao atingir o limite",
            options = values.map { mb ->
                ObsidianDialogs.Option(
                    title = formatQuotaLabel(mb),
                    subtitle = if (mb == 2048) "Padrão recomendado" else "Máximo reservado para a Dashcam",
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

    private fun confirmDeleteAllClips() {
        val mgr = activeManager()
        val clips = mgr.listClips()
        if (clips.isEmpty()) {
            AppToast.show(this, "Não há vídeos salvos para apagar.")
            return
        }
        val usedMb = mgr.totalStorageBytes() / (1024.0 * 1024.0)
        ObsidianDialogs.showConfirm(
            context = this,
            title = "Apagar todos os vídeos?",
            message = "Remover permanentemente ${clips.size} vídeo(s) (${"%.1f".format(ptBr, usedMb)} MB), incluindo clipes de loop e protegidos?",
            positiveText = "Apagar tudo",
            negativeText = "Cancelar",
            destructive = true
        ) {
            clearPlayer()
            val (deleted, freedBytes) = companionService?.dashcamEngine?.deleteAllClipsSafely()
                ?: mgr.deleteAllClips()
            val freedMb = freedBytes / (1024.0 * 1024.0)
            refreshStorageAndClips()
            AppToast.show(this, "$deleted vídeo(s) apagado(s) (${"%.1f".format(ptBr, freedMb)} MB liberados).")
        }
    }

    // ------------------------------------------------------------------
    // Recordings Library & Inline MP4 Player
    // ------------------------------------------------------------------

    private fun setupPlayerControls() {
        listOf(binding.pillFilterAll to 0, binding.pillFilterSentry to 1, binding.pillFilterLoop to 2).forEach { (pill, idx) ->
            pill.setOnClickListener {
                clipFilter = idx
                updateFilterPills()
                renderClipsList(activeManager().listClips())
            }
        }
        binding.btnRefreshClips.setOnClickListener { refreshStorageAndClips() }
        binding.btnPruneLoops.setOnClickListener {
            val pruned = activeManager().pruneOldClips()
            refreshStorageAndClips()
            AppToast.show(
                this,
                if (pruned > 0) "$pruned clipe(s) de loop removido(s) (protegidos mantidos)."
                else "Dentro da quota (${formatQuotaLabel(prefs.dashcamMaxStorageMb)})."
            )
        }

        binding.btnPlayerPlayPause.setOnClickListener { togglePlayPause() }
        binding.btnPlayerRewind.setOnClickListener { seekByMs(-5_000) }
        binding.btnPlayerForward.setOnClickListener { seekByMs(5_000) }

        binding.sbPlayerProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && playerPrepared) {
                    binding.tvPlayerCurrentTime.text = formatDurationMs(progress)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeekingPlayer = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                if (playerPrepared && seekBar != null) {
                    runCatching { binding.vvClipPlayer.seekTo(seekBar.progress) }
                }
                isSeekingPlayer = false
            }
        })

        binding.vvClipPlayer.setOnPreparedListener { mp ->
            playerPrepared = true
            mp.isLooping = false
            binding.sbPlayerProgress.max = mp.duration.coerceAtLeast(1)
            binding.tvPlayerTotalTime.text = formatDurationMs(mp.duration)
            binding.playerEmptyState.visibility = View.GONE
            binding.vvClipPlayer.visibility = View.VISIBLE
            binding.vvClipPlayer.start()
            playerIsPlaying = true
            updatePlayPauseButton()
        }
        binding.vvClipPlayer.setOnCompletionListener {
            playerIsPlaying = false
            updatePlayPauseButton()
        }
        binding.vvClipPlayer.setOnErrorListener { _, _, _ ->
            playerPrepared = false
            playerIsPlaying = false
            binding.vvClipPlayer.visibility = View.GONE
            binding.playerEmptyState.visibility = View.VISIBLE
            binding.tvPlayerEmptyText.text = "Não foi possível reproduzir aqui. Tente 'Externo'."
            updatePlayPauseButton()
            true
        }

        binding.btnClipProtect.setOnClickListener {
            val clip = selectedClip ?: return@setOnClickListener
            if (clip.isSentry) {
                AppToast.show(this, "Este clipe já está protegido.")
                return@setOnClickListener
            }
            val promoted = activeManager().promoteClipToSentry(File(clip.path), label = "protected")
            if (promoted != null) {
                AppToast.show(this, "Protegido: ${promoted.name}")
                refreshStorageAndClips()
            } else {
                AppToast.show(this, "Erro ao proteger clipe.")
            }
        }
        binding.btnClipShare.setOnClickListener {
            val clip = selectedClip ?: return@setOnClickListener
            val file = File(clip.path)
            if (!file.exists()) {
                AppToast.show(this, "Arquivo não encontrado.")
                return@setOnClickListener
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { startActivity(Intent.createChooser(share, "Compartilhar gravação")) }.onFailure {
                AppToast.show(this, "Salvo em: ${file.absolutePath}")
            }
        }
        binding.btnClipExternal.setOnClickListener {
            val clip = selectedClip ?: return@setOnClickListener
            val file = File(clip.path)
            if (!file.exists()) {
                AppToast.show(this, "Arquivo não encontrado.")
                return@setOnClickListener
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { startActivity(view) }.onFailure {
                AppToast.show(this, "Nenhum player MP4 externo instalado na central.")
            }
        }
        binding.btnClipDelete.setOnClickListener {
            val clip = selectedClip ?: return@setOnClickListener
            ObsidianDialogs.showConfirm(
                context = this,
                title = "Excluir gravação?",
                message = "Remover permanentemente ${clip.name} (${clip.formattedSize()})?",
                positiveText = "Excluir",
                negativeText = "Cancelar",
                destructive = true
            ) {
                if (activeManager().deleteClip(clip.path)) {
                    clearPlayer()
                    AppToast.show(this, "Gravação excluída.")
                    refreshStorageAndClips()
                } else {
                    AppToast.show(this, "Erro ao excluir gravação.")
                }
            }
        }
    }

    private fun refreshStorageAndClips() {
        val mgr = activeManager()
        val clips = mgr.listClips()
        val usedMb = mgr.totalStorageBytes() / (1024.0 * 1024.0)
        val quota = prefs.dashcamMaxStorageMb
        val pct = ((usedMb / quota.coerceAtLeast(1)) * 100.0).roundToInt().coerceIn(0, 100)
        val overFlag = if (usedMb > quota) " ⚠" else ""

        binding.pbStorageUsage.progress = pct
        binding.tvStorageSummary.text =
            "${"%.1f".format(ptBr, usedMb)} / $quota MB$overFlag · Seg. ${prefs.dashcamSegmentMinutes} min"
        binding.btnSentryQuickClips.text = "Clipes (${clips.size})"
        binding.tvLibraryHeader.text = "Gravações (${clips.size})"
        binding.tvLibraryStorage.text = "Uso: ${"%.1f".format(ptBr, usedMb)} / $quota MB$overFlag"

        updateFilterPills()
        renderClipsList(clips)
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
                    else -> "Nenhuma gravação ainda. Ative 'Gravar ao dirigir (D → P)' e dirija, ou toque em 'Proteger clipe'."
                }
                setTextColor(p.onSurfaceVariant)
                textSize = 12.5f
                setPadding(HmiUiUtils.dp(this@SentryActivity, 8), HmiUiUtils.dp(this@SentryActivity, 20), HmiUiUtils.dp(this@SentryActivity, 8), HmiUiUtils.dp(this@SentryActivity, 20))
            })
            return
        }

        filtered.forEach { clip ->
            val isSelected = selectedClip?.path == clip.path
            val badge = if (clip.isSentry) "PROTEGIDO" else "LOOP"
            val badgeColor = if (clip.isSentry) ObsidianTokens.SECONDARY else if (isOceanTheme()) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.EV_CYAN
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = HmiUiUtils.dpF(this@SentryActivity, if (isOceanTheme()) 12f else 8f)
                    setColor(
                        when {
                            isSelected && isOceanTheme() -> 0x3322D3EE
                            isSelected -> 0x224EDEA3
                            isOceanTheme() -> 0x20FFFFFF
                            else -> ObsidianTokens.SURFACE_LOW
                        }
                    )
                    setStroke(
                        HmiUiUtils.dp(this@SentryActivity, if (isSelected) 2 else 1),
                        if (isSelected) badgeColor else if (isOceanTheme()) 0x2694D2FF else ObsidianTokens.OUTLINE_VARIANT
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
                setOnClickListener { selectAndLoadClip(clip, autoPlay = true) }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this).apply {
                text = badge
                setTextColor(badgeColor)
                textSize = 10f
                typeface = HmiFonts.SANS_BOLD
            })
            topRow.addView(TextView(this).apply {
                text = " · ${dateTimeFmt.format(Date(clip.timestampMs))} · ${clip.formattedSize()}"
                setTextColor(p.onSurfaceVariant)
                textSize = 11f
                typeface = HmiFonts.MONO_REGULAR
            })
            card.addView(topRow)

            card.addView(TextView(this).apply {
                text = clip.name
                setTextColor(p.onSurface)
                textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                setPadding(0, HmiUiUtils.dp(this@SentryActivity, 4), 0, 0)
            })

            container.addView(card)
        }
    }

    private fun selectAndLoadClip(clip: ClipItem, autoPlay: Boolean) {
        selectedClip = clip
        playerPrepared = false
        playerIsPlaying = false
        binding.tvPlayerClipTitle.text = clip.name
        binding.tvPlayerClipMeta.text = "${dateTimeFmt.format(Date(clip.timestampMs))} · ${clip.formattedSize()}"
        binding.tvPlayerBadge.text = if (clip.isSentry) "PROTEGIDO" else "LOOP"
        binding.tvPlayerBadge.setTextColor(
            if (clip.isSentry) ObsidianTokens.SECONDARY else if (isOceanTheme()) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.EV_CYAN
        )
        binding.btnClipProtect.visibility = if (clip.isSentry) View.GONE else View.VISIBLE
        binding.sbPlayerProgress.progress = 0
        binding.tvPlayerCurrentTime.text = "00:00"
        binding.tvPlayerTotalTime.text = "00:00"

        val file = File(clip.path)
        if (!file.exists() || file.length() <= 0L) {
            binding.vvClipPlayer.visibility = View.GONE
            binding.playerEmptyState.visibility = View.VISIBLE
            binding.tvPlayerEmptyText.text = "Arquivo indisponível ou vazio."
            renderClipsList(activeManager().listClips())
            return
        }

        if (autoPlay) {
            binding.playerEmptyState.visibility = View.GONE
            binding.vvClipPlayer.visibility = View.VISIBLE
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            binding.vvClipPlayer.setVideoURI(uri)
        }
        renderClipsList(activeManager().listClips())
    }

    private fun clearPlayer() {
        selectedClip = null
        playerPrepared = false
        playerIsPlaying = false
        runCatching { binding.vvClipPlayer.stopPlayback() }
        binding.vvClipPlayer.visibility = View.GONE
        binding.playerEmptyState.visibility = View.VISIBLE
        binding.tvPlayerEmptyText.text = "Selecione uma gravação ao lado para reproduzir"
        binding.tvPlayerClipTitle.text = "Nenhuma gravação selecionada"
        binding.tvPlayerClipMeta.text = ""
        binding.tvPlayerBadge.text = "PLAYER MP4"
        binding.sbPlayerProgress.progress = 0
        binding.tvPlayerCurrentTime.text = "00:00"
        binding.tvPlayerTotalTime.text = "00:00"
        binding.btnClipProtect.visibility = View.VISIBLE
        updatePlayPauseButton()
    }

    private fun togglePlayPause() {
        if (selectedClip == null) {
            val first = activeManager().listClips().firstOrNull()
            if (first != null) selectAndLoadClip(first, autoPlay = true)
            else AppToast.show(this, "Nenhuma gravação disponível.")
            return
        }
        if (!playerPrepared) {
            selectAndLoadClip(selectedClip!!, autoPlay = true)
            return
        }
        if (binding.vvClipPlayer.isPlaying) {
            binding.vvClipPlayer.pause()
            playerIsPlaying = false
        } else {
            binding.vvClipPlayer.start()
            playerIsPlaying = true
        }
        updatePlayPauseButton()
    }

    private fun pausePlayerIfPlaying() {
        if (playerPrepared && runCatching { binding.vvClipPlayer.isPlaying }.getOrDefault(false)) {
            runCatching { binding.vvClipPlayer.pause() }
            playerIsPlaying = false
            updatePlayPauseButton()
        }
    }

    private fun seekByMs(deltaMs: Int) {
        if (!playerPrepared) return
        val dur = runCatching { binding.vvClipPlayer.duration }.getOrDefault(0).coerceAtLeast(0)
        val next = (runCatching { binding.vvClipPlayer.currentPosition }.getOrDefault(0) + deltaMs).coerceIn(0, dur)
        runCatching { binding.vvClipPlayer.seekTo(next) }
        binding.sbPlayerProgress.progress = next
        binding.tvPlayerCurrentTime.text = formatDurationMs(next)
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
        val radius = HmiUiUtils.dpF(this, 12f)
        val provider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        listOf(
            binding.camCard1,
            binding.camCard2,
            binding.camCard3,
            binding.camCard4,
            binding.cameraFocusContainer
        ).forEach { v ->
            v.outlineProvider = provider
            v.clipToOutline = true
        }
    }

    // ------------------------------------------------------------------
    // Shared Shell Actions (same as RouteMapActivity / LauncherActivity)
    // ------------------------------------------------------------------

    private fun runVehicleAction(action: VehicleAction) {
        val svc = companionService
        if (svc == null) {
            AppToast.show(this, "Serviço conectando ao veículo…")
            return
        }
        lifecycleScope.launch {
            val report = svc.vehicleController.executeAction(action)
            renderShellChrome(svc.stateStore.current)
            AppToast.show(this@SentryActivity, report.summary)
        }
    }

    private fun triggerLiveTelemetrySync() {
        val svc = companionService ?: return
        lifecycleScope.launch {
            val r = svc.refreshLiveTelemetryNow(priority = true)
            renderShellChrome(svc.stateStore.current)
            AppToast.show(this@SentryActivity, "Telemetria: SoC ${r.socPercent ?: "--"}% · ${svc.stateStore.current.gear}")
        }
    }

    private fun showProfileSelectorDialog(anchor: View? = null) {
        VehicleQuickDialogs.showDriverProfileDialog(
            context = this,
            scope = lifecycleScope,
            prefs = prefs,
            profileRepo = profileRepo,
            companionService = companionService,
            anchorView = anchor
        ) { _, summary ->
            renderShellChrome(activeStateStore().current)
            summary?.let { AppToast.show(this, it) }
        }
    }

    private fun showThemeSelectorDialog(anchor: View? = null) {
        VehicleQuickDialogs.showCockpitThemeDialog(
            context = this,
            prefs = prefs,
            anchorView = anchor,
            onThemeSelected = { chosen ->
                activeTheme = chosen
                applyCockpitTheme()
                renderShellChrome(activeStateStore().current)
                AppToast.show(this, "Tema ativado: ${chosen.titlePt}")
            }
        )
    }

    private fun openSplitComposer() {
        SplitDialogs.showSplitComposerDialog(
            context = this,
            prefs = prefs,
            splitPresetRepo = splitPresetRepo
        ) { pkg1, pkg2, ratio, orientation ->
            prefs.app1Package = pkg1
            prefs.app2Package = pkg2
            prefs.splitRatioPercent = ratio
            prefs.splitOrientation = orientation
            renderShellChrome(activeStateStore().current)
            val svc = companionService ?: return@showSplitComposerDialog
            lifecycleScope.launch {
                val res = svc.splitManager.launchCustomSplit(
                    app1Pkg = pkg1,
                    app2Pkg = pkg2,
                    ratioPercent = ratio,
                    orientation = orientation,
                    customApp1Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp1CustomBounds else null,
                    customApp2Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp2CustomBounds else null
                )
                AppToast.show(this@SentryActivity, res.message.lines().firstOrNull().orEmpty().ifBlank { "Split iniciado." })
            }
        }
    }

    private fun launchPackage(pkg: String) {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            AppToast.show(this, "App não instalado: $pkg")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }.onFailure {
            AppToast.show(this, "Erro ao abrir $pkg")
        }
    }

    private fun openGeminiLiveDialog() {
        val svc = companionService ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        GeminiLiveDialog.show(this, svc.geminiLiveManager, svc.stateStore.state) { reason ->
            AppToast.show(this, reason)
        }
    }

    private fun startVoiceCommand() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        VoiceCommandRouter.startListening(
            context = this,
            onResult = { spoken ->
                when (val result = VoiceCommandRouter.route(spoken)) {
                    is VoiceCommandResult.Action -> {
                        AppToast.show(this, result.spokenConfirmation)
                        runVehicleAction(result.action)
                    }
                    is VoiceCommandResult.Climate -> {
                        AppToast.show(this, result.spokenConfirmation)
                        val svc = companionService
                        if (svc != null) {
                            lifecycleScope.launch {
                                val report = svc.vehicleController.executeClimateCommand(result.command)
                                renderShellChrome(svc.stateStore.current)
                                AppToast.show(this@SentryActivity, report.summary)
                            }
                        }
                    }
                    is VoiceCommandResult.Split -> {
                        AppToast.show(this, result.spokenConfirmation)
                        companionService?.ttsManager?.speakIfEnabled(result.spokenConfirmation)
                        val preset = splitPresetRepo.loadAll().firstOrNull()
                        val svc = companionService
                        if (svc != null) {
                            lifecycleScope.launch {
                                val res = if (preset != null) svc.splitManager.launchPreset(preset) else svc.splitManager.launchCustomSplit()
                                AppToast.show(this@SentryActivity, res.message)
                            }
                        }
                    }
                    is VoiceCommandResult.BassToggle -> {
                        prefs.eqEnabled = result.enabled
                        companionService?.audioManager?.setEnabled(result.enabled)
                        renderShellChrome(activeStateStore().current)
                        AppToast.show(this, result.spokenConfirmation)
                        companionService?.ttsManager?.speakIfEnabled(result.spokenConfirmation)
                    }
                    is VoiceCommandResult.SentryToggle -> {
                        prefs.dashcamEnabled = result.enabled
                        syncControlsFromPrefs()
                        reconcileEngineAfterToggle()
                        val msg = if (result.enabled) "Dashcam armada para gravar ao dirigir (D → P)." else "Dashcam desligada."
                        AppToast.show(this, msg)
                        companionService?.ttsManager?.speakIfEnabled(msg)
                    }
                    is VoiceCommandResult.Unknown -> AppToast.show(this, "Comando não reconhecido: '${result.rawText}'")
                }
            },
            onError = { msg -> AppToast.show(this, msg) }
        )
    }

    companion object {
        const val EXTRA_VIEW_RECORDINGS = "extra_view_recordings"
    }
}
