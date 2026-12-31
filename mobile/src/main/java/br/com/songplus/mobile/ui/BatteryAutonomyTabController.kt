package br.com.songplus.mobile.ui

import android.graphics.Color
import android.widget.LinearLayout
import android.widget.TextView
import br.com.songplus.mobile.R
import br.com.songplus.mobile.data.AutonomyMetric
import br.com.songplus.mobile.data.CarSyncBundle
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.data.RouteSessionItem
import br.com.songplus.mobile.data.TimeRangeFilter
import br.com.songplus.mobile.data.deltaFormat
import br.com.songplus.mobile.data.formatBrl
import br.com.songplus.mobile.databinding.TabMobileBatteryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BatteryAutonomyTabController(
    private val binding: TabMobileBatteryBinding,
    private val prefs: MobilePrefs,
    private val onExportAutonomyCsv: () -> Unit,
    private val onExportFullJson: () -> Unit,
    private val onExportSummaryTxt: () -> Unit,
    private val onOpenRouteDetail: (RouteSessionItem) -> Unit
) {
    private var currentBundle: CarSyncBundle? = null
    private var selectedMetric: AutonomyMetric = AutonomyMetric.SOC
    private var selectedRange: TimeRangeFilter = TimeRangeFilter.H24
    private var selectedListTab: Int = 0 // 0=Trips, 1=Charges, 2=Routes

    init {
        val metricMap = listOf(
            binding.pillMetricSoc to AutonomyMetric.SOC,
            binding.pillMetricTotal to AutonomyMetric.TOTAL_RANGE,
            binding.pillMetricEv to AutonomyMetric.EV_RANGE,
            binding.pillMetricKmL to AutonomyMetric.CONSUMPTION_KML,
            binding.pillMetric12v to AutonomyMetric.BATTERY_12V
        )
        metricMap.forEach { (pill, metric) ->
            pill.setOnClickListener {
                selectedMetric = metric
                updatePillHighlights()
                currentBundle?.let { updateChart(it) }
            }
        }

        val rangeMap = listOf(
            binding.pillRange24h to TimeRangeFilter.H24,
            binding.pillRange7d to TimeRangeFilter.D7,
            binding.pillRange30d to TimeRangeFilter.D30,
            binding.pillRangeAll to TimeRangeFilter.ALL
        )
        rangeMap.forEach { (pill, range) ->
            pill.setOnClickListener {
                selectedRange = range
                updatePillHighlights()
                currentBundle?.let { updateChart(it) }
            }
        }

        listOf(binding.segTrips to 0, binding.segCharges to 1, binding.segRoutes to 2).forEach { (pill, idx) ->
            pill.setOnClickListener {
                selectedListTab = idx
                updatePillHighlights()
                currentBundle?.let { renderHistoryList(it) }
            }
        }

        binding.autonomyChartView.onPointSelected = { sample ->
            val ptBr = Locale("pt", "BR")
            val dt = SimpleDateFormat("dd/MM HH:mm", ptBr).format(Date(sample.timestampMs))
            binding.tvChartSelection.text =
                "$dt · SoC ${sample.socPercent}% · EV ${sample.evRangeKm} km · Total ${sample.totalRangeKm} km · 12V ${"%.1f".format(ptBr, sample.battery12vVolts)}V"
        }

        binding.btnBatExportCsv.setOnClickListener { onExportAutonomyCsv() }
        binding.btnBatExportJson.setOnClickListener { onExportFullJson() }
        binding.btnBatExportSummary.setOnClickListener { onExportSummaryTxt() }
    }

    fun render(bundle: CarSyncBundle) {
        currentBundle = bundle
        val s = bundle.status
        val t = bundle.history.totals
        val ptBr = Locale("pt", "BR")
        val nominalKwh = bundle.history.parameters.batteryNominalKwh

        binding.tvBatSocBig.text = "${"%.1f".format(ptBr, s.socExactPercent)}%"
        binding.tvBatEnergy.text = "${"%.1f".format(ptBr, s.remainingBatteryKwh(nominalKwh))} / ${"%.1f".format(ptBr, nominalKwh)} kWh"
        val socTargetTxt = if (s.socTargetPercent > 0) "${s.socTargetPercent}%" else "Auto"
        binding.tvBatChargeStatus.text =
            if (s.isCharging) "Carregando · ${"%.1f".format(ptBr, s.chargingPowerKw)} kW · ETA ${s.chargeEtaMin} min"
            else "Não carregando · Meta SoC: $socTargetTxt"

        val sohTxt = t.lastSohPercent?.let { "${"%.1f".format(ptBr, it)}\u00A0%" } ?: "N/D"
        binding.tvBatSoh.text = "SOH\n$sohTxt"
        binding.tvBat12v.text = "12V\n${"%.1f".format(ptBr, s.battery12vVolts)}\u00A0V"
        binding.tvBatEvRange.text = "EV\n${s.evRangeKm}\u00A0km"

        binding.tvKpiDistance.text = "Distância\n${"%.1f".format(ptBr, t.totalDistanceKm)}\u00A0km"
        val avgTxt = t.overallKmPerL?.let { kmL ->
            if (prefs.showKmPerLiter) "${"%.1f".format(ptBr, kmL)}\u00A0km/L"
            else "${"%.1f".format(ptBr, 100f / kmL)}\u00A0L/100"
        } ?: "--"
        binding.tvKpiAvg.text = "Média\n$avgTxt"
        binding.tvKpiSavings.text = "Economia\n${formatBrl(t.totalSavingsBrl)}"

        updatePillHighlights()
        updateChart(bundle)
        renderHistoryList(bundle)
    }

    private fun updatePillHighlights() {
        MobileUiUtils.stylePill(binding.pillMetricSoc, selectedMetric == AutonomyMetric.SOC)
        MobileUiUtils.stylePill(binding.pillMetricTotal, selectedMetric == AutonomyMetric.TOTAL_RANGE)
        MobileUiUtils.stylePill(binding.pillMetricEv, selectedMetric == AutonomyMetric.EV_RANGE)
        MobileUiUtils.stylePill(binding.pillMetricKmL, selectedMetric == AutonomyMetric.CONSUMPTION_KML)
        MobileUiUtils.stylePill(binding.pillMetric12v, selectedMetric == AutonomyMetric.BATTERY_12V)

        MobileUiUtils.stylePill(binding.pillRange24h, selectedRange == TimeRangeFilter.H24)
        MobileUiUtils.stylePill(binding.pillRange7d, selectedRange == TimeRangeFilter.D7)
        MobileUiUtils.stylePill(binding.pillRange30d, selectedRange == TimeRangeFilter.D30)
        MobileUiUtils.stylePill(binding.pillRangeAll, selectedRange == TimeRangeFilter.ALL)

        MobileUiUtils.stylePill(binding.segTrips, selectedListTab == 0)
        MobileUiUtils.stylePill(binding.segCharges, selectedListTab == 1)
        MobileUiUtils.stylePill(binding.segRoutes, selectedListTab == 2)
    }

    private fun updateChart(bundle: CarSyncBundle) {
        val windowMs = selectedRange.windowMs
        val cutoff = if (windowMs != null) System.currentTimeMillis() - windowMs else null
        val filtered = bundle.autonomySamples.filter { cutoff == null || it.timestampMs >= cutoff }
        binding.autonomyChartView.setData(filtered, selectedMetric)
        if (filtered.isEmpty()) {
            binding.tvChartSelection.text = "Sem amostras no período ${selectedRange.labelPt}."
        } else {
            val last = filtered.last()
            val ptBr = Locale("pt", "BR")
            val dt = SimpleDateFormat("dd/MM HH:mm", ptBr).format(Date(last.timestampMs))
            binding.tvChartSelection.text =
                "${filtered.size} amostra(s) · Última $dt · SoC\u00A0${last.socPercent}% · Total\u00A0${last.totalRangeKm}\u00A0km"
        }
    }

    private fun renderHistoryList(bundle: CarSyncBundle) {
        val ctx = binding.root.context
        val container = binding.historyListContainer
        container.removeAllViews()
        val ptBr = Locale("pt", "BR")
        val dtFmt = SimpleDateFormat("dd/MM HH:mm", ptBr)

        fun addEmpty(msg: String) {
            container.addView(TextView(ctx).apply {
                text = msg
                setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
                textSize = 12.5f
                setPadding(8, 20, 8, 20)
            })
        }

        fun addCard(title: String, subtitle: String, badge: String? = null, onClick: (() -> Unit)? = null) {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_seg_container)
                setPadding(28, 20, 28, 20)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 12 }
                if (onClick != null) setOnClickListener { onClick() }
            }
            card.addView(TextView(ctx).apply {
                text = if (badge != null) "$title  ·  $badge" else title
                setTextColor(ObsidianTokens.ON_SURFACE)
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            card.addView(TextView(ctx).apply {
                text = subtitle
                setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
                textSize = 11.5f
                setPadding(0, 4, 0, 0)
            })
            container.addView(card)
        }

        when (selectedListTab) {
            0 -> {
                if (bundle.history.trips.isEmpty()) {
                    addEmpty("Nenhuma viagem registrada ainda.")
                } else {
                    bundle.history.trips.forEach { t ->
                        val econ = t.avgFuelKmPerL?.takeIf { it > 0.1f }?.let { kmL ->
                            if (prefs.showKmPerLiter) "${"%.1f".format(ptBr, kmL)}\u00A0km/L"
                            else "${"%.1f".format(ptBr, 100f / kmL)}\u00A0L/100"
                        } ?: "${"%.1f".format(ptBr, t.electricKwh)}\u00A0kWh EV"
                        val soc = deltaFormat(t.startSocPercent, t.endSocPercent)
                        val title = "${dtFmt.format(Date(t.startedAtMs))} · ${"%.1f".format(ptBr, t.distanceKm)}\u00A0km"
                        val sub = "${t.durationMin}\u00A0min · $econ · Econ. ${formatBrl(t.savingsVsGasBrl)}" +
                            if (soc.isNotEmpty()) "\nBateria: $soc" else ""
                        addCard(title, sub, t.evHevMode ?: t.driveMode)
                    }
                }
            }
            1 -> {
                if (bundle.history.charges.isEmpty()) {
                    addEmpty("Nenhuma recarga registrada ainda.")
                } else {
                    bundle.history.charges.forEach { c ->
                        addCard(
                            "${dtFmt.format(Date(c.timestampMs))} · ${c.startSoc}% → ${c.endSoc}%",
                            "${"%.1f".format(ptBr, c.kwhAdded)}\u00A0kWh · Custo: ${formatBrl(c.costBrl)}",
                            "AC"
                        )
                    }
                }
            }
            else -> {
                if (bundle.routes.isEmpty()) {
                    addEmpty("Nenhuma rota GPS gravada ainda.")
                } else {
                    bundle.routes.forEach { r ->
                        val cons = r.avgKmPerL?.takeIf { it > 0.1f }?.let { kmL ->
                            if (prefs.showKmPerLiter) "${"%.1f".format(ptBr, kmL)}\u00A0km/L"
                            else "${"%.1f".format(ptBr, 100f / kmL)}\u00A0L/100"
                        } ?: "--"
                        val slope = r.maxUphillSlopePercent?.let { "Máx +${"%.1f".format(ptBr, it)}%" } ?: ""
                        addCard(
                            r.name,
                            "${"%.1f".format(ptBr, r.distanceKm)}\u00A0km · ${r.formattedDuration()} · Média $cons · ${r.pointCount}\u00A0pts $slope\nToque para abrir mapa e exportar GPX/JSON",
                            onClick = { onOpenRouteDetail(r) }
                        )
                    }
                }
            }
        }
    }
}

