package br.com.songplus.companion.launcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.os.IBinder
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import br.com.songplus.companion.R
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.data.DockActionType
import br.com.songplus.companion.data.DockItem
import br.com.songplus.companion.data.DockRepository
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.LayoutContext
import br.com.songplus.companion.data.SplitPreset
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.SunroofState
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.TripTotals
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.data.WindowState
import br.com.songplus.companion.databinding.ActivityLauncherBinding
import br.com.songplus.companion.extras.ExtendedVoiceIntent
import br.com.songplus.companion.extras.VoiceCommandResult
import br.com.songplus.companion.extras.VoiceCommandRouter
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.CompanionService
import br.com.songplus.companion.split.FreeformSplitManager
import br.com.songplus.companion.ui.ActionPopover
import br.com.songplus.companion.ui.AppToast
import br.com.songplus.companion.ui.ClimateAndSeatsController
import br.com.songplus.companion.ui.ClimateAndSeatsDialog
import br.com.songplus.companion.ui.ConsumptionExportFormat
import br.com.songplus.companion.ui.GeminiLiveDialog
import br.com.songplus.companion.ui.HmiFonts
import br.com.songplus.companion.ui.HmiNavDestination
import br.com.songplus.companion.ui.HmiNavigator
import br.com.songplus.companion.ui.HmiRoute
import br.com.songplus.companion.ui.HmiShellController
import br.com.songplus.companion.ui.HmiUiUtils
import br.com.songplus.companion.ui.ObsidianDialogs
import br.com.songplus.companion.ui.ObsidianTokens
import br.com.songplus.companion.ui.OceanClimateAndSeatsController
import br.com.songplus.companion.ui.OtaUpdateDialog
import br.com.songplus.companion.ui.SplitDialogs
import br.com.songplus.companion.ui.TelemetryFreshness
import br.com.songplus.companion.ui.TripDialogs
import br.com.songplus.companion.ui.VehicleQuickDialogs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale

/**
 * Dual-Template Home Launcher (Oceano Translúcido & Obsidian Graphite) +
 * Customizable Widgets Board + Integrated Dual-Zone Climate & Seats
 * for BYD Song Plus DM-i 2024 (DiLink 3.0 · 13.1.32.2608).
 */
class LauncherActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLauncherBinding
    private lateinit var prefs: AppPrefs
    private lateinit var widgetRepo: WidgetRepository
    private lateinit var profileRepo: DriverProfileRepository
    private lateinit var splitPresetRepo: SplitPresetRepository
    private lateinit var dockRepo: DockRepository
    private lateinit var tripRepo: TripAndBatteryRepository
    private lateinit var adapter: LauncherWidgetAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper

    private enum class HomeSection {
        COCKPIT, WIDGETS, CLIMATE;

        fun toNavDestination(): HmiNavDestination = when (this) {
            COCKPIT -> HmiNavDestination.COCKPIT
            WIDGETS -> HmiNavDestination.WIDGETS
            CLIMATE -> HmiNavDestination.CLIMATE
        }
    }

    private var currentContext: LayoutContext = LayoutContext.PARKED
    private val localStateStore = VehicleStateStore()
    private var activeSection: HomeSection = HomeSection.COCKPIT
    private var activeTheme: CockpitTheme = CockpitTheme.OCEAN_SPATIAL
    private var oceanAutonomyExpanded: Boolean = true
    private var roadModePreview: Boolean = false
    private var lastDisplayedRoadMode: Boolean = false
    private var lastRoadTransitionMs: Long = 0L
    private val inFlightActions = mutableSetOf<VehicleAction>()
    private enum class WazeHomePreset { NONE, HOME, WORK, CHARGE }
    private var selectedWazePreset: WazeHomePreset = WazeHomePreset.NONE
    private var oceanYtPlayingOverride: Boolean? = null
    private lateinit var climateController: ClimateAndSeatsController
    private lateinit var oceanClimateController: OceanClimateAndSeatsController

    private var companionService: CompanionService? = null
    private var bound = false
    private var isResumed = false
    private var serviceForegroundNotified = false
    private var isManualSyncRunning = false
    private val ptBr = Locale("pt", "BR")
    private val viewBgCache = java.util.IdentityHashMap<View, Int>()
    private var widgetsAdapterDirty = false
    private val viewTextColorCache = java.util.IdentityHashMap<TextView, Int>()
    private var telemetryPollJob: Job? = null
    private var stateObserverJob: Job? = null
    private var tripStartObserverJob: Job? = null
    private var tripSummaryObserverJob: Job? = null
    private var bootVoiceObserverJob: Job? = null
    private var mediaObserverJob: Job? = null

    private val recordAudioPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            openGeminiLiveDialog()
        } else {
            toast("Permissão de microfone negada — usando voz offline.", AppToast.Severity.WARNING)
            startVoiceCommand()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? CompanionService.LocalBinder ?: return
            val svc = binder.getService()
            companionService = svc
            bound = true
            if (isResumed && !serviceForegroundNotified) {
                svc.onActivityForeground()
                serviceForegroundNotified = true
            }
            observeState()
            renderHeroSnapshot(activeStateStore().current)
            if (activeSection == HomeSection.WIDGETS) {
                adapter.refreshDynamic()
                widgetsAdapterDirty = false
            } else {
                widgetsAdapterDirty = true
            }
            startClockRefresh()
            maybeShowPendingTripSummary()
            maybeStartPendingBootVoiceGreeting()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            stateObserverJob?.cancel()
            tripStartObserverJob?.cancel()
            tripSummaryObserverJob?.cancel()
            bootVoiceObserverJob?.cancel()
            mediaObserverJob?.cancel()
            telemetryPollJob?.cancel()
            serviceForegroundNotified = false
            companionService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLauncherBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.vehicleStageCard.outlineProvider = ViewOutlineProvider.BACKGROUND
        binding.vehicleStageCard.clipToOutline = true

        // Make the Road HUD's included nav pill sit flush without a nested capsule border
        binding.oceanRoadNavPill.root.background = null
        binding.oceanRoadNavPill.root.setPadding(0, 0, 0, 0)

        prefs = AppPrefs(this)
        activeTheme = prefs.activeCockpitTheme
        widgetRepo = WidgetRepository(this)
        profileRepo = DriverProfileRepository(this)
        splitPresetRepo = SplitPresetRepository(this)
        dockRepo = DockRepository(this)
        tripRepo = TripAndBatteryRepository(this, prefs)

        currentContext = LayoutContext.fromName(
            intent?.getStringExtra("layout_context") ?: prefs.activeLayoutContext
        )

        val svcIntent = Intent(this, CompanionService::class.java).apply {
            action = CompanionService.ACTION_START
        }
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)

        setupShellBarsAndWidgetsControls()
        setupOceanSpatialControls()
        setupLuxuryCockpitControls()
        climateController = ClimateAndSeatsController(
            context = this,
            binding = binding.climateBoardContainer,
            scope = lifecycleScope,
            stateStoreProvider = { activeStateStore() },
            onClimateCommand = ::dispatchLauncherClimateCommand,
            onHotDayStart = ::dispatchLauncherHotDayStart,
            onStatusMessage = { msg ->
                if (activeSection == HomeSection.CLIMATE) {
                    binding.cockpitFooterContainer.tvHeroBodyStatus.text = msg
                }
            }
        )
        oceanClimateController = OceanClimateAndSeatsController(
            context = this,
            binding = binding.oceanClimateBoardContainer,
            scope = lifecycleScope,
            stateStoreProvider = { activeStateStore() },
            onClimateCommand = ::dispatchLauncherClimateCommand,
            onHotDayStart = ::dispatchLauncherHotDayStart,
            onStatusMessage = { msg ->
                if (activeSection == HomeSection.CLIMATE) {
                    binding.cockpitFooterContainer.tvHeroBodyStatus.text = msg
                }
            }
        )
        setupWidgetGrid()
        rebuildDock()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleLauncherBack()
            }
        })

        val isBack = intent?.getBooleanExtra(HmiNavigator.EXTRA_IS_BACK_NAVIGATION, false) == true
        val initialSection = when {
            intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_WIDGETS, false) == true -> HomeSection.WIDGETS
            intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_CLIMATE, false) == true -> HomeSection.CLIMATE
            else -> HomeSection.COCKPIT
        }
        setActiveSection(initialSection, recordHistory = false, animate = false)
        if (!isBack) {
            if (initialSection == HomeSection.COCKPIT && intent?.getBooleanExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, false) == true) {
                HmiNavigator.resetToRoot()
            } else {
                HmiNavigator.recordCurrent(currentRoute())
            }
        }
        if (intent?.getBooleanExtra(HmiNavigator.EXTRA_OPEN_VOICE, false) == true) {
            binding.root.post { triggerVoiceFlow() }
        }
    }

    private fun currentRoute(): HmiRoute = when (activeSection) {
        HomeSection.WIDGETS -> HmiRoute(HmiNavDestination.WIDGETS)
        HomeSection.CLIMATE -> HmiRoute(HmiNavDestination.CLIMATE)
        HomeSection.COCKPIT -> HmiRoute(HmiNavDestination.COCKPIT)
    }

    private fun triggerVoiceFlow() {
        if (prefs.geminiLiveEnabled && companionService != null) {
            openGeminiLiveDialog()
        } else {
            startVoiceCommand()
        }
    }

    private fun handleLauncherBack() {
        if (activeSection == HomeSection.COCKPIT) {
            return
        }
        val handled = HmiNavigator.navigateBack(this, currentRoute()) { prev ->
            when (prev.destination) {
                HmiNavDestination.COCKPIT -> {
                    setActiveSection(HomeSection.COCKPIT, recordHistory = false)
                    true
                }
                HmiNavDestination.WIDGETS -> {
                    setActiveSection(HomeSection.WIDGETS, recordHistory = false)
                    true
                }
                HmiNavDestination.CLIMATE -> {
                    openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC, recordHistory = false)
                    true
                }
                else -> false
            }
        }
        if (!handled) {
            setActiveSection(HomeSection.COCKPIT, recordHistory = false)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val isBack = intent?.getBooleanExtra(HmiNavigator.EXTRA_IS_BACK_NAVIGATION, false) == true
        if (intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_TRIP_SUMMARY, false) == true) {
            maybeShowPendingTripSummary()
        }
        when {
            intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_WIDGETS, false) == true -> {
                setActiveSection(HomeSection.WIDGETS, recordHistory = !isBack)
            }
            intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_CLIMATE, false) == true -> {
                openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC, recordHistory = !isBack)
            }
            intent?.getBooleanExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, false) == true -> {
                setActiveSection(HomeSection.COCKPIT, recordHistory = false)
                if (!isBack) {
                    HmiNavigator.resetToRoot()
                }
            }
        }
        if (intent?.getBooleanExtra(HmiNavigator.EXTRA_OPEN_VOICE, false) == true) {
            binding.root.post { triggerVoiceFlow() }
        }
        if (intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_GEMINI_LIVE_BOOT, false) == true) {
            openGeminiLiveDialog(bootMode = true)
        }
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        SystemNavBarController.applyActivityBottomBarInsets(this, binding.root, prefs)
        companionService?.let { svc ->
            if (!serviceForegroundNotified) {
                svc.onActivityForeground()
                serviceForegroundNotified = true
            }
        }
        activeStateStore().update { s ->
            if (s.telemetryLive) {
                s.copy(
                    sentryArmed = false,
                    dashcamRecording = companionService?.dashcamEngine?.isRecording?.value ?: s.dashcamRecording
                )
            } else {
                s.copy(
                    driveMode = prefs.driveMode,
                    highRegen = prefs.highRegenEnabled,
                    evHevMode = prefs.evHevMode,
                    steeringFeel = prefs.steeringFeel,
                    brakeFeel = prefs.brakeFeel,
                    laneAssistMode = prefs.laneAssistMode,
                    laneAssistFeel = prefs.laneAssistFeel,
                    socTargetPercent = prefs.socTargetPercent,
                    sentryArmed = false,
                    dashcamRecording = companionService?.dashcamEngine?.isRecording?.value ?: false
                )
            }
        }
        companionService?.requestTelemetryRefreshIfStale(maxAgeMs = 2_000L)
        activeTheme = prefs.activeCockpitTheme
        oceanYtPlayingOverride = null
        widgetsAdapterDirty = true
        rebuildDock()
        setActiveSection(activeSection, recordHistory = false, animate = false)
        if (::adapter.isInitialized && activeSection == HomeSection.WIDGETS && widgetsAdapterDirty) {
            adapter.refreshDynamic()
            widgetsAdapterDirty = false
        }
        if (bound) {
            startClockRefresh()
            maybeShowPendingTripSummary()
        }
    }

    override fun onPause() {
        isResumed = false
        if (serviceForegroundNotified) {
            companionService?.onActivityBackground()
            serviceForegroundNotified = false
        }
        telemetryPollJob?.cancel()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::prefs.isInitialized && ::binding.isInitialized && prefs.customNavBarEnabled) {
            SystemNavBarController.applyActivityBottomBarInsets(this, binding.root, prefs)
        }
    }

    override fun onDestroy() {
        telemetryPollJob?.cancel()
        stateObserverJob?.cancel()
        tripStartObserverJob?.cancel()
        tripSummaryObserverJob?.cancel()
        bootVoiceObserverJob?.cancel()
        mediaObserverJob?.cancel()
        if (serviceForegroundNotified) {
            companionService?.onActivityBackground()
            serviceForegroundNotified = false
        }
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    private fun startClockRefresh() {
        telemetryPollJob?.cancel()
        telemetryPollJob = lifecycleScope.launch {
            while (isActive) {
                updateGreetingAndDate()
                delay(30_000L)
            }
        }
    }

    private suspend fun dispatchLauncherClimateCommand(cmd: ClimateCommand): String {
        val svc = companionService
        return if (svc == null) {
            applyOfflineClimatePreview(cmd)
            renderHeroSnapshot(localStateStore.current)
            cmd.label
        } else {
            val report = svc.vehicleController.executeClimateCommand(cmd)
            renderHeroSnapshot(svc.stateStore.current)
            report.summary
        }
    }

    private fun applyOfflineClimatePreview(cmd: ClimateCommand) {
        localStateStore.update { s ->
            when (cmd) {
                is ClimateCommand.SetAcPower -> s.copy(acOn = cmd.on, acMaxCool = if (!cmd.on) false else s.acMaxCool)
                is ClimateCommand.SetAutoMode -> s.copy(acAutoMode = cmd.auto, acOn = if (cmd.auto) true else s.acOn)
                is ClimateCommand.SetCompressor -> s.copy(acCompressorOn = cmd.on)
                is ClimateCommand.SetMaxCool -> s.copy(
                    acMaxCool = cmd.on,
                    acOn = if (cmd.on) true else s.acOn,
                    acTargetTempC = if (cmd.on) ClimateCommand.MIN_TEMP_C else s.acTargetTempC,
                    seatVentLevel = if (cmd.on) 2 else s.seatVentLevel,
                    seatHeatLevel = if (cmd.on) 0 else s.seatHeatLevel,
                    seatPassVentLevel = if (cmd.on) 2 else s.seatPassVentLevel,
                    seatPassHeatLevel = if (cmd.on) 0 else s.seatPassHeatLevel
                )
                is ClimateCommand.SetDualZone -> s.copy(
                    acDualZone = cmd.dual,
                    acPassengerTempC = if (!cmd.dual) s.acTargetTempC else s.acPassengerTempC
                )
                is ClimateCommand.SetDriverTemp -> {
                    val t = cmd.tempC.coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
                    s.copy(acTargetTempC = t, acPassengerTempC = if (!s.acDualZone) t else s.acPassengerTempC)
                }
                is ClimateCommand.SetPassengerTemp -> {
                    val t = cmd.tempC.coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
                    s.copy(acPassengerTempC = t, acDualZone = true)
                }
                is ClimateCommand.SetFanLevel -> {
                    val lvl = cmd.level.coerceIn(0, ClimateCommand.MAX_FAN_LEVEL)
                    s.copy(acFanLevel = lvl, acOn = lvl > 0, acAutoMode = if (lvl > 0) false else s.acAutoMode)
                }
                is ClimateCommand.SetCycleMode -> s.copy(acCycleMode = cmd.mode)
                is ClimateCommand.SetFrontDefrost -> s.copy(acFrontDefrost = cmd.on)
                is ClimateCommand.SetRearDefrost -> s.copy(acRearDefrost = cmd.on)
                is ClimateCommand.SetAirPurifier -> s.copy(acAirPurifier = cmd.on)
                is ClimateCommand.SetSeatVent -> {
                    val lvl = cmd.level.coerceIn(0, ClimateCommand.MAX_SEAT_LEVEL)
                    if (cmd.seat == br.com.songplus.companion.automation.SeatPosition.DRIVER) {
                        s.copy(seatVentLevel = lvl, seatHeatLevel = if (lvl > 0) 0 else s.seatHeatLevel)
                    } else {
                        s.copy(seatPassVentLevel = lvl, seatPassHeatLevel = if (lvl > 0) 0 else s.seatPassHeatLevel)
                    }
                }
                is ClimateCommand.SetSeatHeat -> {
                    val lvl = cmd.level.coerceIn(0, ClimateCommand.MAX_SEAT_LEVEL)
                    if (cmd.seat == br.com.songplus.companion.automation.SeatPosition.DRIVER) {
                        s.copy(seatHeatLevel = lvl, seatVentLevel = if (lvl > 0) 0 else s.seatVentLevel)
                    } else {
                        s.copy(seatPassHeatLevel = lvl, seatPassVentLevel = if (lvl > 0) 0 else s.seatPassHeatLevel)
                    }
                }
                ClimateCommand.TurnOffAllSeats -> s.copy(
                    seatVentLevel = 0,
                    seatHeatLevel = 0,
                    seatPassVentLevel = 0,
                    seatPassHeatLevel = 0
                )
            }
        }
    }

    private suspend fun dispatchLauncherHotDayStart(): String {
        val svc = companionService
        return if (svc == null) {
            "Serviço inicializando..."
        } else {
            val report = svc.vehicleController.runHotDayStart(svc.stateStore.current.outsideTempC)
            renderHeroSnapshot(svc.stateStore.current)
            report.summary
        }
    }

    private fun activeStateStore(): VehicleStateStore = companionService?.stateStore ?: localStateStore

    private fun activeProfileCode(): String {
        val all = profileRepo.loadAll()
        val active = profileRepo.getActive(prefs)
        val idx = all.indexOfFirst { it.id == active.id }.coerceAtLeast(0)
        return "P${idx + 1}"
    }

    private fun observeState() {
        val svc = companionService ?: return
        stateObserverJob?.cancel()
        tripStartObserverJob?.cancel()
        tripSummaryObserverJob?.cancel()

        stateObserverJob = lifecycleScope.launch {
            svc.stateStore.state.collectLatest { snapshot ->
                renderHeroSnapshot(snapshot)
                svc.overlayManager.updateTelemetry(snapshot)
            }
        }
        tripStartObserverJob = lifecycleScope.launch {
            svc.tripTracker.tripStartedEvents.collect {
                if (isResumed) toast("Viagem iniciada automaticamente · Modo D")
            }
        }
        tripSummaryObserverJob = lifecycleScope.launch {
            svc.tripTracker.pendingSummary.collectLatest { record ->
                if (record != null && isResumed) maybeShowPendingTripSummary()
            }
        }
        bootVoiceObserverJob?.cancel()
        bootVoiceObserverJob = lifecycleScope.launch {
            svc.pendingBootVoiceGreeting.collectLatest { pending ->
                if (pending && isResumed) maybeStartPendingBootVoiceGreeting()
            }
        }
        mediaObserverJob?.cancel()
        mediaObserverJob = lifecycleScope.launch {
            svc.mediaSessionHub.nowPlaying.collectLatest {
                if (activeTheme == CockpitTheme.OCEAN_SPATIAL && activeSection == HomeSection.COCKPIT) {
                    renderOceanHomeWidgets()
                }
            }
        }
    }

    private fun maybeStartPendingBootVoiceGreeting() {
        val svc = companionService ?: return
        if (!svc.pendingBootVoiceGreeting.value) return
        if (!prefs.geminiLiveEnabled || !prefs.geminiLiveBootGreetingEnabled) {
            svc.consumePendingBootVoiceGreeting()
            return
        }
        if (svc.geminiLiveManager.isSessionActive()) {
            svc.consumePendingBootVoiceGreeting()
            return
        }
        if (!svc.geminiLiveManager.hasAudioPermission()) return
        if (svc.consumePendingBootVoiceGreeting()) {
            openGeminiLiveDialog(bootMode = true)
        }
    }

    private fun maybeShowPendingTripSummary() {
        val svc = companionService ?: return
        if (!isResumed || isFinishing || isDestroyed) return
        val record = svc.tripTracker.consumePendingSummary() ?: return
        TripDialogs.showTripSummaryDialog(
            activity = this,
            record = record,
            prefs = prefs,
            tripRepo = tripRepo,
            onOpenHistory = { openConsumptionHistory() },
            onDataChanged = { renderHeroSnapshot(activeStateStore().current) }
        )
    }

    private fun openConsumptionHistory() {
        TripDialogs.showConsumptionHistoryDialog(
            activity = this,
            prefs = prefs,
            tripRepo = tripRepo,
            onDataChanged = { renderHeroSnapshot(activeStateStore().current) }
        )
    }

    private fun greetingLabel(): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val greeting = when {
            hour in 5..11 -> "Bom dia"
            hour in 12..17 -> "Boa tarde"
            else -> "Boa noite"
        }
        val activeName = prefs.driverDisplayName.ifBlank { profileRepo.getActive(prefs).name }
        return "$greeting, $activeName"
    }

    private fun updateGreetingAndDate() {
        if (activeSection == HomeSection.COCKPIT) {
            binding.obsidianTopBar.tvGreeting.text = greetingLabel()
        }
    }

    private fun updateHeaderForSection(s: VehicleSnapshot) {
        when (activeSection) {
            HomeSection.COCKPIT -> {
                binding.obsidianTopBar.tvGreeting.text = greetingLabel()
                binding.obsidianTopBar.tvLiveMotionStatus.text = when {
                    s.isCharging -> "CARREGANDO · ${"%.1f".format(ptBr, s.chargingPowerKw)} KW · SONG PLUS DM-i 2024"
                    s.speedKmh >= 1f -> "${s.gear} · EM MOVIMENTO · ${s.speedKmh.toInt()} KM/H"
                    else -> "${s.gear} · ESTACIONADO · SONG PLUS DM-i 2024"
                }
            }
            HomeSection.WIDGETS -> {
                binding.obsidianTopBar.tvGreeting.text = "Widgets & Contextos"
                binding.obsidianTopBar.tvLiveMotionStatus.text = "GRADE CUSTOMIZÁVEL · 13 CATEGORIAS"
            }
            HomeSection.CLIMATE -> {
                binding.obsidianTopBar.tvGreeting.text = "Clima & Bancos"
                binding.obsidianTopBar.tvLiveMotionStatus.text = "EXTERNA ${s.outsideTempC}°C · CABINE ${s.cabinTempC}°C · SONG PLUS DM-i"
            }
        }
    }

    private fun renderHeroSnapshot(s: VehicleSnapshot) {
        updateHeaderForSection(s)
        val navDest = activeSection.toNavDestination()
        val profCode = activeProfileCode()
        val isOcean = activeTheme == CockpitTheme.OCEAN_SPATIAL
        val showCockpit = activeSection == HomeSection.COCKPIT
        val showClimate = activeSection == HomeSection.CLIMATE

        // --- Shared Shell Chrome (only update active template chrome!) ---
        val showKmL = prefs.showKmPerLiter
        val consumptionTxt = if (showKmL) {
            if (s.instantKmPerL > 0f) "${"%.1f".format(ptBr, s.instantKmPerL)} km/L" else "-- km/L"
        } else {
            "${"%.1f".format(ptBr, s.instantFuelLPer100Km)} L/100"
        }
        val evWeight = s.socPercent.coerceIn(2, 50).toFloat()
        val fuelWeight = (s.fuelPercent.coerceIn(0, 100) * 0.7f).coerceAtLeast(2f)
        val emptyWeight = (100f - evWeight - fuelWeight).coerceAtLeast(1f)

        if (!isOcean) {
            HmiShellController.renderObsidianTopBar(binding.obsidianTopBar, navDest, s, profCode)
            val footerStatus = if (showClimate) {
                s.lastActionStatus.ifBlank { "Comandos sincronizados via autoservice BYD" }
            } else {
                "Cabine ${s.cabinTempC}°C · ${if (prefs.eqEnabled) "Bass EQ Ativo (10 Bandas)" else "Bass EQ Desligado"}"
            }
            HmiShellController.renderObsidianFooterBar(binding.cockpitFooterContainer, prefs, footerStatus)
        } else {
            HmiShellController.renderOceanNavPill(binding.oceanNavPill, navDest, s)
            HmiShellController.renderOceanNavPill(binding.oceanRoadNavPill, navDest, s)
            if (activeSection == HomeSection.WIDGETS) {
                HmiShellController.renderOceanTopBar(binding.oceanWidgetsTopBar, navDest, s, profCode)
            }
            if (showClimate) {
                HmiShellController.renderOceanTopBar(
                    binding.oceanClimateBoardContainer.oceanClimateTopBar,
                    navDest,
                    s,
                    profCode
                )
                HmiShellController.renderOceanFloatingDock(
                    binding.oceanClimateBoardContainer.oceanClimateBottomDock,
                    s,
                    prefs
                )
            }
            if (showCockpit) {
                HmiShellController.renderOceanFloatingDock(binding.oceanBottomDock, s, prefs)
            }
            binding.btnOceanParkedProfile.text = profCode
        }

        if (showClimate) {
            if (isOcean && ::oceanClimateController.isInitialized) {
                oceanClimateController.render(s)
            } else if (!isOcean && ::climateController.isInitialized) {
                climateController.render(s)
            }
            return
        }

        if (isOcean) {
            if (showCockpit) {
                renderOceanSpatialSnapshot(s, consumptionTxt, evWeight, fuelWeight, emptyWeight)
            }
            return
        }

        if (!showCockpit) return

        // --- OBSIDIAN DETAILED COCKPIT: Autonomy Hero Card ---
        binding.tvTotalRangeNum.text = s.totalRangeKm.toString()
        binding.tvRangeEv.text = "Elétrico ${s.evRangeKm} km (${s.socPercent}%)"
        binding.tvRangeFuel.text = "Tanque ${s.fuelRangeKm} km (${s.fuelPercent}%)"

        HmiUiUtils.setLayoutWeight(binding.barEvProgress, evWeight)
        HmiUiUtils.setLayoutWeight(binding.barFuelProgress, fuelWeight)
        HmiUiUtils.setLayoutWeight(binding.barEmptyProgress, emptyWeight)

        val remLiters = s.remainingFuelLiters(prefs.fuelTankCapacityLiters)
        binding.tvSocFuelSubline.text =
            "Bateria Blade 18,3 kWh · Tanque ${"%.1f".format(ptBr, remLiters)} L / ${prefs.fuelTankCapacityLiters.toInt()} L"

        // --- OBSIDIAN DETAILED COCKPIT: Consumption km/L Sparkline Card ---
        binding.btnToggleUnitKmL.text = if (showKmL) "km/L ⇄" else "L/100 ⇄"
        binding.tvConsumptionNow.text = consumptionTxt

        val (freshness, ageMs) = HmiShellController.resolveTelemetryFreshness(s)
        val costKm = s.estimatedCostPerKmBrl(prefs.gasPriceBrl, prefs.acTariffBrl)
        binding.tvCostPerKm.text = if (freshness == TelemetryFreshness.OFFLINE) "--" else "R$ ${"%.2f".format(ptBr, costKm)} / km"
        binding.tvElecRateMini.text = if (freshness == TelemetryFreshness.OFFLINE) "--" else "${"%.1f".format(ptBr, s.consumptionKwhPer100)} kWh/100km"
        binding.consumptionSparkline.setSamples(if (freshness == TelemetryFreshness.OFFLINE) emptyList() else s.consumptionHistory)

        val tripKmL = s.tripKmPerL
        binding.tvTripConsumption.text = when {
            tripKmL != null && showKmL -> "${"%.1f".format(ptBr, tripKmL)} km/L"
            tripKmL != null && !showKmL -> "${"%.1f".format(ptBr, 100f / tripKmL)} L/100"
            else -> "--"
        }

        val totals = tripRepo.getTotals()
        val userAvgKmL = if (totals.totalDistanceKm >= 1f && totals.totalFuelLiters >= 0.05f) {
            totals.totalDistanceKm / totals.totalFuelLiters
        } else {
            s.avg50KmPerL
        }
        binding.tvUserAvgConsumption.text = if (showKmL) {
            "${"%.1f".format(ptBr, userAvgKmL)} km/L"
        } else {
            val l100 = if (userAvgKmL > 0.1f) 100f / userAvgKmL else s.avgFuel50KmLPer100Km
            "${"%.1f".format(ptBr, l100)} L/100"
        }
        binding.tvByd50KmConsumption.text = if (showKmL) {
            "${"%.1f".format(ptBr, s.avg50KmPerL)} km/L"
        } else {
            "${"%.1f".format(ptBr, s.avgFuel50KmLPer100Km)} L/100"
        }

        // --- OBSIDIAN DETAILED COCKPIT: 12V Pill, TPMS Pill & 2x4 Body Shortcuts ---
        if (prefs.showTpmsBar) {
            binding.tvTpmsValues.text = if (freshness == TelemetryFreshness.OFFLINE) "--" else s.tpmsBar.joinToString(" · ") { "%.2f".format(ptBr, it) }
            binding.tvTpmsUnit.text = "TPMS (bar) · Toque para PSI"
        } else {
            binding.tvTpmsValues.text = if (freshness == TelemetryFreshness.OFFLINE) "--" else s.tpmsPsi.joinToString(" · ")
            binding.tvTpmsUnit.text = "TPMS (PSI) · Toque para bar"
        }

        binding.tvBattery12vVal.text = if (freshness == TelemetryFreshness.OFFLINE) "--" else "${"%.1f".format(ptBr, s.battery12vVolts)} V"
        binding.tvBattery12vHealth.text = when (freshness) {
            TelemetryFreshness.LIVE -> "Bateria 12V ${s.battery12vHealthLabel()}"
            TelemetryFreshness.STALE -> "Última leitura ${HmiShellController.formatAgeLabel(ageMs)}"
            TelemetryFreshness.OFFLINE -> "Aguardando leitura 12V"
        }
        val activePal = ObsidianTokens.palette(activeTheme, ObsidianTokens.isHighContrastDay(this))
        val liveColor = when (freshness) {
            TelemetryFreshness.LIVE -> activePal.primary
            TelemetryFreshness.STALE -> activePal.warning
            TelemetryFreshness.OFFLINE -> activePal.onSurfaceVariant
        }
        binding.tvHeroBatteryBadge.text = when (freshness) {
            TelemetryFreshness.LIVE -> "● Live"
            TelemetryFreshness.STALE -> "◐ ${HmiShellController.formatAgeLabel(ageMs)}"
            TelemetryFreshness.OFFLINE -> "○ Offline"
        }
        setTextColorIfChanged(binding.tvHeroBatteryBadge, liveColor)

        binding.tvCanfdLiveBadge.text = when (freshness) {
            TelemetryFreshness.LIVE -> "CANFD LIVE"
            TelemetryFreshness.STALE -> "CANFD STALE"
            TelemetryFreshness.OFFLINE -> "CANFD OFFLINE"
        }
        setTextColorIfChanged(binding.tvCanfdLiveBadge, liveColor)

        binding.tvTileWindowsState.text = if (s.windowsState == WindowState.CLOSED) "Vidros" else s.windowsState.labelPt
        setBgIfChanged(
            binding.tileWindows,
            if (s.windowsState != WindowState.CLOSED) R.drawable.bg_shortcut_tile_active else R.drawable.bg_stage_pill
        )

        binding.tvTileSunroofState.text = if (s.sunroofState == SunroofState.CLOSED) "Teto Solar" else s.sunroofState.labelPt
        setBgIfChanged(
            binding.tileSunroof,
            if (s.sunroofState != SunroofState.CLOSED) R.drawable.bg_shortcut_tile_active else R.drawable.bg_stage_pill
        )

        binding.tvTileSunshadeState.text = if (s.sunshadeOpen) "Cort. Aberta" else "Cortina"
        setBgIfChanged(
            binding.tileSunshade,
            if (s.sunshadeOpen) R.drawable.bg_shortcut_tile_active else R.drawable.bg_stage_pill
        )

        binding.tvTileTrunkState.text = if (s.trunkOpen) "Malas Aberto" else "Malas"
        setBgIfChanged(
            binding.tileTrunk,
            if (s.trunkOpen) R.drawable.bg_shortcut_tile_active else R.drawable.bg_stage_pill
        )

        binding.tvTileLocksState.text = if (s.doorsLocked) "Travado" else "Aberto"
        setBgIfChanged(
            binding.tileLocks,
            if (s.doorsLocked) R.drawable.bg_tile_locked_active else R.drawable.bg_stage_pill
        )
        val lockTextColor = if (s.doorsLocked) ObsidianTokens.ON_PRIMARY_CONTAINER else ObsidianTokens.ON_SURFACE
        val lockIconColor = if (s.doorsLocked) ObsidianTokens.ON_PRIMARY_CONTAINER else ObsidianTokens.ON_SURFACE_VARIANT
        setTextColorIfChanged(binding.tvTileLocksState, lockTextColor)
        binding.ivTileLocks.imageTintList = ColorStateList.valueOf(lockIconColor)

        binding.tvTileClimateState.text = s.climateShortLabel()
        setBgIfChanged(
            binding.tileClimate,
            if (s.acOn) R.drawable.bg_tile_cyan_active else R.drawable.bg_stage_pill
        )
        val climateTextColor = if (s.acOn) ObsidianTokens.EV_CYAN else ObsidianTokens.ON_SURFACE
        val climateIconColor = if (s.acOn) ObsidianTokens.EV_CYAN else ObsidianTokens.ON_SURFACE_VARIANT
        setTextColorIfChanged(binding.tvTileClimateState, climateTextColor)
        binding.ivTileClimate.imageTintList = ColorStateList.valueOf(climateIconColor)

        binding.tvTileSeatsState.text = s.seatShortLabel()
        setBgIfChanged(
            binding.tileSeats,
            if (s.hasAnySeatActive()) R.drawable.bg_shortcut_tile_active else R.drawable.bg_stage_pill
        )

        binding.tvTileLightsState.text = if (s.lightsFlashing) "Piscando" else "Farol"
        setBgIfChanged(
            binding.tileLights,
            if (s.lightsFlashing) R.drawable.bg_shortcut_tile_active else R.drawable.bg_stage_pill
        )
        binding.ivTileLights.imageTintList = ColorStateList.valueOf(ObsidianTokens.SECONDARY)

        // --- OBSIDIAN DETAILED COCKPIT: Right Column Segmented Controls ---
        styleSeg(binding.btnSegRegenStd, !s.highRegen)
        styleSeg(binding.btnSegRegenHigh, s.highRegen)

        styleSeg(binding.btnSegSteerComfort, !s.steeringFeel.equals("Sport", ignoreCase = true))
        styleSeg(binding.btnSegSteerSport, s.steeringFeel.equals("Sport", ignoreCase = true))

        styleSeg(binding.btnSegBrakeNormal, !s.brakeFeel.equals("Sport", ignoreCase = true))
        styleSeg(binding.btnSegBrakeSport, s.brakeFeel.equals("Sport", ignoreCase = true))

        styleSeg(binding.btnSegLaneOff, s.laneAssistMode.equals("Off", ignoreCase = true))
        styleSeg(binding.btnSegLaneWarn, s.laneAssistMode.equals("Avisos", ignoreCase = true))
        styleSeg(
            binding.btnSegLaneKeep,
            s.laneAssistMode.equals("Manutencao", ignoreCase = true) ||
                s.laneAssistMode.equals("Manutenção", ignoreCase = true)
        )
        styleSeg(binding.btnSegLaneNormal, !s.laneAssistFeel.equals("Sport", ignoreCase = true))
        styleSeg(binding.btnSegLaneSport, s.laneAssistFeel.equals("Sport", ignoreCase = true))

        styleSeg(binding.btnSegEv, s.evHevMode.equals("EV", ignoreCase = true))
        styleSeg(binding.btnSegHev, !s.evHevMode.equals("EV", ignoreCase = true))

        styleSeg(binding.btnSegEco, s.driveMode.equals("Eco", ignoreCase = true))
        styleSeg(binding.btnSegNormal, s.driveMode.equals("Normal", ignoreCase = true))
        styleSeg(binding.btnSegSport, s.driveMode.equals("Sport", ignoreCase = true))
        styleSeg(binding.btnSegSnow, s.driveMode.equals("Neve", ignoreCase = true) || s.driveMode.equals("Snow", ignoreCase = true))

        styleSeg(binding.btnSegSocOff, s.socTargetPercent == 0)
        styleSeg(binding.btnSegSoc30, s.socTargetPercent == 30)
        styleSeg(binding.btnSegSoc50, s.socTargetPercent == 50)
        styleSeg(binding.btnSegSoc70, s.socTargetPercent == 70)

        val elapsedMin = ((System.currentTimeMillis() - s.tripStartedAtMs) / 60_000L).coerceAtLeast(0L)
        binding.tvOnRoadTime.text = when {
            s.tripActive && elapsedMin < 1L -> "● Em viagem · D"
            s.tripActive -> "● Em viagem há $elapsedMin min"
            elapsedMin < 1L -> "Na estrada agora"
            else -> "Na estrada há $elapsedMin min"
        }
        binding.tvTripSubHint.text = "${"%.1f".format(ptBr, s.tripDistanceKm)} km percorridos nesta sessão"
    }

    private fun isOceanRoadMode(s: VehicleSnapshot): Boolean {
        if (roadModePreview) {
            lastDisplayedRoadMode = true
            return true
        }
        val desired = s.gear.equals("D", ignoreCase = true) || s.speedKmh >= 5f
        val now = System.currentTimeMillis()
        if (desired != lastDisplayedRoadMode) {
            if (lastRoadTransitionMs == 0L || (now - lastRoadTransitionMs) >= ROAD_DEBOUNCE_MS) {
                lastDisplayedRoadMode = desired
                lastRoadTransitionMs = now
            }
        } else {
            lastRoadTransitionMs = now
        }
        return lastDisplayedRoadMode
    }

    private fun renderOceanRoadSnapshot(
        s: VehicleSnapshot,
        consumptionTxt: String
    ) {
        val (freshness, ageMs) = HmiShellController.resolveTelemetryFreshness(s)
        val offline = freshness == TelemetryFreshness.OFFLINE
        val staleSuffix = if (freshness == TelemetryFreshness.STALE) " · ${HmiShellController.formatAgeLabel(ageMs)}" else ""
        binding.btnOceanRoadGearBadge.text = if (roadModePreview && !s.gear.equals("D", ignoreCase = true)) {
            "D · PREVIEW"
        } else {
            "${s.gear} · EM ROTA"
        }
        binding.tvOceanRoadRange.text = if (offline) "-- km" else "${s.totalRangeKm} km"
        binding.tvOceanRoadConsumption.text = if (offline) "--" else consumptionTxt
        binding.tvOceanRoadSocFuel.text = if (offline) {
            "Telemetria offline"
        } else {
            "EV ${s.socPercent}% · Tanque ${s.fuelPercent}%$staleSuffix"
        }
        binding.tvOceanRoadTemp.text = if (offline) "--°C · " else "${s.outsideTempC}°C · "

        fun styleRoadSeg(view: TextView, active: Boolean, activeBg: Int) {
            setBgIfChanged(view, if (active) activeBg else 0)
            setTextColorIfChanged(view, if (active) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK)
            view.typeface = HmiFonts.sans(active)
        }

        styleRoadSeg(binding.btnOceanRoadEco, s.driveMode.equals("Eco", ignoreCase = true), R.drawable.bg_ocean_btn_cyan_sm)
        styleRoadSeg(binding.btnOceanRoadNormal, s.driveMode.equals("Normal", ignoreCase = true), R.drawable.bg_ocean_btn_cyan_sm)
        styleRoadSeg(binding.btnOceanRoadSport, s.driveMode.equals("Sport", ignoreCase = true), R.drawable.bg_ocean_btn_cyan_sm)
        styleRoadSeg(
            binding.btnOceanRoadSnow,
            s.driveMode.equals("Neve", ignoreCase = true) || s.driveMode.equals("Snow", ignoreCase = true),
            R.drawable.bg_ocean_btn_cyan_sm
        )

        val isEv = s.evHevMode.equals("EV", ignoreCase = true)
        styleRoadSeg(binding.btnOceanRoadEv, isEv, R.drawable.bg_ocean_btn_mint)
        styleRoadSeg(binding.btnOceanRoadHev, !isEv, R.drawable.bg_ocean_btn_mint)
        styleRoadSeg(binding.btnOceanRoadRegenStd, !s.highRegen, R.drawable.bg_ocean_btn_mint)
        styleRoadSeg(binding.btnOceanRoadRegenHigh, s.highRegen, R.drawable.bg_ocean_btn_mint)

        binding.tvOceanRoadClimateBtn.text = if (s.acOn) "Clima ${s.acTargetTempC}°C" else "Clima OFF"
        binding.tvOceanRoadBassEq.text = if (prefs.eqEnabled) "Bass EQ ON" else "Bass EQ"
        binding.tvOceanRoadSplit.text = HmiUiUtils.formatSplitButtonLabel(prefs)
    }

    private fun showOceanHomeWidgetsPopover(anchorView: View) {
        ActionPopover.toggle(
            context = this,
            anchorView = anchorView,
            widthDp = 304,
            preferAbove = false,
            highlightAnchor = false
        ) { popup, root, palette ->
            val density = resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).toInt()
            val wazeOn = prefs.oceanShowWazeWidget
            val ytOn = prefs.oceanShowYouTubeWidget
            val activeCount = (if (wazeOn) 1 else 0) + (if (ytOn) 1 else 0)

            ActionPopover.addHeaderRow(
                context = this,
                container = root,
                palette = palette,
                title = "Widgets na Home",
                statusText = "$activeCount/2 ativos",
                statusColor = if (activeCount > 0) ObsidianTokens.OCEAN_MINT else palette.onSurfaceVariant
            )

            val wazeRow = ActionPopover.createOptionRow(
                context = this,
                palette = palette,
                title = "Waze",
                subtitle = "Rotas rápidas · Casa, Trabalho e Carga",
                badge = if (wazeOn) "ATIVO" else "OCULTO",
                badgeColor = if (wazeOn) ObsidianTokens.OCEAN_CYAN else palette.onSurfaceVariant,
                selected = wazeOn
            ) {
                prefs.oceanShowWazeWidget = !wazeOn
                renderHeroSnapshot(activeStateStore().current)
                popup.dismiss()
                toast(if (!wazeOn) "Widget Waze exibido na Home" else "Widget Waze ocultado")
            }
            root.addView(
                wazeRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            )

            val ytRow = ActionPopover.createOptionRow(
                context = this,
                palette = palette,
                title = "YouTube",
                subtitle = "Mini-player ReVanced com controles de mídia (oculto em D)",
                badge = if (ytOn) "ATIVO" else "OCULTO",
                badgeColor = if (ytOn) ObsidianTokens.OCEAN_MINT else palette.onSurfaceVariant,
                selected = ytOn
            ) {
                prefs.oceanShowYouTubeWidget = !ytOn
                renderHeroSnapshot(activeStateStore().current)
                popup.dismiss()
                toast(if (!ytOn) "Widget YouTube exibido na Home" else "Widget YouTube ocultado")
            }
            root.addView(
                ytRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            )

            ActionPopover.addDivider(this, root)
            val showBoth = !(wazeOn && ytOn)
            val bulkRow = ActionPopover.createOptionRow(
                context = this,
                palette = palette,
                title = if (showBoth) "Mostrar ambos os widgets" else "Ocultar ambos os widgets",
                subtitle = if (showBoth) "Exibir Waze e YouTube no Cockpit" else "Deixar apenas o card de Propulsão DM-i",
                badge = if (showBoth) "EXIBIR" else "OCULTAR",
                badgeColor = if (showBoth) ObsidianTokens.OCEAN_CYAN else palette.onSurfaceVariant,
                selected = false
            ) {
                prefs.oceanShowWazeWidget = showBoth
                prefs.oceanShowYouTubeWidget = showBoth
                renderHeroSnapshot(activeStateStore().current)
                popup.dismiss()
                toast(if (showBoth) "Waze e YouTube exibidos na Home" else "Widgets ocultados na Home")
            }
            root.addView(bulkRow)
        }
    }

    private fun renderOceanSpatialSnapshot(
        s: VehicleSnapshot,
        consumptionTxt: String,
        evWeight: Float,
        fuelWeight: Float,
        emptyWeight: Float
    ) {
        val roadMode = isOceanRoadMode(s)
        binding.oceanParkedOverlay.visibility = if (roadMode) View.GONE else View.VISIBLE
        binding.oceanRoadOverlay.visibility = if (roadMode) View.VISIBLE else View.GONE
        if (roadMode) {
            renderOceanRoadSnapshot(s, consumptionTxt)
            return
        }

        val (freshness, ageMs) = HmiShellController.resolveTelemetryFreshness(s)
        val offline = freshness == TelemetryFreshness.OFFLINE
        val palette = ObsidianTokens.palette(activeTheme, ObsidianTokens.isHighContrastDay(this))
        val dayCardBg = if (ObsidianTokens.isHighContrastDay(this)) {
            R.drawable.bg_ocean_glass_card_day
        } else {
            R.drawable.bg_ocean_glass_card
        }
        setBgIfChanged(binding.cardOceanAutonomy, dayCardBg)
        setBgIfChanged(binding.cardOceanDrive, dayCardBg)
        setBgIfChanged(binding.cardOceanWazeWidget, dayCardBg)
        setBgIfChanged(binding.cardOceanYouTubeWidget, dayCardBg)

        binding.tvOceanStatusTpms.text = when {
            offline -> "TPMS --"
            prefs.showTpmsBar -> {
                val avgTpmsBar = if (s.tpmsBar.isNotEmpty()) s.tpmsBar.average().toFloat() else 0f
                "TPMS ${"%.2f".format(ptBr, avgTpmsBar)} bar"
            }
            else -> {
                val avgTpmsPsi = if (s.tpmsPsi.isNotEmpty()) s.tpmsPsi.average().toInt() else 0
                "TPMS $avgTpmsPsi PSI"
            }
        }
        val isGearD = s.gear.equals("D", ignoreCase = true)
        binding.btnOceanParkedGearStatus.text = when (freshness) {
            TelemetryFreshness.LIVE -> "${s.gear} · Widgets"
            TelemetryFreshness.STALE -> "${s.gear} · ${HmiShellController.formatAgeLabel(ageMs)}"
            TelemetryFreshness.OFFLINE -> "${s.gear} · Offline"
        }
        setBgIfChanged(
            binding.btnOceanParkedGearStatus,
            if (isGearD) R.drawable.bg_ocean_badge_mint else R.drawable.bg_ocean_badge_cyan
        )
        setTextColorIfChanged(
            binding.btnOceanParkedGearStatus,
            when {
                freshness == TelemetryFreshness.STALE -> palette.warning
                isGearD -> ObsidianTokens.OCEAN_MINT
                else -> ObsidianTokens.OCEAN_CYAN
            }
        )
        binding.tvOceanTotalRange.text = if (offline) "--" else s.totalRangeKm.toString()
        binding.tvOceanConsumption.text = if (offline) "--" else consumptionTxt

        HmiUiUtils.setLayoutWeight(binding.barOceanEvProgress, evWeight)
        HmiUiUtils.setLayoutWeight(binding.barOceanFuelProgress, fuelWeight)
        HmiUiUtils.setLayoutWeight(binding.barOceanEmptyProgress, emptyWeight)

        binding.tvOceanRangeEv.text = if (offline) "EV --" else "EV ${s.evRangeKm} km (${s.socPercent}%)"
        binding.tvOceanRangeFuel.text = if (offline) "Tanque --" else "Tanque ${s.fuelRangeKm} km (${s.fuelPercent}%)"
        binding.tvOceanBattery12v.text = if (offline) "12V --" else "12V: ${"%.1f".format(ptBr, s.battery12vVolts)}V"
        setTextColorIfChanged(
            binding.tvOceanBattery12v,
            when (freshness) {
                TelemetryFreshness.LIVE -> palette.mint
                TelemetryFreshness.STALE -> palette.warning
                TelemetryFreshness.OFFLINE -> palette.onSurfaceVariant
            }
        )

        // --- Expandable Autonomy Details: Consumption, Battery Save & Lane Assist ---
        binding.oceanAutonomyDetails.visibility = if (oceanAutonomyExpanded) View.VISIBLE else View.GONE
        binding.btnOceanAutonomyExpand.rotation = if (oceanAutonomyExpanded) 180f else 0f
        binding.btnOceanAutonomyExpand.contentDescription = if (oceanAutonomyExpanded) {
            "Recolher detalhes de autonomia, consumo e assistência"
        } else {
            "Expandir detalhes de autonomia, consumo e assistência"
        }

        binding.tvOceanElecRate.text = if (offline) "--" else "${"%.1f".format(ptBr, s.consumptionKwhPer100)} kWh/100km"
        binding.tvOceanBatteryKwh.text = if (offline) "--" else "${"%.1f".format(ptBr, s.remainingBatteryKwh())} kWh rest."

        fun styleOceanTrackBtn(view: TextView, active: Boolean, activeBg: Int) {
            setBgIfChanged(view, if (active) activeBg else 0)
            setTextColorIfChanged(view, if (active) ObsidianTokens.OCEAN_DEEP else palette.onSurfaceVariant)
            view.typeface = HmiFonts.sans(active)
        }

        styleOceanTrackBtn(binding.btnOceanSocOff, s.socTargetPercent == 0, R.drawable.bg_ocean_btn_cyan_sm)
        styleOceanTrackBtn(binding.btnOceanSoc30, s.socTargetPercent == 30, R.drawable.bg_ocean_btn_cyan_sm)
        styleOceanTrackBtn(binding.btnOceanSoc50, s.socTargetPercent == 50, R.drawable.bg_ocean_btn_cyan_sm)
        styleOceanTrackBtn(binding.btnOceanSoc70, s.socTargetPercent == 70, R.drawable.bg_ocean_btn_cyan_sm)

        val isLkaActive = !s.laneAssistMode.equals("Off", ignoreCase = true)
        setBgIfChanged(
            binding.btnOceanLkaToggle,
            if (isLkaActive) R.drawable.bg_ocean_btn_mint else R.drawable.bg_ocean_btn_ghost_sm
        )
        val lkaFg = if (isLkaActive) ObsidianTokens.OCEAN_DEEP else palette.onSurfaceVariant
        setTextColorIfChanged(binding.tvOceanLkaLabel, lkaFg)
        setTextColorIfChanged(binding.tvOceanLkaState, lkaFg)
        binding.tvOceanLkaLabel.typeface = HmiFonts.sans(isLkaActive)
        binding.tvOceanLkaState.text = when {
            s.laneAssistMode.equals("Avisos", ignoreCase = true) -> "Avisos"
            isLkaActive -> "Manut."
            else -> "Off"
        }

        val isSteerSport = s.steeringFeel.equals("Sport", ignoreCase = true)
        styleOceanTrackBtn(binding.btnOceanSteerComfort, !isSteerSport, R.drawable.bg_ocean_btn_cyan_sm)
        styleOceanTrackBtn(binding.btnOceanSteerSport, isSteerSport, R.drawable.bg_ocean_btn_cyan_sm)

        fun styleOceanDrive(view: TextView, active: Boolean) {
            setBgIfChanged(view, if (active) R.drawable.bg_ocean_btn_cyan else R.drawable.bg_ocean_btn_ghost)
            setTextColorIfChanged(view, if (active) ObsidianTokens.OCEAN_DEEP else palette.onSurface)
            view.typeface = HmiFonts.sans(active)
        }

        fun styleOceanSubSeg(view: TextView, active: Boolean) {
            setBgIfChanged(view, if (active) R.drawable.bg_ocean_btn_mint else 0)
            setTextColorIfChanged(view, if (active) ObsidianTokens.OCEAN_DEEP else palette.onSurfaceVariant)
            view.typeface = HmiFonts.sans(active)
        }

        val isEco = s.driveMode.equals("Eco", ignoreCase = true)
        val isNormal = s.driveMode.equals("Normal", ignoreCase = true)
        val isSport = s.driveMode.equals("Sport", ignoreCase = true)
        val isSnow = s.driveMode.equals("Neve", ignoreCase = true) || s.driveMode.equals("Snow", ignoreCase = true)
        val isEv = s.evHevMode.equals("EV", ignoreCase = true)

        styleOceanDrive(binding.btnOceanEco, isEco)
        styleOceanDrive(binding.btnOceanNormal, isNormal)
        styleOceanDrive(binding.btnOceanSport, isSport)
        styleOceanDrive(binding.btnOceanSnow, isSnow)

        styleOceanSubSeg(binding.btnOceanEv, isEv)
        styleOceanSubSeg(binding.btnOceanHev, !isEv)
        styleOceanSubSeg(binding.btnOceanRegenStd, !s.highRegen)
        styleOceanSubSeg(binding.btnOceanRegenHigh, s.highRegen)

        // --- Optional Home Widgets: Waze & YouTube (hidden automatically in D via Road Mode) ---
        renderOceanHomeWidgets()
    }

    private fun renderOceanHomeWidgets() {
        val showWaze = prefs.oceanShowWazeWidget
        val showYt = prefs.oceanShowYouTubeWidget
        binding.cardOceanWazeWidget.visibility = if (showWaze) View.VISIBLE else View.GONE
        binding.cardOceanYouTubeWidget.visibility = if (showYt) View.VISIBLE else View.GONE

        if (showWaze) {
            val homeAddr = prefs.geminiLiveHomeDestination
            val workAddr = prefs.geminiLiveWorkDestination
            when (selectedWazePreset) {
                WazeHomePreset.NONE -> {
                    binding.tvOceanWazeEta.text = "Rotas rápidas"
                    binding.tvOceanWazeDest.text = "Para onde vamos?"
                    binding.tvOceanWazeTurn.text = "Toque para abrir o Waze ao vivo"
                }
                WazeHomePreset.HOME -> {
                    binding.tvOceanWazeEta.text = "Casa"
                    binding.tvOceanWazeDest.text = homeAddr.ifBlank { "Definir endereço de Casa" }
                    binding.tvOceanWazeTurn.text = if (homeAddr.isBlank()) {
                        "Toque em Casa para configurar"
                    } else {
                        "Rota rápida via Waze"
                    }
                }
                WazeHomePreset.WORK -> {
                    binding.tvOceanWazeEta.text = "Trabalho"
                    binding.tvOceanWazeDest.text = workAddr
                    binding.tvOceanWazeTurn.text = "Rota rápida via Waze"
                }
                WazeHomePreset.CHARGE -> {
                    binding.tvOceanWazeEta.text = "Eletropostos"
                    binding.tvOceanWazeDest.text = "Recarga próxima"
                    binding.tvOceanWazeTurn.text = "Buscar carregadores no Waze"
                }
            }
            setBgIfChanged(
                binding.btnOceanWazeHome,
                if (selectedWazePreset == WazeHomePreset.HOME) R.drawable.bg_ocean_widget_preset_active else R.drawable.bg_ocean_btn_ghost_sm
            )
            setBgIfChanged(
                binding.btnOceanWazeWork,
                if (selectedWazePreset == WazeHomePreset.WORK) R.drawable.bg_ocean_widget_preset_active else R.drawable.bg_ocean_btn_ghost_sm
            )
            setBgIfChanged(
                binding.btnOceanWazeCharge,
                if (selectedWazePreset == WazeHomePreset.CHARGE) R.drawable.bg_ocean_widget_preset_active else R.drawable.bg_ocean_btn_ghost_sm
            )
        }

        if (showYt) {
            val ytPkg = FreeformSplitManager.resolveBestYouTubePackage(this)
            val fallbackBadge = when {
                ytPkg.contains("revanced", ignoreCase = true) -> "ReVanced"
                ytPkg.contains("rvx", ignoreCase = true) -> "RVX"
                ytPkg.contains("music", ignoreCase = true) -> "YT Music"
                else -> "YouTube"
            }
            val nowPlaying = companionService?.mediaSessionHub?.nowPlaying?.value
            if (nowPlaying != null && nowPlaying.hasRealSession) {
                oceanYtPlayingOverride = null
                val appLabel = nowPlaying.appLabel.ifBlank { fallbackBadge }
                binding.tvOceanYtAppBadge.text = appLabel
                binding.ivOceanYtPlayPause.setImageResource(
                    if (nowPlaying.isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow
                )
                binding.tvOceanYtTitle.text = nowPlaying.title.ifBlank { appLabel }
                binding.tvOceanYtMeta.text = when {
                    nowPlaying.artist.isNotBlank() -> "${nowPlaying.artist} · $appLabel"
                    nowPlaying.isPlaying -> "Reproduzindo · $appLabel"
                    else -> "Pausado · $appLabel"
                }
                if (nowPlaying.durationMs > 0L) {
                    val pct = ((nowPlaying.estimatedPositionMs() * 100f) / nowPlaying.durationMs.toFloat())
                        .coerceIn(0f, 100f)
                    binding.oceanYtProgressContainer.visibility = View.VISIBLE
                    HmiUiUtils.setLayoutWeight(binding.barOceanYtProgress, pct)
                    HmiUiUtils.setLayoutWeight(binding.barOceanYtEmpty, (100f - pct).coerceAtLeast(0.1f))
                } else {
                    binding.oceanYtProgressContainer.visibility = View.GONE
                }
            } else {
                binding.tvOceanYtAppBadge.text = fallbackBadge
                val am = getSystemService(AudioManager::class.java)
                val isPlaying = oceanYtPlayingOverride ?: (am?.isMusicActive == true)
                binding.ivOceanYtPlayPause.setImageResource(
                    if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow
                )
                binding.tvOceanYtTitle.text = if (isPlaying) "Reproduzindo áudio" else "YouTube $fallbackBadge"
                binding.tvOceanYtMeta.text = if (isPlaying) "Mídia ativa no sistema" else "Toque play ou Abrir"
                binding.oceanYtProgressContainer.visibility = View.GONE
            }
        }
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val am = getSystemService(AudioManager::class.java) ?: return
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    private fun navigateWazeQuick(query: String, navigate: Boolean, fallbackToast: String) {
        val nav = companionService?.externalAppNavigator
        if (nav == null) {
            launchPackage("com.waze")
            toast(fallbackToast)
            return
        }
        lifecycleScope.launch {
            val res = nav.navigateWaze(query = query, navigate = navigate)
            if (!res.success) {
                launchPackage("com.waze")
            }
            toast(res.message)
        }
    }

    private fun promptHomeDestinationAndNavigate() {
        val input = ObsidianDialogs.styledInput(
            context = this,
            hint = "Ex: Av. Paulista, 1374, São Paulo",
            initialText = prefs.geminiLiveHomeDestination
        )
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ObsidianDialogs.styledLabel(this@LauncherActivity, "ENDEREÇO DE CASA (WAZE)"))
            addView(input)
        }
        ObsidianDialogs.showCustom(
            context = this,
            title = "Endereço de Casa",
            subtitle = "Salvo para o atalho rápido Casa no widget Waze",
            content = content,
            positiveText = "Salvar e ir",
            negativeText = "Abrir Waze",
            maxWidthDp = 480
        ) {
            val addr = input.text.toString().trim()
            if (addr.isNotBlank()) {
                prefs.geminiLiveHomeDestination = addr
                renderOceanHomeWidgets()
                navigateWazeQuick(query = addr, navigate = true, fallbackToast = "Abrindo Waze para Casa...")
            } else {
                launchPackage("com.waze")
            }
        }
    }

    private fun setBgIfChanged(view: View, resId: Int) {
        if (viewBgCache[view] == resId) return
        viewBgCache[view] = resId
        if (resId == 0) {
            view.background = null
        } else {
            view.setBackgroundResource(resId)
        }
    }

    private fun setTextColorIfChanged(view: TextView, color: Int) {
        if (viewTextColorCache[view] == color) return
        viewTextColorCache[view] = color
        view.setTextColor(color)
    }

    private fun styleSeg(view: TextView, active: Boolean) {
        setBgIfChanged(view, if (active) R.drawable.bg_seg_active else R.drawable.bg_seg_inactive)
        setTextColorIfChanged(view, if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
    }

    private fun setActiveSection(
        section: HomeSection,
        recordHistory: Boolean = true,
        animate: Boolean = true
    ) {
        if (animate && ::binding.isInitialized && section != activeSection) {
            HmiNavigator.fadeSections(binding.launcherRoot as android.view.ViewGroup)
        }
        activeSection = section
        if (recordHistory) {
            if (section == HomeSection.COCKPIT) {
                HmiNavigator.resetToRoot()
            } else {
                HmiNavigator.recordCurrent(currentRoute())
            }
        }
        val showCockpit = section == HomeSection.COCKPIT
        val showWidgets = section == HomeSection.WIDGETS
        val showClimate = section == HomeSection.CLIMATE
        val showBack = !showCockpit
        val isOcean = activeTheme == CockpitTheme.OCEAN_SPATIAL
        val isDay = ObsidianTokens.isHighContrastDay(this)
        val palette = ObsidianTokens.palette(activeTheme, isDay)

        HmiShellController.setObsidianBackVisible(binding.obsidianTopBar, showBack)
        HmiShellController.setOceanBackVisible(binding.oceanWidgetsTopBar, showBack)
        HmiShellController.setOceanBackVisible(binding.oceanClimateBoardContainer.oceanClimateTopBar, showBack)

        binding.ivOceanHeroCar.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.oceanSpatialCockpitContainer.visibility = if (showCockpit && isOcean) View.VISIBLE else View.GONE
        binding.luxuryCockpitContainer.visibility = if (showCockpit && !isOcean) View.VISIBLE else View.GONE
        binding.widgetsBoardContainer.visibility = if (showWidgets) View.VISIBLE else View.GONE
        binding.oceanClimateBoardContainer.root.visibility = if (showClimate && isOcean) View.VISIBLE else View.GONE
        binding.climateBoardContainer.root.visibility = if (showClimate && !isOcean) View.VISIBLE else View.GONE

        // Obsidian shell chrome is only shown when Obsidian template is active
        binding.obsidianTopBar.root.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianTopDivider.visibility = if (isOcean) View.GONE else View.VISIBLE
        val showObsidianFooter = !isOcean && (showCockpit || showClimate)
        binding.cockpitFooterContainer.root.visibility = if (showObsidianFooter) View.VISIBLE else View.GONE
        binding.cockpitFooterContainer.btnOverlays.visibility = View.VISIBLE
        binding.cockpitFooterContainer.btnQuickBassToggle.visibility = View.VISIBLE

        // Theme Widgets Board dynamically for BOTH Oceano and Obsidian (+ daylight anti-glare)
        binding.oceanWidgetsHeaderWrap.visibility = if (showWidgets && isOcean) View.VISIBLE else View.GONE
        binding.widgetsBoardContainer.setBackgroundResource(
            when {
                isOcean && isDay -> R.drawable.bg_ocean_stage_scrim_day
                isOcean -> R.drawable.bg_ocean_scrim_75
                else -> 0
            }
        )
        binding.widgetsContextRail.setBackgroundResource(
            when {
                isOcean && isDay -> R.drawable.bg_ocean_glass_pill_day
                isOcean -> R.drawable.bg_ocean_glass_pill
                else -> R.drawable.bg_seg_container
            }
        )
        listOf(
            binding.btnAddWidget to palette.mint,
            binding.btnEditDock to palette.onSurface,
            binding.btnResetWidgets to palette.secondary
        ).forEach { (btn, color) ->
            btn.setBackgroundResource(palette.secondaryBtnDrawableRes)
            btn.setTextColor(color)
        }
        val editActive = ::adapter.isInitialized && adapter.editMode
        binding.btnToggleEditMode.setBackgroundResource(
            if (editActive) palette.primaryBtnDrawableRes else palette.secondaryBtnDrawableRes
        )
        binding.btnToggleEditMode.setTextColor(
            if (editActive) palette.onPrimary else palette.onSurface
        )
        binding.widgetsDockDivider.setBackgroundColor(palette.outlineVariant)
        binding.widgetsDockFooter.setBackgroundColor(palette.chromeBg)
        binding.tvWidgetsDockHint.setTextColor(palette.onSurfaceVariant)
        updateContextTabs()
        rebuildDock()
        if (::adapter.isInitialized && showWidgets && widgetsAdapterDirty) {
            adapter.refreshDynamic()
            widgetsAdapterDirty = false
        }

        binding.consumptionSparkline.applyPalette(palette.primary, palette.onSurfaceVariant)
        binding.launcherRoot.setBackgroundColor(palette.stageBg)
        HmiNavigator.applyWindowBackground(this, palette.stageBg)
        renderHeroSnapshot(activeStateStore().current)
    }

    private fun setupShellBarsAndWidgetsControls() {
        val navCallbacks = HmiShellController.NavCallbacks(
            onCockpit = { setActiveSection(HomeSection.COCKPIT) },
            onWidgets = { setActiveSection(HomeSection.WIDGETS) },
            onClimate = { openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC) },
            onMap = { HmiNavigator.navigate(this, HmiNavDestination.MAP, fromRoute = currentRoute()) },
            onSentry = { HmiNavigator.navigate(this, HmiNavDestination.SENTRY, fromRoute = currentRoute()) },
            onSettings = { HmiNavigator.navigate(this, HmiNavDestination.SETTINGS, fromRoute = currentRoute()) },
            onCockpitLongPress = { showThemeSelectorDialog() },
            onCockpitLongPressAnchor = { anchor -> showThemeSelectorDialog(anchor) }
        )

        val topCallbacks = HmiShellController.TopBarCallbacks(
            nav = navCallbacks,
            onLeftPillClick = {
                if (activeTheme.isOcean()) triggerLiveTelemetrySync() else showRenameDriverDialog()
            },
            on12vSyncClick = { triggerLiveTelemetrySync() },
            onProfileClick = { showProfileSelectorDialog() },
            onProfileAnchorClick = { anchor -> showProfileSelectorDialog(anchor) },
            onVoiceClick = { triggerVoiceFlow() },
            onVoiceLongClick = { startVoiceCommand() },
            onBydHomeClick = {
                prefs.pauseHomeInterceptUntilMs = System.currentTimeMillis() + 20_000L
                val bydHome = OfficialHomeManager.findStockBydHomeIntent(this)
                if (bydHome != null) {
                    runCatching { startActivity(bydHome) }.onFailure {
                        toast("Tela BYD original não encontrada.")
                    }
                } else {
                    toast("Tela BYD original não encontrada.")
                }
            },
            onBackClick = { handleLauncherBack() }
        )

        val toggleBassEq = {
            val next = !prefs.eqEnabled
            prefs.eqEnabled = next
            companionService?.audioManager?.setEnabled(next)
            renderHeroSnapshot(activeStateStore().current)
            toast(if (next) "Bass Booster & EQ ATIVO" else "Bass Booster & EQ DESATIVADO")
        }

        val dockCallbacks = HmiShellController.DockCallbacks(
            onWindows = { VehicleQuickDialogs.showWindowsDialog(this, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onWindowsAnchor = { anchor -> VehicleQuickDialogs.showWindowsDialog(this, anchorView = anchor, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onSunroof = { VehicleQuickDialogs.showSunroofDialog(this, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onSunroofAnchor = { anchor -> VehicleQuickDialogs.showSunroofDialog(this, anchorView = anchor, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onTrunk = { runVehicleAction(VehicleAction.TRUNK_TOGGLE) },
            onLocks = {
                val action = if (activeStateStore().current.doorsLocked) {
                    VehicleAction.DOORS_UNLOCK
                } else {
                    VehicleAction.DOORS_LOCK
                }
                runVehicleAction(action)
            },
            onWaze = { launchPackage("com.waze") },
            onWazeLongClick = { openSplitComposer() },
            onYouTube = { launchPackage(FreeformSplitManager.resolveBestYouTubePackage(this)) },
            onToggleBassEq = toggleBassEq,
            onSplit = { openSplitComposer() },
            onSplitLongClick = { showSplitPresetsDialog() },
            onOverlays = { showOverlaysDialog() },
            onOverlaysAnchor = { anchor -> showOverlaysDialog(anchor) }
        )

        // Bind EVERY top navbar and bottom dock/footer once through HmiShellController
        HmiShellController.bindObsidianTopBar(this, binding.obsidianTopBar, topCallbacks)
        HmiShellController.bindObsidianFooterBar(this, binding.cockpitFooterContainer, dockCallbacks)

        HmiShellController.bindOceanNavPill(binding.oceanNavPill, navCallbacks)
        HmiShellController.bindOceanNavPill(binding.oceanRoadNavPill, navCallbacks)
        HmiShellController.bindOceanTopBar(binding.oceanWidgetsTopBar, topCallbacks)
        HmiShellController.bindOceanTopBar(
            binding.oceanClimateBoardContainer.oceanClimateTopBar,
            topCallbacks
        )
        HmiShellController.bindOceanFloatingDock(binding.oceanBottomDock, dockCallbacks)
        HmiShellController.bindOceanFloatingDock(
            binding.oceanClimateBoardContainer.oceanClimateBottomDock,
            dockCallbacks
        )

        // Widgets Board context & edit actions
        binding.btnBackToCockpit.setOnClickListener { setActiveSection(HomeSection.COCKPIT) }
        binding.tabParked.setOnClickListener { switchContext(LayoutContext.PARKED) }
        binding.tabDriving.setOnClickListener {
            setActiveSection(HomeSection.WIDGETS)
            switchContext(LayoutContext.DRIVING)
        }
        binding.tabCharging.setOnClickListener {
            setActiveSection(HomeSection.WIDGETS)
            switchContext(LayoutContext.CHARGING)
        }

        binding.btnToggleEditMode.setOnClickListener {
            if (activeSection != HomeSection.WIDGETS) {
                setActiveSection(HomeSection.WIDGETS)
            }
            val next = !adapter.editMode
            adapter.editMode = next
            val p = ObsidianTokens.palette(activeTheme)
            binding.btnToggleEditMode.text = if (next) "Concluir" else "Editar"
            binding.btnToggleEditMode.setBackgroundResource(
                if (next) p.primaryBtnDrawableRes else p.secondaryBtnDrawableRes
            )
            binding.btnToggleEditMode.setTextColor(
                if (next) p.onPrimary else p.onSurfaceVariant
            )
        }

        binding.btnAddWidget.setOnClickListener { showAddWidgetDialog() }
        binding.btnEditDock.setOnClickListener { showEditDockDialog() }
        binding.btnResetWidgets.setOnClickListener {
            ObsidianDialogs.showConfirm(
                context = this,
                title = "Redefinir layout?",
                subtitle = "Contexto: ${currentContext.labelPt}",
                message = "Os widgets e tamanhos personalizados de '${currentContext.labelPt}' serão restaurados para o padrão de fábrica.",
                positiveText = "Redefinir",
                negativeText = "Cancelar",
                destructive = true
            ) {
                val defaults = widgetRepo.resetToDefault(currentContext)
                adapter.submitItems(defaults)
                toast("Layout '${currentContext.labelPt}' restaurado!", AppToast.Severity.SUCCESS)
            }
        }
    }

    private fun CockpitTheme.isOcean(): Boolean = this == CockpitTheme.OCEAN_SPATIAL

    private fun triggerLiveTelemetrySync() {
        val svc = companionService
        if (svc != null && !isManualSyncRunning) {
            isManualSyncRunning = true
            binding.tvHeroBatteryBadge.text = "↻ Sync..."
            lifecycleScope.launch {
                try {
                    val r = svc.refreshLiveTelemetryNow(priority = true)
                    toast("Live: SoC ${r.socPercent ?: "--"}% · EV ${r.evRangeKm ?: "--"}km · Comb ${r.fuelRangeKm ?: "--"}km · ${r.gear ?: "--"}")
                } finally {
                    isManualSyncRunning = false
                    renderHeroSnapshot(svc.stateStore.current)
                }
            }
        }
    }

    private fun setupOceanSpatialControls() {
        val toggleKmLUnit: (View) -> Unit = { v ->
            HmiShellController.haptic(v)
            prefs.showKmPerLiter = !prefs.showKmPerLiter
            renderHeroSnapshot(activeStateStore().current)
            toast(if (prefs.showKmPerLiter) "Consumo em km/L" else "Consumo em L/100km")
        }
        val toggleBassEq: (View) -> Unit = { v ->
            HmiShellController.haptic(v)
            val next = !prefs.eqEnabled
            prefs.eqEnabled = next
            companionService?.audioManager?.setEnabled(next)
            renderHeroSnapshot(activeStateStore().current)
            toast(if (next) "Bass Booster & EQ ATIVO" else "Bass Booster & EQ DESATIVADO")
        }

        // --- Parked (P) Overlay --- (click restricted to KPI row to avoid accidental triggers inside nested buttons)
        binding.oceanAutonomyKpiTap.setOnClickListener { v ->
            HmiShellController.haptic(v)
            openAutonomyPage()
        }
        binding.btnOceanAutonomyExpand.setOnClickListener { v ->
            HmiShellController.haptic(v)
            oceanAutonomyExpanded = !oceanAutonomyExpanded
            renderHeroSnapshot(activeStateStore().current)
        }
        binding.btnOceanSocOff.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.SOC_TARGET_OFF) }
        binding.btnOceanSoc30.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.SOC_TARGET_30) }
        binding.btnOceanSoc50.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.SOC_TARGET_50) }
        binding.btnOceanSoc70.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.SOC_TARGET_70) }
        binding.btnOceanLkaToggle.setOnClickListener { v ->
            HmiShellController.haptic(v)
            val mode = activeStateStore().current.laneAssistMode
            val nextAction = when {
                mode.equals("Off", ignoreCase = true) -> VehicleAction.LANE_ASSIST_WARNING
                mode.equals("Avisos", ignoreCase = true) -> VehicleAction.LANE_ASSIST_KEEP
                else -> VehicleAction.LKA_OFF
            }
            runVehicleAction(nextAction)
        }
        binding.btnOceanSteerComfort.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.STEERING_COMFORT) }
        binding.btnOceanSteerSport.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.STEERING_SPORT) }
        binding.btnOceanParkedGearStatus.setOnClickListener { view ->
            HmiShellController.haptic(view)
            showOceanHomeWidgetsPopover(view)
        }
        binding.cardOceanDrive.setOnLongClickListener { view ->
            HmiShellController.haptic(view)
            showOceanHomeWidgetsPopover(view)
            true
        }
        binding.cardOceanWazeWidget.setOnLongClickListener { view ->
            HmiShellController.haptic(view)
            showOceanHomeWidgetsPopover(view)
            true
        }
        binding.cardOceanYouTubeWidget.setOnLongClickListener { view ->
            HmiShellController.haptic(view)
            showOceanHomeWidgetsPopover(view)
            true
        }
        binding.tvOceanStatusTpms.setOnClickListener { v ->
            HmiShellController.haptic(v)
            prefs.showTpmsBar = !prefs.showTpmsBar
            renderHeroSnapshot(activeStateStore().current)
            toast(if (prefs.showTpmsBar) "TPMS em bar" else "TPMS em PSI")
        }
        binding.btnOceanParkedProfile.setOnClickListener { view ->
            HmiShellController.haptic(view)
            showProfileSelectorDialog(view)
        }
        binding.btnOceanParkedVoice.setOnClickListener { v ->
            HmiShellController.haptic(v)
            if (prefs.geminiLiveEnabled && companionService != null) {
                openGeminiLiveDialog()
            } else {
                startVoiceCommand()
            }
        }
        binding.btnOceanParkedVoice.setOnLongClickListener { v ->
            HmiShellController.haptic(v)
            startVoiceCommand()
            true
        }
        binding.tvOceanConsumption.setOnClickListener(toggleKmLUnit)
        binding.tvOceanBattery12v.setOnClickListener { HmiShellController.haptic(it); triggerLiveTelemetrySync() }
        binding.oceanCarStageTapArea.setOnClickListener { triggerLiveTelemetrySync() }

        binding.btnOceanEco.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.DRIVE_MODE_ECO) }
        binding.btnOceanNormal.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.DRIVE_MODE_NORMAL) }
        binding.btnOceanSport.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.DRIVE_MODE_SPORT) }
        binding.btnOceanSnow.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.DRIVE_MODE_SNOW) }

        binding.btnOceanEv.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.EV_MODE) }
        binding.btnOceanHev.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.HEV_MODE) }
        binding.btnOceanRegenStd.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.REGEN_STANDARD) }
        binding.btnOceanRegenHigh.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.REGEN_HIGH) }

        // --- Fast-Access Waze Widget ---
        val openActiveWaze: (View) -> Unit = { v ->
            HmiShellController.haptic(v)
            when (selectedWazePreset) {
                WazeHomePreset.HOME -> {
                    val addr = prefs.geminiLiveHomeDestination
                    if (addr.isBlank()) promptHomeDestinationAndNavigate()
                    else navigateWazeQuick(addr, true, "Abrindo Waze para Casa...")
                }
                WazeHomePreset.WORK -> {
                    navigateWazeQuick(prefs.geminiLiveWorkDestination, true, "Abrindo Waze para Trabalho...")
                }
                WazeHomePreset.CHARGE -> {
                    navigateWazeQuick("eletroposto", false, "Buscando eletropostos no Waze...")
                }
                WazeHomePreset.NONE -> launchPackage("com.waze")
            }
        }
        binding.btnOceanWazeOpen.setOnClickListener(openActiveWaze)
        binding.btnOceanWazeRouteBox.setOnClickListener(openActiveWaze)
        binding.btnOceanWazeHome.setOnClickListener { v ->
            HmiShellController.haptic(v)
            selectedWazePreset = WazeHomePreset.HOME
            renderOceanHomeWidgets()
            val addr = prefs.geminiLiveHomeDestination
            if (addr.isBlank()) promptHomeDestinationAndNavigate()
            else navigateWazeQuick(addr, true, "Abrindo Waze para Casa...")
        }
        binding.btnOceanWazeHome.setOnLongClickListener {
            promptHomeDestinationAndNavigate()
            true
        }
        binding.btnOceanWazeWork.setOnClickListener { v ->
            HmiShellController.haptic(v)
            selectedWazePreset = WazeHomePreset.WORK
            renderOceanHomeWidgets()
            navigateWazeQuick(prefs.geminiLiveWorkDestination, true, "Abrindo Waze para Trabalho...")
        }
        binding.btnOceanWazeCharge.setOnClickListener { v ->
            HmiShellController.haptic(v)
            selectedWazePreset = WazeHomePreset.CHARGE
            renderOceanHomeWidgets()
            navigateWazeQuick("eletroposto", false, "Buscando eletropostos no Waze...")
        }

        // --- Fast-Access YouTube Widget ---
        binding.btnOceanYtOpen.setOnClickListener { v ->
            HmiShellController.haptic(v)
            launchPackage(FreeformSplitManager.resolveBestYouTubePackage(this))
        }
        binding.btnOceanYtPrev.setOnClickListener { v ->
            HmiShellController.haptic(v)
            val hub = companionService?.mediaSessionHub
            if (hub != null) hub.previous() else dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            toast("Mídia: faixa anterior")
        }
        binding.btnOceanYtPlayPause.setOnClickListener { v ->
            HmiShellController.haptic(v)
            val hub = companionService?.mediaSessionHub
            if (hub != null && hub.nowPlaying.value.hasRealSession) {
                hub.playPause()
            } else {
                val am = getSystemService(AudioManager::class.java)
                val currentlyPlaying = oceanYtPlayingOverride ?: (am?.isMusicActive == true)
                oceanYtPlayingOverride = !currentlyPlaying
                if (hub != null) hub.playPause() else dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                renderOceanHomeWidgets()
            }
        }
        binding.btnOceanYtNext.setOnClickListener { v ->
            HmiShellController.haptic(v)
            val hub = companionService?.mediaSessionHub
            if (hub != null) hub.next() else dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            toast("Mídia: próxima faixa")
        }

        // --- Active Road Mode (D) HUD bindings (oversized 50-52dp targets) ---
        binding.btnOceanRoadGearBadge.setOnClickListener { view ->
            HmiShellController.haptic(view)
            if (roadModePreview && !activeStateStore().current.gear.equals("D", ignoreCase = true)) {
                roadModePreview = false
                lastDisplayedRoadMode = false
                renderHeroSnapshot(activeStateStore().current)
                toast("Preview Modo Estrada encerrado")
            } else {
                showOceanHomeWidgetsPopover(view)
            }
        }
        binding.btnOceanRoadAutonomy.setOnClickListener { HmiShellController.haptic(it); openAutonomyPage() }
        binding.tvOceanRoadConsumption.setOnClickListener(toggleKmLUnit)

        binding.btnOceanRoadMic.setOnClickListener { v ->
            HmiShellController.haptic(v)
            if (prefs.geminiLiveEnabled && companionService != null) {
                openGeminiLiveDialog()
            } else {
                startVoiceCommand()
            }
        }
        binding.btnOceanRoadMic.setOnLongClickListener { v ->
            HmiShellController.haptic(v)
            startVoiceCommand()
            true
        }
        binding.oceanRoadCarTapArea.setOnClickListener { triggerLiveTelemetrySync() }

        binding.btnOceanRoadEco.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.DRIVE_MODE_ECO) }
        binding.btnOceanRoadNormal.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.DRIVE_MODE_NORMAL) }
        binding.btnOceanRoadSport.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.DRIVE_MODE_SPORT) }
        binding.btnOceanRoadSnow.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.DRIVE_MODE_SNOW) }

        binding.btnOceanRoadEv.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.EV_MODE) }
        binding.btnOceanRoadHev.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.HEV_MODE) }
        binding.btnOceanRoadRegenStd.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.REGEN_STANDARD) }
        binding.btnOceanRoadRegenHigh.setOnClickListener { HmiShellController.haptic(it); runVehicleAction(VehicleAction.REGEN_HIGH) }

        binding.btnOceanRoadWaze.setOnClickListener { HmiShellController.haptic(it); launchPackage("com.waze") }
        binding.btnOceanRoadWaze.setOnLongClickListener {
            openSplitComposer()
            true
        }
        binding.btnOceanRoadClimate.setOnClickListener { v ->
            HmiShellController.haptic(v)
            openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC)
        }
        binding.btnOceanRoadBassEq.setOnClickListener(toggleBassEq)
        binding.btnOceanRoadRevanced.setOnClickListener { v ->
            HmiShellController.haptic(v)
            launchPackage(FreeformSplitManager.resolveBestYouTubePackage(this))
        }
        binding.btnOceanRoadSplit.setOnClickListener { HmiShellController.haptic(it); openSplitComposer() }
        binding.btnOceanRoadSplit.setOnLongClickListener {
            showSplitPresetsDialog()
            true
        }
    }

    private fun showThemeSelectorDialog(anchorView: View? = null) {
        VehicleQuickDialogs.showCockpitThemeDialog(
            context = this,
            prefs = prefs,
            showRoadPreviewToggle = activeTheme == CockpitTheme.OCEAN_SPATIAL,
            inRoadMode = isOceanRoadMode(activeStateStore().current),
            anchorView = anchorView,
            onThemeSelected = { chosen ->
                activeTheme = chosen
                widgetsAdapterDirty = true
                setActiveSection(activeSection, recordHistory = false, animate = false)
                toast("Tema ativado: ${chosen.titlePt}")
            },
            onToggleRoadPreview = {
                roadModePreview = !roadModePreview
                lastDisplayedRoadMode = roadModePreview || activeStateStore().current.gear.equals("D", ignoreCase = true)
                renderHeroSnapshot(activeStateStore().current)
                toast(if (roadModePreview) "Preview Modo Estrada (D) ativo" else "Preview Modo Estrada encerrado")
            }
        )
    }

    private fun setupLuxuryCockpitControls() {
        binding.cardAutonomyHero.setOnClickListener { openAutonomyPage() }
        binding.cardConsumption.setOnClickListener { openAutonomyPage() }
        binding.btnOpenAutonomyCenter.setOnClickListener { openAutonomyPage() }

        binding.btnToggleUnitKmL.setOnClickListener {
            prefs.showKmPerLiter = !prefs.showKmPerLiter
            renderHeroSnapshot(activeStateStore().current)
            toast(if (prefs.showKmPerLiter) "Consumo em km/L" else "Consumo em L/100km")
        }

        binding.cardTpms.setOnClickListener {
            prefs.showTpmsBar = !prefs.showTpmsBar
            renderHeroSnapshot(activeStateStore().current)
        }

        binding.cardBattery12v.setOnClickListener { triggerLiveTelemetrySync() }
        binding.ivHeroCar.setOnClickListener { triggerLiveTelemetrySync() }

        binding.tileWindows.setOnClickListener { view ->
            VehicleQuickDialogs.showWindowsDialog(this, anchorView = view, snapshot = activeStateStore().current, onAction = ::runVehicleAction)
        }
        binding.tileSunroof.setOnClickListener { view ->
            VehicleQuickDialogs.showSunroofDialog(this, anchorView = view, snapshot = activeStateStore().current, onAction = ::runVehicleAction)
        }
        binding.tileSunshade.setOnClickListener {
            val action = if (activeStateStore().current.sunshadeOpen) VehicleAction.SUNSHADE_CLOSE else VehicleAction.SUNSHADE_OPEN
            runVehicleAction(action)
        }
        binding.tileTrunk.setOnClickListener { runVehicleAction(VehicleAction.TRUNK_TOGGLE) }
        binding.tileLocks.setOnClickListener {
            val action = if (activeStateStore().current.doorsLocked) VehicleAction.DOORS_UNLOCK else VehicleAction.DOORS_LOCK
            runVehicleAction(action)
        }
        binding.tileClimate.setOnClickListener { openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC) }
        binding.tileSeats.setOnClickListener { openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.SEATS) }
        binding.tileLights.setOnClickListener { runVehicleAction(VehicleAction.LIGHTS_FLASH_HORN) }

        binding.btnSegRegenStd.setOnClickListener { runVehicleAction(VehicleAction.REGEN_STANDARD) }
        binding.btnSegRegenHigh.setOnClickListener { runVehicleAction(VehicleAction.REGEN_HIGH) }

        binding.btnSegSteerComfort.setOnClickListener { runVehicleAction(VehicleAction.STEERING_COMFORT) }
        binding.btnSegSteerSport.setOnClickListener { runVehicleAction(VehicleAction.STEERING_SPORT) }

        binding.btnSegBrakeNormal.setOnClickListener { runVehicleAction(VehicleAction.BRAKE_COMFORT) }
        binding.btnSegBrakeSport.setOnClickListener { runVehicleAction(VehicleAction.BRAKE_SPORT) }

        binding.btnSegLaneOff.setOnClickListener { runVehicleAction(VehicleAction.LKA_OFF) }
        binding.btnSegLaneWarn.setOnClickListener { runVehicleAction(VehicleAction.LANE_ASSIST_WARNING) }
        binding.btnSegLaneKeep.setOnClickListener { runVehicleAction(VehicleAction.LANE_ASSIST_KEEP) }
        binding.btnSegLaneNormal.setOnClickListener { runVehicleAction(VehicleAction.LANE_ASSIST_NORMAL) }
        binding.btnSegLaneSport.setOnClickListener { runVehicleAction(VehicleAction.LANE_ASSIST_SPORT) }

        binding.btnSegEv.setOnClickListener { runVehicleAction(VehicleAction.EV_MODE) }
        binding.btnSegHev.setOnClickListener { runVehicleAction(VehicleAction.HEV_MODE) }

        binding.btnSegEco.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_ECO) }
        binding.btnSegNormal.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_NORMAL) }
        binding.btnSegSport.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_SPORT) }
        binding.btnSegSnow.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_SNOW) }

        binding.btnSegSocOff.setOnClickListener { runVehicleAction(VehicleAction.SOC_TARGET_OFF) }
        binding.btnSegSoc30.setOnClickListener { runVehicleAction(VehicleAction.SOC_TARGET_30) }
        binding.btnSegSoc50.setOnClickListener { runVehicleAction(VehicleAction.SOC_TARGET_50) }
        binding.btnSegSoc70.setOnClickListener { runVehicleAction(VehicleAction.SOC_TARGET_70) }

        binding.btnTripTimerCard.setOnClickListener {
            val svc = companionService
            val p = ObsidianTokens.palette(this)
            val hasActive = svc?.tripTracker?.activeTrip?.value != null
            val options = listOf(
                ObsidianDialogs.Option(
                    title = "Ver Histórico & Exportar",
                    subtitle = "Gráficos de consumo, economia DM-i e arquivos CSV/JSON",
                    badge = "HISTÓRICO",
                    badgeColor = p.cyan
                ),
                if (hasActive) {
                    ObsidianDialogs.Option(
                        title = "Encerrar viagem atual",
                        subtitle = "Finaliza o registro em andamento e exibe o resumo",
                        badge = "ATIVA",
                        badgeColor = p.mint
                    )
                } else {
                    ObsidianDialogs.Option(
                        title = "Exportar CSV agora",
                        subtitle = "Salva imediatamente o histórico de viagens em CSV",
                        badge = "CSV",
                        badgeColor = p.mint
                    )
                },
                ObsidianDialogs.Option(
                    title = "Zerar contador de viagem",
                    subtitle = "Reinicia distância, tempo e consumo desta sessão",
                    badge = "ZERAR",
                    badgeColor = p.error,
                    destructive = true
                )
            )
            ObsidianDialogs.showOptionList(
                context = this,
                title = "Viagens & Histórico de Consumo",
                subtitle = if (hasActive) "Viagem em andamento detectada" else "Gerenciar registros DM-i",
                options = options,
                cancelText = "Fechar"
            ) { which ->
                when (which) {
                    0 -> openConsumptionHistory()
                    1 -> if (hasActive) {
                        svc?.tripTracker?.endActiveTripManually()
                        maybeShowPendingTripSummary()
                    } else {
                        TripDialogs.exportConsumptionFile(this, tripRepo, ConsumptionExportFormat.CSV).fold(
                            onSuccess = { toast("CSV exportado: ${it.displayLocation}") },
                            onFailure = { toast("Erro ao exportar: ${it.message}") }
                        )
                    }
                    2 -> {
                        svc?.tripTracker?.resetActiveTrip() ?: activeStateStore().update {
                            it.copy(
                                tripActive = false,
                                tripDistanceKm = 0f,
                                tripFuelLiters = 0f,
                                tripElectricKwh = 0f,
                                tripStartedAtMs = System.currentTimeMillis()
                            )
                        }
                        toast("Contador de viagem atual zerado!")
                    }
                }
            }
        }
    }

    private fun openAutonomyPage() {
        HmiNavigator.navigate(this, HmiNavDestination.MAP, autonomy = true, fromRoute = currentRoute())
    }

    private fun showRenameDriverDialog() {
        val input = ObsidianDialogs.styledInput(
            context = this,
            hint = "Seu nome (ex: Luiz)",
            initialText = prefs.driverDisplayName
        )
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ObsidianDialogs.styledLabel(this@LauncherActivity, "NOME NA SAUDAÇÃO"))
            addView(input)
        }
        ObsidianDialogs.showCustom(
            context = this,
            title = "Nome na Saudação",
            subtitle = "Exibido na barra superior do Cockpit",
            content = content,
            positiveText = "Salvar",
            negativeText = "Cancelar",
            maxWidthDp = 480
        ) {
            prefs.driverDisplayName = input.text.toString()
            updateGreetingAndDate()
        }
    }

    private fun switchContext(ctx: LayoutContext) {
        currentContext = ctx
        prefs.activeLayoutContext = ctx.name
        updateContextTabs()
        val loaded = widgetRepo.load(ctx)
        adapter.submitItems(loaded)
        renderHeroSnapshot(activeStateStore().current)
    }

    private fun updateContextTabs() {
        val isOcean = activeTheme == CockpitTheme.OCEAN_SPATIAL
        val pal = ObsidianTokens.palette(activeTheme, ObsidianTokens.isHighContrastDay(this))
        fun style(view: TextView, selected: Boolean) {
            if (isOcean) {
                if (selected) {
                    view.setBackgroundResource(R.drawable.bg_ocean_pill_cyan)
                    view.setTextColor(ObsidianTokens.OCEAN_DEEP)
                    view.typeface = HmiFonts.SANS_BOLD
                } else {
                    view.background = null
                    view.setTextColor(pal.onSurface)
                    view.typeface = HmiFonts.SANS_REGULAR
                }
            } else {
                view.setBackgroundResource(if (selected) R.drawable.bg_seg_active else R.drawable.bg_seg_inactive)
                view.setTextColor(if (selected) pal.onPrimary else pal.onSurfaceVariant)
                view.typeface = HmiFonts.SANS_BOLD
            }
        }
        style(binding.tabParked, currentContext == LayoutContext.PARKED)
        style(binding.tabDriving, currentContext == LayoutContext.DRIVING)
        style(binding.tabCharging, currentContext == LayoutContext.CHARGING)
    }

    private fun runVehicleAction(action: VehicleAction) {
        val svc = companionService
        if (svc == null) {
            toast("Serviço inicializando...", AppToast.Severity.WARNING)
            return
        }
        if (!inFlightActions.add(action)) {
            return
        }
        lifecycleScope.launch {
            try {
                val report = svc.vehicleController.executeAction(action)
                renderHeroSnapshot(svc.stateStore.current)
                if (::adapter.isInitialized && activeSection == HomeSection.WIDGETS) {
                    adapter.refreshDynamic()
                }
                toast(
                    report.summary,
                    if (report.success) AppToast.Severity.SUCCESS else AppToast.Severity.ERROR
                )
            } finally {
                inFlightActions.remove(action)
            }
        }
    }

    private fun openClimateAndSeatsPanel(
        @Suppress("UNUSED_PARAMETER") initialTab: ClimateAndSeatsDialog.Tab,
        recordHistory: Boolean = true
    ) {
        setActiveSection(HomeSection.CLIMATE, recordHistory = recordHistory)
        val svc = companionService
        if (svc != null && svc.adbClient.isConnected()) {
            lifecycleScope.launch {
                val r = svc.refreshClimateQuickNow(priority = true)
                renderHeroSnapshot(svc.stateStore.current)
                if (activeSection == HomeSection.CLIMATE) {
                    binding.cockpitFooterContainer.tvHeroBodyStatus.text =
                        "Live · A/C ${if (r.acOn == true) "ON" else if (r.acOn == false) "OFF" else "--"} · ${r.acTargetTempC ?: "--"}°C · Vent ${r.acFanLevel ?: "--"} · Mot V${r.seatDriverVentLevel ?: "-"}/A${r.seatDriverHeatLevel ?: "-"}"
                }
            }
        }
    }

    private fun showProfileSelectorDialog(anchorView: View? = null) {
        VehicleQuickDialogs.showDriverProfileDialog(
            context = this,
            scope = lifecycleScope,
            prefs = prefs,
            profileRepo = profileRepo,
            companionService = companionService,
            anchorView = anchorView
        ) { _, summary ->
            renderHeroSnapshot(activeStateStore().current)
            if (::adapter.isInitialized) adapter.refreshDynamic()
            summary?.let { toast(it) }
        }
    }

    private fun openSplitComposer() {
        SplitDialogs.showSplitComposerDialog(
            context = this,
            prefs = prefs,
            splitPresetRepo = splitPresetRepo,
            isSplitActive = companionService?.splitManager?.hasActiveOrSuspendedSplit == true,
            onExitSplit = {
                val svc = companionService ?: return@showSplitComposerDialog
                lifecycleScope.launch {
                    val res = svc.splitManager.exitSplit()
                    toast(res.message)
                }
            }
        ) { pkg1, pkg2, ratio, orientation ->
            prefs.app1Package = pkg1
            prefs.app2Package = pkg2
            prefs.splitRatioPercent = ratio
            prefs.splitOrientation = orientation
            renderHeroSnapshot(activeStateStore().current)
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
                toast(res.message)
            }
        }
    }

    private fun showSplitPresetsDialog() {
        val p = ObsidianTokens.palette(this)
        val presets = splitPresetRepo.loadAll()
        val hasSplit = companionService?.splitManager?.hasActiveOrSuspendedSplit == true
        val options = mutableListOf<ObsidianDialogs.Option>()
        presets.forEach {
            val desc = when {
                it.isSingleFullscreen -> "Tela Cheia"
                it.app1Bounds.isNotBlank() && it.app2Bounds.isNotBlank() -> "Livre"
                it.orientation == FreeformSplitManager.ORIENTATION_VERTICAL -> "↕ ${it.ratioPercent}/${100 - it.ratioPercent}"
                else -> "↔ ${it.ratioPercent}/${100 - it.ratioPercent}"
            }
            options.add(
                ObsidianDialogs.Option(
                    title = it.name,
                    subtitle = "${it.app1Pkg} + ${it.app2Pkg}".takeIf { _ -> !it.isSingleFullscreen } ?: it.app1Pkg,
                    badge = desc.uppercase(ptBr),
                    badgeColor = p.cyan
                )
            )
        }
        options.add(
            ObsidianDialogs.Option(
                title = "Fechar Split atual (Tela cheia)",
                subtitle = "Encerra o Split Nativo/Overlay/Freeform imediatamente",
                badge = if (hasSplit) "ATIVO" else "SAIR",
                badgeColor = p.error
            )
        )
        options.add(
            ObsidianDialogs.Option(
                title = "Modo do Split",
                subtitle = "Alternar entre Nativo, Overlay Flutuante e Freeform ADB",
                badge = FreeformSplitManager.splitModeShortLabel(prefs.splitMode).uppercase(ptBr),
                badgeColor = p.mint
            )
        )
        options.add(
            ObsidianDialogs.Option(
                title = "Novo split",
                subtitle = "Escolher quaisquer 2 aplicativos e proporção",
                badge = "NOVO",
                badgeColor = p.mint
            )
        )
        options.add(
            ObsidianDialogs.Option(
                title = "Dimensões livres (px)",
                subtitle = "Definir retângulos personalizados em pixels",
                badge = "PX",
                badgeColor = p.secondary
            )
        )
        options.add(
            ObsidianDialogs.Option(
                title = "Alça de redimensionamento ao vivo",
                subtitle = "Exibe divisor arrastável enquanto os apps estão abertos",
                badge = if (prefs.splitResizeHandleEnabled) "ON" else "OFF",
                badgeColor = if (prefs.splitResizeHandleEnabled) p.mint else p.onSurfaceVariant,
                selected = prefs.splitResizeHandleEnabled
            )
        )

        ObsidianDialogs.showOptionList(
            context = this,
            title = "Tela Dividida",
            subtitle = "Modo atual: ${FreeformSplitManager.splitModeShortLabel(prefs.splitMode)}",
            options = options,
            cancelText = "Cancelar"
        ) { which ->
            when {
                which < presets.size -> launchSplitPreset(presets[which])
                which == presets.size -> {
                    val svc = companionService ?: return@showOptionList
                    lifecycleScope.launch {
                        val res = svc.splitManager.exitSplit()
                        toast(res.message)
                    }
                }
                which == presets.size + 1 -> showSplitModeChooserDialog()
                which == presets.size + 2 -> openSplitComposer()
                which == presets.size + 3 -> {
                    SplitDialogs.showCustomDimensionsDialog(context = this, prefs = prefs) {
                        renderHeroSnapshot(activeStateStore().current)
                        toast("Dimensões salvas! Toque em Split para abrir.")
                    }
                }
                else -> {
                    prefs.splitResizeHandleEnabled = !prefs.splitResizeHandleEnabled
                    companionService?.syncSplitResizeOverlay()
                    toast("Alça ao vivo: ${if (prefs.splitResizeHandleEnabled) "ATIVADA" else "DESATIVADA"}")
                }
            }
        }
    }

    private fun showSplitModeChooserDialog() {
        val p = ObsidianTokens.palette(this)
        val modes = listOf(
            Triple(FreeformSplitManager.MODE_NATIVE, "Split Nativo (Android / BYD)", "Mais compatível no DiLink 3.0"),
            Triple(FreeformSplitManager.MODE_OVERLAY, "Sobrepor Apps (Overlay Flutuante)", "Sem precisar de ADB"),
            Triple(FreeformSplitManager.MODE_FREEFORM, "Freeform (Janelas Livres)", "Modo 5 via ADB com bounds personalizados")
        )
        val options = modes.map { (mode, title, subtitle) ->
            val selected = mode == prefs.splitMode
            ObsidianDialogs.Option(
                title = title,
                subtitle = subtitle,
                badge = if (selected) "ATIVO" else null,
                badgeColor = p.mint,
                selected = selected
            )
        }
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Modo da Tela Dividida",
            subtitle = "Escolha o motor usado ao abrir splits",
            options = options,
            cancelText = "Fechar"
        ) { which ->
            val chosen = modes[which].first
            prefs.splitMode = chosen
            renderHeroSnapshot(activeStateStore().current)
            toast("Modo Split: ${FreeformSplitManager.splitModeShortLabel(chosen)}")
        }
    }

    private fun launchSplitPreset(preset: SplitPreset?) {
        val svc = companionService ?: return
        lifecycleScope.launch {
            val res = if (preset != null) {
                svc.splitManager.launchPreset(preset)
            } else {
                svc.splitManager.launchCustomSplit()
            }
            toast(res.message)
        }
    }

    private fun showOverlaysDialog(anchorView: View? = null) {
        VehicleQuickDialogs.showOverlaysDialog(
            activity = this,
            rootView = binding.root,
            scope = lifecycleScope,
            prefs = prefs,
            companionService = companionService,
            includeNavBarOptions = true,
            anchorView = anchorView
        ) { msg ->
            msg?.let { toast(it) }
        }
    }

    private fun runHotDayStart() {
        val svc = companionService ?: return
        lifecycleScope.launch {
            val r = svc.vehicleController.runHotDayStart(svc.stateStore.current.outsideTempC)
            toast(r.summary)
        }
    }

    private fun setupWidgetGrid() {
        val widgets = widgetRepo.load(currentContext)
        adapter = LauncherWidgetAdapter(
            context = this,
            items = widgets,
            prefs = prefs,
            callbacks = object : LauncherWidgetAdapter.Callbacks {
                override fun onStartDrag(holder: RecyclerView.ViewHolder) {
                    itemTouchHelper.startDrag(holder)
                }

                override fun onLayoutChanged() {
                    widgetRepo.save(adapter.items, currentContext)
                }

                override fun onRenameRequested(widget: WidgetInstance, position: Int) {
                    showRenameDialog(widget, position)
                }

                override fun onApplyAutomationNow() {
                    val svc = companionService ?: return
                    lifecycleScope.launch {
                        val report = svc.vehicleController.applyStartupAutomations()
                        toast(report.summary)
                    }
                }

                override fun onVehicleAction(action: VehicleAction) = runVehicleAction(action)
                override fun onLaunchSplitPreset(preset: SplitPreset?) = launchSplitPreset(preset)
                override fun onBassChanged(strength: Int) {
                    companionService?.audioManager?.setBassStrength(strength)
                }

                override fun onEqToggleChanged(enabled: Boolean) {
                    companionService?.audioManager?.setEnabled(enabled)
                }

                override fun onOpenDiagnostics() {
                    HmiNavigator.navigate(this@LauncherActivity, HmiNavDestination.SETTINGS, fromRoute = currentRoute())
                }

                override fun onHotDayStartNow() = runHotDayStart()
                override fun onOpenClimatePanel() = openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.ALL)

                override fun onToggleSentry(enabled: Boolean) {
                    prefs.dashcamEnabled = enabled
                    val msg = companionService?.dashcamEngine?.syncFromPrefs()?.second
                        ?: if (enabled) "Loop armado · grava ao colocar em D" else "Dashcam desligada"
                    renderHeroSnapshot(activeStateStore().current)
                    toast(msg)
                }

                override fun onToggleWebServer(enabled: Boolean) {
                    val svc = companionService ?: return
                    if (enabled) {
                        val res = svc.webServer.start(prefs.webServerPort)
                        toast(if (res.isSuccess) "Web App ativo na porta ${res.getOrNull()}" else "Erro: ${res.exceptionOrNull()?.message}")
                    } else {
                        svc.webServer.stop()
                        toast("Web App local parado.")
                    }
                }

                override fun onDetectCarPlay() {
                    val svc = companionService ?: return
                    val apps = svc.carProjectionHelper.detectApps()
                    val found = apps.filter { it.installed }.map { it.name }
                    toast(
                        if (found.isEmpty()) "Nenhum receptor CarPlay/AA instalado."
                        else "Instalados: ${found.joinToString(", ")}"
                    )
                }

                override fun onStartVoice() = startVoiceCommand()

                override fun onBackupNow() {
                    val svc = companionService ?: return
                    val file = svc.backupManager.saveBackupFile()
                    toast("Backup salvo em ${file.name}")
                }

                override fun onCheckOta() {
                    OtaUpdateDialog.checkAndShow(this@LauncherActivity, prefs)
                }

                override fun getSnapshot(): VehicleSnapshot = activeStateStore().current
                override fun getTripTotals(): TripTotals? = tripRepo.getTotals()
                override fun getSplitPresets(): List<SplitPreset> = splitPresetRepo.loadAll()
                override fun getClipsCount(): Int = companionService?.dashcamManager?.listClips()?.size ?: 0
                override fun getClipsStorageMb(): Double =
                    (companionService?.dashcamManager?.totalStorageBytes() ?: 0L) / (1024.0 * 1024.0)
                override fun onOpenClips() {
                    HmiNavigator.navigate(
                        this@LauncherActivity,
                        HmiNavDestination.SENTRY,
                        recordings = true,
                        fromRoute = currentRoute()
                    )
                }
            }
        )

        val layoutManager = GridLayoutManager(this, 3).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    return adapter.items.getOrNull(position)?.colSpan?.coerceIn(1, 2) ?: 1
                }
            }
        }

        binding.rvWidgets.layoutManager = layoutManager
        binding.rvWidgets.adapter = adapter

        itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = adapter.editMode

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    adapter.setCardDragging(viewHolder, true)
                }
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                adapter.moveItem(viewHolder.adapterPosition, target.adapterPosition)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                adapter.setCardDragging(viewHolder, false)
                widgetRepo.save(adapter.items, currentContext)
            }
        })
        itemTouchHelper.attachToRecyclerView(binding.rvWidgets)
    }

    private fun rebuildDock() {
        val dock = binding.dockContainer
        dock.removeAllViews()
        val p = ObsidianTokens.palette(activeTheme, ObsidianTokens.isHighContrastDay(this))
        val padH = HmiUiUtils.dp(this, 16)
        val minW = HmiUiUtils.dp(this, 76)
        val btnH = HmiUiUtils.dp(this, 44)
        val gap = HmiUiUtils.dp(this, 8)
        val items = dockRepo.loadAll()
        items.forEachIndexed { idx, item ->
            val isAccent = item.actionType == DockActionType.OPEN_SPLIT_PRESETS
            val btn = TextView(this).apply {
                text = item.label
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = 12.5f
                minWidth = minW
                setPadding(padH, 0, padH, 0)
                typeface = if (isAccent || !p.isOcean) HmiFonts.SANS_BOLD else HmiFonts.SANS_MEDIUM
                setBackgroundResource(if (isAccent) p.primaryBtnDrawableRes else p.secondaryBtnDrawableRes)
                setTextColor(if (isAccent) p.onPrimary else p.onSurface)
                setOnClickListener {
                    HmiShellController.haptic(it)
                    handleDockClick(item)
                }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, btnH).apply {
                if (idx < items.lastIndex) marginEnd = gap
            }
            dock.addView(btn, lp)
        }
    }

    private fun handleDockClick(item: DockItem) {
        when (item.actionType) {
            DockActionType.LAUNCH_APP -> launchPackage(item.target)
            DockActionType.OPEN_SPLIT_PRESETS -> openSplitComposer()
            DockActionType.APPLY_PROFILE -> showProfileSelectorDialog()
            DockActionType.ALL_APPS -> showAllAppsDialog()
            DockActionType.VOICE -> startVoiceCommand()
        }
    }

    private fun showEditDockDialog() {
        val p = ObsidianTokens.palette(this)
        val items = dockRepo.loadAll()
        val options = items.map { item ->
            val isSplit = item.actionType == DockActionType.OPEN_SPLIT_PRESETS
            ObsidianDialogs.Option(
                title = item.label,
                subtitle = item.target.ifBlank { item.actionType.name },
                badge = item.actionType.name.replace("_", " "),
                badgeColor = if (isSplit) p.mint else p.cyan
            )
        } + ObsidianDialogs.Option(
            title = "+ Adicionar atalho ao Dock",
            subtitle = "Waze, YT ReVanced, Spotify, Voz, Split, Perfil ou Apps",
            badge = "NOVO",
            badgeColor = p.mint
        )
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Editar Barra Inferior (Dock)",
            subtitle = "Toque em um atalho para renomear, mover ou remover",
            options = options,
            cancelText = "Fechar",
            neutralText = "Restaurar Padrão",
            onNeutral = {
                dockRepo.resetToDefault()
                rebuildDock()
                toast("Dock restaurado!", AppToast.Severity.SUCCESS)
            }
        ) { which ->
            if (which == items.size) {
                showAddDockItemDialog(items)
                return@showOptionList
            }
            val target = items[which]
            val actions = mutableListOf<ObsidianDialogs.Option>()
            val actionIds = mutableListOf<String>()
            actions.add(ObsidianDialogs.Option("✎ Renomear", target.label, badge = "EDITAR", badgeColor = p.cyan))
            actionIds.add("rename")
            if (which > 0) {
                actions.add(ObsidianDialogs.Option("← Mover para esquerda", "Prioridade mais próxima ao motorista", badge = "ORDEM", badgeColor = p.mint))
                actionIds.add("up")
            }
            if (which < items.lastIndex) {
                actions.add(ObsidianDialogs.Option("→ Mover para direita", "Deslocar posição no dock", badge = "ORDEM", badgeColor = p.mint))
                actionIds.add("down")
            }
            if (items.size > 1) {
                actions.add(ObsidianDialogs.Option("✕ Remover do dock", "Você pode readicionar depois", badge = "EXCLUIR", badgeColor = p.error))
                actionIds.add("remove")
            }
            ObsidianDialogs.showOptionList(
                context = this,
                title = target.label,
                subtitle = "Ação: ${target.actionType.name}",
                options = actions,
                cancelText = "Voltar"
            ) { actIdx ->
                when (actionIds[actIdx]) {
                    "rename" -> {
                        val input = ObsidianDialogs.styledInput(
                            context = this,
                            hint = "Rótulo do atalho",
                            initialText = target.label
                        ).apply { setSelection(text.length) }
                        val content = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(ObsidianDialogs.styledLabel(this@LauncherActivity, "NOME NO DOCK"))
                            addView(input)
                        }
                        ObsidianDialogs.showCustom(
                            context = this,
                            title = "Renomear Atalho",
                            subtitle = "Ação: ${target.actionType.name}",
                            content = content,
                            positiveText = "Salvar",
                            negativeText = "Cancelar",
                            maxWidthDp = 480
                        ) {
                            val next = input.text.toString().trim()
                            if (next.isNotBlank()) {
                                target.label = next
                                dockRepo.saveAll(items)
                                rebuildDock()
                                toast("Atalho renomeado!", AppToast.Severity.SUCCESS)
                            }
                        }
                    }
                    "up" -> {
                        java.util.Collections.swap(items, which, which - 1)
                        dockRepo.saveAll(items)
                        rebuildDock()
                        showEditDockDialog()
                    }
                    "down" -> {
                        java.util.Collections.swap(items, which, which + 1)
                        dockRepo.saveAll(items)
                        rebuildDock()
                        showEditDockDialog()
                    }
                    "remove" -> {
                        items.removeAt(which)
                        dockRepo.saveAll(items)
                        rebuildDock()
                        toast("Atalho removido do dock")
                    }
                }
            }
        }
    }

    private fun showAddDockItemDialog(items: MutableList<DockItem>) {
        val ytPkg = FreeformSplitManager.resolveBestYouTubePackage(this)
        val presets = listOf(
            DockItem(label = "Waze", actionType = DockActionType.LAUNCH_APP, target = "com.waze"),
            DockItem(label = "YT ReVanced", actionType = DockActionType.LAUNCH_APP, target = ytPkg),
            DockItem(label = "Spotify", actionType = DockActionType.LAUNCH_APP, target = "com.spotify.music"),
            DockItem(label = "Split Custom", actionType = DockActionType.OPEN_SPLIT_PRESETS),
            DockItem(label = "Voz", actionType = DockActionType.VOICE),
            DockItem(label = "Eco / Perfil", actionType = DockActionType.APPLY_PROFILE),
            DockItem(label = "Apps", actionType = DockActionType.ALL_APPS)
        )
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Adicionar Atalho ao Dock",
            subtitle = "Escolha a ação desejada",
            options = presets.map {
                ObsidianDialogs.Option(it.label, it.target.ifBlank { it.actionType.name })
            },
            cancelText = "Cancelar"
        ) { idx ->
            items.add(presets[idx].copy(id = java.util.UUID.randomUUID().toString()))
            dockRepo.saveAll(items)
            rebuildDock()
            toast("Atalho adicionado ao dock!", AppToast.Severity.SUCCESS)
        }
    }

    private fun openGeminiLiveDialog(bootMode: Boolean = false) {
        val svc = companionService
        if (svc == null) {
            startVoiceCommand()
            return
        }
        if (!svc.geminiLiveManager.hasAudioPermission()) {
            recordAudioPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        }
        GeminiLiveDialog.show(
            activity = this,
            manager = svc.geminiLiveManager,
            vehicleState = svc.stateStore.state,
            bootMode = bootMode,
            onFallbackOffline = { reason ->
                toast("Gemini Live indisponível ($reason). Abrindo voz offline.")
                startVoiceCommand()
            }
        )
    }

    private fun startVoiceCommand() {
        VoiceCommandRouter.startListening(
            context = this,
            onResult = { spoken ->
                when (val ext = VoiceCommandRouter.parseExtended(spoken)) {
                    is ExtendedVoiceIntent.NavigateWaze -> {
                        val dest = ext.query?.trim().orEmpty()
                        if (dest.isBlank()) {
                            launchPackage("com.waze")
                            val msg = "Abrindo Waze."
                            toast(msg)
                            companionService?.ttsManager?.speakIfEnabled(msg)
                        } else {
                            navigateWazeQuick(dest, navigate = true, fallbackToast = "Abrindo Waze para $dest...")
                            companionService?.ttsManager?.speakIfEnabled("Navegando para $dest no Waze.")
                        }
                        return@startListening
                    }
                    ExtendedVoiceIntent.QueryAutonomy -> {
                        val s = activeStateStore().current
                        val (freshness, _) = HmiShellController.resolveTelemetryFreshness(s)
                        val msg = if (freshness == TelemetryFreshness.OFFLINE) {
                            "Telemetria offline — conecte a central para ler a autonomia."
                        } else {
                            "Autonomia total: ${s.totalRangeKm} km (${s.evRangeKm} km elétrico e ${s.fuelRangeKm} km combustível)."
                        }
                        toast(msg, if (freshness == TelemetryFreshness.OFFLINE) AppToast.Severity.WARNING else AppToast.Severity.INFO)
                        companionService?.ttsManager?.speakIfEnabled(msg)
                        return@startListening
                    }
                    ExtendedVoiceIntent.QueryBattery -> {
                        val s = activeStateStore().current
                        val (freshness, _) = HmiShellController.resolveTelemetryFreshness(s)
                        val msg = if (freshness == TelemetryFreshness.OFFLINE) {
                            "Telemetria offline — aguardando leitura da bateria."
                        } else {
                            val chg = if (s.isCharging) " · Carregando ${"%.1f".format(ptBr, s.chargingPowerKw)} kW" else ""
                            "Bateria Blade em ${s.socPercent}% (${s.evRangeKm} km EV) · 12V ${"%.1f".format(ptBr, s.battery12vVolts)} V$chg."
                        }
                        toast(msg, if (freshness == TelemetryFreshness.OFFLINE) AppToast.Severity.WARNING else AppToast.Severity.INFO)
                        companionService?.ttsManager?.speakIfEnabled(msg)
                        return@startListening
                    }
                    ExtendedVoiceIntent.QueryTpms -> {
                        val s = activeStateStore().current
                        val (freshness, _) = HmiShellController.resolveTelemetryFreshness(s)
                        val msg = if (freshness == TelemetryFreshness.OFFLINE) {
                            "Telemetria offline — aguardando leitura dos pneus."
                        } else if (prefs.showTpmsBar) {
                            "Pressão dos pneus: ${s.tpmsBar.joinToString(" / ") { "%.2f".format(ptBr, it) }} bar."
                        } else {
                            "Pressão dos pneus: ${s.tpmsPsi.joinToString(" / ")} PSI."
                        }
                        toast(msg, if (freshness == TelemetryFreshness.OFFLINE) AppToast.Severity.WARNING else AppToast.Severity.INFO)
                        companionService?.ttsManager?.speakIfEnabled(msg)
                        return@startListening
                    }
                    ExtendedVoiceIntent.QueryStatus -> {
                        val s = activeStateStore().current
                        val (freshness, ageMs) = HmiShellController.resolveTelemetryFreshness(s)
                        val msg = if (freshness == TelemetryFreshness.OFFLINE) {
                            "Status offline — aguardando conexão com o veículo."
                        } else {
                            val age = if (freshness == TelemetryFreshness.STALE) " (${HmiShellController.formatAgeLabel(ageMs)})" else ""
                            val lock = if (s.doorsLocked) "travado" else "destravado"
                            "Marcha ${s.gear}, ${s.socPercent}% SoC, ${s.totalRangeKm} km, cabine ${s.cabinTempC}°C, $lock, 12V ${"%.1f".format(ptBr, s.battery12vVolts)} V$age."
                        }
                        toast(msg, if (freshness == TelemetryFreshness.OFFLINE) AppToast.Severity.WARNING else AppToast.Severity.INFO)
                        companionService?.ttsManager?.speakIfEnabled(msg)
                        return@startListening
                    }
                    null -> Unit
                }

                when (val result = VoiceCommandRouter.route(spoken)) {
                    is VoiceCommandResult.Action -> {
                        if (result.requiresConfirmation || VoiceCommandRouter.requiresConfirmation(result.action)) {
                            companionService?.ttsManager?.speakIfEnabled(result.spokenConfirmation)
                            ObsidianDialogs.showConfirm(
                                context = this,
                                title = "Confirmar ação por voz",
                                subtitle = result.action.label,
                                message = result.spokenConfirmation,
                                positiveText = "Confirmar",
                                negativeText = "Cancelar",
                                destructive = true
                            ) {
                                runVehicleAction(result.action)
                            }
                        } else {
                            toast(result.spokenConfirmation)
                            runVehicleAction(result.action)
                        }
                    }
                    is VoiceCommandResult.Climate -> {
                        toast(result.spokenConfirmation)
                        val svc = companionService
                        if (svc != null) {
                            lifecycleScope.launch {
                                val report = svc.vehicleController.executeClimateCommand(result.command)
                                renderHeroSnapshot(svc.stateStore.current)
                                toast(
                                    report.summary,
                                    if (report.success) AppToast.Severity.SUCCESS else AppToast.Severity.ERROR
                                )
                            }
                        }
                    }
                    is VoiceCommandResult.Split -> {
                        toast(result.spokenConfirmation)
                        companionService?.ttsManager?.speakIfEnabled(result.spokenConfirmation)
                        launchSplitPreset(splitPresetRepo.loadAll().firstOrNull())
                    }
                    is VoiceCommandResult.BassToggle -> {
                        prefs.eqEnabled = result.enabled
                        companionService?.audioManager?.setEnabled(result.enabled)
                        renderHeroSnapshot(activeStateStore().current)
                        toast(result.spokenConfirmation)
                        companionService?.ttsManager?.speakIfEnabled(result.spokenConfirmation)
                    }
                    is VoiceCommandResult.SentryToggle -> {
                        prefs.dashcamEnabled = result.enabled
                        val msg = companionService?.dashcamEngine?.syncFromPrefs()?.second
                            ?: if (result.enabled) "Dashcam armada para gravar ao dirigir (D → P)." else "Dashcam desligada."
                        renderHeroSnapshot(activeStateStore().current)
                        toast(msg)
                        companionService?.ttsManager?.speakIfEnabled(msg)
                    }
                    is VoiceCommandResult.Unknown -> toast("Comando não reconhecido: '${result.rawText}'", AppToast.Severity.WARNING)
                }
            },
            onError = { msg -> toast(msg, AppToast.Severity.ERROR) }
        )
    }

    private fun showAddWidgetDialog() {
        val p = ObsidianTokens.palette(this)
        val types = WidgetType.values()
        val options = types.map { type ->
            val accent = runCatching { Color.parseColor(type.defaultAccentHex) }.getOrDefault(p.primary)
            ObsidianDialogs.Option(
                title = type.defaultTitle,
                subtitle = type.description,
                badge = "${type.defaultSpan}×",
                badgeColor = accent
            )
        }
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Adicionar Widget",
            subtitle = "Contexto: ${currentContext.labelPt} · ${types.size} categorias",
            options = options,
            cancelText = "Cancelar"
        ) { which ->
            val chosen = types[which]
            adapter.items.add(WidgetInstance(type = chosen))
            adapter.notifyItemInserted(adapter.items.lastIndex)
            widgetRepo.save(adapter.items, currentContext)
        }
    }

    private fun showRenameDialog(widget: WidgetInstance, position: Int) {
        val input = ObsidianDialogs.styledInput(
            context = this,
            hint = "Título do widget",
            initialText = widget.title
        ).apply {
            setSelection(text.length)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ObsidianDialogs.styledLabel(this@LauncherActivity, "TÍTULO EXIBIDO NO CARTÃO"))
            addView(input)
        }
        ObsidianDialogs.showCustom(
            context = this,
            title = "Renomear Widget",
            subtitle = widget.type.defaultTitle,
            content = content,
            positiveText = "Salvar",
            negativeText = "Cancelar",
            maxWidthDp = 480
        ) {
            val newTitle = input.text.toString().trim()
            if (newTitle.isNotBlank()) {
                widget.title = newTitle
                adapter.notifyItemChanged(position)
                widgetRepo.save(adapter.items, currentContext)
            }
        }
    }

    private fun launchPackage(pkg: String) {
        HmiUiUtils.launchPackageWithYoutubeFallback(this, pkg) { missing ->
            toast("App não instalado: $missing")
        }
    }

    private fun showAllAppsDialog() {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        val apps = pm.queryIntentActivities(mainIntent, 0)
            .sortedBy { it.loadLabel(pm).toString().lowercase() }
        val options = apps.map { resolve ->
            ObsidianDialogs.Option(
                title = resolve.loadLabel(pm).toString(),
                subtitle = resolve.activityInfo.packageName
            )
        }
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Aplicativos",
            subtitle = "${apps.size} aplicativos instalados",
            options = options,
            cancelText = "Fechar"
        ) { which ->
            launchPackage(apps[which].activityInfo.packageName)
        }
    }

    private fun toast(
        message: String,
        severity: AppToast.Severity? = null
    ) {
        if (severity != null) {
            AppToast.show(this, message, severity = severity)
        } else {
            AppToast.show(this, message)
        }
    }

    companion object {
        private const val ROAD_DEBOUNCE_MS = 1_200L
    }
}
