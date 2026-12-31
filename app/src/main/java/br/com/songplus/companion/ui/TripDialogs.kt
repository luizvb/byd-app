package br.com.songplus.companion.ui

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.ChargeSession
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.TripRecord
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ConsumptionExportFormat(val extension: String, val mimeType: String, val label: String) {
    CSV("csv", "text/csv", "CSV (Excel/Sheets)"),
    JSON("json", "application/json", "JSON completo")
}

data class ConsumptionExportResult(
    val file: File,
    val displayLocation: String,
    val content: String,
    val shareUri: Uri?,
    val format: ConsumptionExportFormat
)

/**
 * Shared Dual-Template (Oceano Translúcido & Obsidian Graphite) dialogs for:
 *   1. Automatic trip summary when shifting into P (Park) — showing consumption, energy & autonomy deltas.
 *   2. Full exportable consumption history (trips + charges) with CSV/JSON file export, share & clipboard.
 */
object TripDialogs {

    private val PT_BR = Locale("pt", "BR")

    private fun cardBg(context: Context, p: HmiPalette, elevated: Boolean = false): GradientDrawable =
        ObsidianTokens.surfaceDrawable(
            fillColor = if (elevated) p.surfaceCard else p.surfaceLow,
            strokeColor = p.outlineVariant,
            radiusPx = HmiUiUtils.dpF(context, p.rowRadiusDp),
            strokeWidthPx = HmiUiUtils.dp(context, 1).coerceAtLeast(1)
        )

    private fun formatDelta(delta: Int?, unit: String): String {
        if (delta == null) return ""
        val sign = if (delta > 0) "+" else ""
        return " ($sign$delta$unit)"
    }

    private fun formatTripConsumption(record: TripRecord, showKmPerLiter: Boolean): String {
        val kmL = record.effectiveAvgKmPerL
        return when {
            kmL != null && showKmPerLiter -> "${"%.1f".format(PT_BR, kmL)} km/L"
            kmL != null -> "${"%.1f".format(PT_BR, 100f / kmL)} L/100"
            record.electricKwh >= 0.05f -> "100% EV"
            else -> "--"
        }
    }

    private fun formatRangeTransition(start: Int?, end: Int?, unit: String = " km"): String {
        return when {
            start != null && end != null -> "$start → $end$unit${formatDelta(end - start, unit)}"
            end != null -> "$end$unit"
            start != null -> "$start$unit"
            else -> "--"
        }
    }

    fun formatTripSummaryPlainText(record: TripRecord, prefs: AppPrefs): String {
        val dtFmt = SimpleDateFormat("dd/MM/yyyy HH:mm", PT_BR)
        val timeFmt = SimpleDateFormat("HH:mm", PT_BR)
        val savingsSign = if (record.savingsVsGasBrl >= 0f) "+" else ""
        return buildString {
            appendLine("BYD Song Plus DM-i · Resumo da Viagem")
            appendLine("Data: ${dtFmt.format(Date(record.startedAtMs))} → ${timeFmt.format(Date(record.endedAtMs))} (${record.formattedDuration()})")
            appendLine("Origem: ${if (record.isAutoGear) "Automático (D → P)" else "Manual"}")
            appendLine("Distância: ${"%.1f".format(PT_BR, record.distanceKm)} km")
            appendLine("Consumo: ${formatTripConsumption(record, prefs.showKmPerLiter)}")
            record.effectiveCombinedKmPerLEquiv?.let {
                appendLine("Equivalente combinado: ${"%.1f".format(PT_BR, it)} km/L eq.")
            }
            if (record.evDistanceKm > 0.1f || record.hevDistanceKm > 0.1f) {
                appendLine("Distância EV/HEV: ${"%.1f".format(PT_BR, record.evDistanceKm)} km EV / ${"%.1f".format(PT_BR, record.hevDistanceKm)} km HEV")
            }
            appendLine("Combustível: ${"%.2f".format(PT_BR, record.fuelLiters)} L (R$ ${"%.2f".format(PT_BR, record.fuelCostBrl)})")
            if (record.electricKwhNet < -0.05f) {
                appendLine("Elétrico líquido: ${"%.2f".format(PT_BR, record.electricKwhNet)} kWh (gerado p/ bateria)")
            } else {
                appendLine("Elétrico: ${"%.2f".format(PT_BR, record.electricKwh)} kWh (R$ ${"%.2f".format(PT_BR, record.electricCostBrl)})")
            }
            appendLine("Autonomia Total: ${formatRangeTransition(record.startTotalRangeKm, record.endTotalRangeKm)}")
            appendLine("Autonomia EV: ${formatRangeTransition(record.startEvRangeKm, record.endEvRangeKm)}")
            appendLine("Autonomia Combustível: ${formatRangeTransition(record.startFuelRangeKm, record.endFuelRangeKm)}")
            appendLine("Bateria (SoC): ${formatRangeTransition(record.startSocPercent, record.endSocPercent, "%")}")
            appendLine("Tanque: ${formatRangeTransition(record.startFuelPercent, record.endFuelPercent, "%")}")
            appendLine("Custo total: R$ ${"%.2f".format(PT_BR, record.totalCostBrl)}")
            appendLine("Economia vs. gasolina: ${savingsSign}R$ ${"%.2f".format(PT_BR, record.savingsVsGasBrl)}")
        }.trim()
    }

