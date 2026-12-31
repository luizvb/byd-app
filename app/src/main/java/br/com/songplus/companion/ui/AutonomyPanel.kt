package br.com.songplus.companion.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import br.com.songplus.companion.R
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.AutonomyHistoryRepository
import br.com.songplus.companion.data.AutonomySample
import br.com.songplus.companion.data.ChargeSession
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.TripRecord
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.databinding.ActivityAutonomyBinding
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.CompanionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * (legacy doc) Dedicated modern Autonomy & Fuel Economy Studio page for BYD Song Plus DM-i 2024 (DiLink 3.0).
 * Launched when tapping the Consumo widget, Autonomy hero, or Autonomia button in the cockpit.
 */
/**
 * Autonomy & Fuel Economy Studio rendered as an embeddable panel (Oceano + Obsidian palettes).
 * It lives inside [RouteMapActivity] as the "Autonomia" view of the unified Mapa & Autonomia screen.
 * The host owns the CompanionService binding and forwards it with [attachService].
 */
class AutonomyPanel(
    private val host: AppCompatActivity,
    private val binding: ActivityAutonomyBinding,
    private val embedded: Boolean = true,
    private val onOpenMap: (() -> Unit)? = null
) {

    private enum class TimeRange(val label: String, val durationMs: Long?) {
        H24("24h", 24L * 3600_000L),
        D7("7d", 7L * 24L * 3600_000L),
        D30("30d", 30L * 24L * 3600_000L),
        ALL("Tudo", null)
    }

    private val ptBr = Locale("pt", "BR")
    private val dtFmt = SimpleDateFormat("dd/MM HH:mm", ptBr)
    private val intFmt = NumberFormat.getIntegerInstance(ptBr)

    private val fallbackStore = VehicleStateStore()

    private var companionService: CompanionService? = null
    private var stateObserverJob: Job? = null
    private var chartLoadJob: Job? = null
    private var activityLoadJob: Job? = null
    private var lastActivitySignature: String? = null
    private var lastChartSignature: String? = null

    private enum class AutoTextRole { SURFACE, VARIANT, OUTLINE, CYAN, PRIMARY, SECONDARY }

    private var activeMetric: AutonomyChartMetric = AutonomyChartMetric.ECONOMY
    private var activeRange: TimeRange = TimeRange.D7
    private var showingProjectionTab: Boolean = false

    private val cachedKpiContainers = mutableListOf<LinearLayout>()
    private val cachedSegTracks = mutableListOf<LinearLayout>()
    private val cachedTextRoles = mutableListOf<Pair<TextView, AutoTextRole>>()

    private fun palette(): HmiPalette = ObsidianTokens.palette(prefs.activeCockpitTheme)

    private val prefs: AppPrefs = AppPrefs(host)
    private val tripRepo: TripAndBatteryRepository = TripAndBatteryRepository(host, prefs)
    private val autonomyRepo: AutonomyHistoryRepository = AutonomyHistoryRepository(host)

    init {
        if (embedded) {
            binding.btnBackAutonomy.visibility = View.GONE
            binding.btnAutonomyOpenMap.visibility = View.GONE
            // Sits inside the shared shell (top bar + switch + dock): slightly tighter hero row and a guaranteed
            // chart row height; the host wraps the panel in a scroll view for small displays.
            binding.autonomyRoot.setPadding(HmiUiUtils.dp(host, 8), 0, HmiUiUtils.dp(host, 8), HmiUiUtils.dp(host, 12))
            (binding.cardAutoStudioHero.parent as? View)?.let { row ->
                row.layoutParams = row.layoutParams.apply {
                    height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                }
                row.minimumHeight = HmiUiUtils.dp(host, 274)
            }
            (binding.cardAutoStudioChart.parent as? View)?.let { row ->
                row.layoutParams = row.layoutParams.apply { height = HmiUiUtils.dp(host, 310) }
                row.minimumHeight = HmiUiUtils.dp(host, 310)
            }
        }
        captureStudioRoles()
        setupHeaderActions()
        setupDmiControls()
        setupChartControls()
        setupSidePanelControls()
        applyCockpitTheme()
        val initial = buildInitialSnapshot()
        fallbackStore.update { initial }
        renderAll(initial)
    }

    /** Called by the host once the foreground service is bound (or null when it disconnects). */
    fun attachService(svc: CompanionService?) {
        companionService = svc
        if (svc == null) {
            stateObserverJob?.cancel()
            return
        }
        observeState(svc.stateStore)
        svc.requestTelemetryRefreshIfStale(maxAgeMs = 3_000L)
        renderAll(svc.stateStore.current)
    }

    /** Re-applies theme + refreshes data; call when the panel becomes visible / host resumes. */
    fun refresh() {
        lastActivitySignature = null
        lastChartSignature = null
        applyCockpitTheme()
        companionService?.requestTelemetryRefreshIfStale(maxAgeMs = 3_000L)
        renderAll(activeStateStore().current)
    }

    fun release() {
        stateObserverJob?.cancel()
        chartLoadJob?.cancel()
        activityLoadJob?.cancel()
        stateObserverJob = null
        chartLoadJob = null
        activityLoadJob = null
    }

    private fun activeStateStore(): VehicleStateStore = companionService?.stateStore ?: fallbackStore

    private fun buildInitialSnapshot(): VehicleSnapshot {
        val last = autonomyRepo.loadSamples(limit = 1).lastOrNull()
        val base = VehicleSnapshot(
            driveMode = prefs.driveMode,
            highRegen = prefs.highRegenEnabled,
            evHevMode = prefs.evHevMode,
            socTargetPercent = prefs.socTargetPercent,
            sentryArmed = prefs.sentryEnabled,
            dashcamRecording = prefs.dashcamEnabled,
            hasRealData = false
        )
        return if (last != null) {
            base.copy(
                socPercent = last.socPercent,
                socExactPercent = last.socExactPercent,
                evRangeKm = last.evRangeKm,
                fuelRangeKm = last.fuelRangeKm,
                fuelPercent = last.fuelPercent,
                totalRangeKm = last.totalRangeKm,
                battery12vVolts = last.battery12vVolts,
                powerKw = last.powerKw,
                instantFuelLPer100Km = if (last.instantKmPerL > 0.1f) 100f / last.instantKmPerL else base.instantFuelLPer100Km,
                avgFuel50KmLPer100Km = if (last.avg50KmPerL > 0.1f) 100f / last.avg50KmPerL else base.avgFuel50KmLPer100Km,
                consumptionKwhPer100 = if (last.consumptionKwhPer100 > 0.1f) last.consumptionKwhPer100 else base.consumptionKwhPer100,
                outsideTempC = last.outsideTempC,
                gear = last.gear,
                isCharging = last.isCharging,
                chargingPowerKw = last.chargingPowerKw,
                evHevMode = last.evHevMode,
                driveMode = last.driveMode,
                hasRealData = true,
                lastTelemetrySyncMs = last.timestampMs
            )
        } else {
            base
        }
    }

    private fun observeState(store: VehicleStateStore) {
        stateObserverJob?.cancel()
        stateObserverJob = host.lifecycleScope.launch {
            store.state.collectLatest { snap ->
                renderAll(snap)
            }
        }
    }

    private fun setupHeaderActions() {
        binding.btnBackAutonomy.setOnClickListener { host.finish() }

        binding.btnAutonomyUnitToggle.setOnClickListener {
            prefs.showKmPerLiter = !prefs.showKmPerLiter
            renderAll(activeStateStore().current)
            AppToast.show(host, if (prefs.showKmPerLiter) "Unidade alterada para km/L" else "Unidade alterada para L/100km")
        }

        binding.btnAutonomyOpenMap.setOnClickListener {
            host.startActivity(Intent(host, RouteMapActivity::class.java))
        }

        binding.btnAutonomyOpenHistory.setOnClickListener {
            openFullHistory()
        }

        binding.btnAutonomyRefresh.setOnClickListener {
            val svc = companionService
            if (svc == null) {
                AppToast.show(host, "Serviço inicializando...")
                return@setOnClickListener
            }
            binding.btnAutonomyRefresh.text = "↻ ..."
            host.lifecycleScope.launch {
                val r = svc.refreshLiveTelemetryNow(priority = true)
                binding.btnAutonomyRefresh.text = "↻ Sync"
                renderAll(svc.stateStore.current)
                AppToast.show(
                    host,
                    "Atualizado: EV ${r.evRangeKm ?: "--"} km · Comb ${r.fuelRangeKm ?: "--"} km · SoC ${r.socPercent ?: "--"}%"
                )
            }
        }

        binding.btnAutonomyCalibrate.setOnClickListener { showCalibrateDialog() }
    }

    private fun setupDmiControls() {
        binding.btnAutoEv.setOnClickListener { runVehicleAction(VehicleAction.EV_MODE) }
        binding.btnAutoHev.setOnClickListener { runVehicleAction(VehicleAction.HEV_MODE) }

        binding.btnAutoEco.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_ECO) }
        binding.btnAutoNormal.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_NORMAL) }
        binding.btnAutoSport.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_SPORT) }
        binding.btnAutoSnow.setOnClickListener { runVehicleAction(VehicleAction.DRIVE_MODE_SNOW) }

        binding.btnAutoSocOff.setOnClickListener { runVehicleAction(VehicleAction.SOC_TARGET_OFF) }
        binding.btnAutoSoc30.setOnClickListener { runVehicleAction(VehicleAction.SOC_TARGET_30) }
        binding.btnAutoSoc50.setOnClickListener { runVehicleAction(VehicleAction.SOC_TARGET_50) }
        binding.btnAutoSoc70.setOnClickListener { runVehicleAction(VehicleAction.SOC_TARGET_70) }

        binding.btnAutoRegenStd.setOnClickListener { runVehicleAction(VehicleAction.REGEN_STANDARD) }
        binding.btnAutoRegenHigh.setOnClickListener { runVehicleAction(VehicleAction.REGEN_HIGH) }

        binding.btnResetActiveTrip.setOnClickListener {
            ObsidianDialogs.showConfirm(
                context = host,
                title = "Zerar viagem atual?",
                message = "Isso reinicia os contadores de distância, combustível e energia da viagem em andamento.",
                positiveText = "Zerar",
                negativeText = "Cancelar",
                destructive = true,
                onPositive = {
                    companionService?.tripTracker?.resetActiveTrip() ?: activeStateStore().update {
                        it.copy(
                            tripActive = false,
                            tripDistanceKm = 0f,
                            tripFuelLiters = 0f,
                            tripElectricKwh = 0f,
                            tripStartedAtMs = System.currentTimeMillis()
                        )
                    }
                    renderAll(activeStateStore().current)
                    AppToast.show(host, "Viagem atual zerada!")
                }
            )
        }
    }

    private fun setupChartControls() {
        val metricBindings = listOf(
            binding.chipMetricEconomy to AutonomyChartMetric.ECONOMY,
            binding.chipMetricTotal to AutonomyChartMetric.TOTAL_RANGE,
            binding.chipMetricEv to AutonomyChartMetric.EV_RANGE,
            binding.chipMetricSoc to AutonomyChartMetric.SOC,
            binding.chipMetricElec to AutonomyChartMetric.ELEC_RATE,
            binding.chipMetric12v to AutonomyChartMetric.BATTERY_12V
        )
        metricBindings.forEach { (view, metric) ->
            view.setOnClickListener {
                activeMetric = metric
                renderChart(activeStateStore().current)
            }
        }

        val rangeBindings = listOf(
            binding.chipRange24h to TimeRange.H24,
            binding.chipRange7d to TimeRange.D7,
            binding.chipRange30d to TimeRange.D30,
            binding.chipRangeAll to TimeRange.ALL
        )
        rangeBindings.forEach { (view, range) ->
            view.setOnClickListener {
                activeRange = range
                renderChart(activeStateStore().current)
            }
        }

        binding.autonomyTrendChart.onPointSelected = { pt, _ ->
            if (pt != null) {
                val unit = activeMetric.unitLabel(prefs.showKmPerLiter)
                val dec = activeMetric.decimals
                val valStr = "${"%.${dec}f".format(ptBr, pt.value)} $unit"
                val extra = pt.subLabel.ifBlank { pt.label }
                binding.tvStatSelected.text = if (extra.isNotBlank()) "$valStr · $extra" else valStr
            }
        }
    }

    private fun setupSidePanelControls() {
        binding.tabSideActivity.setOnClickListener {
            showingProjectionTab = false
            updateSideTabs()
        }
        binding.tabSideProjection.setOnClickListener {
            showingProjectionTab = true
            updateSideTabs()
        }
        binding.btnSideViewAll.setOnClickListener { openFullHistory() }
        binding.btnLogFuelTrip.setOnClickListener { showLogFuelTripDialog() }
        binding.btnLogAcCharge.setOnClickListener { showLogChargeDialog() }
        binding.btnQuickExportCsv.setOnClickListener {
            TripDialogs.exportConsumptionFile(host, tripRepo, ConsumptionExportFormat.CSV).fold(
                onSuccess = { AppToast.show(host, "CSV exportado: ${it.displayLocation}") },
                onFailure = { AppToast.show(host, "Erro ao exportar CSV: ${it.message}") }
            )
        }
        updateSideTabs()
    }

    private fun captureStudioRoles() {
        cachedKpiContainers.clear()
        cachedSegTracks.clear()
        cachedTextRoles.clear()

        val mainCardIds = setOf(
            R.id.cardAutoStudioHero,
            R.id.cardAutoStudioControls,
            R.id.cardAutoStudioChart,
            R.id.cardAutoStudioSide
        )
        val headerPillIds = setOf(
            R.id.btnBackAutonomy,
            R.id.btnAutonomyUnitToggle,
            R.id.btnAutonomyOpenMap,
            R.id.btnAutonomyOpenHistory,
            R.id.btnAutonomyRefresh,
            R.id.btnAutonomyCalibrate,
            R.id.btnLogFuelTrip,
            R.id.btnLogAcCharge,
            R.id.btnQuickExportCsv
        )
        val dynamicIds = headerPillIds + setOf(
            R.id.tvAutonomyLivePill, R.id.tvHeroModeTag, R.id.tvHeroPowerKw,
            R.id.tvKpiEfficiencyBadge, R.id.tvKpiBydDelta, R.id.tvKpiSavingsBadge,
            R.id.btnResetActiveTrip, R.id.tvProjSoh12v,
            R.id.btnAutoEv, R.id.btnAutoHev,
            R.id.btnAutoEco, R.id.btnAutoNormal, R.id.btnAutoSport, R.id.btnAutoSnow,
            R.id.btnAutoSocOff, R.id.btnAutoSoc30, R.id.btnAutoSoc50, R.id.btnAutoSoc70,
            R.id.btnAutoRegenStd, R.id.btnAutoRegenHigh,
            R.id.chipRange24h, R.id.chipRange7d, R.id.chipRange30d, R.id.chipRangeAll,
            R.id.chipMetricEconomy, R.id.chipMetricTotal, R.id.chipMetricEv,
            R.id.chipMetricSoc, R.id.chipMetricElec, R.id.chipMetric12v,
            R.id.tabSideActivity, R.id.tabSideProjection
        )
        val segTrackPadMax = HmiUiUtils.dp(host, 5)

        fun traverse(v: View) {
            when {
                v is TextView -> {
                    if (v.id !in dynamicIds) {
                        val role = when (v.currentTextColor) {
                            ObsidianTokens.ON_SURFACE -> AutoTextRole.SURFACE
                            ObsidianTokens.ON_SURFACE_VARIANT -> AutoTextRole.VARIANT
                            ObsidianTokens.EV_CYAN -> AutoTextRole.CYAN
                            ObsidianTokens.PRIMARY -> AutoTextRole.PRIMARY
                            ObsidianTokens.SECONDARY -> AutoTextRole.SECONDARY
                            else -> AutoTextRole.OUTLINE
                        }
                        cachedTextRoles.add(v to role)
                    }
                }
                v is LinearLayout -> {
                    if (v.id != R.id.autonomyRoot && v.id !in mainCardIds && v.background != null) {
                        if (v.paddingLeft in 1..segTrackPadMax) {
                            cachedSegTracks.add(v)
                        } else if (v.paddingLeft > segTrackPadMax) {
                            cachedKpiContainers.add(v)
                        }
                    }
                    for (i in 0 until v.childCount) {
                        traverse(v.getChildAt(i))
                    }
                }
                v is ViewGroup -> {
                    for (i in 0 until v.childCount) {
                        traverse(v.getChildAt(i))
                    }
                }
            }
        }
        traverse(binding.autonomyRoot)
    }

    private fun applyCockpitTheme() {
        val p = palette()
        val isOcean = p.isOcean

        if (embedded) {
            binding.autonomyRoot.setBackgroundColor(Color.TRANSPARENT)
        } else if (isOcean) {
            binding.autonomyRoot.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#081B33"), ObsidianTokens.OCEAN_DEEP, Color.parseColor("#040E1C"))
            )
        } else {
            binding.autonomyRoot.setBackgroundColor(ObsidianTokens.SURFACE)
        }

        listOf(
            binding.cardAutoStudioHero,
            binding.cardAutoStudioControls,
            binding.cardAutoStudioChart,
            binding.cardAutoStudioSide
        ).forEach { it.setBackgroundResource(p.cardDrawableRes) }

        val kpiRes = if (isOcean) R.drawable.bg_ocean_input else R.drawable.bg_seg_container
        cachedKpiContainers.forEach { it.setBackgroundResource(kpiRes) }
        cachedSegTracks.forEach { it.setBackgroundResource(p.segContainerDrawableRes) }

        val headerBtnRes = if (isOcean) R.drawable.bg_ocean_pill_ghost else R.drawable.bg_seg_container
        listOf(
            binding.btnBackAutonomy to p.onSurface,
            binding.btnAutonomyUnitToggle to p.onSurface,
            binding.btnAutonomyOpenMap to p.cyan,
            binding.btnAutonomyOpenHistory to p.onSurface,
            binding.btnAutonomyRefresh to p.mint,
            binding.btnAutonomyCalibrate to p.secondary,
            binding.btnLogAcCharge to p.mint,
            binding.btnQuickExportCsv to p.onSurface
        ).forEach { (btn, fg) ->
            btn.setBackgroundResource(headerBtnRes)
            btn.setTextColor(fg)
        }

        binding.btnLogFuelTrip.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_pill_cyan else R.drawable.bg_seg_cool_active
        )
        binding.btnLogFuelTrip.setTextColor(p.onCyan)

        binding.btnResetActiveTrip.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_pill_ghost else R.drawable.bg_autonomy_chip_inactive
        )
        binding.btnResetActiveTrip.setTextColor(p.onSurfaceVariant)

        val badgeRes = if (isOcean) R.drawable.bg_ocean_pill_ghost else R.drawable.bg_badge_glass
        binding.tvAutonomyLivePill.setBackgroundResource(badgeRes)
        binding.tvHeroPowerKw.setBackgroundResource(badgeRes)
        binding.tvKpiEfficiencyBadge.setBackgroundResource(badgeRes)
        binding.tvHeroModeTag.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_badge_cyan else R.drawable.bg_autonomy_chip_active
        )
        binding.tvHeroModeTag.setTextColor(p.cyan)

        cachedTextRoles.forEach { (tv, role) ->
            val color = when (role) {
                AutoTextRole.SURFACE -> p.onSurface
                AutoTextRole.VARIANT -> p.onSurfaceVariant
                AutoTextRole.OUTLINE -> p.outline
                AutoTextRole.CYAN -> p.cyan
                AutoTextRole.PRIMARY -> p.mint
                AutoTextRole.SECONDARY -> p.secondary
            }
            tv.setTextColor(color)
        }

        binding.autonomyTrendChart.applyPalette(p)
        updateSideTabs()
    }

    private fun updateSideTabs() {
        val p = palette()
        binding.panelSideActivity.visibility = if (showingProjectionTab) View.GONE else View.VISIBLE
        binding.panelSideProjection.visibility = if (showingProjectionTab) View.VISIBLE else View.GONE

        val activeRes = p.segActiveDrawableRes
        binding.tabSideActivity.setBackgroundResource(if (!showingProjectionTab) activeRes else 0)
        binding.tabSideActivity.setTextColor(if (!showingProjectionTab) p.onPrimary else p.onSurfaceVariant)

        binding.tabSideProjection.setBackgroundResource(if (showingProjectionTab) activeRes else 0)
        binding.tabSideProjection.setTextColor(if (showingProjectionTab) p.onPrimary else p.onSurfaceVariant)
    }

    private fun runVehicleAction(action: VehicleAction) {
        val svc = companionService
        if (svc == null) {
            AppToast.show(host, "Serviço inicializando...")
            return
        }
        host.lifecycleScope.launch {
            val report = svc.vehicleController.executeAction(action)
            renderAll(svc.stateStore.current)
            AppToast.show(host, report.summary)
        }
    }

    private fun openFullHistory() {
        TripDialogs.showConsumptionHistoryDialog(
            activity = host,
            prefs = prefs,
            tripRepo = tripRepo,
            onDataChanged = { renderAll(activeStateStore().current) }
        )
    }

    private fun renderAll(s: VehicleSnapshot) {
        val p = palette()
        val showKmL = prefs.showKmPerLiter
        val totals = tripRepo.getTotals()

        // --- Header ---
        binding.tvAutonomySubtitle.text =
            "Song Plus DM-i 2024 · Blade ${"%.1f".format(ptBr, prefs.batteryNominalKwh)} kWh · Tanque ${"%.0f".format(ptBr, prefs.fuelTankCapacityLiters)} L"
        binding.btnAutonomyUnitToggle.text = if (showKmL) "km/L ⇄" else "L/100 ⇄"
        binding.tvAutonomyLivePill.text = when {
            s.isCharging -> "⚡ Carregando"
            s.telemetryLive -> "● Ao vivo · BYD"
            else -> "● Última leitura"
        }
        binding.tvAutonomyLivePill.setTextColor(
            when {
                s.isCharging -> p.mint
                s.telemetryLive -> p.cyan
                else -> p.onSurfaceVariant
            }
        )

        // --- Hero Dual-Arc Gauge ---
        val remKwh = s.remainingBatteryKwh(prefs.batteryNominalKwh)
        val remLiters = s.remainingFuelLiters(prefs.fuelTankCapacityLiters)
        binding.autonomyDualGauge.setLevels(
            evPercent = s.socExactPercent,
            fuelPercent = s.fuelPercent.toFloat(),
            charging = s.isCharging,
            animate = false
        )
        binding.tvHeroTotalRange.text = s.totalRangeKm.toString()
        binding.tvHeroModeTag.text = "${s.evHevMode.uppercase(ptBr)} · ${s.driveMode.uppercase(ptBr)}"
        binding.tvHeroPowerKw.text = when {
            s.isCharging -> "Carga +${"%.1f".format(ptBr, s.chargingPowerKw)} kW"
            s.powerKw < -0.2f -> "Regen ${"%.1f".format(ptBr, s.powerKw)} kW"
            s.powerKw > 0.2f -> "+${"%.1f".format(ptBr, s.powerKw)} kW · ${s.gear}"
            else -> "0,0 kW · ${s.gear}"
        }
        binding.tvHeroPowerKw.setTextColor(
            when {
                s.isCharging || s.powerKw < -0.2f -> p.mint
                s.powerKw > 35f -> p.warning
                else -> p.onSurface
            }
        )
        binding.tvHeroGearTemp.text =
            "${"%.1f".format(ptBr, s.battery12vVolts)} V · ${s.outsideTempC}°C"
        binding.tvGaugeEvKm.text = "${s.evRangeKm} km EV"
        binding.tvGaugeEvSub.text = "${s.socPercent}% · ${"%.1f".format(ptBr, remKwh)} kWh"
        binding.tvGaugeFuelKm.text = "${s.fuelRangeKm} km Comb."
        binding.tvGaugeFuelSub.text = "${s.fuelPercent}% · ${"%.1f".format(ptBr, remLiters)} L"

        // --- KPI 1: Consumo Agora ---
        val nowKmL = s.instantKmPerL
        binding.tvKpiNowValue.text = formatEconomy(nowKmL, s.instantFuelLPer100Km, showKmL)
        val costKm = s.estimatedCostPerKmBrl(prefs.gasPriceBrl, prefs.acTariffBrl)
        binding.tvKpiNowSub.text =
            "${"%.1f".format(ptBr, s.consumptionKwhPer100)} kWh/100km · R$ ${"%.2f".format(ptBr, costKm)}/km"
        val (effLabel, effColor) = when {
            nowKmL <= 0.1f -> "100% EV" to p.cyan
            s.evHevMode.equals("EV", ignoreCase = true) -> "EV ativo" to p.cyan
            nowKmL >= 20f -> "Excelente" to p.mint
            nowKmL >= 15.5f -> "Eficiente" to p.cyan
            nowKmL >= 12f -> "Moderado" to p.warning
            else -> "Elevado" to p.error
        }
        binding.tvKpiEfficiencyBadge.text = effLabel
        binding.tvKpiEfficiencyBadge.setTextColor(effColor)

        // --- KPI 2: Média BYD 50 km ---
        val bydKmL = s.avg50KmPerL
        val estFullTankKm = (prefs.fuelTankCapacityLiters * bydKmL).toInt()
        binding.tvKpiByd50Value.text = formatEconomy(bydKmL, s.avgFuel50KmLPer100Km, showKmL)
        binding.tvKpiByd50Sub.text = "Tanque cheio (${"%.0f".format(ptBr, prefs.fuelTankCapacityLiters)} L): ~${intFmt.format(estFullTankKm)} km"
        val deltaVsGas = bydKmL - prefs.gasBaselineKmPerL
        val deltaSign = if (deltaVsGas >= 0f) "+" else ""
        binding.tvKpiBydDelta.text = "${deltaSign}${"%.1f".format(ptBr, deltaVsGas)} vs gas."
        binding.tvKpiBydDelta.setTextColor(if (deltaVsGas >= 0f) p.mint else p.warning)

        // --- KPI 3: Sua Média Real ---
        val userAvgKmL = totals.overallKmPerL
        val displayUserKmL = userAvgKmL ?: bydKmL
        binding.tvKpiUserAvgValue.text = formatEconomy(
            displayUserKmL,
            if (displayUserKmL > 0.1f) 100f / displayUserKmL else s.avgFuel50KmLPer100Km,
            showKmL
        )
        binding.tvKpiUserAvgSub.text = if (totals.tripCount > 0) {
            "${totals.tripCount} viagens · ${"%.0f".format(ptBr, totals.totalDistanceKm)} km · ${totals.chargeCount} rec."
        } else {
            "Sem viagens salvas · usando média BYD"
        }
        val savSign = if (totals.totalSavingsBrl >= 0f) "+" else ""
        binding.tvKpiSavingsBadge.text = "${savSign}R$ ${"%.2f".format(ptBr, totals.totalSavingsBrl)}"
        binding.tvKpiSavingsBadge.setTextColor(if (totals.totalSavingsBrl >= 0f) p.mint else p.warning)

        // --- KPI 4: Viagem Atual ---
        val tripKmL = s.tripKmPerL
        binding.tvKpiTripLabel.text = if (s.tripActive) "● VIAGEM EM ANDAMENTO" else "VIAGEM ATUAL · AUTO D→P"
        binding.tvKpiTripValue.text = when {
            tripKmL != null && showKmL -> "${"%.1f".format(ptBr, tripKmL)} km/L"
            tripKmL != null -> "${"%.1f".format(ptBr, 100f / tripKmL)} L/100"
            s.tripDistanceKm >= 0.2f && s.tripElectricKwh >= 0.05f -> "100% EV"
            else -> "-- ${if (showKmL) "km/L" else "L/100"}"
        }
        binding.tvKpiTripSub.text =
            "${"%.1f".format(ptBr, s.tripDistanceKm)} km · ${"%.1f".format(ptBr, s.tripElectricKwh)} kWh · ${"%.2f".format(ptBr, s.tripFuelLiters)} L"

        // --- DM-i Segmented Control Highlights ---
        val coolActiveRes = if (p.isOcean) R.drawable.bg_ocean_btn_cyan_sm else R.drawable.bg_seg_cool_active
        val mintActiveRes = p.segActiveDrawableRes
        val warmActiveRes = R.drawable.bg_seg_warm_active

        val isEv = s.evHevMode.equals("EV", ignoreCase = true)
        setSeg(binding.btnAutoEv, isEv, coolActiveRes, p.onCyan, p.onSurfaceVariant)
        setSeg(binding.btnAutoHev, !isEv, warmActiveRes, p.onSecondary, p.onSurfaceVariant)

        val dm = s.driveMode.lowercase(ptBr)
        setSeg(binding.btnAutoEco, dm.contains("eco"), mintActiveRes, p.onPrimary, p.onSurfaceVariant)
        setSeg(binding.btnAutoNormal, dm.contains("norm"), mintActiveRes, p.onPrimary, p.onSurfaceVariant)
        setSeg(binding.btnAutoSport, dm.contains("sport"), warmActiveRes, p.onSecondary, p.onSurfaceVariant)
        setSeg(binding.btnAutoSnow, dm.contains("neve") || dm.contains("snow"), coolActiveRes, p.onCyan, p.onSurfaceVariant)

        setSeg(binding.btnAutoSocOff, s.socTargetPercent == 0, mintActiveRes, p.onPrimary, p.onSurfaceVariant)
        setSeg(binding.btnAutoSoc30, s.socTargetPercent == 30, mintActiveRes, p.onPrimary, p.onSurfaceVariant)
        setSeg(binding.btnAutoSoc50, s.socTargetPercent == 50, mintActiveRes, p.onPrimary, p.onSurfaceVariant)
        setSeg(binding.btnAutoSoc70, s.socTargetPercent == 70, mintActiveRes, p.onPrimary, p.onSurfaceVariant)

        setSeg(binding.btnAutoRegenStd, !s.highRegen, mintActiveRes, p.onPrimary, p.onSurfaceVariant)
        setSeg(binding.btnAutoRegenHigh, s.highRegen, coolActiveRes, p.onCyan, p.onSurfaceVariant)

        // --- Chart, Activity Feed & Projection Panel ---
        renderChart(s)
        renderActivityList()
        renderProjectionPanel(s, totals.lastSohPercent)
    }

    private fun renderChart(s: VehicleSnapshot) {
        val p = palette()
        val showKmL = prefs.showKmPerLiter
        binding.chipMetricEconomy.text = AutonomyChartMetric.ECONOMY.chipLabel(showKmL)

        // Highlight metric chips
        listOf(
            binding.chipMetricEconomy to AutonomyChartMetric.ECONOMY,
            binding.chipMetricTotal to AutonomyChartMetric.TOTAL_RANGE,
            binding.chipMetricEv to AutonomyChartMetric.EV_RANGE,
            binding.chipMetricSoc to AutonomyChartMetric.SOC,
            binding.chipMetricElec to AutonomyChartMetric.ELEC_RATE,
            binding.chipMetric12v to AutonomyChartMetric.BATTERY_12V
        ).forEach { (view, metric) ->
            val active = metric == activeMetric
            if (p.isOcean) {
                view.setBackgroundResource(
                    if (active) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
                )
            } else {
                view.setBackgroundResource(
                    if (active) R.drawable.bg_autonomy_chip_active else R.drawable.bg_autonomy_chip_inactive
                )
            }
            view.setTextColor(if (active) p.onSurface else p.onSurfaceVariant)
        }

        // Highlight timeframe pills
        listOf(
            binding.chipRange24h to TimeRange.H24,
            binding.chipRange7d to TimeRange.D7,
            binding.chipRange30d to TimeRange.D30,
            binding.chipRangeAll to TimeRange.ALL
        ).forEach { (view, range) ->
            val active = range == activeRange
            view.setBackgroundResource(if (active) p.segActiveDrawableRes else 0)
            view.setTextColor(if (active) p.onPrimary else p.onSurfaceVariant)
        }

        val sinceMs = activeRange.durationMs?.let { System.currentTimeMillis() - it }
        val rangeLabel = activeRange.label
        val metric = activeMetric
        val oceanFlag = p.isOcean
        val hasRealData = s.hasRealData
        val evHevMode = s.evHevMode
        val driveMode = s.driveMode
        val fallbackHist = if (hasRealData) s.consumptionHistory else emptyList()

        chartLoadJob?.cancel()
        chartLoadJob = host.lifecycleScope.launch {
            val repoSamples = withContext(Dispatchers.IO) {
                autonomyRepo.loadSamples(limit = 500, sinceMs = sinceMs)
            }
            val chartSig = "$metric|$activeRange|$showKmL|$oceanFlag|${repoSamples.size}|${repoSamples.lastOrNull()?.timestampMs}|${fallbackHist.hashCode()}"
            if (chartSig == lastChartSignature) return@launch
            lastChartSignature = chartSig

            val (chartPoints, sourceLabel) = if (repoSamples.size >= 2) {
                val pts = repoSamples.mapNotNull { sample ->
                    val v = metricValueFromSample(sample, metric, showKmL) ?: return@mapNotNull null
                    AutonomyChartPoint(
                        timestampMs = sample.timestampMs,
                        value = v,
                        label = dtFmt.format(Date(sample.timestampMs)),
                        subLabel = "${dtFmt.format(Date(sample.timestampMs))} · ${sample.evHevMode}/${sample.driveMode}"
                    )
                }
                pts to "${pts.size} amostras registradas · $rangeLabel"
            } else if (metric == AutonomyChartMetric.ECONOMY && hasRealData && fallbackHist.size >= 2) {
                val pts = fallbackHist.mapIndexed { idx, kmL ->
                    val v = if (showKmL) kmL else if (kmL > 0.1f) (100f / kmL).coerceAtMost(40f) else 0f
                    AutonomyChartPoint(
                        timestampMs = null,
                        value = v,
                        label = "#${idx + 1}",
                        subLabel = "Leitura #${idx + 1} · $evHevMode/$driveMode"
                    )
                }
                pts to "Amostras recentes da sessão · arraste p/ inspecionar"
            } else {
                emptyList<AutonomyChartPoint>() to "Sem histórico suficiente para $rangeLabel ainda"
            }

            binding.tvChartSourceLabel.text = sourceLabel
            binding.autonomyTrendChart.setData(chartPoints, metric, showKmL)

            val unit = metric.unitLabel(showKmL)
            val dec = metric.decimals
            if (chartPoints.isNotEmpty()) {
                val vals = chartPoints.map { it.value }
                val minV = vals.minOrNull() ?: 0f
                val maxV = vals.maxOrNull() ?: 0f
                val avgV = vals.average().toFloat()
                val last = chartPoints.last()
                binding.tvStatMin.text = "${"%.${dec}f".format(ptBr, minV)} $unit"
                binding.tvStatAvg.text = "${"%.${dec}f".format(ptBr, avgV)} $unit"
                binding.tvStatMax.text = "${"%.${dec}f".format(ptBr, maxV)} $unit"
                binding.tvStatSelected.text = "${"%.${dec}f".format(ptBr, last.value)} $unit · ${last.subLabel}"
            } else {
                binding.tvStatMin.text = "--"
                binding.tvStatAvg.text = "--"
                binding.tvStatMax.text = "--"
                binding.tvStatSelected.text = "Aguardando amostras"
            }
        }
    }

    private fun metricValueFromSample(
        sample: AutonomySample,
        metric: AutonomyChartMetric,
        showKmL: Boolean
    ): Float? {
        return when (metric) {
            AutonomyChartMetric.ECONOMY -> {
                val kmL = when {
                    sample.avg50KmPerL > 0.1f -> sample.avg50KmPerL
                    sample.instantKmPerL > 0.1f -> sample.instantKmPerL
                    else -> return null
                }
                if (showKmL) kmL else (100f / kmL).coerceAtMost(40f)
            }
            AutonomyChartMetric.TOTAL_RANGE -> sample.totalRangeKm.toFloat()
            AutonomyChartMetric.EV_RANGE -> sample.evRangeKm.toFloat()
            AutonomyChartMetric.SOC -> sample.socExactPercent
            AutonomyChartMetric.ELEC_RATE -> sample.consumptionKwhPer100.takeIf { it > 0.1f }
            AutonomyChartMetric.BATTERY_12V -> sample.battery12vVolts.takeIf { it > 1f }
        }
    }

    private fun renderActivityList() {
        val p = palette()
        val showKmL = prefs.showKmPerLiter
        activityLoadJob?.cancel()
        activityLoadJob = host.lifecycleScope.launch {
            val (trips, charges, totals) = withContext(Dispatchers.IO) {
                Triple(tripRepo.loadTrips(), tripRepo.loadCharges(), tripRepo.getTotals())
            }
            // P0 fix: evaluate full signature (including charges and totals) BEFORE clearing views!
            val actSig = "${p.isOcean}|$showKmL|${trips.size}|${trips.firstOrNull()?.id}|${trips.firstOrNull()?.endedAtMs}|${charges.size}|${charges.firstOrNull()?.id}|${charges.firstOrNull()?.timestampMs}|${"%.2f".format(totals.totalDistanceKm)}"
            if (actSig == lastActivitySignature) return@launch
            lastActivitySignature = actSig

            val container = binding.listActivityContainer
            container.removeAllViews()

            val combined = mutableListOf<Pair<Long, Any>>()
            trips.forEach { combined.add(it.endedAtMs to it) }
            charges.forEach { combined.add(it.timestampMs to it) }
            combined.sortByDescending { it.first }

            if (combined.isEmpty()) {
                val emptyBox = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = miniCardBg(p)
                    setPadding(24, 34, 24, 34)
                    addView(TextView(host).apply {
                        text = "Sem registros ainda"
                        textSize = 13.5f
                        typeface = HmiFonts.SANS_BOLD
                        setTextColor(p.onSurface)
                        gravity = Gravity.CENTER
                    })
                    addView(TextView(host).apply {
                        text = "As viagens são gravadas automaticamente no ciclo D → P.\nOu use os botões acima para lançar um abastecimento ou recarga AC."
                        textSize = 11f
                        setTextColor(p.outline)
                        gravity = Gravity.CENTER
                        setPadding(0, 8, 0, 0)
                    })
                }
                container.addView(emptyBox)
                return@launch
            }

            combined.take(12).forEach { (_, item) ->
                val card = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    background = miniCardBg(p)
                    setPadding(16, 11, 16, 11)
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 7 }

                if (item is TripRecord) {
                    val top = LinearLayout(host).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val badge = if (item.isAutoGear) "AUTO D→P" else "VIAGEM"
                    top.addView(TextView(host).apply {
                        text = "${dtFmt.format(Date(item.endedAtMs))} · $badge"
                        textSize = 10f
                        typeface = HmiFonts.SANS_BOLD
                        fontFeatureSettings = "tnum"
                        setTextColor(if (item.isAutoGear) p.cyan else p.secondary)
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                    val kmL = item.effectiveAvgKmPerL
                    val consStr = when {
                        kmL != null && showKmL -> "${"%.1f".format(ptBr, kmL)} km/L"
                        kmL != null -> "${"%.1f".format(ptBr, 100f / kmL)} L/100"
                        item.electricKwh >= 0.05f -> "100% EV"
                        else -> "--"
                    }
                    top.addView(TextView(host).apply {
                        text = consStr
                        textSize = 12f
                        typeface = HmiFonts.SANS_BOLD
                        fontFeatureSettings = "tnum"
                        setTextColor(p.onSurface)
                    })
                    card.addView(top)

                    val sign = if (item.savingsVsGasBrl >= 0f) "+" else ""
                    val bottom = LinearLayout(host).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, 3, 0, 0)
                    }
                    bottom.addView(TextView(host).apply {
                        text = "${"%.1f".format(ptBr, item.distanceKm)} km · ${"%.2f".format(ptBr, item.fuelLiters)} L · ${"%.1f".format(ptBr, item.electricKwhNet)} kWh"
                        textSize = 10.5f
                        fontFeatureSettings = "tnum"
                        setTextColor(p.onSurfaceVariant)
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    bottom.addView(TextView(host).apply {
                        text = "${sign}R$ ${"%.2f".format(ptBr, item.savingsVsGasBrl)}"
                        textSize = 10.5f
                        typeface = HmiFonts.SANS_BOLD
                        fontFeatureSettings = "tnum"
                        setTextColor(if (item.savingsVsGasBrl >= 0f) p.mint else p.warning)
                    })
                    card.addView(bottom)

                    card.setOnClickListener {
                        TripDialogs.showTripSummaryDialog(
                            activity = host,
                            record = item,
                            prefs = prefs,
                            tripRepo = tripRepo,
                            titleOverride = "Detalhes da viagem",
                            onOpenHistory = null,
                            onDataChanged = { renderAll(activeStateStore().current) }
                        )
                    }
                } else if (item is ChargeSession) {
                    val top = LinearLayout(host).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val badge = if (item.autoDetected) "AUTO AC" else "RECARGA AC"
                    top.addView(TextView(host).apply {
                        text = "${dtFmt.format(Date(item.timestampMs))} · $badge"
                        textSize = 10f
                        typeface = HmiFonts.SANS_BOLD
                        fontFeatureSettings = "tnum"
                        setTextColor(p.mint)
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    top.addView(TextView(host).apply {
                        text = "+${"%.1f".format(ptBr, item.batteryKwh)} kWh"
                        textSize = 12f
                        typeface = HmiFonts.SANS_BOLD
                        fontFeatureSettings = "tnum"
                        setTextColor(p.onSurface)
                    })
                    card.addView(top)
                    val confTag = item.sohConfidence?.let { " · SOH $it" }.orEmpty()
                    card.addView(TextView(host).apply {
                        text = "SoC ${item.startSoc}% → ${item.endSoc}% · R$ ${"%.2f".format(ptBr, item.costBrl)}$confTag"
                        textSize = 10.5f
                        fontFeatureSettings = "tnum"
                        setTextColor(p.onSurfaceVariant)
                        setPadding(0, 3, 0, 0)
                    })
                    card.setOnLongClickListener {
                        ObsidianDialogs.showConfirm(
                            context = host,
                            title = "Excluir recarga AC?",
                            message = "Remover recarga de +${"%.1f".format(ptBr, item.batteryKwh)} kWh?",
                            positiveText = "Excluir",
                            negativeText = "Cancelar",
                            destructive = true,
                            onPositive = {
                                tripRepo.deleteCharge(item.id)
                                renderAll(activeStateStore().current)
                            }
                        )
                        true
                    }
                }

                container.addView(card, lp)
            }
        }
    }

    private fun renderProjectionPanel(s: VehicleSnapshot, lastSoh: Float?) {
        val kwhPer100 = s.consumptionKwhPer100.coerceAtLeast(8f)
        val evCostPerKm = (kwhPer100 / 100f) * (prefs.acTariffBrl / TripAndBatteryRepository.DEFAULT_OBC_EFFICIENCY_HIGH_AC)
        val hevCostPerKm = (s.avgFuel50KmLPer100Km.coerceAtLeast(1f) / 100f) * prefs.gasPriceBrl
        val gasCostPerKm = prefs.gasPriceBrl / prefs.gasBaselineKmPerL.coerceAtLeast(1f)
        val maxCost = maxOf(evCostPerKm, hevCostPerKm, gasCostPerKm, 0.01f)

        binding.tvCostEvPerKm.text = "R$ ${"%.2f".format(ptBr, evCostPerKm)}/km"
        binding.tvCostHevPerKm.text = "R$ ${"%.2f".format(ptBr, hevCostPerKm)}/km"
        binding.tvCostGasPerKm.text = "R$ ${"%.2f".format(ptBr, gasCostPerKm)}/km"
        binding.tvCostGasLabel.text = "Gasolina comum (${"%.1f".format(ptBr, prefs.gasBaselineKmPerL)} km/L)"

        val evW = ((evCostPerKm / maxCost) * 100f).coerceIn(4f, 100f)
        setWeight(binding.barCostEv, evW)
        setWeight(binding.barCostEvRest, (100f - evW).coerceAtLeast(0.1f))

        val hevW = ((hevCostPerKm / maxCost) * 100f).coerceIn(4f, 100f)
        setWeight(binding.barCostHev, hevW)
        setWeight(binding.barCostHevRest, (100f - hevW).coerceAtLeast(0.1f))

        val fullTankKm = (prefs.fuelTankCapacityLiters * s.avg50KmPerL).toInt()
        val usableKwh = s.usableBatteryKwh(prefs.batteryNominalKwh, tripRepo.lfpUsableRatio)
        val fullEvKm = ((usableKwh / kwhPer100) * 100f).toInt().coerceIn(30, 160)
        val combinedMax = fullTankKm + fullEvKm

        binding.tvProjFullTank.text = "~${intFmt.format(fullTankKm)} km"
        binding.tvProjFullEv.text = "~${intFmt.format(fullEvKm)} km"
        binding.tvProjCombinedMax.text = "~${intFmt.format(combinedMax)} km"

        val p = palette()
        val sohConf = tripRepo.getLastSohConfidence()?.let { " ($it)" }.orEmpty()
        val sohStr = lastSoh?.let { "${"%.1f".format(ptBr, it)}%$sohConf" } ?: "N/D"
        binding.tvProjSoh12v.text = "$sohStr · ${"%.1f".format(ptBr, s.battery12vVolts)} V"
        binding.tvProjSoh12v.setTextColor(
            when {
                s.battery12vVolts in 0.1f..12.0f -> p.warning
                lastSoh != null && lastSoh < 85f -> p.warning
                else -> p.mint
            }
        )

        val blendLabel = if (kotlin.math.abs(tripRepo.fuelEnergyKwhPerL - TripAndBatteryRepository.FUEL_ENERGY_E32_KWH_PER_L) < 0.05f) "E32" else "E30"
        binding.tvSmartTip.text = buildSmartEfficiencyTip(s)
        binding.tvTariffSummary.text =
            "Gas. $blendLabel R$ ${"%.2f".format(ptBr, prefs.gasPriceBrl)}/L · AC R$ ${"%.2f".format(ptBr, prefs.acTariffBrl)}/kWh · Base ${"%.1f".format(ptBr, prefs.gasBaselineKmPerL)} km/L"
    }

    private fun buildSmartEfficiencyTip(s: VehicleSnapshot): String {
        val lowTire = s.tpmsBar.minOrNull()
        return when {
            lowTire != null && lowTire in 0.5f..2.19f ->
                "Pneu abaixo do ideal (${"%.2f".format(ptBr, lowTire)} bar). Calibrar reduz o consumo em até 4%."
            s.isCharging ->
                "Recarga AC em andamento (${"%.1f".format(ptBr, s.chargingPowerKw)} kW). Cargas de ≥50% atualizam a estimativa de SOH."
            s.driveMode.equals("Sport", ignoreCase = true) ->
                "Modo Sport prioriza resposta imediata. Alternar para Eco pode aumentar o alcance urbano."
            !s.highRegen ->
                "Ative o Regen Elevado para recuperar mais energia em desacelerações e descidas."
            s.socPercent <= 20 && s.evHevMode.equals("EV", ignoreCase = true) ->
                "Bateria em ${s.socPercent}%. Mudar para HEV ou ajustar Meta SoC para 30% preserva reserva elétrica."
            s.socPercent >= 65 && s.evHevMode.equals("HEV", ignoreCase = true) && s.speedKmh < 75f ->
                "Bateria com boa carga (${s.socPercent}%). Modo EV entrega o menor custo por km no trânsito urbano."
            else ->
                "Configuração eficiente ativa (${s.evHevMode} · ${s.driveMode} · Regen ${if (s.highRegen) "Elevado" else "Padrão"}). Excelente equilíbrio!"
        }
    }

    private fun showLogFuelTripDialog() {
        val layout = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
        }
        val numInput = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val etKm = ObsidianDialogs.styledInput(host, "Ex: 320", inputType = numInput).apply {
            fontFeatureSettings = "tnum"
        }
        val etLiters = ObsidianDialogs.styledInput(host, "Ex: 16.5", inputType = numInput).apply {
            fontFeatureSettings = "tnum"
        }
        val etKwh = ObsidianDialogs.styledInput(host, "Ex: 12.0 (opcional)", inputType = numInput).apply {
            fontFeatureSettings = "tnum"
        }
        layout.addView(ObsidianDialogs.styledLabel(host, "Distância percorrida (km)"))
        layout.addView(etKm)
        layout.addView(ObsidianDialogs.styledLabel(host, "Litros abastecidos (L)"))
        layout.addView(etLiters)
        layout.addView(ObsidianDialogs.styledLabel(host, "Energia elétrica usada (kWh, opcional)"))
        layout.addView(etKwh)

        var dialog: android.app.Dialog? = null
        dialog = ObsidianDialogs.showCustom(
            context = host,
            title = "Registrar Abastecimento / Viagem",
            subtitle = "Lançamento manual para cálculo de economia real",
            content = layout,
            positiveText = "Salvar",
            negativeText = "Cancelar",
            dismissOnPositive = false,
            widthFraction = 0.54f,
            maxWidthDp = 560,
            onPositive = {
                val km = etKm.text.toString().replace(',', '.').toFloatOrNull() ?: 0f
                val liters = etLiters.text.toString().replace(',', '.').toFloatOrNull() ?: 0f
                val kwh = etKwh.text.toString().replace(',', '.').toFloatOrNull() ?: 0f
                if (km <= 0f) {
                    AppToast.show(host, "Informe a distância em km.")
                    return@showCustom
                }
                val s = activeStateStore().current
                val rec = tripRepo.logTrip(
                    distanceKm = km,
                    durationMin = (km * 1.1f).toInt().coerceAtLeast(1),
                    electricKwh = kwh,
                    fuelLiters = liters,
                    driveMode = s.driveMode,
                    evHevMode = s.evHevMode
                )
                val kmPerL = if (liters > 0.05f) km / liters else 0f
                activeStateStore().update { cur ->
                    val nextHistory = if (kmPerL > 0f) (cur.consumptionHistory + kmPerL).takeLast(16) else cur.consumptionHistory
                    cur.copy(consumptionHistory = nextHistory)
                }
                renderAll(activeStateStore().current)
                val msg = if (kmPerL > 0f) {
                    "Salvo: ${"%.1f".format(ptBr, kmPerL)} km/L · Economia R$ ${"%.2f".format(ptBr, rec.savingsVsGasBrl)}"
                } else {
                    "Viagem EV salva (${"%.0f".format(ptBr, km)} km) · Economia R$ ${"%.2f".format(ptBr, rec.savingsVsGasBrl)}"
                }
                AppToast.show(host, msg)
                dialog?.dismiss()
            }
        )
    }

    private fun showLogChargeDialog() {
        val currentSoc = activeStateStore().current.socPercent
        val layout = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
        }
        val numInput = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val etStart = ObsidianDialogs.styledInput(
            host,
            "Ex: 20",
            initialText = currentSoc.coerceIn(0, 100).toString(),
            inputType = InputType.TYPE_CLASS_NUMBER
        ).apply { fontFeatureSettings = "tnum" }
        val etEnd = ObsidianDialogs.styledInput(
            host,
            "Ex: 100",
            initialText = "100",
            inputType = InputType.TYPE_CLASS_NUMBER
        ).apply { fontFeatureSettings = "tnum" }
        val etKwh = ObsidianDialogs.styledInput(host, "Ex: 14.5", inputType = numInput).apply {
            fontFeatureSettings = "tnum"
        }

        val cbWallMeter = android.widget.CheckBox(host).apply {
            text = "Medidor da tomada AC (desconta ~10% perda OBC)"
            setTextColor(palette().onSurface)
            textSize = 12f
            isChecked = false
            setPadding(0, 10, 0, 6)
        }
        val cbPortable = android.widget.CheckBox(host).apply {
            text = "Carregador portátil ≤2,2 kW (~15% perda OBC)"
            setTextColor(palette().onSurfaceVariant)
            textSize = 11.5f
            isChecked = false
            visibility = View.GONE
        }
        cbWallMeter.setOnCheckedChangeListener { _, checked ->
            cbPortable.visibility = if (checked) View.VISIBLE else View.GONE
        }

        layout.addView(ObsidianDialogs.styledLabel(host, "SoC inicial (%)"))
        layout.addView(etStart)
        layout.addView(ObsidianDialogs.styledLabel(host, "SoC final (%)"))
        layout.addView(etEnd)
        layout.addView(ObsidianDialogs.styledLabel(host, "Energia adicionada (kWh)"))
        layout.addView(etKwh)
        layout.addView(cbWallMeter)
        layout.addView(cbPortable)

        var dialog: android.app.Dialog? = null
        dialog = ObsidianDialogs.showCustom(
            context = host,
            title = "Registrar Recarga AC",
            subtitle = "Tipo 2 (até 6,6 kW AC) · ΔSoC ≥ 60% até 100% = SOH confiança ALTA",
            content = layout,
            positiveText = "Salvar",
            negativeText = "Cancelar",
            dismissOnPositive = false,
            widthFraction = 0.54f,
            maxWidthDp = 560,
            onPositive = {
                val startSoc = etStart.text.toString().toIntOrNull() ?: 0
                val endSoc = etEnd.text.toString().toIntOrNull() ?: 0
                val kwh = etKwh.text.toString().replace(',', '.').toFloatOrNull() ?: 0f
                if (endSoc <= startSoc || kwh <= 0f) {
                    AppToast.show(host, "Informe SoC final maior que inicial e kWh > 0.")
                    return@showCustom
                }
                val source = if (cbWallMeter.isChecked) {
                    ChargeSession.SOURCE_WALL_METER
                } else {
                    ChargeSession.SOURCE_BMS_PACK
                }
                val eta = if (cbWallMeter.isChecked && cbPortable.isChecked) {
                    TripAndBatteryRepository.DEFAULT_OBC_EFFICIENCY_PORTABLE
                } else {
                    TripAndBatteryRepository.DEFAULT_OBC_EFFICIENCY_HIGH_AC
                }
                val session = tripRepo.logCharge(
                    type = "AC",
                    startSoc = startSoc,
                    endSoc = endSoc,
                    kwhAdded = kwh,
                    energySource = source,
                    obcEfficiency = eta
                )
                renderAll(activeStateStore().current)
                val sohMsg = session.estimatedSohPercent?.let {
                    val conf = session.sohConfidence?.let { c -> " [$c]" }.orEmpty()
                    " · SOH est. ${"%.1f".format(ptBr, it)}%$conf"
                }.orEmpty()
                AppToast.show(
                    host,
                    "Recarga AC salva (+${"%.1f".format(ptBr, session.batteryKwh)} kWh bat. · R$ ${"%.2f".format(ptBr, session.costBrl)})$sohMsg"
                )
                dialog?.dismiss()
            }
        )
    }

    private fun showCalibrateDialog() {
        val layout = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
        }
        val numInput = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val etGas = ObsidianDialogs.styledInput(host, "R$/L", "%.2f".format(ptBr, prefs.gasPriceBrl), numInput).apply {
            fontFeatureSettings = "tnum"
        }
        val etAc = ObsidianDialogs.styledInput(host, "R$/kWh", "%.2f".format(ptBr, prefs.acTariffBrl), numInput).apply {
            fontFeatureSettings = "tnum"
        }
        val etBase = ObsidianDialogs.styledInput(host, "km/L", "%.1f".format(ptBr, prefs.gasBaselineKmPerL), numInput).apply {
            fontFeatureSettings = "tnum"
        }
        val etTank = ObsidianDialogs.styledInput(host, "Song Plus = 60", "%.0f".format(ptBr, prefs.fuelTankCapacityLiters), numInput).apply {
            fontFeatureSettings = "tnum"
        }
        val etBat = ObsidianDialogs.styledInput(host, "Song Plus = 18,3", "%.1f".format(ptBr, prefs.batteryNominalKwh), numInput).apply {
            fontFeatureSettings = "tnum"
        }
        val etFuelEnergy = ObsidianDialogs.styledInput(
            host,
            "E30 = 8,08 · E32 = 7,95",
            "%.2f".format(ptBr, tripRepo.fuelEnergyKwhPerL),
            numInput
        ).apply { fontFeatureSettings = "tnum" }
        val etUsable = ObsidianDialogs.styledInput(
            host,
            "0,70 a 1,00 (padrão 0,88)",
            "%.2f".format(ptBr, tripRepo.lfpUsableRatio),
            numInput
        ).apply { fontFeatureSettings = "tnum" }

        layout.addView(ObsidianDialogs.styledLabel(host, "Preço gasolina (R$/L)"))
        layout.addView(etGas)
        layout.addView(ObsidianDialogs.styledLabel(host, "Tarifa energia AC (R$/kWh)"))
        layout.addView(etAc)
        layout.addView(ObsidianDialogs.styledLabel(host, "Referência gasolina comum (km/L)"))
        layout.addView(etBase)
        layout.addView(ObsidianDialogs.styledLabel(host, "Capacidade tanque (L) — Song Plus = 60"))
        layout.addView(etTank)
        layout.addView(ObsidianDialogs.styledLabel(host, "Bateria nominal (kWh) — Song Plus = 18,3"))
        layout.addView(etBat)
        layout.addView(ObsidianDialogs.styledLabel(host, "Energia gasolina BR (kWh/L) — E30=8,08 · E32=7,95"))
        layout.addView(etFuelEnergy)
        layout.addView(ObsidianDialogs.styledLabel(host, "Fração útil Blade LFP (padrão 0,88)"))
        layout.addView(etUsable)

        ObsidianDialogs.showCustom(
            context = host,
            title = "Calibrar Tanque, Bateria & Tarifas",
            subtitle = "Parâmetros de referência do Song Plus DM-i (Brasil)",
            content = layout,
            positiveText = "Salvar",
            negativeText = "Cancelar",
            widthFraction = 0.56f,
            maxWidthDp = 580,
            onPositive = {
                etGas.text.toString().replace(',', '.').toFloatOrNull()?.let { prefs.gasPriceBrl = it }
                etAc.text.toString().replace(',', '.').toFloatOrNull()?.let { prefs.acTariffBrl = it }
                etBase.text.toString().replace(',', '.').toFloatOrNull()?.let { prefs.gasBaselineKmPerL = it }
                etTank.text.toString().replace(',', '.').toFloatOrNull()?.let { prefs.fuelTankCapacityLiters = it }
                etBat.text.toString().replace(',', '.').toFloatOrNull()?.let { prefs.batteryNominalKwh = it }
                etFuelEnergy.text.toString().replace(',', '.').toFloatOrNull()?.let { tripRepo.fuelEnergyKwhPerL = it }
                etUsable.text.toString().replace(',', '.').toFloatOrNull()?.let { tripRepo.lfpUsableRatio = it }
                renderAll(activeStateStore().current)
                AppToast.show(host, "Parâmetros salvos!")
            }
        )
    }

    private fun formatEconomy(kmPerL: Float, lPer100: Float, showKmL: Boolean): String =
        if (showKmL) {
            if (kmPerL > 0.1f) "${"%.1f".format(ptBr, kmPerL)} km/L" else "-- km/L"
        } else {
            if (lPer100 > 0.1f) "${"%.1f".format(ptBr, lPer100)} L/100" else "-- L/100"
        }

    private fun setSeg(view: TextView, active: Boolean, activeBgRes: Int, activeTextColor: Int, inactiveTextColor: Int) {
        if (active) {
            view.setBackgroundResource(activeBgRes)
            view.setTextColor(activeTextColor)
        } else {
            view.background = null
            view.setTextColor(inactiveTextColor)
        }
    }

    private fun setWeight(view: View, weight: Float) {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
        if (abs(lp.weight - weight) > 0.01f) {
            lp.weight = weight
            view.layoutParams = lp
        }
    }

    private fun miniCardBg(p: HmiPalette): GradientDrawable = ObsidianTokens.surfaceDrawable(
        fillColor = p.surfaceLow,
        strokeColor = p.outlineVariant,
        radiusPx = HmiUiUtils.dpF(host, p.rowRadiusDp),
        strokeWidthPx = HmiUiUtils.dp(host, 1)
    )
}
