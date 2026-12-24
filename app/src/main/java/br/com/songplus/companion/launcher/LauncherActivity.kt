package br.com.songplus.companion.launcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import br.com.songplus.companion.BuildConfig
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
import br.com.songplus.companion.extras.OtaUpdateChecker
import br.com.songplus.companion.extras.VoiceCommandResult
import br.com.songplus.companion.extras.VoiceCommandRouter
import br.com.songplus.companion.service.CompanionService
import br.com.songplus.companion.split.FreeformSplitManager
import br.com.songplus.companion.ui.AutonomyActivity
import br.com.songplus.companion.ui.ClimateAndSeatsController
import br.com.songplus.companion.ui.ClimateAndSeatsDialog
import br.com.songplus.companion.ui.GeminiLiveDialog
import br.com.songplus.companion.ui.MainActivity
import br.com.songplus.companion.ui.ObsidianDialogs
import br.com.songplus.companion.ui.ObsidianTokens
import br.com.songplus.companion.ui.OceanClimateAndSeatsController
import br.com.songplus.companion.ui.RouteMapActivity
import br.com.songplus.companion.ui.TripDialogs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Luxury 3-column ambient DM-i Cockpit + toggleable Customizable Widgets & ADAS Board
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

    private enum class HomeSection { COCKPIT, WIDGETS, CLIMATE }

    private var currentContext: LayoutContext = LayoutContext.PARKED
    private var localStateStore = VehicleStateStore()
    private var activeSection: HomeSection = HomeSection.COCKPIT
    private var activeTheme: CockpitTheme = CockpitTheme.OCEAN_SPATIAL
    private var oceanRoadPreviewOverride: Boolean? = null
    private var lastObservedLiveGear: String? = null
    private lateinit var climateController: ClimateAndSeatsController
    private lateinit var oceanClimateController: OceanClimateAndSeatsController

    private var companionService: CompanionService? = null
    private var bound = false
    private var isResumed = false
    private var serviceForegroundNotified = false
    private var isManualSyncRunning = false
    private val ptBr = Locale("pt", "BR")
    private val viewBgCache = java.util.IdentityHashMap<View, Int>()
    private val viewTextColorCache = java.util.IdentityHashMap<TextView, Int>()
    private var telemetryPollJob: Job? = null
    private var stateObserverJob: Job? = null
    private var tripStartObserverJob: Job? = null
    private var tripSummaryObserverJob: Job? = null

    private val recordAudioPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            openGeminiLiveDialog()
        } else {
            toast("Permissão de microfone negada — usando voz offline.")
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
            refreshProfilePill()
            adapter.notifyDataSetChanged()
            startClockRefresh()
            maybeShowPendingTripSummary()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            stateObserverJob?.cancel()
            tripStartObserverJob?.cancel()
            tripSummaryObserverJob?.cancel()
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
        applyCompactCompoundIconSize(
            listOf(
                binding.btnNavCockpit,
                binding.btnToggleBoard,
                binding.btnNavClimate,
                binding.btnOpenRouteMap,
                binding.btnOpenSettings,
                binding.btnQuickWazeSearch,
                binding.btnQuickRevanced,
                binding.btnQuickSplit,
                binding.btnQuickBassToggle
            ),
            sizeDp = 16
        )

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

        setupTopBar()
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
                    binding.tvHeroBodyStatus.text = msg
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
                    binding.tvHeroBodyStatus.text = msg
                }
            }
        )
        setupWidgetGrid()
        rebuildDock()
        renderHeroSnapshot(activeStateStore().current)
        updateContextTabs()
        refreshProfilePill()
        updateGreetingAndDate()
        setActiveSection(HomeSection.COCKPIT)
        if (intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_WIDGETS, false) == true) {
            binding.root.post { setActiveSection(HomeSection.WIDGETS) }
        } else if (intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_CLIMATE, false) == true) {
            binding.root.post { openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC) }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_TRIP_SUMMARY, false) == true) {
            maybeShowPendingTripSummary()
        }
        if (intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_WIDGETS, false) == true) {
            setActiveSection(HomeSection.WIDGETS)
        }
        if (intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_CLIMATE, false) == true) {
            openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeSection != HomeSection.COCKPIT) {
            setActiveSection(HomeSection.COCKPIT)
        }
        // Stay on Official Home launcher (never close Home on Back press)
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        br.com.songplus.companion.overlay.SystemNavBarController.applyActivityBottomBarInsets(
            this,
            binding.root,
            prefs
        )
        companionService?.let { svc ->
            if (!serviceForegroundNotified) {
                svc.onActivityForeground()
                serviceForegroundNotified = true
            }
        }
        activeStateStore().update { s ->
            if (s.telemetryLive) {
                // Never clobber live car button states with stale SharedPreferences on resume
                s.copy(
                    sentryArmed = prefs.sentryEnabled,
                    dashcamRecording = prefs.dashcamEnabled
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
                    sentryArmed = prefs.sentryEnabled,
                    dashcamRecording = prefs.dashcamEnabled
                )
            }
        }
        companionService?.requestTelemetryRefreshIfStale(maxAgeMs = 2_000L)
        updateGreetingAndDate()
        refreshProfilePill()
        rebuildDock()
        activeTheme = prefs.activeCockpitTheme
        setActiveSection(activeSection)
        if (::adapter.isInitialized) {
            adapter.notifyDataSetChanged()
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
            br.com.songplus.companion.overlay.SystemNavBarController.applyActivityBottomBarInsets(
                this,
                binding.root,
                prefs
            )
        }
    }

    override fun onDestroy() {
        telemetryPollJob?.cancel()
        stateObserverJob?.cancel()
        tripStartObserverJob?.cancel()
        tripSummaryObserverJob?.cancel()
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
                    acTargetTempC = if (cmd.on) ClimateCommand.MIN_TEMP_C else s.acTargetTempC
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
                        s.copy(seatPassHeatLevel = lvl, seatPassVentLevel = if (lvl > 0) 0 else s.seatPassVentLevel)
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
                if (isResumed) {
                    toast("Viagem iniciada automaticamente · Modo D")
                }
            }
        }
        tripSummaryObserverJob = lifecycleScope.launch {
            svc.tripTracker.pendingSummary.collect { record ->
                if (record != null && isResumed) {
                    maybeShowPendingTripSummary()
                }
            }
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

    private fun updateGreetingAndDate() {
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val greeting = when {
            hour in 5..11 -> "Bom dia"
            hour in 12..17 -> "Boa tarde"
            else -> "Boa noite"
        }
        val activeName = prefs.driverDisplayName.ifBlank { profileRepo.getActive(prefs).name }
        if (activeSection == HomeSection.COCKPIT) {
            binding.tvGreeting.text = "$greeting, $activeName"
        }
    }

    private fun renderHeroSnapshot(s: VehicleSnapshot) {
        updateHeaderForSection(s)
        binding.tvTopTemp.text = "${s.outsideTempC}°C"

        // --- LEFT/CENTER STAGE: Autonomy Hero Card ---
        binding.tvTotalRangeNum.text = s.totalRangeKm.toString()
        binding.tvRangeEv.text = "Elétrico ${s.evRangeKm} km (${s.socPercent}%)"
        binding.tvRangeFuel.text = "Tanque ${s.fuelRangeKm} km (${s.fuelPercent}%)"

        val evWeight = s.socPercent.coerceIn(2, 50).toFloat()
        val fuelWeight = ((s.fuelPercent.coerceIn(0, 100) * 0.7f).coerceAtLeast(2f))
        val emptyWeight = (100f - evWeight - fuelWeight).coerceAtLeast(1f)
        setLayoutWeight(binding.barEvProgress, evWeight)
        setLayoutWeight(binding.barFuelProgress, fuelWeight)
        setLayoutWeight(binding.barEmptyProgress, emptyWeight)

        val remLiters = s.remainingFuelLiters(prefs.fuelTankCapacityLiters)
        binding.tvSocFuelSubline.text =
            "Bateria Blade 18,3 kWh · Tanque ${"%.1f".format(ptBr, remLiters)} L / ${prefs.fuelTankCapacityLiters.toInt()} L"

        // --- LEFT/CENTER STAGE: Consumption km/L Sparkline Card ---
        val showKmL = prefs.showKmPerLiter
        binding.btnToggleUnitKmL.text = if (showKmL) "km/L ⇄" else "L/100 ⇄"
        binding.tvConsumptionNow.text = if (showKmL) {
            if (s.instantKmPerL > 0f) "${"%.1f".format(ptBr, s.instantKmPerL)} km/L" else "-- km/L"
        } else {
            "${"%.1f".format(ptBr, s.instantFuelLPer100Km)} L/100"
        }

        val costKm = s.estimatedCostPerKmBrl(prefs.gasPriceBrl, prefs.acTariffBrl)
        binding.tvCostPerKm.text = "R$ ${"%.2f".format(ptBr, costKm)} / km"
        binding.tvElecRateMini.text = "${"%.1f".format(ptBr, s.consumptionKwhPer100)} kWh/100km"
        binding.consumptionSparkline.setSamples(s.consumptionHistory)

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

        // --- CENTER VEHICLE STAGE: 12V Pill, TPMS Pill & 2x4 Body Shortcuts ---
        if (prefs.showTpmsBar) {
            binding.tvTpmsValues.text = s.tpmsBar.joinToString(" · ") { "%.2f".format(ptBr, it) }
            binding.tvTpmsUnit.text = "TPMS (bar) · Toque para PSI"
        } else {
            binding.tvTpmsValues.text = s.tpmsPsi.joinToString(" · ")
            binding.tvTpmsUnit.text = "TPMS (PSI) · Toque para bar"
        }
        binding.btnQuickSplit.text = when {
            prefs.splitFreeformManualEnabled -> "Split Livre"
            prefs.splitOrientation == FreeformSplitManager.ORIENTATION_VERTICAL ->
                "Split ↕ ${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}"
            else -> "Split ${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}"
        }

        binding.tvBattery12vVal.text = "${"%.1f".format(ptBr, s.battery12vVolts)} V"
        binding.tvBattery12vHealth.text = "Bateria 12V ${s.battery12vHealthLabel()}"
        binding.tvHeroBatteryBadge.text = if (s.telemetryLive) "● Live" else "↻ Sync"
        setTextColorIfChanged(
            binding.tvHeroBatteryBadge,
            if (s.telemetryLive) Color.parseColor("#4EDEA3") else Color.parseColor("#A9ABB2")
        )

        binding.tvCanfdLiveBadge.text = if (s.telemetryLive) "CANFD LIVE" else "CANFD STANDBY"
        setTextColorIfChanged(
            binding.tvCanfdLiveBadge,
            if (s.telemetryLive) Color.parseColor("#4EDEA3") else Color.parseColor("#A9ABB2")
        )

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
        val lockTextColor = if (s.doorsLocked) Color.parseColor("#002B1B") else Color.parseColor("#E1E2E9")
        val lockIconColor = if (s.doorsLocked) Color.parseColor("#002B1B") else Color.parseColor("#A9ABB2")
        setTextColorIfChanged(binding.tvTileLocksState, lockTextColor)
        binding.ivTileLocks.imageTintList = ColorStateList.valueOf(lockIconColor)

        binding.tvTileClimateState.text = s.climateShortLabel()
        setBgIfChanged(
            binding.tileClimate,
            if (s.acOn) R.drawable.bg_tile_cyan_active else R.drawable.bg_stage_pill
        )
        val climateTextColor = if (s.acOn) Color.parseColor("#38BDF8") else Color.parseColor("#E1E2E9")
        val climateIconColor = if (s.acOn) Color.parseColor("#38BDF8") else Color.parseColor("#A9ABB2")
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
        binding.ivTileLights.imageTintList = ColorStateList.valueOf(Color.parseColor("#FFB95F"))

        // --- PERSISTENT BOTTOM FOOTER ---
        if (activeSection == HomeSection.CLIMATE) {
            binding.tvHeroBodyStatus.text =
                s.lastActionStatus.ifBlank { "Comandos sincronizados via autoservice BYD" }
        } else {
            binding.tvHeroBodyStatus.text =
                "Cabine ${s.cabinTempC}°C · ${if (prefs.eqEnabled) "Bass EQ Ativo (10 Bandas)" else "Bass EQ Desligado"}"
        }
        if (::climateController.isInitialized) {
            climateController.render(s)
        }
        if (::oceanClimateController.isInitialized) {
            oceanClimateController.render(s)
        }
        binding.btnQuickBassToggle.text = "Bass EQ"
        setBgIfChanged(
            binding.btnQuickBassToggle,
            if (prefs.eqEnabled) R.drawable.bg_shortcut_tile_active else R.drawable.bg_luxury_card
        )
        val bassColor = if (prefs.eqEnabled) Color.parseColor("#4EDEA3") else Color.parseColor("#A9ABB2")
        setTextColorIfChanged(binding.btnQuickBassToggle, bassColor)
        setCompoundTint(binding.btnQuickBassToggle, bassColor)

        // --- RIGHT COLUMN: Segmented Controls ---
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

        if (s.routeRecording) {
            val slopeTxt = s.routeSlopePercent?.let { " ${if (it >= 0f) "+" else ""}${"%.0f".format(ptBr, it)}%" }.orEmpty()
            binding.btnOpenRouteMap.text = "● Rota$slopeTxt"
            setBgIfChanged(binding.btnOpenRouteMap, R.drawable.bg_seg_warm_active)
            val routeColor = Color.parseColor("#472A00")
            setTextColorIfChanged(binding.btnOpenRouteMap, routeColor)
            setCompoundTint(binding.btnOpenRouteMap, routeColor)
        } else {
            binding.btnOpenRouteMap.text = "Mapa"
            setBgIfChanged(binding.btnOpenRouteMap, R.drawable.bg_seg_inactive)
            val mapColor = Color.parseColor("#A9ABB2")
            setTextColorIfChanged(binding.btnOpenRouteMap, mapColor)
            setCompoundTint(binding.btnOpenRouteMap, mapColor)
        }

        renderOceanSpatialSnapshot(s)
    }

    private fun isOceanRoadMode(s: VehicleSnapshot): Boolean {
        if (s.telemetryLive) {
            if (lastObservedLiveGear != null && !lastObservedLiveGear.equals(s.gear, ignoreCase = true)) {
                oceanRoadPreviewOverride = null
            }
            lastObservedLiveGear = s.gear
        }
        return oceanRoadPreviewOverride ?: s.gear.equals("D", ignoreCase = true)
    }

    private fun toggleOceanRoadPreview() {
        val currentSnap = activeStateStore().current
        val nextRoad = !isOceanRoadMode(currentSnap)
        if (!currentSnap.telemetryLive) {
            oceanRoadPreviewOverride = null
            activeStateStore().update {
                it.copy(
                    gear = if (nextRoad) "D" else "P",
                    powerKw = if (nextRoad && it.powerKw == 0f) 18.4f else if (!nextRoad) 0f else it.powerKw
                )
            }
            renderHeroSnapshot(activeStateStore().current)
        } else {
            oceanRoadPreviewOverride = nextRoad
            renderHeroSnapshot(currentSnap)
        }
        toast(if (nextRoad) "Oceano · Modo Estrada (D)" else "Oceano · Modo Estacionado (P)")
    }

    private fun renderOceanSpatialSnapshot(s: VehicleSnapshot) {
        val inRoadMode = isOceanRoadMode(s)
        binding.oceanParkedOverlay.visibility = if (inRoadMode) View.GONE else View.VISIBLE
        binding.oceanRoadOverlay.visibility = if (inRoadMode) View.VISIBLE else View.GONE

        binding.tvOceanStatusGear.text = "${s.gear} · "
        binding.tvOceanStatusTemp.text = " · ${s.outsideTempC}°C"
        binding.tvOceanTotalRange.text = s.totalRangeKm.toString()

        val showKmL = prefs.showKmPerLiter
        val consumptionTxt = if (showKmL) {
            if (s.instantKmPerL > 0f) "${"%.1f".format(ptBr, s.instantKmPerL)} km/L" else "-- km/L"
        } else {
            "${"%.1f".format(ptBr, s.instantFuelLPer100Km)} L/100"
        }
        binding.tvOceanConsumption.text = consumptionTxt

        val evWeight = s.socPercent.coerceIn(2, 50).toFloat()
        val fuelWeight = (s.fuelPercent.coerceIn(0, 100) * 0.7f).coerceAtLeast(2f)
        val emptyWeight = (100f - evWeight - fuelWeight).coerceAtLeast(1f)
        setLayoutWeight(binding.barOceanEvProgress, evWeight)
        setLayoutWeight(binding.barOceanFuelProgress, fuelWeight)
        setLayoutWeight(binding.barOceanEmptyProgress, emptyWeight)

        binding.tvOceanRangeEv.text = "EV ${s.evRangeKm} km (${s.socPercent}%)"
        binding.tvOceanRangeFuel.text = "Tanque ${s.fuelRangeKm} km (${s.fuelPercent}%)"

        val climateLabel = if (s.acOn) "Clima ${s.acTargetTempC}°C" else "Clima OFF"
        binding.btnOceanNavClimate.text = climateLabel
        if (s.routeRecording) {
            val slopeTxt = s.routeSlopePercent?.let { " ${if (it >= 0f) "+" else ""}${"%.0f".format(ptBr, it)}%" }.orEmpty()
            binding.btnOceanNavMap.text = "● Rota$slopeTxt"
            setBgIfChanged(binding.btnOceanNavMap, R.drawable.bg_seg_warm_active)
            setTextColorIfChanged(binding.btnOceanNavMap, Color.parseColor("#472A00"))
        } else {
            binding.btnOceanNavMap.text = "Mapa"
            setBgIfChanged(binding.btnOceanNavMap, 0)
            setTextColorIfChanged(binding.btnOceanNavMap, ObsidianTokens.OCEAN_INK)
        }

        binding.tvOceanBattery12v.text = "12V: ${"%.1f".format(ptBr, s.battery12vVolts)}V"

        fun styleOceanDrive(view: TextView, active: Boolean) {
            setBgIfChanged(view, if (active) R.drawable.bg_ocean_btn_cyan else R.drawable.bg_ocean_btn_ghost)
            setTextColorIfChanged(view, if (active) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK)
            view.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }

        fun styleOceanSubSeg(view: TextView, active: Boolean) {
            setBgIfChanged(view, if (active) R.drawable.bg_ocean_btn_mint else 0)
            setTextColorIfChanged(view, if (active) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_MUTED)
            view.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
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

        val windowsOpen = s.windowsState != WindowState.CLOSED
        setBgIfChanged(
            binding.btnOceanWindows,
            if (windowsOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        binding.tvOceanWindows.text = if (windowsOpen) s.windowsState.labelPt else "Vidros"

        val sunroofOpen = s.sunroofState != SunroofState.CLOSED
        setBgIfChanged(
            binding.btnOceanSunroof,
            if (sunroofOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        binding.tvOceanSunroof.text = if (sunroofOpen) s.sunroofState.labelPt else "Teto"

        setBgIfChanged(
            binding.btnOceanTrunk,
            if (s.trunkOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        binding.tvOceanTrunk.text = if (s.trunkOpen) "Aberto" else "Malas"

        setBgIfChanged(
            binding.btnOceanLocks,
            if (s.doorsLocked) R.drawable.bg_ocean_pill_mint else R.drawable.bg_ocean_pill_ghost
        )
        val oceanLockFg = if (s.doorsLocked) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK
        binding.tvOceanLocks.text = if (s.doorsLocked) "Travado" else "Aberto"
        setTextColorIfChanged(binding.tvOceanLocks, oceanLockFg)
        binding.tvOceanLocks.setTypeface(null, if (s.doorsLocked) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        binding.ivOceanLocks.imageTintList = ColorStateList.valueOf(oceanLockFg)

        setBgIfChanged(
            binding.btnOceanEq,
            if (prefs.eqEnabled) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        val eqFg = if (prefs.eqEnabled) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.OCEAN_INK
        setTextColorIfChanged(binding.tvOceanEq, eqFg)
        binding.ivOceanEq.imageTintList = ColorStateList.valueOf(eqFg)

        // --- MODO ESTRADA (Marcha D) ---
        val roadGearLabel = if (s.gear.equals("D", ignoreCase = true)) "D · EM ROTA" else "${s.gear} · EM ROTA"
        binding.btnOceanRoadGearBadge.text = roadGearLabel
        binding.tvOceanRoadRange.text = "${s.totalRangeKm} km"
        binding.tvOceanRoadConsumption.text = consumptionTxt
        binding.tvOceanRoadSocFuel.text = "EV ${s.socPercent}% · Tanque ${s.fuelPercent}%"
        binding.btnOceanRoadNavClimate.text = climateLabel
        binding.tvOceanRoadClimateBtn.text = climateLabel
        binding.tvOceanRoadTemp.text = "${s.outsideTempC}°C · "

        if (s.routeRecording) {
            val slopeTxt = s.routeSlopePercent?.let { " ${if (it >= 0f) "+" else ""}${"%.0f".format(ptBr, it)}%" }.orEmpty()
            binding.btnOceanRoadNavMap.text = "● Rota$slopeTxt"
            setBgIfChanged(binding.btnOceanRoadNavMap, R.drawable.bg_seg_warm_active)
            setTextColorIfChanged(binding.btnOceanRoadNavMap, Color.parseColor("#472A00"))
        } else {
            binding.btnOceanRoadNavMap.text = "Mapa"
            setBgIfChanged(binding.btnOceanRoadNavMap, 0)
            setTextColorIfChanged(binding.btnOceanRoadNavMap, ObsidianTokens.OCEAN_INK)
        }

        fun styleRoadTrackBtn(view: TextView, active: Boolean, activeBg: Int) {
            setBgIfChanged(view, if (active) activeBg else 0)
            setTextColorIfChanged(view, if (active) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK)
            view.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }

        styleRoadTrackBtn(binding.btnOceanRoadEco, isEco, R.drawable.bg_ocean_btn_cyan_sm)
        styleRoadTrackBtn(binding.btnOceanRoadNormal, isNormal, R.drawable.bg_ocean_btn_cyan_sm)
        styleRoadTrackBtn(binding.btnOceanRoadSport, isSport, R.drawable.bg_ocean_btn_cyan_sm)
        styleRoadTrackBtn(binding.btnOceanRoadSnow, isSnow, R.drawable.bg_ocean_btn_cyan_sm)

        styleRoadTrackBtn(binding.btnOceanRoadEv, isEv, R.drawable.bg_ocean_btn_mint)
        styleRoadTrackBtn(binding.btnOceanRoadHev, !isEv, R.drawable.bg_ocean_btn_mint)
        styleRoadTrackBtn(binding.btnOceanRoadRegenStd, !s.highRegen, R.drawable.bg_ocean_btn_mint)
        styleRoadTrackBtn(binding.btnOceanRoadRegenHigh, s.highRegen, R.drawable.bg_ocean_btn_mint)

        setBgIfChanged(
            binding.btnOceanRoadBassEq,
            if (prefs.eqEnabled) R.drawable.bg_ocean_launcher_active else R.drawable.bg_ocean_launcher_ghost
        )
        val roadBassFg = if (prefs.eqEnabled) ObsidianTokens.OCEAN_MINT else ObsidianTokens.OCEAN_INK
        setTextColorIfChanged(binding.tvOceanRoadBassEq, roadBassFg)
        binding.tvOceanRoadBassEq.setTypeface(
            null,
            if (prefs.eqEnabled) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )

        binding.tvOceanRoadSplit.text = binding.btnQuickSplit.text

        // --- OCEAN CLIMATE & SEATS SPATIAL CHROME ---
        val ocClim = binding.oceanClimateBoardContainer
        ocClim.btnOcClimNavClimate.text = climateLabel
        ocClim.tvOcClimGearTemp.text = "${s.gear} · ${s.outsideTempC}°C · "
        ocClim.tvOcClimBattery12v.text = "12V ${"%.1f".format(ptBr, s.battery12vVolts)}V"

        if (s.routeRecording) {
            val slopeTxt = s.routeSlopePercent?.let { " ${if (it >= 0f) "+" else ""}${"%.0f".format(ptBr, it)}%" }.orEmpty()
            ocClim.btnOcClimNavMap.text = "● Rota$slopeTxt"
            setBgIfChanged(ocClim.btnOcClimNavMap, R.drawable.bg_seg_warm_active)
            setTextColorIfChanged(ocClim.btnOcClimNavMap, Color.parseColor("#472A00"))
        } else {
            ocClim.btnOcClimNavMap.text = "Mapa"
            setBgIfChanged(ocClim.btnOcClimNavMap, 0)
            setTextColorIfChanged(ocClim.btnOcClimNavMap, ObsidianTokens.OCEAN_INK)
        }

        setBgIfChanged(
            ocClim.btnOcDockWindows,
            if (windowsOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        ocClim.tvOcDockWindows.text = if (windowsOpen) s.windowsState.labelPt else "Vidros"

        setBgIfChanged(
            ocClim.btnOcDockSunroof,
            if (sunroofOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        ocClim.tvOcDockSunroof.text = if (sunroofOpen) s.sunroofState.labelPt else "Teto"

        setBgIfChanged(
            ocClim.btnOcDockTrunk,
            if (s.trunkOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        ocClim.tvOcDockTrunk.text = if (s.trunkOpen) "Aberto" else "Malas"

        setBgIfChanged(
            ocClim.btnOcDockLocks,
            if (s.doorsLocked) R.drawable.bg_ocean_pill_mint else R.drawable.bg_ocean_pill_ghost
        )
        ocClim.tvOcDockLocks.text = if (s.doorsLocked) "Travado" else "Aberto"
        setTextColorIfChanged(ocClim.tvOcDockLocks, oceanLockFg)
        ocClim.tvOcDockLocks.setTypeface(null, if (s.doorsLocked) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        ocClim.ivOcDockLocks.imageTintList = ColorStateList.valueOf(oceanLockFg)

        setBgIfChanged(
            ocClim.btnOcDockEq,
            if (prefs.eqEnabled) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        setTextColorIfChanged(ocClim.tvOcDockEq, eqFg)
        ocClim.ivOcDockEq.imageTintList = ColorStateList.valueOf(
            if (prefs.eqEnabled) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.OCEAN_MINT
        )
        ocClim.tvOcDockSplit.text = binding.btnQuickSplit.text
    }

    private fun applyCompactCompoundIconSize(views: List<TextView>, sizeDp: Int) {
        val px = (sizeDp * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        views.forEach { tv ->
            val drawables = tv.compoundDrawablesRelative
            val start = drawables[0]?.mutate() ?: return@forEach
            start.setBounds(0, 0, px, px)
            tv.setCompoundDrawablesRelative(start, drawables[1], drawables[2], drawables[3])
        }
    }

    private fun setCompoundTint(view: TextView, color: Int) {
        view.compoundDrawableTintList = ColorStateList.valueOf(color)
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
        setTextColorIfChanged(view, if (active) Color.parseColor("#003824") else Color.parseColor("#A9ABB2"))
    }

    private fun setLayoutWeight(view: View, weight: Float) {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.weight == weight) return
        lp.weight = weight
        view.layoutParams = lp
    }

    private fun refreshProfilePill() {
        val all = profileRepo.loadAll()
        val active = profileRepo.getActive(prefs)
        val idx = all.indexOfFirst { it.id == active.id }.coerceAtLeast(0)
        binding.btnProfilePill.text = "P${idx + 1} ▾"
        binding.oceanClimateBoardContainer.btnOcClimProfile.text = "P${idx + 1}"
    }

    private fun updateHeaderForSection(s: VehicleSnapshot) {
        when (activeSection) {
            HomeSection.COCKPIT -> {
                val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                val greeting = when {
                    hour in 5..11 -> "Bom dia"
                    hour in 12..17 -> "Boa tarde"
                    else -> "Boa noite"
                }
                val activeName = prefs.driverDisplayName.ifBlank { profileRepo.getActive(prefs).name }
                binding.tvGreeting.text = "$greeting, $activeName"
                binding.tvLiveMotionStatus.text = when {
                    s.isCharging -> "CARREGANDO · ${"%.1f".format(ptBr, s.chargingPowerKw)} KW · SONG PLUS DM-i 2024"
                    s.speedKmh >= 1f -> "${s.gear} · EM MOVIMENTO · ${s.speedKmh.toInt()} KM/H"
                    else -> "${s.gear} · ESTACIONADO · SONG PLUS DM-i 2024"
                }
            }
            HomeSection.WIDGETS -> {
                binding.tvGreeting.text = "Widgets & Contextos"
                binding.tvLiveMotionStatus.text = "GRADE CUSTOMIZÁVEL · 13 CATEGORIAS"
            }
            HomeSection.CLIMATE -> {
                binding.tvGreeting.text = "Clima & Bancos"
                binding.tvLiveMotionStatus.text = "EXTERNA ${s.outsideTempC}°C · CABINE ${s.cabinTempC}°C · SONG PLUS DM-i"
            }
        }
    }

    private fun setActiveSection(section: HomeSection) {
        activeSection = section
        val showCockpit = section == HomeSection.COCKPIT
        val showWidgets = section == HomeSection.WIDGETS
        val showClimate = section == HomeSection.CLIMATE
        val isOcean = activeTheme == CockpitTheme.OCEAN_SPATIAL
        val showOceanCockpit = showCockpit && isOcean
        val showObsidianCockpit = showCockpit && !isOcean
        val showOceanClimate = showClimate && isOcean
        val showObsidianClimate = showClimate && !isOcean

        binding.oceanSpatialCockpitContainer.visibility = if (showOceanCockpit) View.VISIBLE else View.GONE
        binding.luxuryCockpitContainer.visibility = if (showObsidianCockpit) View.VISIBLE else View.GONE
        binding.widgetsBoardContainer.visibility = if (showWidgets) View.VISIBLE else View.GONE
        binding.oceanClimateBoardContainer.root.visibility = if (showOceanClimate) View.VISIBLE else View.GONE
        binding.climateBoardContainer.root.visibility = if (showObsidianClimate) View.VISIBLE else View.GONE

        val hideObsidianChrome = showOceanCockpit || showOceanClimate
        binding.obsidianTopBar.visibility = if (hideObsidianChrome) View.GONE else View.VISIBLE
        binding.obsidianTopDivider.visibility = if (hideObsidianChrome) View.GONE else View.VISIBLE
        binding.cockpitFooterContainer.visibility = if (showObsidianCockpit || showObsidianClimate) View.VISIBLE else View.GONE
        binding.btnOverlays.visibility = if (showObsidianClimate) View.GONE else View.VISIBLE
        binding.btnQuickBassToggle.visibility = if (showObsidianClimate) View.GONE else View.VISIBLE

        binding.launcherRoot.setBackgroundColor(if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.SURFACE)
        binding.obsidianTopBar.setBackgroundColor(if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.BG)
        binding.obsidianTopDivider.setBackgroundColor(if (isOcean) ObsidianTokens.OCEAN_BORDER else ObsidianTokens.OUTLINE_VARIANT)

        val activeBg = if (isOcean) R.drawable.bg_ocean_pill_cyan else R.drawable.bg_seg_active
        val inactiveBg = R.drawable.bg_seg_inactive
        val activeColor = if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.ON_PRIMARY
        val inactiveColor = if (isOcean) ObsidianTokens.OCEAN_MUTED else ObsidianTokens.ON_SURFACE_VARIANT

        fun styleNav(tv: TextView, active: Boolean) {
            setBgIfChanged(tv, if (active) activeBg else inactiveBg)
            val color = if (active) activeColor else inactiveColor
            setTextColorIfChanged(tv, color)
            setCompoundTint(tv, color)
        }

        styleNav(binding.btnNavCockpit, showCockpit)
        binding.btnToggleBoard.text = "Widgets"
        styleNav(binding.btnToggleBoard, showWidgets)
        styleNav(binding.btnNavClimate, showClimate)

        renderHeroSnapshot(activeStateStore().current)
    }

    private fun setBoardVisible(showWidgets: Boolean) {
        setActiveSection(if (showWidgets) HomeSection.WIDGETS else HomeSection.COCKPIT)
    }

    private fun setupTopBar() {
        binding.btnGreetingArea.setOnClickListener { showRenameDriverDialog() }
        binding.btnProfilePill.setOnClickListener { showProfileSelectorDialog() }
        binding.btnNavCockpit.setOnClickListener { setActiveSection(HomeSection.COCKPIT) }
        binding.btnNavCockpit.setOnLongClickListener {
            showThemeSelectorDialog()
            true
        }
        binding.btnNavClimate.setOnClickListener {
            openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC)
        }
        binding.btnOpenRouteMap.setOnClickListener {
            startActivity(Intent(this, RouteMapActivity::class.java))
        }
        binding.btnToggleBoard.setOnClickListener {
            setActiveSection(if (activeSection == HomeSection.WIDGETS) HomeSection.COCKPIT else HomeSection.WIDGETS)
        }
        binding.btnBackToCockpit.setOnClickListener { setActiveSection(HomeSection.COCKPIT) }

        binding.tabParked.setOnClickListener {
            switchContext(LayoutContext.PARKED)
        }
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
            binding.btnToggleEditMode.text = if (next) "Concluir" else "Editar"
            binding.btnToggleEditMode.setBackgroundResource(
                if (next) R.drawable.bg_seg_active else R.drawable.bg_btn_secondary_obsidian
            )
            binding.btnToggleEditMode.setTextColor(
                if (next) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT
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
                adapter.items.clear()
                adapter.items.addAll(defaults)
                adapter.notifyDataSetChanged()
                toast("Layout '${currentContext.labelPt}' restaurado!")
            }
        }

        binding.btnVoice.setOnClickListener {
            if (prefs.geminiLiveEnabled && companionService != null) {
                openGeminiLiveDialog()
            } else {
                startVoiceCommand()
            }
        }
        binding.btnVoice.setOnLongClickListener {
            startVoiceCommand()
            true
        }
        binding.btnOverlays.setOnClickListener { showOverlaysDialog() }
        binding.btnBydHome.setOnClickListener {
            prefs.pauseHomeInterceptUntilMs = System.currentTimeMillis() + 20_000L
            val bydHome = OfficialHomeManager.findStockBydHomeIntent(this)
            if (bydHome != null) {
                runCatching { startActivity(bydHome) }.onFailure {
                    toast("Tela BYD original não encontrada.")
                }
            } else {
                toast("Tela BYD original não encontrada.")
            }
        }
        binding.btnOpenSettings.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }
    }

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
        val toggleKmLUnit: (View) -> Unit = {
            prefs.showKmPerLiter = !prefs.showKmPerLiter
            renderHeroSnapshot(activeStateStore().current)
            toast(if (prefs.showKmPerLiter) "Consumo em km/L" else "Consumo em L/100km")
        }
        val toggleBassEq: (View) -> Unit = {
            val next = !prefs.eqEnabled
            prefs.eqEnabled = next
            companionService?.audioManager?.setEnabled(next)
            renderHeroSnapshot(activeStateStore().current)
            toast(if (next) "Bass Booster & EQ ATIVO" else "Bass Booster & EQ DESATIVADO")
        }

        // --- Parked (P) Overlay ---
        binding.cardOceanAutonomy.setOnClickListener { openAutonomyPage() }
        binding.btnOceanParkedGearStatus.setOnClickListener { toggleOceanRoadPreview() }
        binding.tvOceanConsumption.setOnClickListener(toggleKmLUnit)

        binding.btnOceanNavCockpit.setOnClickListener { setActiveSection(HomeSection.COCKPIT) }
        binding.btnOceanNavCockpit.setOnLongClickListener {
            showThemeSelectorDialog()
            true
        }
        binding.btnOceanNavWidgets.setOnClickListener { setActiveSection(HomeSection.WIDGETS) }
        binding.btnOceanNavClimate.setOnClickListener {
            openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC)
        }
        binding.btnOceanNavMap.setOnClickListener {
            startActivity(Intent(this, RouteMapActivity::class.java))
        }
        binding.btnOceanNavSettings.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }

        binding.tvOceanBattery12v.setOnClickListener { triggerLiveTelemetrySync() }
        binding.oceanCarStageTapArea.setOnClickListener { triggerLiveTelemetrySync() }

        binding.btnOceanEco.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_ECO) }
        binding.btnOceanNormal.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_NORMAL) }
        binding.btnOceanSport.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_SPORT) }
        binding.btnOceanSnow.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_SNOW) }

        binding.btnOceanEv.setOnClickListener { runVehicleAction(VehicleAction.EV_MODE) }
        binding.btnOceanHev.setOnClickListener { runVehicleAction(VehicleAction.HEV_MODE) }
        binding.btnOceanRegenStd.setOnClickListener { runVehicleAction(VehicleAction.REGEN_STANDARD) }
        binding.btnOceanRegenHigh.setOnClickListener { runVehicleAction(VehicleAction.REGEN_HIGH) }

        binding.btnOceanWindows.setOnClickListener { showWindowsDialog() }
        binding.btnOceanSunroof.setOnClickListener { showSunroofDialog() }
        binding.btnOceanTrunk.setOnClickListener { runVehicleAction(VehicleAction.TRUNK_TOGGLE) }
        binding.btnOceanLocks.setOnClickListener {
            val action = if (activeStateStore().current.doorsLocked) VehicleAction.DOORS_UNLOCK else VehicleAction.DOORS_LOCK
            runVehicleAction(action)
        }
        binding.btnOceanWaze.setOnClickListener { launchPackage("com.waze") }
        binding.btnOceanWaze.setOnLongClickListener {
            openSplitComposer()
            true
        }
        binding.btnOceanEq.setOnClickListener(toggleBassEq)

        // --- Road Mode (D · Modo Estrada) Overlay ---
        binding.btnOceanRoadGearBadge.setOnClickListener { toggleOceanRoadPreview() }
        binding.btnOceanRoadAutonomy.setOnClickListener { openAutonomyPage() }
        binding.tvOceanRoadConsumption.setOnClickListener(toggleKmLUnit)

        binding.btnOceanRoadNavCockpit.setOnClickListener { setActiveSection(HomeSection.COCKPIT) }
        binding.btnOceanRoadNavCockpit.setOnLongClickListener {
            showThemeSelectorDialog()
            true
        }
        binding.btnOceanRoadNavWidgets.setOnClickListener { setActiveSection(HomeSection.WIDGETS) }
        binding.btnOceanRoadNavClimate.setOnClickListener {
            openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC)
        }
        binding.btnOceanRoadNavMap.setOnClickListener {
            startActivity(Intent(this, RouteMapActivity::class.java))
        }
        binding.btnOceanRoadNavSettings.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }

        binding.btnOceanRoadMic.setOnClickListener {
            if (prefs.geminiLiveEnabled && companionService != null) {
                openGeminiLiveDialog()
            } else {
                startVoiceCommand()
            }
        }
        binding.btnOceanRoadMic.setOnLongClickListener {
            startVoiceCommand()
            true
        }
        binding.oceanRoadCarTapArea.setOnClickListener { triggerLiveTelemetrySync() }

        binding.btnOceanRoadEco.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_ECO) }
        binding.btnOceanRoadNormal.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_NORMAL) }
        binding.btnOceanRoadSport.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_SPORT) }
        binding.btnOceanRoadSnow.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_SNOW) }

        binding.btnOceanRoadEv.setOnClickListener { runVehicleAction(VehicleAction.EV_MODE) }
        binding.btnOceanRoadHev.setOnClickListener { runVehicleAction(VehicleAction.HEV_MODE) }
        binding.btnOceanRoadRegenStd.setOnClickListener { runVehicleAction(VehicleAction.REGEN_STANDARD) }
        binding.btnOceanRoadRegenHigh.setOnClickListener { runVehicleAction(VehicleAction.REGEN_HIGH) }

        binding.btnOceanRoadWaze.setOnClickListener { launchPackage("com.waze") }
        binding.btnOceanRoadClimate.setOnClickListener {
            openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC)
        }
        binding.btnOceanRoadBassEq.setOnClickListener(toggleBassEq)
        binding.btnOceanRoadRevanced.setOnClickListener {
            launchPackage(FreeformSplitManager.resolveBestYouTubePackage(this))
        }
        binding.btnOceanRoadSplit.setOnClickListener { openSplitComposer() }
        binding.btnOceanRoadSplit.setOnLongClickListener {
            showSplitPresetsDialog()
            true
        }

        // --- Ocean Spatial Climate & Seats Top Bar + Bottom Floating Dock ---
        val ocClim = binding.oceanClimateBoardContainer
        ocClim.cardOcClimVehiclePill.setOnClickListener { triggerLiveTelemetrySync() }
        ocClim.tvOcClimBattery12v.setOnClickListener { triggerLiveTelemetrySync() }
        ocClim.btnOcClimProfile.setOnClickListener { showProfileSelectorDialog() }
        ocClim.btnOcClimVoice.setOnClickListener {
            if (prefs.geminiLiveEnabled && companionService != null) {
                openGeminiLiveDialog()
            } else {
                startVoiceCommand()
            }
        }
        ocClim.btnOcClimVoice.setOnLongClickListener {
            startVoiceCommand()
            true
        }

        ocClim.btnOcClimNavCockpit.setOnClickListener { setActiveSection(HomeSection.COCKPIT) }
        ocClim.btnOcClimNavCockpit.setOnLongClickListener {
            showThemeSelectorDialog()
            true
        }
        ocClim.btnOcClimNavWidgets.setOnClickListener { setActiveSection(HomeSection.WIDGETS) }
        ocClim.btnOcClimNavClimate.setOnClickListener {
            openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC)
        }
        ocClim.btnOcClimNavMap.setOnClickListener {
            startActivity(Intent(this, RouteMapActivity::class.java))
        }
        ocClim.btnOcClimNavSettings.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }

        ocClim.btnOcDockWindows.setOnClickListener { showWindowsDialog() }
        ocClim.btnOcDockSunroof.setOnClickListener { showSunroofDialog() }
        ocClim.btnOcDockTrunk.setOnClickListener { runVehicleAction(VehicleAction.TRUNK_TOGGLE) }
        ocClim.btnOcDockLocks.setOnClickListener {
            val action = if (activeStateStore().current.doorsLocked) VehicleAction.DOORS_UNLOCK else VehicleAction.DOORS_LOCK
            runVehicleAction(action)
        }
        ocClim.btnOcDockWaze.setOnClickListener { launchPackage("com.waze") }
        ocClim.btnOcDockWaze.setOnLongClickListener {
            openSplitComposer()
            true
        }
        ocClim.btnOcDockEq.setOnClickListener(toggleBassEq)
        ocClim.btnOcDockSplit.setOnClickListener { openSplitComposer() }
        ocClim.btnOcDockSplit.setOnLongClickListener {
            showSplitPresetsDialog()
            true
        }
    }

    private fun showThemeSelectorDialog() {
        val current = prefs.activeCockpitTheme
        val themes = CockpitTheme.entries
        val inRoad = isOceanRoadMode(activeStateStore().current)
        val options = buildList {
            themes.forEach { theme ->
                val selected = theme == current
                add(
                    ObsidianDialogs.Option(
                        title = theme.titlePt,
                        subtitle = theme.descriptionPt,
                        badge = if (selected) "ATIVO" else theme.badgePt,
                        badgeColor = if (theme == CockpitTheme.OCEAN_SPATIAL) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.PRIMARY,
                        selected = selected
                    )
                )
            }
            if (current == CockpitTheme.OCEAN_SPATIAL) {
                add(
                    ObsidianDialogs.Option(
                        title = if (inRoad) "Voltar ao Modo Estacionado (P)" else "Testar Modo Estrada (Marcha D)",
                        subtitle = "No carro real alterna automaticamente ao engatar D ou P",
                        badge = if (inRoad) "EM D" else "EM P",
                        badgeColor = ObsidianTokens.OCEAN_MINT
                    )
                )
            }
        }
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Tema do Cockpit",
            subtitle = "Alterne entre o palco espacial padrão e o painel detalhado",
            options = options,
            cancelText = "Fechar"
        ) { which ->
            if (which < themes.size) {
                val chosen = themes[which]
                prefs.cockpitTheme = chosen.key
                activeTheme = chosen
                setActiveSection(activeSection)
                toast("Tema ativado: ${chosen.titlePt}")
            } else {
                setActiveSection(HomeSection.COCKPIT)
                toggleOceanRoadPreview()
            }
        }
    }

    private fun setupLuxuryCockpitControls() {
        // Left Column: Dedicated Autonomy & Consumption Studio page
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

        binding.btnQuickWazeSearch.setOnClickListener { launchPackage("com.waze") }
        binding.btnQuickRevanced.setOnClickListener {
            launchPackage(FreeformSplitManager.resolveBestYouTubePackage(this))
        }
        binding.btnQuickSplit.setOnClickListener { openSplitComposer() }
        binding.btnQuickSplit.setOnLongClickListener {
            showSplitPresetsDialog()
            true
        }

        // Center Column: Sync Telemetry + 8 Body/Comfort Shortcuts + Quick Bass/EQ
        binding.cardBattery12v.setOnClickListener { triggerLiveTelemetrySync() }
        binding.ivHeroCar.setOnClickListener { triggerLiveTelemetrySync() }

        binding.tileWindows.setOnClickListener { showWindowsDialog() }
        binding.tileSunroof.setOnClickListener { showSunroofDialog() }
        binding.tileSunshade.setOnClickListener {
            val action = if (activeStateStore().current.sunshadeOpen) VehicleAction.SUNSHADE_CLOSE else VehicleAction.SUNSHADE_OPEN
            runVehicleAction(action)
        }
        binding.tileTrunk.setOnClickListener { runVehicleAction(VehicleAction.TRUNK_TOGGLE) }
        binding.tileLocks.setOnClickListener {
            val action = if (activeStateStore().current.doorsLocked) VehicleAction.DOORS_UNLOCK else VehicleAction.DOORS_LOCK
            runVehicleAction(action)
        }
        binding.tileClimate.setOnClickListener { showClimateDialog() }
        binding.tileSeats.setOnClickListener { showSeatsDialog() }
        binding.tileLights.setOnClickListener { runVehicleAction(VehicleAction.LIGHTS_FLASH_HORN) }

        binding.btnQuickBassToggle.setOnClickListener {
            val next = !prefs.eqEnabled
            prefs.eqEnabled = next
            companionService?.audioManager?.setEnabled(next)
            renderHeroSnapshot(activeStateStore().current)
            toast(if (next) "Bass Booster & EQ ATIVO" else "Bass Booster & EQ DESATIVADO")
        }

        // Right Column: Yoldas-Style Frosted Segmented Controls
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
            val hasActive = svc?.tripTracker?.activeTrip?.value != null
            val options = listOf(
                ObsidianDialogs.Option(
                    title = "Ver Histórico & Exportar",
                    subtitle = "Gráficos de consumo, economia DM-i e arquivos CSV/JSON",
                    badge = "HISTÓRICO",
                    badgeColor = ObsidianTokens.EV_CYAN
                ),
                if (hasActive) {
                    ObsidianDialogs.Option(
                        title = "Encerrar viagem atual",
                        subtitle = "Finaliza o registro em andamento e exibe o resumo",
                        badge = "ATIVA",
                        badgeColor = ObsidianTokens.PRIMARY
                    )
                } else {
                    ObsidianDialogs.Option(
                        title = "Exportar CSV agora",
                        subtitle = "Salva imediatamente o histórico de viagens em CSV",
                        badge = "CSV",
                        badgeColor = ObsidianTokens.PRIMARY
                    )
                },
                ObsidianDialogs.Option(
                    title = "Zerar contador de viagem",
                    subtitle = "Reinicia distância, tempo e consumo desta sessão",
                    badge = "ZERAR",
                    badgeColor = ObsidianTokens.ERROR,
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
                        TripDialogs.exportConsumptionFile(this, tripRepo, br.com.songplus.companion.ui.ConsumptionExportFormat.CSV).fold(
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
        startActivity(Intent(this, AutonomyActivity::class.java))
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
        adapter.items.clear()
        adapter.items.addAll(loaded)
        adapter.notifyDataSetChanged()

        activeStateStore().update {
            when (ctx) {
                LayoutContext.PARKED -> it.copy(gear = "P", isCharging = false, powerKw = 0f)
                LayoutContext.DRIVING -> it.copy(gear = "D", isCharging = false, powerKw = 18.4f)
                LayoutContext.CHARGING -> it.copy(gear = "P", isCharging = true, chargingPowerKw = 6.6f, chargeEtaMin = 28)
            }
        }
        renderHeroSnapshot(activeStateStore().current)
    }

    private fun updateContextTabs() {
        fun style(view: TextView, selected: Boolean) {
            view.setBackgroundResource(if (selected) R.drawable.bg_seg_active else R.drawable.bg_seg_inactive)
            view.setTextColor(if (selected) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
        }
        style(binding.tabParked, currentContext == LayoutContext.PARKED)
        style(binding.tabDriving, currentContext == LayoutContext.DRIVING)
        style(binding.tabCharging, currentContext == LayoutContext.CHARGING)
    }

    private fun runVehicleAction(action: VehicleAction) {
        val svc = companionService
        if (svc == null) {
            toast("Serviço inicializando...")
            return
        }
        lifecycleScope.launch {
            val report = svc.vehicleController.executeAction(action)
            renderHeroSnapshot(svc.stateStore.current)
            toast(report.summary)
        }
    }

    private fun showWindowsDialog() {
        val items = listOf(
            ObsidianDialogs.Option("Fresta 15% (Ventilar)", "Abre levemente os 4 vidros para circulação", "15%", ObsidianTokens.EV_CYAN) to VehicleAction.WINDOWS_VENT,
            ObsidianDialogs.Option("Abrir Todos os Vidros", "Abertura completa das 4 janelas", "ABRIR", ObsidianTokens.PRIMARY) to VehicleAction.WINDOWS_OPEN_ALL,
            ObsidianDialogs.Option("Fechar Todos os Vidros", "Fechamento completo das 4 janelas", "FECHAR", ObsidianTokens.SECONDARY) to VehicleAction.WINDOWS_CLOSE_ALL,
            ObsidianDialogs.Option("Dianteiro Esquerdo", "Alterna abertura do vidro do motorista", "DE", ObsidianTokens.ON_SURFACE_VARIANT) to VehicleAction.WINDOW_FL_TOGGLE,
            ObsidianDialogs.Option("Dianteiro Direito", "Alterna abertura do vidro do passageiro", "DD", ObsidianTokens.ON_SURFACE_VARIANT) to VehicleAction.WINDOW_FR_TOGGLE,
            ObsidianDialogs.Option("Traseiro Esquerdo", "Alterna abertura do vidro traseiro esquerdo", "TE", ObsidianTokens.ON_SURFACE_VARIANT) to VehicleAction.WINDOW_RL_TOGGLE,
            ObsidianDialogs.Option("Traseiro Direito", "Alterna abertura do vidro traseiro direito", "TD", ObsidianTokens.ON_SURFACE_VARIANT) to VehicleAction.WINDOW_RR_TOGGLE
        )
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Controle de Vidros",
            subtitle = "Song Plus DM-i 2024 · Acionamento via autoservice BYD",
            options = items.map { it.first },
            cancelText = "Fechar"
        ) { which ->
            runVehicleAction(items[which].second)
        }
    }

    private fun showSunroofDialog() {
        val items = listOf(
            ObsidianDialogs.Option("Abrir Teto Solar (Sky Window)", "Desliza o vidro panorâmico totalmente", "ABRIR", ObsidianTokens.PRIMARY) to VehicleAction.SUNROOF_OPEN,
            ObsidianDialogs.Option("Bascular Teto Solar (Tilt 25%)", "Eleva a traseira do vidro para ventilação", "25%", ObsidianTokens.EV_CYAN) to VehicleAction.SUNROOF_TILT,
            ObsidianDialogs.Option("Fechar Teto Solar", "Fecha completamente o vidro panorâmico", "FECHAR", ObsidianTokens.SECONDARY) to VehicleAction.SUNROOF_CLOSE,
            ObsidianDialogs.Option("Abrir Cortina do Teto", "Recolhe a cortina elétrica solar", "ABRIR", ObsidianTokens.PRIMARY) to VehicleAction.SUNSHADE_OPEN,
            ObsidianDialogs.Option("Fechar Cortina do Teto", "Fecha a cortina elétrica solar", "FECHAR", ObsidianTokens.SECONDARY) to VehicleAction.SUNSHADE_CLOSE
        )
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Teto Solar Panorâmico",
            subtitle = "Sky Window & Cortina elétrica",
            options = items.map { it.first },
            cancelText = "Fechar"
        ) { which ->
            runVehicleAction(items[which].second)
        }
    }

    private fun showClimateDialog() {
        openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC)
    }

    private fun showSeatsDialog() {
        openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.SEATS)
    }

    private fun openClimateAndSeatsPanel(@Suppress("UNUSED_PARAMETER") initialTab: ClimateAndSeatsDialog.Tab) {
        setActiveSection(HomeSection.CLIMATE)
        val svc = companionService
        if (svc != null && svc.adbClient.isConnected()) {
            lifecycleScope.launch {
                val r = svc.refreshClimateQuickNow(priority = true)
                renderHeroSnapshot(svc.stateStore.current)
                if (activeSection == HomeSection.CLIMATE) {
                    binding.tvHeroBodyStatus.text =
                        "Live · A/C ${if (r.acOn == true) "ON" else if (r.acOn == false) "OFF" else "--"} · ${r.acTargetTempC ?: "--"}°C · Vent ${r.acFanLevel ?: "--"} · Mot V${r.seatDriverVentLevel ?: "-"}/A${r.seatDriverHeatLevel ?: "-"}"
                }
            }
        }
    }

    private fun showProfileSelectorDialog() {
        val profiles = profileRepo.loadAll()
        val activeId = profileRepo.getActive(prefs).id
        val options = profiles.mapIndexed { idx, p ->
            val regenLabel = if (p.highRegen) "Regen Alto" else "Regen Padrão"
            val isSelected = p.id == activeId
            ObsidianDialogs.Option(
                title = p.name,
                subtitle = "${p.driveMode} · $regenLabel · EQ ${p.eqPreset}",
                badge = if (isSelected) "P${idx + 1} · ATIVO" else "P${idx + 1}",
                badgeColor = if (isSelected) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT,
                selected = isSelected
            )
        }
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Selecionar Perfil de Motorista",
            subtitle = "Aplica modo de condução, regen, EQ e Bass Boost",
            options = options,
            cancelText = "Cancelar"
        ) { which ->
            val chosen = profiles[which]
            profileRepo.setActive(chosen.id, prefs)
            refreshProfilePill()
            val svc = companionService
            if (svc != null) {
                lifecycleScope.launch {
                    val report = svc.vehicleController.applyDriverProfile(chosen)
                    svc.audioManager.applyPreset(chosen.eqPreset)
                    svc.audioManager.setBassStrength(chosen.bassBoostStrength)
                    toast(report.summary)
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun openSplitComposer() {
        br.com.songplus.companion.ui.SplitDialogs.showSplitComposerDialog(
            context = this,
            prefs = prefs,
            splitPresetRepo = splitPresetRepo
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
        val presets = splitPresetRepo.loadAll()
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
                    badgeColor = ObsidianTokens.EV_CYAN
                )
            )
        }
        options.add(
            ObsidianDialogs.Option(
                title = "Modo do Split",
                subtitle = "Alternar entre Nativo, Overlay Flutuante e Freeform ADB",
                badge = FreeformSplitManager.splitModeShortLabel(prefs.splitMode).uppercase(ptBr),
                badgeColor = ObsidianTokens.PRIMARY
            )
        )
        options.add(
            ObsidianDialogs.Option(
                title = "Novo split",
                subtitle = "Escolher quaisquer 2 aplicativos e proporção",
                badge = "NOVO",
                badgeColor = ObsidianTokens.PRIMARY
            )
        )
        options.add(
            ObsidianDialogs.Option(
                title = "Dimensões livres (px)",
                subtitle = "Definir retângulos personalizados em pixels",
                badge = "PX",
                badgeColor = ObsidianTokens.SECONDARY
            )
        )
        options.add(
            ObsidianDialogs.Option(
                title = "Alça de redimensionamento ao vivo",
                subtitle = "Exibe divisor arrastável enquanto os apps estão abertos",
                badge = if (prefs.splitResizeHandleEnabled) "ON" else "OFF",
                badgeColor = if (prefs.splitResizeHandleEnabled) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT,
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
                which == presets.size -> showSplitModeChooserDialog()
                which == presets.size + 1 -> openSplitComposer()
                which == presets.size + 2 -> {
                    br.com.songplus.companion.ui.SplitDialogs.showCustomDimensionsDialog(
                        context = this,
                        prefs = prefs
                    ) {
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
                badgeColor = ObsidianTokens.PRIMARY,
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

    private fun showOverlaysDialog() {
        val options = listOf(
            ObsidianDialogs.Option(
                title = "Barra Inferior do Android",
                subtitle = "Substituir botões do sistema por barra personalizada",
                badge = if (prefs.customNavBarEnabled) "ON" else "OFF",
                badgeColor = if (prefs.customNavBarEnabled) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT,
                selected = prefs.customNavBarEnabled
            ),
            ObsidianDialogs.Option(
                title = "Personalizar Barra Inferior",
                subtitle = "Editar botões, ordem e tamanho dos atalhos",
                badge = "EDITAR",
                badgeColor = ObsidianTokens.EV_CYAN
            ),
            ObsidianDialogs.Option(
                title = "Quick Button Flutuante",
                subtitle = "Botão rápido sempre acessível sobre outros apps",
                badge = if (prefs.floatingQuickButtonEnabled) "ON" else "OFF",
                badgeColor = if (prefs.floatingQuickButtonEnabled) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT,
                selected = prefs.floatingQuickButtonEnabled
            ),
            ObsidianDialogs.Option(
                title = "Mini-Janela Telemetria",
                subtitle = "SoC, consumo e autonomia em overlay compacto",
                badge = if (prefs.floatingTelemetryEnabled) "ON" else "OFF",
                badgeColor = if (prefs.floatingTelemetryEnabled) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT,
                selected = prefs.floatingTelemetryEnabled
            ),
            ObsidianDialogs.Option(
                title = "Alça de Redimensionamento do Split",
                subtitle = "Divisor arrastável para ajustar janelas em tempo real",
                badge = if (prefs.splitResizeHandleEnabled) "ON" else "OFF",
                badgeColor = if (prefs.splitResizeHandleEnabled) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT,
                selected = prefs.splitResizeHandleEnabled
            )
        )
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Janelas Flutuantes & Barra Inferior",
            subtitle = "Requer permissão 'Sobrepor a outros apps'",
            options = options,
            cancelText = "Fechar"
        ) { which ->
            when (which) {
                0 -> {
                    val next = !prefs.customNavBarEnabled
                    val svc = companionService
                    if (svc != null) {
                        lifecycleScope.launch {
                            val (_, msg) = svc.setCustomNavBarEnabled(next)
                            br.com.songplus.companion.overlay.SystemNavBarController
                                .applyActivityBottomBarInsets(this@LauncherActivity, binding.root, prefs)
                            toast(msg)
                        }
                    } else {
                        prefs.customNavBarEnabled = next
                        br.com.songplus.companion.overlay.SystemNavBarController
                            .applyActivityBottomBarInsets(this, binding.root, prefs)
                    }
                    return@showOptionList
                }
                1 -> {
                    val repo = companionService?.navBarRepo
                        ?: br.com.songplus.companion.data.NavBarRepository(this)
                    br.com.songplus.companion.ui.NavBarConfigDialog.show(this, prefs, repo) {
                        companionService?.syncCustomNavBar(applySystemHide = true)
                        br.com.songplus.companion.overlay.SystemNavBarController
                            .applyActivityBottomBarInsets(this, binding.root, prefs)
                    }
                    return@showOptionList
                }
                2 -> prefs.floatingQuickButtonEnabled = !prefs.floatingQuickButtonEnabled
                3 -> prefs.floatingTelemetryEnabled = !prefs.floatingTelemetryEnabled
                4 -> prefs.splitResizeHandleEnabled = !prefs.splitResizeHandleEnabled
            }
            companionService?.syncOverlays()
            toast("Overlays atualizados (requer permissão 'Sobrepor a outros apps').")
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
                    startActivity(Intent(this@LauncherActivity, MainActivity::class.java))
                }

                override fun onHotDayStartNow() = runHotDayStart()
                override fun onOpenClimatePanel() = openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.ALL)

                override fun onToggleSentry(enabled: Boolean) {
                    activeStateStore().update { it.copy(sentryArmed = enabled) }
                    renderHeroSnapshot(activeStateStore().current)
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
                    br.com.songplus.companion.ui.OtaUpdateDialog.checkAndShow(this@LauncherActivity, prefs)
                }

                override fun getSnapshot(): VehicleSnapshot = activeStateStore().current
                override fun getTripTotals(): TripTotals? = tripRepo.getTotals()
                override fun getSplitPresets(): List<SplitPreset> = splitPresetRepo.loadAll()
                override fun getClipsCount(): Int = companionService?.dashcamManager?.listClips()?.size ?: 0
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
        val density = resources.displayMetrics.density
        val padH = (16 * density).toInt()
        val minW = (76 * density).toInt()
        val btnH = (36 * density).toInt()
        val gap = (8 * density).toInt()
        val items = dockRepo.loadAll()
        items.forEachIndexed { idx, item ->
            val isAccent = item.actionType == DockActionType.OPEN_SPLIT_PRESETS
            val btn = TextView(this).apply {
                text = item.label
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                textSize = 12f
                minWidth = minW
                setPadding(padH, 0, padH, 0)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundResource(if (isAccent) R.drawable.bg_btn_primary_obsidian else R.drawable.bg_btn_secondary_obsidian)
                setTextColor(if (isAccent) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)
                setOnClickListener { handleDockClick(item) }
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
        val items = dockRepo.loadAll()
        val options = items.map { item ->
            val isSplit = item.actionType == DockActionType.OPEN_SPLIT_PRESETS
            ObsidianDialogs.Option(
                title = item.label,
                subtitle = item.target.ifBlank { item.actionType.name },
                badge = item.actionType.name.replace("_", " "),
                badgeColor = if (isSplit) ObsidianTokens.PRIMARY else ObsidianTokens.EV_CYAN
            )
        }
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Editar Barra Inferior (Dock)",
            subtitle = "Toque em um atalho para renomear",
            options = options,
            cancelText = "Fechar",
            neutralText = "Restaurar Padrão",
            onNeutral = {
                dockRepo.resetToDefault()
                rebuildDock()
                toast("Dock restaurado!")
            }
        ) { which ->
            val target = items[which]
            val input = ObsidianDialogs.styledInput(
                context = this,
                hint = "Rótulo do atalho",
                initialText = target.label
            ).apply {
                setSelection(text.length)
            }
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
                }
            }
        }
    }

    private fun openGeminiLiveDialog() {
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
                when (val result = VoiceCommandRouter.route(spoken)) {
                    is VoiceCommandResult.Action -> {
                        toast(result.spokenConfirmation)
                        runVehicleAction(result.action)
                    }
                    is VoiceCommandResult.Climate -> {
                        toast(result.spokenConfirmation)
                        val svc = companionService
                        if (svc != null) {
                            lifecycleScope.launch {
                                val report = svc.vehicleController.executeClimateCommand(result.command)
                                renderHeroSnapshot(svc.stateStore.current)
                                toast(report.summary)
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
                        prefs.sentryEnabled = result.enabled
                        activeStateStore().update { it.copy(sentryArmed = result.enabled) }
                        renderHeroSnapshot(activeStateStore().current)
                        toast(result.spokenConfirmation)
                        companionService?.ttsManager?.speakIfEnabled(result.spokenConfirmation)
                    }
                    is VoiceCommandResult.Unknown -> toast("Comando não reconhecido: '${result.rawText}'")
                }
            },
            onError = { msg -> toast(msg) }
        )
    }

    private fun showAddWidgetDialog() {
        val types = WidgetType.values()
        val options = types.map { type ->
            val accent = runCatching { Color.parseColor(type.defaultAccentHex) }.getOrDefault(ObsidianTokens.PRIMARY)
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
        var intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null && pkg in FreeformSplitManager.YOUTUBE_CANDIDATES) {
            for (alt in FreeformSplitManager.YOUTUBE_CANDIDATES) {
                intent = packageManager.getLaunchIntentForPackage(alt)
                if (intent != null) break
            }
        }
        if (intent != null) {
            startActivity(intent)
        } else {
            toast("App não instalado: $pkg")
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

    private fun toast(message: String) {
        br.com.songplus.companion.ui.AppToast.show(this, message)
    }
}
