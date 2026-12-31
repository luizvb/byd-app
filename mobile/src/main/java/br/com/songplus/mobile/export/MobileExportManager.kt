package br.com.songplus.mobile.export

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import br.com.songplus.mobile.data.CarSyncBundle
import br.com.songplus.mobile.data.formatBrl
import br.com.songplus.mobile.data.formatPsiOrBar
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MobileExportManager(private val rootDir: File) {

    constructor(context: Context) : this(File(context.filesDir, "exports"))

    init {
        rootDir.mkdirs()
    }

    fun buildFullJson(bundle: CarSyncBundle): String =
        bundle.toJson(includeSnapshotBase64 = false).toString(2)

    fun buildTripsAndChargesCsv(bundle: CarSyncBundle): String {
        val iso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.append('\uFEFF')
        sb.appendLine(
            "tipo,id,data_inicio,data_fim,origem,duracao_min,distancia_km,consumo_km_l,combustivel_l,energia_kwh,soc_inicio,soc_fim,modo_conducao,modo_energia,custo_eletrico_brl,custo_comb_brl,custo_total_brl,economia_vs_gas_brl,tipo_recarga"
        )
        fun fmt(v: Float?, dec: Int = 2): String =
            if (v == null || v.isNaN() || v.isInfinite()) "" else String.format(Locale.US, "%.${dec}f", v)

        bundle.history.trips.forEach { t ->
            sb.appendLine(
                listOf(
                    csvCell("VIAGEM"), csvCell(t.id), iso.format(Date(t.startedAtMs)), iso.format(Date(t.endedAtMs)),
                    csvCell(t.source), t.durationMin.toString(), fmt(t.distanceKm), fmt(t.avgFuelKmPerL),
                    fmt(t.fuelLiters, 3), fmt(t.electricKwh, 3),
                    t.startSocPercent?.toString().orEmpty(), t.endSocPercent?.toString().orEmpty(),
                    csvCell(t.driveMode.orEmpty()), csvCell(t.evHevMode.orEmpty()),
                    fmt(t.electricCostBrl), fmt(t.fuelCostBrl), fmt(t.totalCostBrl), fmt(t.savingsVsGasBrl), ""
                ).joinToString(",")
            )
        }

        bundle.history.charges.forEach { c ->
            sb.appendLine(
                listOf(
                    csvCell("RECARGA"), csvCell(c.id), iso.format(Date(c.timestampMs)), iso.format(Date(c.timestampMs)),
                    csvCell("CARRO"), "", "", "", "", fmt(c.kwhAdded),
                    c.startSoc.toString(), c.endSoc.toString(), "", "",
                    fmt(c.costBrl), "", fmt(c.costBrl), "", csvCell(c.type)
                ).joinToString(",")
            )
        }
        return sb.toString()
    }

    fun buildAutonomyHistoryCsv(bundle: CarSyncBundle): String {
        val iso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.append('\uFEFF')
        sb.appendLine(
            "timestamp_ms,data_hora,soc_pct,soc_exato_pct,autonomia_ev_km,autonomia_comb_km,autonomia_total_km,tanque_pct,bateria_12v_v,potencia_kw,consumo_km_l,media_50km_l,consumo_kwh_100,temp_externa_c,marcha,carregando,potencia_carga_kw,modo_energia,modo_conducao"
        )
        fun fmt(v: Float, dec: Int = 2): String =
            if (v.isNaN() || v.isInfinite()) "" else String.format(Locale.US, "%.${dec}f", v)

        bundle.autonomySamples.forEach { s ->
            sb.appendLine(
                listOf(
                    s.timestampMs.toString(), iso.format(Date(s.timestampMs)), s.socPercent.toString(),
                    fmt(s.socExactPercent, 1), s.evRangeKm.toString(), s.fuelRangeKm.toString(),
                    s.totalRangeKm.toString(), s.fuelPercent.toString(), fmt(s.battery12vVolts, 2),
                    fmt(s.powerKw, 1), fmt(s.instantKmPerL, 2), fmt(s.avg50KmPerL, 2),
                    fmt(s.consumptionKwhPer100, 2), s.outsideTempC.toString(), csvCell(s.gear),
                    s.isCharging.toString(), fmt(s.chargingPowerKw, 1), csvCell(s.evHevMode), csvCell(s.driveMode)
                ).joinToString(",")
            )
        }
        return sb.toString()
    }

    fun buildExecutiveSummaryTxt(
        bundle: CarSyncBundle,
        showKmPerLiter: Boolean,
        showTpmsBar: Boolean
    ): String {
        val ptBr = Locale("pt", "BR")
        val dt = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", ptBr).format(Date(bundle.syncedAtMs))
        val s = bundle.status
        val t = bundle.history.totals
        val econTxt = if (showKmPerLiter) {
            "${"%.1f".format(ptBr, s.avg50KmPerL)} km/L"
        } else {
            val l100 = if (s.avg50KmPerL > 0.1f) 100f / s.avg50KmPerL else 0f
            "${"%.1f".format(ptBr, l100)} L/100km"
        }
        val tpmsLabels = listOf("DE", "DD", "TE", "TD")
        val tpmsTxt = s.tpmsPsi.mapIndexed { idx, psi -> "${tpmsLabels.getOrElse(idx) { "$idx" }}: ${formatPsiOrBar(psi, showTpmsBar)}" }.joinToString(" | ")
        val sohTxt = t.lastSohPercent?.let { "${"%.1f".format(ptBr, it)}%" } ?: "N/D"

        return buildString {
            appendLine("======================================")
            appendLine("  ${bundle.vehicleName}")
            appendLine("  Relatório Mobile · $dt")
            appendLine("======================================")
            appendLine()
            appendLine("BATERIA & AUTONOMIA")
            appendLine("- SoC: ${s.socPercent}% (${"%.1f".format(ptBr, s.socExactPercent)}%) · ${"%.1f".format(ptBr, s.remainingBatteryKwh(bundle.history.parameters.batteryNominalKwh))} kWh")
            appendLine("- Autonomia EV: ${s.evRangeKm} km")
            appendLine("- Autonomia Combustível: ${s.fuelRangeKm} km (${s.fuelPercent}% / ${"%.1f".format(ptBr, s.remainingFuelLiters(bundle.history.parameters.fuelTankCapacityLiters))} L)")
            appendLine("- Autonomia Total: ${s.totalRangeKm} km")
            appendLine("- Bateria 12V: ${"%.1f".format(ptBr, s.battery12vVolts)} V (${s.battery12vHealthLabel()})")
            appendLine("- SOH estimado: $sohTxt")
            appendLine("- Média 50 km: $econTxt")
            appendLine()
            appendLine("ESTADO ATUAL")
            appendLine("- Marcha: ${s.gear} · Velocidade: ${"%.0f".format(ptBr, s.speedKmh)} km/h · Modo: ${s.evHevMode}/${s.driveMode}")
            appendLine("- Temperatura: Externa ${s.outsideTempC}°C · Cabine ${s.cabinTempC}°C")
            appendLine("- Clima: ${s.climateSummary()}")
            appendLine("- ${s.bodySummary()}")
            appendLine("- Pneus (TPMS): $tpmsTxt")
            appendLine()
            appendLine("CÂMERAS & SEGURANÇA")
            appendLine("- Dashcam: ${if (bundle.cameras.dashcamRecording) "Gravando" else "Parada"}")
            appendLine("- Sentinela: ${if (bundle.cameras.sentryArmed) "Armado" else "Desarmado"}")
            appendLine("- Clipes salvos: ${bundle.clips.size} (${bundle.clips.count { it.isSentry }} Sentinela)")
            appendLine()
            appendLine("HISTÓRICO ACUMULADO")
            appendLine("- Viagens: ${t.tripCount} · Distância: ${"%.1f".format(ptBr, t.totalDistanceKm)} km")
            appendLine("- Recargas: ${t.chargeCount} · Energia: ${"%.1f".format(ptBr, t.totalChargeKwh)} kWh (${formatBrl(t.totalChargeCostBrl)})")
            appendLine("- Economia estimada vs. gasolina: ${formatBrl(t.totalSavingsBrl)}")
            appendLine("- Amostras de autonomia: ${bundle.autonomySamples.size}")
            appendLine("- Rotas GPS: ${bundle.routes.size}")
        }
    }

    fun exportFile(fileName: String, content: String): File {
        rootDir.mkdirs()
        val f = File(rootDir, safeName(fileName))
        writeAtomic(f, content.toByteArray(Charsets.UTF_8))
        return f
    }

    fun exportBinaryFile(fileName: String, bytes: ByteArray): File {
        rootDir.mkdirs()
        val f = File(rootDir, safeName(fileName))
        writeAtomic(f, bytes)
        return f
    }

    fun cleanupOldExports(maxAgeMs: Long = 7L * 24L * 60L * 60L * 1000L, nowMs: Long = System.currentTimeMillis()): Int {
        var deleted = 0
        rootDir.listFiles()?.forEach { file ->
            if (file.isFile && (nowMs - file.lastModified()) > maxAgeMs) {
                if (file.delete()) deleted++
            }
        }
        return deleted
    }

    fun shareFile(activity: Activity, file: File, mimeType: String, chooserTitle: String) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = android.content.ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(share, chooserTitle))
    }

    fun openVideoExternally(activity: Activity, file: File, chooserTitle: String) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            clipData = android.content.ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(viewIntent, chooserTitle))
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    private fun safeName(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "export.txt" }

    companion object {
        /**
         * Escapes a CSV string field per RFC 4180 and neutralizes spreadsheet formula prefixes
         * (`=`, `+`, `-`, `@`, tab, CR) by prepending a single quote.
         */
        fun csvCell(raw: String): String {
            val neutralized = if (raw.isNotEmpty() && raw[0] in charArrayOf('=', '+', '-', '@', '\t', '\r')) {
                "'$raw"
            } else {
                raw
            }
            return if (neutralized.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
                "\"${neutralized.replace("\"", "\"\"")}\""
            } else {
                neutralized
            }
        }
    }
}
