package br.com.songplus.companion.launcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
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
import br.com.songplus.companion.ui.ClimateAndSeatsDialog
import br.com.songplus.companion.ui.MainActivity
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

    private var currentContext: LayoutContext = LayoutContext.PARKED
    private var localStateStore = VehicleStateStore()
    private var showingWidgetsBoard = false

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

        prefs = AppPrefs(this)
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
        setupLuxuryCockpitControls()
        setupWidgetGrid()
        rebuildDock()
        renderHeroSnapshot(activeStateStore().current)
        updateContextTabs()
        refreshProfilePill()
        updateGreetingAndDate()
        if (intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_CLIMATE, false) == true) {
            binding.root.post { openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC) }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_TRIP_SUMMARY, false) == true) {
            maybeShowPendingTripSummary()
        }
        if (intent?.getBooleanExtra(CompanionService.EXTRA_OPEN_CLIMATE, false) == true) {
            openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (showingWidgetsBoard) {
            setBoardVisible(false)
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
        renderHeroSnapshot(activeStateStore().current)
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
        binding.tvGreeting.text = "$greeting, $activeName"

        val dateStr = SimpleDateFormat("EEEE · dd MMMM", ptBr).format(Date()).uppercase(ptBr)
        binding.tvTopDate.text = dateStr
    }

    private fun renderHeroSnapshot(s: VehicleSnapshot) {
        val motionLabel = when {
            s.isCharging -> "Carregando · ${"%.1f".format(ptBr, s.chargingPowerKw)} kW"
            s.speedKmh >= 1f -> "Em movimento · ${s.gear} · ${s.speedKmh.toInt()} km/h"
            else -> "Estacionado · ${s.gear} · Song Plus DM-i"
        }
        binding.tvLiveMotionStatus.text = motionLabel
        binding.tvTopTemp.text = "${s.outsideTempC}°C"

        // --- LEFT COLUMN: Total Autonomy Hero ---
        binding.tvTotalRangeNum.text = s.totalRangeKm.toString()
        binding.tvRangeBreakdown.text = "Elétrico ${s.evRangeKm} km · Combustível ${s.fuelRangeKm} km"

        val evWeight = s.socPercent.coerceIn(2, 50).toFloat()
        val fuelWeight = ((s.fuelPercent.coerceIn(0, 100) * 0.7f).coerceAtLeast(2f))
        val emptyWeight = (100f - evWeight - fuelWeight).coerceAtLeast(1f)
        setLayoutWeight(binding.barEvProgress, evWeight)
        setLayoutWeight(binding.barFuelProgress, fuelWeight)
        setLayoutWeight(binding.barEmptyProgress, emptyWeight)

        val remLiters = s.remainingFuelLiters(prefs.fuelTankCapacityLiters)
        binding.tvSocFuelSubline.text =
            "Bateria ${s.socPercent}% (${"%.1f".format(ptBr, s.socExactPercent)}%) · Tanque ${s.fuelPercent}% (${"%.1f".format(ptBr, remLiters)} L)"

        // --- LEFT COLUMN: Consumption km/L Sparkline Card ---
        val showKmL = prefs.showKmPerLiter
        binding.btnToggleUnitKmL.text = if (showKmL) "km/L ⇄" else "L/100 ⇄"
        binding.tvConsumptionNow.text = if (showKmL) {
            if (s.instantKmPerL > 0f) "${"%.1f".format(ptBr, s.instantKmPerL)} km/L" else "-- km/L"
        } else {
            "${"%.1f".format(ptBr, s.instantFuelLPer100Km)} L/100"
        }

        val costKm = s.estimatedCostPerKmBrl(prefs.gasPriceBrl, prefs.acTariffBrl)
        binding.tvCostPerKm.text = "R$ ${"%.2f".format(ptBr, costKm)}/km"
        binding.tvElecRateMini.text = "${"%.1f".format(ptBr, s.consumptionKwhPer100)} kWh/100km"
        binding.consumptionSparkline.setSamples(s.consumptionHistory)

        val tripKmL = s.tripKmPerL
        binding.tvTripConsumption.text = when {
            tripKmL != null && showKmL -> "${"%.1f".format(ptBr, tripKmL)} km/L"
            tripKmL != null && !showKmL -> "${"%.1f".format(ptBr, 100f / tripKmL)} L/100"
            else -> "--"
        }
        binding.tvTripEnergySub.text =
            "${"%.1f".format(ptBr, s.tripElectricKwh)} kWh · ${"%.1f".format(ptBr, s.tripDistanceKm)} km"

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

        // --- LEFT COLUMN: TPMS (bar / PSI) & Split Ratio Badge ---
        if (prefs.showTpmsBar) {
            binding.tvTpmsValues.text = s.tpmsBar.joinToString(" · ") { "%.2f".format(ptBr, it) }
            binding.tvTpmsUnit.text = "bar · toque para PSI"
        } else {
            binding.tvTpmsValues.text = s.tpmsPsi.joinToString(" · ")
            binding.tvTpmsUnit.text = "PSI · toque para bar"
        }
        binding.btnQuickSplit.text = when {
            prefs.splitFreeformManualEnabled -> "Split Livre"
            prefs.splitOrientation == FreeformSplitManager.ORIENTATION_VERTICAL ->
                "Split ↕ ${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}"
            else -> "Split ${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}"
        }

        // --- CENTER COLUMN: 12V Battery, Body Shortcuts, Ambient Weather/EQ ---
        binding.tvBattery12vVal.text = "${"%.1f".format(ptBr, s.battery12vVolts)} V"
        binding.tvBattery12vHealth.text = s.battery12vHealthLabel()
        binding.tvHeroBatteryBadge.text = if (s.telemetryLive) "● Live" else "↻ Sync"
        binding.tvHeroBatteryBadge.setTextColor(
            if (s.telemetryLive) Color.parseColor("#34D399") else Color.parseColor("#94A3B8")
        )

        binding.tvTileWindowsState.text = if (s.windowsState == WindowState.CLOSED) "Vidros" else s.windowsState.labelPt
        setBgIfChanged(
            binding.tileWindows,
            if (s.windowsState != WindowState.CLOSED) R.drawable.bg_shortcut_tile_active else R.drawable.bg_luxury_card
        )

        binding.tvTileSunroofState.text = if (s.sunroofState == SunroofState.CLOSED) "Teto Solar" else s.sunroofState.labelPt
        setBgIfChanged(
            binding.tileSunroof,
            if (s.sunroofState != SunroofState.CLOSED) R.drawable.bg_shortcut_tile_active else R.drawable.bg_luxury_card
        )

        binding.tvTileSunshadeState.text = if (s.sunshadeOpen) "Cort. Aberta" else "Cortina"
        setBgIfChanged(
            binding.tileSunshade,
            if (s.sunshadeOpen) R.drawable.bg_shortcut_tile_active else R.drawable.bg_luxury_card
        )

        binding.tvTileTrunkState.text = if (s.trunkOpen) "Malas Aberto" else "Malas"
        setBgIfChanged(
            binding.tileTrunk,
            if (s.trunkOpen) R.drawable.bg_shortcut_tile_active else R.drawable.bg_luxury_card
        )

        binding.tvTileLocksState.text = if (s.doorsLocked) "Travado" else "Aberto"
        setBgIfChanged(
            binding.tileLocks,
            if (!s.doorsLocked) R.drawable.bg_shortcut_tile_active else R.drawable.bg_luxury_card
        )

        binding.tvTileClimateState.text = s.climateShortLabel()
        setBgIfChanged(
            binding.tileClimate,
            if (s.acOn) R.drawable.bg_shortcut_tile_active else R.drawable.bg_luxury_card
        )

        binding.tvTileSeatsState.text = s.seatShortLabel()
        setBgIfChanged(
            binding.tileSeats,
            if (s.hasAnySeatActive()) R.drawable.bg_shortcut_tile_active else R.drawable.bg_luxury_card
        )

        binding.tvTileLightsState.text = if (s.lightsFlashing) "Piscando" else "Farol"
        setBgIfChanged(
            binding.tileLights,
            if (s.lightsFlashing) R.drawable.bg_shortcut_tile_active else R.drawable.bg_luxury_card
        )

        binding.tvWeatherTemp.text = "${s.outsideTempC}°"
        binding.tvHeroBodyStatus.text = "Cabine ${s.cabinTempC}°C · ${s.bodyStatusLine()}"
        binding.tvLauncherSubtitle.text = s.lastActionStatus
        binding.btnQuickBassToggle.text = if (prefs.eqEnabled) "Bass ON" else "Bass OFF"
        setBgIfChanged(
            binding.btnQuickBassToggle,
            if (prefs.eqEnabled) R.drawable.bg_seg_active else R.drawable.bg_seg_container
        )
        setTextColorIfChanged(
            binding.btnQuickBassToggle,
            if (prefs.eqEnabled) Color.parseColor("#0B0F17") else Color.parseColor("#38BDF8")
        )

        // --- RIGHT COLUMN: Luxury Frosted Segmented Controls ---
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
            s.tripActive && elapsedMin < 1L -> "● Em viagem · D · ${"%.1f".format(ptBr, s.tripDistanceKm)} km"
            s.tripActive -> "● Em viagem · $elapsedMin min · ${"%.1f".format(ptBr, s.tripDistanceKm)} km"
            elapsedMin < 1L -> "Na estrada agora"
            else -> "Na estrada há $elapsedMin min"
        }

        if (s.routeRecording) {
            val slopeTxt = s.routeSlopePercent?.let { " ${if (it >= 0f) "+" else ""}${"%.0f".format(ptBr, it)}%" }.orEmpty()
            binding.btnOpenRouteMap.text = "● Rota$slopeTxt"
            setBgIfChanged(binding.btnOpenRouteMap, R.drawable.bg_seg_warm_active)
            setTextColorIfChanged(binding.btnOpenRouteMap, Color.parseColor("#0B0F17"))
        } else {
            binding.btnOpenRouteMap.text = "Mapa"
            setBgIfChanged(binding.btnOpenRouteMap, R.drawable.bg_seg_container)
            setTextColorIfChanged(binding.btnOpenRouteMap, Color.parseColor("#38BDF8"))
        }
    }

    private fun setBgIfChanged(view: View, resId: Int) {
        if (viewBgCache[view] == resId) return
        viewBgCache[view] = resId
        view.setBackgroundResource(resId)
    }

    private fun setTextColorIfChanged(view: TextView, color: Int) {
        if (viewTextColorCache[view] == color) return
        viewTextColorCache[view] = color
        view.setTextColor(color)
    }

    private fun styleSeg(view: TextView, active: Boolean) {
        setBgIfChanged(view, if (active) R.drawable.bg_seg_active else R.drawable.bg_seg_inactive)
        setTextColorIfChanged(view, if (active) Color.parseColor("#0B0F17") else Color.parseColor("#CBD5E1"))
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
    }

    private fun setBoardVisible(showWidgets: Boolean) {
        showingWidgetsBoard = showWidgets
        binding.luxuryCockpitContainer.visibility = if (showWidgets) View.GONE else View.VISIBLE
        binding.widgetsBoardContainer.visibility = if (showWidgets) View.VISIBLE else View.GONE
        binding.btnToggleBoard.text = if (showWidgets) "Cockpit" else "Widgets"
        binding.btnToggleBoard.setBackgroundResource(
            if (showWidgets) R.drawable.bg_seg_active else R.drawable.bg_seg_container
        )
        binding.btnToggleBoard.setTextColor(
            if (showWidgets) Color.parseColor("#0B0F17") else Color.parseColor("#F8FAFC")
        )
    }

    private fun setupTopBar() {
        binding.btnGreetingArea.setOnClickListener { showRenameDriverDialog() }
        binding.btnProfilePill.setOnClickListener { showProfileSelectorDialog() }
        binding.btnOpenRouteMap.setOnClickListener {
            startActivity(Intent(this, RouteMapActivity::class.java))
        }
        binding.btnToggleBoard.setOnClickListener { setBoardVisible(!showingWidgetsBoard) }
        binding.btnBackToCockpit.setOnClickListener { setBoardVisible(false) }

        binding.tabParked.setOnClickListener {
            switchContext(LayoutContext.PARKED)
        }
        binding.tabDriving.setOnClickListener {
            setBoardVisible(true)
            switchContext(LayoutContext.DRIVING)
        }
        binding.tabCharging.setOnClickListener {
            setBoardVisible(true)
            switchContext(LayoutContext.CHARGING)
        }

        binding.btnToggleEditMode.setOnClickListener {
            if (!showingWidgetsBoard) {
                setBoardVisible(true)
            }
            val next = !adapter.editMode
            adapter.editMode = next
            binding.btnToggleEditMode.text = if (next) "Concluir" else "Editar"
            binding.btnToggleEditMode.setBackgroundResource(
                if (next) R.drawable.bg_seg_active else R.drawable.bg_seg_container
            )
            binding.btnToggleEditMode.setTextColor(
                if (next) Color.parseColor("#0B0F17") else Color.parseColor("#CBD5E1")
            )
            binding.btnAddWidget.visibility = if (next) View.VISIBLE else View.GONE
            binding.btnEditDock.visibility = if (next) View.VISIBLE else View.GONE
            binding.btnResetWidgets.visibility = if (next) View.VISIBLE else View.GONE
        }

        binding.btnAddWidget.setOnClickListener { showAddWidgetDialog() }
        binding.btnEditDock.setOnClickListener { showEditDockDialog() }
        binding.btnResetWidgets.setOnClickListener {
            val defaults = widgetRepo.resetToDefault(currentContext)
            adapter.items.clear()
            adapter.items.addAll(defaults)
            adapter.notifyDataSetChanged()
            toast("Layout '${currentContext.labelPt}' restaurado!")
        }

        binding.btnVoice.setOnClickListener { startVoiceCommand() }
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

    private fun setupLuxuryCockpitControls() {
        // Left Column: Maximum Autonomy & km/L Control Center
        binding.cardAutonomyHero.setOnClickListener { showAutonomyControlDialog() }
        binding.cardConsumption.setOnClickListener { showAutonomyControlDialog() }
        binding.btnOpenAutonomyCenter.setOnClickListener { showAutonomyControlDialog() }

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
        val syncNow: (View) -> Unit = {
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
        binding.cardBattery12v.setOnClickListener(syncNow)
        binding.ivHeroCar.setOnClickListener(syncNow)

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
            val options = if (hasActive) {
                arrayOf("Ver Histórico & Exportar (CSV/JSON)", "Encerrar viagem atual e ver resumo", "Zerar contador de viagem")
            } else {
                arrayOf("Ver Histórico & Exportar (CSV/JSON)", "Exportar CSV agora", "Zerar contador de viagem")
            }
            AlertDialog.Builder(this)
                .setTitle("Viagens & Histórico de Consumo")
                .setItems(options) { _, which ->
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
                .setNegativeButton("Fechar", null)
                .show()
        }
    }

    /**
     * Maximum DM-i Autonomy & Fuel Economy (km/L) Control Center.
     * Lets the driver inspect every EV/Fuel/Total autonomy figure, log exact pump fuel-ups for true km/L,
     * calibrate tank/tariffs, reset current trip, and toggle km/L vs L/100km.
     */
    private fun showAutonomyControlDialog() {
        val s = activeStateStore().current
        val totals = tripRepo.getTotals()
        val ptBr = Locale("pt", "BR")
        val remLiters = s.remainingFuelLiters(prefs.fuelTankCapacityLiters)
        val remKwh = s.remainingBatteryKwh(prefs.batteryNominalKwh)
        val costPerKm = s.estimatedCostPerKmBrl(prefs.gasPriceBrl, prefs.acTariffBrl)
        val estFullTankKm = (prefs.fuelTankCapacityLiters * s.avg50KmPerL).toInt()
        val overallKmL = if (totals.totalDistanceKm >= 1f && totals.totalFuelLiters >= 0.05f) {
            "${"%.1f".format(ptBr, totals.totalDistanceKm / totals.totalFuelLiters)} km/L"
        } else {
            "${"%.1f".format(ptBr, s.avg50KmPerL)} km/L (est.)"
        }

        val summary = buildString {
            appendLine("AUTONOMIA TOTAL: ${s.totalRangeKm} km")
            appendLine("• Elétrico (EV): ${s.evRangeKm} km  |  Bateria ${s.socPercent}% (${"%.1f".format(ptBr, remKwh)} / ${"%.1f".format(ptBr, prefs.batteryNominalKwh)} kWh)")
            appendLine("• Combustível: ${s.fuelRangeKm} km  |  Tanque ${s.fuelPercent}% (${"%.1f".format(ptBr, remLiters)} / ${"%.0f".format(ptBr, prefs.fuelTankCapacityLiters)} L)")
            appendLine("• Projeção tanque cheio (${"%.0f".format(ptBr, prefs.fuelTankCapacityLiters)} L): ~$estFullTankKm km")
            appendLine()
            appendLine("CONSUMO (km/L & kWh)")
            appendLine("• Agora: ${"%.1f".format(ptBr, s.instantKmPerL)} km/L  (${"%.1f".format(ptBr, s.instantFuelLPer100Km)} L/100km)")
            appendLine("• Média BYD 50 km: ${"%.1f".format(ptBr, s.avg50KmPerL)} km/L  (${"%.1f".format(ptBr, s.avgFuel50KmLPer100Km)} L/100km)")
            appendLine("• Elétrico: ${"%.1f".format(ptBr, s.consumptionKwhPer100)} kWh/100km")
            appendLine("• Sua média geral registrada: $overallKmL")
            appendLine("• Viagem atual: ${"%.1f".format(ptBr, s.tripDistanceKm)} km · ${s.tripKmPerL?.let { "${"%.1f".format(ptBr, it)} km/L" } ?: "--"}")
            appendLine()
            appendLine("CUSTO & ECONOMIA")
            appendLine("• Custo atual: R$ ${"%.2f".format(ptBr, costPerKm)}/km  (Gas R$ ${"%.2f".format(ptBr, prefs.gasPriceBrl)}/L · kWh R$ ${"%.2f".format(ptBr, prefs.acTariffBrl)})")
            appendLine("• Viagens salvas: ${totals.tripCount} (${"%.0f".format(ptBr, totals.totalDistanceKm)} km) · Economia vs gas.: R$ ${"%.2f".format(ptBr, totals.totalSavingsBrl)}")
        }

        val actions = arrayOf(
            "Mapa de Rotas, Consumo & Inclinação",
            "Histórico de Consumo & Exportar (CSV/JSON)",
            "Registrar Abastecimento / Viagem (calcular km/L real)",
            "Calibrar Gasolina (R$/L), kWh (R$) e Tanque (L)",
            "Alternar Unidade (${if (prefs.showKmPerLiter) "mudar para L/100km" else "mudar para km/L"})",
            "Atualizar Telemetria Real Agora (ADB)",
            "Zerar Viagem Atual"
        )

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 20, 36, 8)
            addView(TextView(this@LauncherActivity).apply {
                text = summary
                textSize = 12.5f
                setTextColor(Color.parseColor("#E2E8F0"))
            })
        }

        AlertDialog.Builder(this)
            .setTitle("Controle Máximo · Autonomia & Consumo (km/L)")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Ações & Calibração") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Gerenciar Autonomia & km/L")
                    .setItems(actions) { _, which ->
                        when (which) {
                            0 -> startActivity(Intent(this, RouteMapActivity::class.java))
                            1 -> openConsumptionHistory()
                            2 -> showLogFuelTripDialog()
                            3 -> showCalibrateEnergyParamsDialog()
                            4 -> {
                                prefs.showKmPerLiter = !prefs.showKmPerLiter
                                renderHeroSnapshot(activeStateStore().current)
                                toast(if (prefs.showKmPerLiter) "Exibindo em km/L" else "Exibindo em L/100km")
                            }
                            5 -> lifecycleScope.launch {
                                val r = companionService?.refreshLiveTelemetryNow()
                                toast("Atualizado: EV ${r?.evRangeKm ?: "--"}km · Comb ${r?.fuelRangeKm ?: "--"}km · SoC ${r?.socPercent ?: "--"}%")
                            }
                            6 -> {
                                companionService?.tripTracker?.resetActiveTrip() ?: activeStateStore().update {
                                    it.copy(tripActive = false, tripDistanceKm = 0f, tripFuelLiters = 0f, tripElectricKwh = 0f, tripStartedAtMs = System.currentTimeMillis())
                                }
                                toast("Viagem atual zerada!")
                            }
                        }
                    }
                    .setNegativeButton("Fechar", null)
                    .show()
            }
            .setNeutralButton("Histórico") { _, _ -> openConsumptionHistory() }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showLogFuelTripDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 12)
        }
        val etKm = EditText(this).apply { hint = "Distância percorrida (km), ex: 320" }
        val etLiters = EditText(this).apply { hint = "Litros abastecidos (L), ex: 16.5" }
        val etKwh = EditText(this).apply { hint = "Energia elétrica usada (kWh, opcional), ex: 12.0" }
        listOf(etKm, etLiters, etKwh).forEach { layout.addView(it) }

        AlertDialog.Builder(this)
            .setTitle("Registrar Consumo Real (km/L)")
            .setView(layout)
            .setPositiveButton("Salvar") { _, _ ->
                val km = etKm.text.toString().replace(',', '.').toFloatOrNull() ?: 0f
                val liters = etLiters.text.toString().replace(',', '.').toFloatOrNull() ?: 0f
                val kwh = etKwh.text.toString().replace(',', '.').toFloatOrNull() ?: 0f
                if (km <= 0f) {
                    toast("Informe a distância em km.")
                    return@setPositiveButton
                }
                val rec = tripRepo.logTrip(distanceKm = km, durationMin = (km * 1.1f).toInt(), electricKwh = kwh, fuelLiters = liters)
                val kmPerL = if (liters > 0.05f) km / liters else 0f
                activeStateStore().update { s ->
                    val nextHistory = if (kmPerL > 0f) (s.consumptionHistory + kmPerL).takeLast(14) else s.consumptionHistory
                    s.copy(
                        tripDistanceKm = s.tripDistanceKm + km,
                        tripFuelLiters = s.tripFuelLiters + liters,
                        tripElectricKwh = s.tripElectricKwh + kwh,
                        consumptionHistory = nextHistory
                    )
                }
                val msg = if (kmPerL > 0f) {
                    "Salvo: ${"%.1f".format(kmPerL)} km/L · Economia: R$ ${"%.2f".format(rec.savingsVsGasBrl)}"
                } else {
                    "Viagem 100% EV salva (${"%.0f".format(km)} km) · Economia: R$ ${"%.2f".format(rec.savingsVsGasBrl)}"
                }
                toast(msg)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showCalibrateEnergyParamsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 12)
        }
        val etGas = EditText(this).apply { hint = "Preço gasolina (R$/L)"; setText(prefs.gasPriceBrl.toString()) }
        val etAc = EditText(this).apply { hint = "Tarifa energia AC (R$/kWh)"; setText(prefs.acTariffBrl.toString()) }
        val etTank = EditText(this).apply { hint = "Capacidade tanque (L) — Song Plus = 60"; setText(prefs.fuelTankCapacityLiters.toString()) }
        val etBat = EditText(this).apply { hint = "Bateria nominal (kWh) — Song Plus = 18.3"; setText(prefs.batteryNominalKwh.toString()) }
        listOf(etGas, etAc, etTank, etBat).forEach { layout.addView(it) }

        AlertDialog.Builder(this)
            .setTitle("Calibrar Tanque & Tarifas DM-i")
            .setView(layout)
            .setPositiveButton("Salvar") { _, _ ->
                etGas.text.toString().replace(',', '.').toFloatOrNull()?.let { prefs.gasPriceBrl = it }
                etAc.text.toString().replace(',', '.').toFloatOrNull()?.let { prefs.acTariffBrl = it }
                etTank.text.toString().replace(',', '.').toFloatOrNull()?.let { prefs.fuelTankCapacityLiters = it }
                etBat.text.toString().replace(',', '.').toFloatOrNull()?.let { prefs.batteryNominalKwh = it }
                renderHeroSnapshot(activeStateStore().current)
                toast("Parâmetros de autonomia salvos!")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showRenameDriverDialog() {
        val input = EditText(this).apply {
            hint = "Seu nome (ex: Luiz)"
            setText(prefs.driverDisplayName)
        }
        AlertDialog.Builder(this)
            .setTitle("Nome na Saudação")
            .setView(input)
            .setPositiveButton("Salvar") { _, _ ->
                prefs.driverDisplayName = input.text.toString()
                updateGreetingAndDate()
            }
            .setNegativeButton("Cancelar", null)
            .show()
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
            view.setBackgroundResource(if (selected) R.drawable.bg_seg_active else R.drawable.bg_seg_container)
            view.setTextColor(if (selected) Color.parseColor("#0B0F17") else Color.parseColor("#CBD5E1"))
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
        val labels = arrayOf(
            "Fresta 15% (Ventilar)",
            "Abrir Todos os Vidros",
            "Fechar Todos os Vidros",
            "Alternar Dianteiro Esquerdo",
            "Alternar Dianteiro Direito",
            "Alternar Traseiro Esquerdo",
            "Alternar Traseiro Direito"
        )
        val actions = arrayOf(
            VehicleAction.WINDOWS_VENT,
            VehicleAction.WINDOWS_OPEN_ALL,
            VehicleAction.WINDOWS_CLOSE_ALL,
            VehicleAction.WINDOW_FL_TOGGLE,
            VehicleAction.WINDOW_FR_TOGGLE,
            VehicleAction.WINDOW_RL_TOGGLE,
            VehicleAction.WINDOW_RR_TOGGLE
        )
        AlertDialog.Builder(this)
            .setTitle("Controle de Vidros · Song Plus 2024")
            .setItems(labels) { _, which -> runVehicleAction(actions[which]) }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showSunroofDialog() {
        val labels = arrayOf(
            "Abrir Teto Solar (Sky Window)",
            "Bascular Teto Solar (Tilt 25%)",
            "Fechar Teto Solar",
            "Abrir Cortina do Teto",
            "Fechar Cortina do Teto"
        )
        val actions = arrayOf(
            VehicleAction.SUNROOF_OPEN,
            VehicleAction.SUNROOF_TILT,
            VehicleAction.SUNROOF_CLOSE,
            VehicleAction.SUNSHADE_OPEN,
            VehicleAction.SUNSHADE_CLOSE
        )
        AlertDialog.Builder(this)
            .setTitle("Teto Solar Panorâmico (Sky Window)")
            .setItems(labels) { _, which -> runVehicleAction(actions[which]) }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showClimateDialog() {
        openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.AC)
    }

    private fun showSeatsDialog() {
        openClimateAndSeatsPanel(ClimateAndSeatsDialog.Tab.SEATS)
    }

    private fun openClimateAndSeatsPanel(initialTab: ClimateAndSeatsDialog.Tab) {
        ClimateAndSeatsDialog(
            context = this,
            scope = lifecycleScope,
            stateStore = activeStateStore(),
            onClimateCommand = { cmd ->
                val svc = companionService
                if (svc == null) {
                    "Serviço inicializando..."
                } else {
                    val report = svc.vehicleController.executeClimateCommand(cmd)
                    renderHeroSnapshot(svc.stateStore.current)
                    report.summary
                }
            },
            onHotDayStart = {
                val svc = companionService
                if (svc == null) {
                    "Serviço inicializando..."
                } else {
                    val report = svc.vehicleController.runHotDayStart(svc.stateStore.current.outsideTempC)
                    renderHeroSnapshot(svc.stateStore.current)
                    report.summary
                }
            },
            onSyncLive = {
                val svc = companionService
                if (svc == null) {
                    "Serviço inicializando..."
                } else {
                    val r = svc.refreshClimateQuickNow(priority = true)
                    renderHeroSnapshot(svc.stateStore.current)
                    "Live · A/C ${if (r.acOn == true) "ON" else if (r.acOn == false) "OFF" else "--"} · ${r.acTargetTempC ?: "--"}°C · Vent ${r.acFanLevel ?: "--"} · Mot V${r.seatDriverVentLevel ?: "-"}/A${r.seatDriverHeatLevel ?: "-"}"
                }
            },
            onDumpFids = {
                companionService?.vehicleController?.autoservice?.dumpClimateAndSeatCatalog()
                    ?: "Serviço ainda inicializando. Tente novamente em instantes."
            }
        ).show(initialTab, autoSyncOnOpen = companionService?.adbClient?.isConnected() == true)
    }

    private fun showProfileSelectorDialog() {
        val profiles = profileRepo.loadAll()
        val labels = profiles.map { "${it.name} (${it.driveMode}, ${if (it.highRegen) "Regen Alto" else "Regen Padrão"})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Selecionar Perfil de Motorista")
            .setItems(labels) { _, which ->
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
            .setNegativeButton("Cancelar", null)
            .show()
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
        val items = mutableListOf<String>()
        presets.forEach {
            val desc = when {
                it.isSingleFullscreen -> "Tela Cheia"
                it.app1Bounds.isNotBlank() && it.app2Bounds.isNotBlank() -> "Livre"
                it.orientation == FreeformSplitManager.ORIENTATION_VERTICAL -> "↕ ${it.ratioPercent}/${100 - it.ratioPercent}"
                else -> "↔ ${it.ratioPercent}/${100 - it.ratioPercent}"
            }
            items.add("${it.name} ($desc)")
        }
        items.add("⚙️ Modo do Split: ${FreeformSplitManager.splitModeShortLabel(prefs.splitMode)}")
        items.add("➕ Novo split (escolher quaisquer 2 apps)")
        items.add("📐 Dimensões livres (px)")
        items.add("✋ Alça de redimensionamento ao vivo: ${if (prefs.splitResizeHandleEnabled) "ON" else "OFF"}")

        AlertDialog.Builder(this)
            .setTitle("Tela Dividida · ${FreeformSplitManager.splitModeShortLabel(prefs.splitMode)}")
            .setItems(items.toTypedArray()) { _, which ->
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
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showSplitModeChooserDialog() {
        val modes = listOf(
            FreeformSplitManager.MODE_NATIVE to "Split Nativo (Android / BYD) — mais compatível no DiLink",
            FreeformSplitManager.MODE_OVERLAY to "Sobrepor Apps (Overlay Flutuante) — sem precisar de ADB",
            FreeformSplitManager.MODE_FREEFORM to "Freeform (Janelas Livres · Modo 5 via ADB)"
        )
        val currentIdx = modes.indexOfFirst { it.first == prefs.splitMode }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Modo da Tela Dividida")
            .setSingleChoiceItems(modes.map { it.second }.toTypedArray(), currentIdx) { dialog, which ->
                val chosen = modes[which].first
                prefs.splitMode = chosen
                renderHeroSnapshot(activeStateStore().current)
                toast("Modo Split: ${FreeformSplitManager.splitModeShortLabel(chosen)}")
                dialog.dismiss()
            }
            .setNegativeButton("Fechar", null)
            .show()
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
        val items = arrayOf(
            "Barra Inferior do Android (Substituir Botões): ${if (prefs.customNavBarEnabled) "ON" else "OFF"}",
            "Personalizar Barra Inferior",
            "Quick Button Flutuante: ${if (prefs.floatingQuickButtonEnabled) "ON" else "OFF"}",
            "Mini-Janela Telemetria: ${if (prefs.floatingTelemetryEnabled) "ON" else "OFF"}",
            "Alça de Redimensionamento do Split: ${if (prefs.splitResizeHandleEnabled) "ON" else "OFF"}"
        )
        AlertDialog.Builder(this)
            .setTitle("Janelas Flutuantes & Barra Inferior")
            .setItems(items) { _, which ->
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
                        return@setItems
                    }
                    1 -> {
                        val repo = companionService?.navBarRepo
                            ?: br.com.songplus.companion.data.NavBarRepository(this)
                        br.com.songplus.companion.ui.NavBarConfigDialog.show(this, prefs, repo) {
                            companionService?.syncCustomNavBar(applySystemHide = true)
                            br.com.songplus.companion.overlay.SystemNavBarController
                                .applyActivityBottomBarInsets(this, binding.root, prefs)
                        }
                        return@setItems
                    }
                    2 -> prefs.floatingQuickButtonEnabled = !prefs.floatingQuickButtonEnabled
                    3 -> prefs.floatingTelemetryEnabled = !prefs.floatingTelemetryEnabled
                    4 -> prefs.splitResizeHandleEnabled = !prefs.splitResizeHandleEnabled
                }
                companionService?.syncOverlays()
                toast("Overlays atualizados (requer permissão 'Sobrepor a outros apps').")
            }
            .setNegativeButton("Fechar", null)
            .show()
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

        val layoutManager = GridLayoutManager(this, 2).apply {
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
                widgetRepo.save(adapter.items, currentContext)
            }
        })
        itemTouchHelper.attachToRecyclerView(binding.rvWidgets)
    }

    private fun rebuildDock() {
        val dock = binding.dockContainer
        dock.removeAllViews()
        val items = dockRepo.loadAll()
        items.forEachIndexed { idx, item ->
            val btn = TextView(this).apply {
                text = item.label
                gravity = Gravity.CENTER
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                val isAccent = item.actionType == DockActionType.OPEN_SPLIT_PRESETS
                setBackgroundResource(if (isAccent) R.drawable.bg_seg_active else R.drawable.bg_luxury_card)
                setTextColor(if (isAccent) Color.parseColor("#0B0F17") else Color.parseColor("#F8FAFC"))
                setOnClickListener { handleDockClick(item) }
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                if (idx < items.lastIndex) marginEnd = 8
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
        val labels = items.map { "${it.label} (${it.actionType.name})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Editar Barra Inferior (Dock)")
            .setItems(labels) { _, which ->
                val target = items[which]
                val input = EditText(this).apply { setText(target.label) }
                AlertDialog.Builder(this)
                    .setTitle("Renomear Atalho")
                    .setView(input)
                    .setPositiveButton("Salvar") { _, _ ->
                        val next = input.text.toString().trim()
                        if (next.isNotBlank()) {
                            target.label = next
                            dockRepo.saveAll(items)
                            rebuildDock()
                        }
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
            .setNeutralButton("Restaurar Padrão") { _, _ ->
                dockRepo.resetToDefault()
                rebuildDock()
                toast("Dock restaurado!")
            }
            .setNegativeButton("Fechar", null)
            .show()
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
                        launchSplitPreset(splitPresetRepo.loadAll().firstOrNull())
                    }
                    is VoiceCommandResult.BassToggle -> {
                        prefs.eqEnabled = result.enabled
                        companionService?.audioManager?.setEnabled(result.enabled)
                        renderHeroSnapshot(activeStateStore().current)
                        toast(result.spokenConfirmation)
                    }
                    is VoiceCommandResult.SentryToggle -> {
                        prefs.sentryEnabled = result.enabled
                        activeStateStore().update { it.copy(sentryArmed = result.enabled) }
                        renderHeroSnapshot(activeStateStore().current)
                        toast(result.spokenConfirmation)
                    }
                    is VoiceCommandResult.Unknown -> toast("Comando não reconhecido: '${result.rawText}'")
                }
            },
            onError = { msg -> toast(msg) }
        )
    }

    private fun showAddWidgetDialog() {
        val types = WidgetType.values()
        val labels = types.map { "${it.defaultTitle} — ${it.description}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Adicionar Widget em '${currentContext.labelPt}'")
            .setItems(labels) { _, which ->
                val chosen = types[which]
                adapter.items.add(WidgetInstance(type = chosen))
                adapter.notifyItemInserted(adapter.items.lastIndex)
                widgetRepo.save(adapter.items, currentContext)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showRenameDialog(widget: WidgetInstance, position: Int) {
        val input = EditText(this).apply {
            setText(widget.title)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Renomear Widget")
            .setView(input)
            .setPositiveButton("Salvar") { _, _ ->
                val newTitle = input.text.toString().trim()
                if (newTitle.isNotBlank()) {
                    widget.title = newTitle
                    adapter.notifyItemChanged(position)
                    widgetRepo.save(adapter.items, currentContext)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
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
        val labels = apps.map { it.loadLabel(pm).toString() }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Aplicativos")
            .setItems(labels) { _, which ->
                launchPackage(apps[which].activityInfo.packageName)
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun toast(message: String) {
        br.com.songplus.companion.ui.AppToast.show(this, message)
    }
}