    fun showTripSummaryDialog(
        activity: Activity,
        record: TripRecord,
        prefs: AppPrefs,
        tripRepo: TripAndBatteryRepository,
        titleOverride: String? = null,
        onOpenHistory: (() -> Unit)? = null,
        onDataChanged: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val p = ObsidianTokens.palette(activity)
        val dtFmt = SimpleDateFormat("dd/MM/yyyy · HH:mm", PT_BR)
        val timeFmt = SimpleDateFormat("HH:mm", PT_BR)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 4)
        }

        val modeBadge = listOfNotNull(record.driveMode, record.evHevMode).joinToString(" · ")
        val originLabel = if (record.isAutoGear) "AUTO D → P" else "MANUAL"
        val metaLine = "${dtFmt.format(Date(record.startedAtMs))} → ${timeFmt.format(Date(record.endedAtMs))} · ${record.formattedDuration()}"
        val subtitleLine = if (modeBadge.isNotBlank()) "$metaLine  |  $modeBadge  |  $originLabel" else "$metaLine  |  $originLabel"

        val kpiRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 16)
        }

        fun addKpiBox(label: String, value: String, sub: String, accentColor: Int, addEndMargin: Boolean) {
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg(activity, p, elevated = true)
                setPadding(20, 16, 20, 16)
                addView(TextView(activity).apply {
                    text = label
                    textSize = 10.5f
                    typeface = HmiFonts.SANS_BOLD
                    letterSpacing = 0.05f
                    setTextColor(p.onSurfaceVariant)
                })
                addView(TextView(activity).apply {
                    text = value
                    textSize = 19f
                    fontFeatureSettings = "tnum"
                    typeface = HmiFonts.MONO_BOLD
                    setTextColor(accentColor)
                    setPadding(0, 4, 0, 2)
                })
                addView(TextView(activity).apply {
                    text = sub
                    textSize = 10.5f
                    typeface = HmiFonts.SANS_REGULAR
                    fontFeatureSettings = "tnum"
                    setTextColor(p.onSurfaceVariant)
                })
            }
            kpiRow.addView(
                box,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (addEndMargin) marginEnd = 10
                }
            )
        }

        val rangeDeltaTxt = record.totalRangeDeltaKm?.let { d ->
            "${if (d > 0) "+$d" else "$d"} km na viagem"
        } ?: "autonomia final"
        val speedSub = record.avgSpeedKmh?.takeIf { it > 0.5f }?.let {
            "média ${"%.0f".format(PT_BR, it)} km/h"
        } ?: record.formattedDuration()

        addKpiBox(
            label = "DISTÂNCIA",
            value = "${"%.1f".format(PT_BR, record.distanceKm)} km",
            sub = speedSub,
            accentColor = p.onSurface,
            addEndMargin = true
        )
        addKpiBox(
            label = "CONSUMO MÉDIO",
            value = formatTripConsumption(record, prefs.showKmPerLiter),
            sub = record.effectiveCombinedKmPerLEquiv?.let { "${"%.1f".format(PT_BR, it)} km/L eq." }
                ?: "${"%.2f".format(PT_BR, record.electricKwh)} kWh",
            accentColor = p.cyan,
            addEndMargin = true
        )
        addKpiBox(
            label = "AUTONOMIA TOTAL",
            value = record.endTotalRangeKm?.let { "$it km" } ?: "--",
            sub = rangeDeltaTxt,
            accentColor = p.mint,
            addEndMargin = false
        )
        root.addView(kpiRow)

        val detailCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(activity, p, elevated = false)
            setPadding(22, 16, 22, 16)
        }
        detailCard.addView(sectionHeader(activity, p, "CONSUMO E ENERGIA"))
        if (record.evDistanceKm > 0.1f || record.hevDistanceKm > 0.1f) {
            detailCard.addView(
                metricRow(
                    activity,
                    p,
                    "Trecho EV / HEV",
                    "${"%.1f".format(PT_BR, record.evDistanceKm)} km EV · ${"%.1f".format(PT_BR, record.hevDistanceKm)} km HEV"
                )
            )
        }
        detailCard.addView(
            metricRow(
                activity,
                p,
                "Combustível usado",
                "${"%.2f".format(PT_BR, record.fuelLiters)} L · R$ ${"%.2f".format(PT_BR, record.fuelCostBrl)}"
            )
        )
        val elecLabel = if (record.electricKwhNet < -0.05f) "Energia gerada p/ bateria" else "Energia elétrica usada"
        val elecVal = if (record.electricKwhNet < -0.05f) {
            "${"%.2f".format(PT_BR, record.electricKwhNet)} kWh (HEV)"
        } else {
            "${"%.2f".format(PT_BR, record.electricKwh)} kWh · R$ ${"%.2f".format(PT_BR, record.electricCostBrl)}"
        }
        detailCard.addView(
            metricRow(
                activity,
                p,
                elecLabel,
                elecVal
            )
        )
        record.effectiveAvgElecKwhPer100Km?.let {
            detailCard.addView(metricRow(activity, p, "Taxa elétrica", "${"%.1f".format(PT_BR, it)} kWh/100km"))
        }
        detailCard.addView(
            metricRow(
                activity,
                p,
                "Bateria (SoC)",
                formatRangeTransition(record.startSocPercent, record.endSocPercent, "%")
            )
        )
        detailCard.addView(
            metricRow(
                activity,
                p,
                "Tanque",
                formatRangeTransition(record.startFuelPercent, record.endFuelPercent, "%")
            )
        )

        detailCard.addView(divider(activity, p))
        detailCard.addView(sectionHeader(activity, p, "AUTONOMIA (INÍCIO → FIM)"))
        detailCard.addView(
            metricRow(
                activity,
                p,
                "Autonomia Elétrica (EV)",
                formatRangeTransition(record.startEvRangeKm, record.endEvRangeKm)
            )
        )
        detailCard.addView(
            metricRow(
                activity,
                p,
                "Autonomia Combustível",
                formatRangeTransition(record.startFuelRangeKm, record.endFuelRangeKm)
            )
        )
        detailCard.addView(
            metricRow(
                activity,
                p,
                "Autonomia Total",
                formatRangeTransition(record.startTotalRangeKm, record.endTotalRangeKm)
            )
        )

        detailCard.addView(divider(activity, p))
        detailCard.addView(sectionHeader(activity, p, "CUSTO E ECONOMIA"))
        val costPerKm = if (record.distanceKm >= 0.2f) record.totalCostBrl / record.distanceKm else 0f
        detailCard.addView(
            metricRow(
                activity,
                p,
                "Custo da viagem",
                "R$ ${"%.2f".format(PT_BR, record.totalCostBrl)} (R$ ${"%.2f".format(PT_BR, costPerKm)}/km)"
            )
        )
        val savingsSign = if (record.savingsVsGasBrl >= 0f) "+" else ""
        detailCard.addView(
            metricRow(
                activity,
                p,
                "Economia vs. gasolina comum",
                "${savingsSign}R$ ${"%.2f".format(PT_BR, record.savingsVsGasBrl)}",
                valueColor = if (record.savingsVsGasBrl >= 0f) p.mint else p.warning
            )
        )
        root.addView(detailCard)

        var dialogRef: Dialog? = null

        if (onOpenHistory != null) {
            val discardLink = TextView(activity).apply {
                text = "Descartar esta viagem do histórico"
                textSize = 12f
                typeface = HmiFonts.SANS_MEDIUM
                setTextColor(p.error)
                gravity = Gravity.CENTER
                minimumHeight = HmiUiUtils.dp(activity, 48)
                isClickable = true
                isFocusable = true
                setPadding(0, 12, 0, 4)
                setOnClickListener {
                    tripRepo.deleteTrip(record.id)
                    onDataChanged?.invoke()
                    dialogRef?.dismiss()
                    AppToast.show(activity, "Viagem descartada do histórico.")
                }
            }
            root.addView(discardLink)
        }

        dialogRef = ObsidianDialogs.showCustom(
            context = activity,
            title = titleOverride ?: if (record.isAutoGear) "Viagem encerrada · Modo P" else "Resumo da viagem",
            subtitle = subtitleLine,
            content = root,
            neutralText = "Exportar",
            onNeutral = {
                showExportChoiceDialog(activity, tripRepo, prefs)
            },
            negativeText = if (onOpenHistory != null) "Histórico" else "Fechar",
            onNegative = if (onOpenHistory != null) {
                { onOpenHistory() }
            } else null,
            positiveText = if (onOpenHistory != null) "Fechar" else "Excluir",
            destructivePositive = onOpenHistory == null,
            onPositive = if (onOpenHistory == null) {
                {
                    tripRepo.deleteTrip(record.id)
                    onDataChanged?.invoke()
                    AppToast.show(activity, "Registro removido do histórico.")
                }
            } else null,
            widthFraction = 0.68f,
            maxWidthDp = 760
        )
    }

    fun showConsumptionHistoryDialog(
        activity: Activity,
        prefs: AppPrefs,
        tripRepo: TripAndBatteryRepository,
        onDataChanged: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val p = ObsidianTokens.palette(activity)
        var filter = "ALL"

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 4)
        }

        val summaryBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(activity, p, elevated = true)
            setPadding(22, 16, 22, 16)
        }
        root.addView(summaryBox)

        val filterRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 14, 0, 10)
        }
        val tabAll = filterPill(activity, p, "Tudo")
        val tabTrips = filterPill(activity, p, "Viagens")
        val tabCharges = filterPill(activity, p, "Recargas")
        listOf(tabAll, tabTrips, tabCharges).forEachIndexed { idx, tv ->
            filterRow.addView(tv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (idx > 0) marginStart = 10
            })
        }
        root.addView(filterRow)

        val exportRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 12)
        }
        val btnCsv = ObsidianDialogs.styledButton(activity, "Exportar CSV", primary = true) {}
        val btnJson = ObsidianDialogs.styledButton(activity, "Exportar JSON", primary = false) {}
        val btnShare = ObsidianDialogs.styledButton(activity, "Compartilhar", primary = false) {}
        val btnCopy = ObsidianDialogs.styledButton(activity, "Copiar CSV", primary = false) {}
        listOf(btnCsv, btnJson, btnShare, btnCopy).forEachIndexed { idx, v ->
            exportRow.addView(v, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                HmiUiUtils.dp(activity, 36)
            ).apply {
                if (idx > 0) marginStart = 8
            })
        }
        root.addView(exportRow)

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(listContainer)

        fun render() {
            val totals = tripRepo.getTotals()
            val trips = tripRepo.loadTrips()
            val charges = tripRepo.loadCharges()

            listOf(tabAll to "ALL", tabTrips to "TRIPS", tabCharges to "CHARGES").forEach { (tv, key) ->
                val active = filter == key
                tv.background = ObsidianDialogs.pillSurface(activity, active = active)
                tv.setTextColor(if (active) p.onPrimary else p.onSurfaceVariant)
                tv.typeface = if (active) HmiFonts.SANS_BOLD else HmiFonts.SANS_MEDIUM
            }

            summaryBox.removeAllViews()
            val overallKmL = totals.overallKmPerL?.let { "${"%.1f".format(PT_BR, it)} km/L" } ?: "--"
            val overallKwh = totals.overallKwhPer100Km?.let { "${"%.1f".format(PT_BR, it)} kWh/100km" } ?: "--"
            val soh = totals.lastSohPercent?.let { "${"%.1f".format(PT_BR, it)}%" } ?: "N/D"
            summaryBox.addView(TextView(activity).apply {
                text = "${totals.tripCount} viagens (${totals.autoTripCount} auto D→P) · ${"%.1f".format(PT_BR, totals.totalDistanceKm)} km · ${totals.chargeCount} recargas"
                textSize = 13f
                typeface = HmiFonts.SANS_BOLD
                fontFeatureSettings = "tnum"
                setTextColor(p.onSurface)
            })
            summaryBox.addView(TextView(activity).apply {
                text = "Média real: $overallKmL · $overallKwh · Comb: ${"%.1f".format(PT_BR, totals.totalFuelLiters)} L · Eléc: ${"%.1f".format(PT_BR, totals.totalElectricKwh)} kWh"
                textSize = 11.5f
                typeface = HmiFonts.MONO_REGULAR
                fontFeatureSettings = "tnum"
                setTextColor(p.cyan)
                setPadding(0, 4, 0, 2)
            })
            val savingsSign = if (totals.totalSavingsBrl >= 0f) "+" else ""
            summaryBox.addView(TextView(activity).apply {
                text = "Custo viagens: R$ ${"%.2f".format(PT_BR, totals.totalTripCostBrl)} · Economia vs gas.: ${savingsSign}R$ ${"%.2f".format(PT_BR, totals.totalSavingsBrl)} · SOH: $soh"
                textSize = 11.5f
                typeface = HmiFonts.MONO_REGULAR
                fontFeatureSettings = "tnum"
                setTextColor(p.mint)
            })

            listContainer.removeAllViews()
            val dtFmt = SimpleDateFormat("dd/MM/yyyy HH:mm", PT_BR)
            val entries = mutableListOf<Pair<Long, Any>>()
            if (filter == "ALL" || filter == "TRIPS") {
                trips.forEach { entries.add(it.endedAtMs to it) }
            }
            if (filter == "ALL" || filter == "CHARGES") {
                charges.forEach { entries.add(it.timestampMs to it) }
            }
            entries.sortByDescending { it.first }

            if (entries.isEmpty()) {
                listContainer.addView(TextView(activity).apply {
                    text = "Nenhum registro ainda.\nAo colocar o câmbio em D e depois em P, suas viagens aparecerão aqui automaticamente."
                    textSize = 12.5f
                    typeface = HmiFonts.SANS_REGULAR
                    setTextColor(p.onSurfaceVariant)
                    gravity = Gravity.CENTER
                    setPadding(20, 48, 20, 48)
                })
                return
            }

            entries.forEach { (_, item) ->
                val rowCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = cardBg(activity, p, elevated = false)
                    setPadding(20, 14, 20, 14)
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 10 }

                if (item is TripRecord) {
                    val badge = if (item.isAutoGear) "AUTO D→P" else "MANUAL"
                    val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    top.addView(TextView(activity).apply {
                        text = "${dtFmt.format(Date(item.endedAtMs))}  ·  $badge"
                        textSize = 11.5f
                        fontFeatureSettings = "tnum"
                        setTextColor(if (item.isAutoGear) p.cyan else p.onSurfaceVariant)
                        typeface = HmiFonts.SANS_BOLD
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    top.addView(TextView(activity).apply {
                        text = formatTripConsumption(item, prefs.showKmPerLiter)
                        textSize = 12.5f
                        typeface = HmiFonts.MONO_BOLD
                        fontFeatureSettings = "tnum"
                        setTextColor(p.onSurface)
                    })
                    rowCard.addView(top)

                    val rangePart = item.endTotalRangeKm?.let { " · Autonomia $it km" }.orEmpty()
                    rowCard.addView(TextView(activity).apply {
                        text = "${"%.1f".format(PT_BR, item.distanceKm)} km · ${item.formattedDuration()} · ${"%.2f".format(PT_BR, item.fuelLiters)} L · ${"%.2f".format(PT_BR, item.electricKwh)} kWh$rangePart"
                        textSize = 11.5f
                        typeface = HmiFonts.SANS_REGULAR
                        fontFeatureSettings = "tnum"
                        setTextColor(p.onSurfaceVariant)
                        setPadding(0, 4, 0, 2)
                    })

                    val sign = if (item.savingsVsGasBrl >= 0f) "+" else ""
                    rowCard.addView(TextView(activity).apply {
                        text = "Custo R$ ${"%.2f".format(PT_BR, item.totalCostBrl)} · Economia ${sign}R$ ${"%.2f".format(PT_BR, item.savingsVsGasBrl)}  (toque p/ detalhes)"
                        textSize = 10.5f
                        typeface = HmiFonts.SANS_MEDIUM
                        fontFeatureSettings = "tnum"
                        setTextColor(if (item.savingsVsGasBrl >= 0f) p.mint else p.warning)
                    })

                    rowCard.setOnClickListener {
                        showTripSummaryDialog(
                            activity = activity,
                            record = item,
                            prefs = prefs,
                            tripRepo = tripRepo,
                            titleOverride = "Detalhes da viagem",
                            onOpenHistory = null,
                            onDataChanged = {
                                onDataChanged?.invoke()
                                render()
                            }
                        )
                    }
                } else if (item is ChargeSession) {
                    val badge = if (item.autoDetected) "AUTO AC" else "RECARGA AC"
                    val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    top.addView(TextView(activity).apply {
                        text = "${dtFmt.format(Date(item.timestampMs))}  ·  $badge"
                        textSize = 11.5f
                        fontFeatureSettings = "tnum"
                        setTextColor(p.mint)
                        typeface = HmiFonts.SANS_BOLD
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    top.addView(TextView(activity).apply {
                        text = "+${"%.1f".format(PT_BR, item.batteryKwh)} kWh"
                        textSize = 12.5f
                        typeface = HmiFonts.MONO_BOLD
                        fontFeatureSettings = "tnum"
                        setTextColor(p.onSurface)
                    })
                    rowCard.addView(top)
                    val gridInfo = if (kotlin.math.abs(item.gridKwh - item.batteryKwh) >= 0.05f) {
                        " · Rede ${"%.1f".format(PT_BR, item.gridKwh)} kWh"
                    } else ""
                    val sohInfo = item.estimatedSohPercent?.let { soh ->
                        val conf = item.sohConfidence?.let { " ($it)" }.orEmpty()
                        " · SOH ${"%.1f".format(PT_BR, soh)}%$conf"
                    }.orEmpty()
                    rowCard.addView(TextView(activity).apply {
                        text = "Bateria ${item.startSoc}% → ${item.endSoc}%$gridInfo · R$ ${"%.2f".format(PT_BR, item.costBrl)}$sohInfo"
                        textSize = 11.5f
                        typeface = HmiFonts.SANS_REGULAR
                        fontFeatureSettings = "tnum"
                        setTextColor(p.onSurfaceVariant)
                        setPadding(0, 4, 0, 0)
                    })
                    rowCard.setOnLongClickListener {
                        ObsidianDialogs.showConfirm(
                            context = activity,
                            title = "Excluir recarga?",
                            message = "Remover recarga AC (+${"%.1f".format(PT_BR, item.batteryKwh)} kWh)?",
                            positiveText = "Excluir",
                            negativeText = "Cancelar",
                            destructive = true,
                            onPositive = {
                                tripRepo.deleteCharge(item.id)
                                onDataChanged?.invoke()
                                render()
                            }
                        )
                        true
                    }
                }

                listContainer.addView(rowCard, lp)
            }
        }

        tabAll.setOnClickListener { filter = "ALL"; render() }
        tabTrips.setOnClickListener { filter = "TRIPS"; render() }
        tabCharges.setOnClickListener { filter = "CHARGES"; render() }

        btnCsv.setOnClickListener {
            exportConsumptionFile(activity, tripRepo, ConsumptionExportFormat.CSV).fold(
                onSuccess = { AppToast.show(activity, "CSV exportado: ${it.displayLocation}") },
                onFailure = { AppToast.show(activity, "Erro ao exportar CSV: ${it.message}") }
            )
        }
        btnJson.setOnClickListener {
            exportConsumptionFile(activity, tripRepo, ConsumptionExportFormat.JSON).fold(
                onSuccess = { AppToast.show(activity, "JSON exportado: ${it.displayLocation}") },
                onFailure = { AppToast.show(activity, "Erro ao exportar JSON: ${it.message}") }
            )
        }
        btnShare.setOnClickListener {
            showExportChoiceDialog(activity, tripRepo, prefs, shareImmediately = true)
        }
        btnCopy.setOnClickListener {
            val csv = tripRepo.exportHistoryCsv()
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Histórico de Consumo BYD", csv))
            AppToast.show(activity, "Histórico CSV copiado para a área de transferência!")
        }

        render()

        ObsidianDialogs.showCustom(
            context = activity,
            title = "Histórico de Consumo",
            subtitle = "Song Plus DM-i · viagens gravadas e recargas",
            content = root,
            negativeText = null,
            positiveText = "Fechar",
            widthFraction = 0.72f,
            maxWidthDp = 820
        )
    }

    fun showExportChoiceDialog(
        activity: Activity,
        tripRepo: TripAndBatteryRepository,
        prefs: AppPrefs,
        shareImmediately: Boolean = false
    ) {
        val p = ObsidianTokens.palette(activity)
        val options = listOf(
            ObsidianDialogs.Option(
                title = "Exportar CSV",
                subtitle = "Compatível com Excel e Google Sheets",
                badge = "CSV",
                badgeColor = p.mint
            ),
            ObsidianDialogs.Option(
                title = "Exportar JSON completo",
                subtitle = "Backup completo para análise técnica",
                badge = "JSON",
                badgeColor = p.cyan
            ),
            ObsidianDialogs.Option(
                title = "Compartilhar CSV",
                subtitle = "Enviar arquivo CSV via Android Share",
                badge = "SHARE",
                badgeColor = p.mint
            ),
            ObsidianDialogs.Option(
                title = "Compartilhar JSON",
                subtitle = "Enviar arquivo JSON completo",
                badge = "SHARE",
                badgeColor = p.cyan
            ),
            ObsidianDialogs.Option(
                title = "Copiar CSV",
                subtitle = "Copia o conteúdo CSV para a área de transferência",
                badge = "CLIP",
                badgeColor = p.secondary
            )
        )
        ObsidianDialogs.showOptionList(
            context = activity,
            title = if (shareImmediately) "Compartilhar Histórico" else "Exportar Histórico de Consumo",
            subtitle = "Escolha o formato de exportação ou compartilhamento",
            options = options,
            cancelText = "Cancelar"
        ) { which ->
            when (which) {
                0 -> exportConsumptionFile(activity, tripRepo, ConsumptionExportFormat.CSV).fold(
                    onSuccess = { AppToast.show(activity, "Salvo em: ${it.displayLocation}") },
                    onFailure = { AppToast.show(activity, "Erro: ${it.message}") }
                )
                1 -> exportConsumptionFile(activity, tripRepo, ConsumptionExportFormat.JSON).fold(
                    onSuccess = { AppToast.show(activity, "Salvo em: ${it.displayLocation}") },
                    onFailure = { AppToast.show(activity, "Erro: ${it.message}") }
                )
                2 -> shareExport(activity, tripRepo, ConsumptionExportFormat.CSV)
                3 -> shareExport(activity, tripRepo, ConsumptionExportFormat.JSON)
                4 -> {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Histórico de Consumo BYD", tripRepo.exportHistoryCsv()))
                    AppToast.show(activity, "CSV copiado!")
                }
            }
        }
    }

    private fun shareExport(
        activity: Activity,
        tripRepo: TripAndBatteryRepository,
        format: ConsumptionExportFormat
    ) {
        exportConsumptionFile(activity, tripRepo, format).fold(
            onSuccess = { exported ->
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = format.mimeType
                    putExtra(Intent.EXTRA_SUBJECT, "Histórico de Consumo — BYD Song Plus DM-i")
                    if (exported.shareUri != null) {
                        putExtra(Intent.EXTRA_STREAM, exported.shareUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } else {
                        putExtra(Intent.EXTRA_TEXT, exported.content)
                    }
                }
                runCatching {
                    activity.startActivity(Intent.createChooser(sendIntent, "Compartilhar ${format.label}"))
                }.onFailure {
                    AppToast.show(activity, "Arquivo salvo em ${exported.displayLocation}")
                }
            },
            onFailure = {
                AppToast.show(activity, "Erro ao preparar arquivo: ${it.message}")
            }
        )
    }

    fun exportConsumptionFile(
        context: Context,
        tripRepo: TripAndBatteryRepository,
        format: ConsumptionExportFormat
    ): Result<ConsumptionExportResult> = runCatching {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date())
        val filename = "song_plus_consumo_$stamp.${format.extension}"
        val content = when (format) {
            ConsumptionExportFormat.CSV -> tripRepo.exportHistoryCsv()
            ConsumptionExportFormat.JSON -> tripRepo.exportHistoryJson()
        }

        val exportDir = File(context.filesDir, "exports").apply { mkdirs() }
        val file = File(exportDir, filename)
        file.writeText(content, Charsets.UTF_8)

        val shareUri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()

        val displayLocation = trySaveToDownloads(context, filename, format.mimeType, content)
            ?: file.absolutePath

        ConsumptionExportResult(
            file = file,
            displayLocation = displayLocation,
            content = content,
            shareUri = shareUri,
            format = format
        )
    }

    private fun trySaveToDownloads(
        context: Context,
        filename: String,
        mimeType: String,
        content: String
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SongPlus")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Downloads/SongPlus/$filename"
        }.getOrNull()
    }

    private fun filterPill(context: Context, p: HmiPalette, label: String): TextView = TextView(context).apply {
        text = label
        textSize = 11.5f
        typeface = HmiFonts.SANS_MEDIUM
        setPadding(24, 10, 24, 10)
        background = ObsidianDialogs.pillSurface(context, active = false)
        setTextColor(p.onSurfaceVariant)
    }

    private fun sectionHeader(context: Context, p: HmiPalette, title: String): TextView = TextView(context).apply {
        text = title
        textSize = 10.5f
        letterSpacing = 0.06f
        typeface = HmiFonts.SANS_BOLD
        setTextColor(if (p.isOcean) p.cyan else p.outline)
        setPadding(0, 4, 0, 6)
    }

    private fun metricRow(
        context: Context,
        p: HmiPalette,
        label: String,
        value: String,
        valueColor: Int = p.onSurface
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, 4, 0, 4)
        addView(TextView(context).apply {
            text = label
            textSize = 12.5f
            typeface = HmiFonts.SANS_REGULAR
            setTextColor(p.onSurfaceVariant)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(context).apply {
            text = value
            textSize = 12.5f
            fontFeatureSettings = "tnum"
            typeface = HmiFonts.MONO_BOLD
            setTextColor(valueColor)
        })
    }

    private fun divider(context: Context, p: HmiPalette): View = View(context).apply {
        setBackgroundColor(p.outlineVariant)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            1
        ).apply {
            topMargin = 12
            bottomMargin = 10
        }
    }
}
