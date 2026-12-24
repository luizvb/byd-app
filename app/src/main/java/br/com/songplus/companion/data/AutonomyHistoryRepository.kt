package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Snapshot of battery SoC, EV/fuel/total autonomy, 12V battery, power, and economy
 * recorded over time so the car and the mobile companion app can plot autonomy history
 * and export CSV/JSON reports.
 */
data class AutonomySample(
    val timestampMs: Long,
    val socPercent: Int,
    val socExactPercent: Float,
    val evRangeKm: Int,
    val fuelRangeKm: Int,
    val fuelPercent: Int,
    val totalRangeKm: Int,
    val battery12vVolts: Float,
    val powerKw: Float,
    val instantKmPerL: Float,
    val avg50KmPerL: Float,
    val consumptionKwhPer100: Float,
    val outsideTempC: Int,
    val gear: String,
    val isCharging: Boolean,
    val chargingPowerKw: Float,
    val evHevMode: String,
    val driveMode: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("timestampMs", timestampMs)
        put("socPercent", socPercent)
        put("socExactPercent", socExactPercent.toDouble())
        put("evRangeKm", evRangeKm)
        put("fuelRangeKm", fuelRangeKm)
        put("fuelPercent", fuelPercent)
        put("totalRangeKm", totalRangeKm)
        put("battery12vVolts", battery12vVolts.toDouble())
        put("powerKw", powerKw.toDouble())
        put("instantKmPerL", instantKmPerL.toDouble())
        put("avg50KmPerL", avg50KmPerL.toDouble())
        put("consumptionKwhPer100", consumptionKwhPer100.toDouble())
        put("outsideTempC", outsideTempC)
        put("gear", gear)
        put("isCharging", isCharging)
        put("chargingPowerKw", chargingPowerKw.toDouble())
        put("evHevMode", evHevMode)
        put("driveMode", driveMode)
    }

    companion object {
        fun fromSnapshot(
            snapshot: VehicleSnapshot,
            timestampMs: Long = System.currentTimeMillis()
        ): AutonomySample = AutonomySample(
            timestampMs = timestampMs,
            socPercent = snapshot.socPercent,
            socExactPercent = snapshot.socExactPercent,
            evRangeKm = snapshot.evRangeKm,
            fuelRangeKm = snapshot.fuelRangeKm,
            fuelPercent = snapshot.fuelPercent,
            totalRangeKm = snapshot.totalRangeKm,
            battery12vVolts = snapshot.battery12vVolts,
            powerKw = snapshot.powerKw,
            instantKmPerL = snapshot.instantKmPerL,
            avg50KmPerL = snapshot.avg50KmPerL,
            consumptionKwhPer100 = snapshot.consumptionKwhPer100,
            outsideTempC = snapshot.outsideTempC,
            gear = snapshot.gear,
            isCharging = snapshot.isCharging,
            chargingPowerKw = snapshot.chargingPowerKw,
            evHevMode = snapshot.evHevMode,
            driveMode = snapshot.driveMode
        )

        fun fromJson(obj: JSONObject): AutonomySample = AutonomySample(
            timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
            socPercent = obj.optInt("socPercent", 0),
            socExactPercent = obj.optDouble("socExactPercent", obj.optInt("socPercent", 0).toDouble()).toFloat(),
            evRangeKm = obj.optInt("evRangeKm", 0),
            fuelRangeKm = obj.optInt("fuelRangeKm", 0),
            fuelPercent = obj.optInt("fuelPercent", 0),
            totalRangeKm = obj.optInt("totalRangeKm", 0),
            battery12vVolts = obj.optDouble("battery12vVolts", 0.0).toFloat(),
            powerKw = obj.optDouble("powerKw", 0.0).toFloat(),
            instantKmPerL = obj.optDouble("instantKmPerL", 0.0).toFloat(),
            avg50KmPerL = obj.optDouble("avg50KmPerL", 0.0).toFloat(),
            consumptionKwhPer100 = obj.optDouble("consumptionKwhPer100", 0.0).toFloat(),
            outsideTempC = obj.optInt("outsideTempC", 0),
            gear = obj.optString("gear", "P"),
            isCharging = obj.optBoolean("isCharging", false),
            chargingPowerKw = obj.optDouble("chargingPowerKw", 0.0).toFloat(),
            evHevMode = obj.optString("evHevMode", "HEV"),
            driveMode = obj.optString("driveMode", "Eco")
        )
    }
}

/**
 * Thread-safe file-backed history of vehicle autonomy & battery snapshots (max 500 entries).
 */
class AutonomyHistoryRepository(private val rootDir: File) {

    companion object {
        const val MAX_SAMPLES = 500
    }

    constructor(context: Context) : this(File(context.filesDir, "autonomy"))

    private val storageFile: File get() = File(rootDir, "autonomy_history.json")
    private var cachedSamples: MutableList<AutonomySample>? = null

    init {
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    @Synchronized
    fun recordIfChanged(
        snapshot: VehicleSnapshot,
        nowMs: Long = System.currentTimeMillis(),
        minIntervalMs: Long = 60_000L
    ): Boolean {
        val current = loadAllInternal()
        val last = current.lastOrNull()
        val shouldRecord = when {
            last == null -> true
            nowMs - last.timestampMs >= minIntervalMs -> true
            abs(snapshot.socPercent - last.socPercent) >= 1 -> true
            abs(snapshot.evRangeKm - last.evRangeKm) >= 2 -> true
            abs(snapshot.totalRangeKm - last.totalRangeKm) >= 5 -> true
            snapshot.isCharging != last.isCharging -> true
            snapshot.gear != last.gear -> true
            else -> false
        }
        if (!shouldRecord) return false
        current.add(AutonomySample.fromSnapshot(snapshot, nowMs))
        saveTrimmed(current)
        return true
    }

    @Synchronized
    fun recordSample(sample: AutonomySample) {
        val current = loadAllInternal()
        current.add(sample)
        saveTrimmed(current)
    }

    @Synchronized
    fun loadSamples(limit: Int = MAX_SAMPLES, sinceMs: Long? = null): List<AutonomySample> {
        val filtered = loadAllInternal()
            .filter { sinceMs == null || it.timestampMs >= sinceMs }
            .sortedBy { it.timestampMs }
        val safeLimit = limit.coerceIn(1, MAX_SAMPLES)
        return if (filtered.size > safeLimit) filtered.takeLast(safeLimit) else filtered
    }

    @Synchronized
    fun exportJsonObject(limit: Int = MAX_SAMPLES, sinceMs: Long? = null): JSONObject {
        val samples = loadSamples(limit = limit, sinceMs = sinceMs)
        val arr = JSONArray()
        samples.forEach { arr.put(it.toJson()) }

        val summary = JSONObject()
        if (samples.isNotEmpty()) {
            summary.put("minSoc", samples.minOf { it.socPercent })
            summary.put("maxSoc", samples.maxOf { it.socPercent })
            summary.put("avgSoc", samples.map { it.socPercent }.average())
            summary.put("minTotalRangeKm", samples.minOf { it.totalRangeKm })
            summary.put("maxTotalRangeKm", samples.maxOf { it.totalRangeKm })
            summary.put("avgEvRangeKm", samples.map { it.evRangeKm }.average())
            summary.put("avg12vVolts", samples.map { it.battery12vVolts.toDouble() }.average())
            val validKmL = samples.map { it.avg50KmPerL.toDouble() }.filter { it > 0.1 }
            summary.put("avgKmPerL", if (validKmL.isNotEmpty()) validKmL.average() else 0.0)
        } else {
            summary.put("minSoc", 0)
            summary.put("maxSoc", 0)
            summary.put("avgSoc", 0.0)
            summary.put("minTotalRangeKm", 0)
            summary.put("maxTotalRangeKm", 0)
            summary.put("avgEvRangeKm", 0.0)
            summary.put("avg12vVolts", 0.0)
            summary.put("avgKmPerL", 0.0)
        }

        return JSONObject().apply {
            put("schemaVersion", 1)
            put("exportedAtMs", System.currentTimeMillis())
            put("sampleCount", samples.size)
            put("summary", summary)
            put("samples", arr)
        }
    }

    @Synchronized
    fun exportJson(limit: Int = MAX_SAMPLES, sinceMs: Long? = null): String =
        exportJsonObject(limit = limit, sinceMs = sinceMs).toString(2)

    @Synchronized
    fun exportCsv(limit: Int = MAX_SAMPLES, sinceMs: Long? = null): String {
        val samples = loadSamples(limit = limit, sinceMs = sinceMs)
        val iso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.append('\uFEFF')
        sb.appendLine(
            listOf(
                "timestamp_ms",
                "data_hora",
                "soc_pct",
                "soc_exato_pct",
                "autonomia_ev_km",
                "autonomia_comb_km",
                "autonomia_total_km",
                "tanque_pct",
                "bateria_12v_v",
                "potencia_kw",
                "consumo_km_l",
                "media_50km_l",
                "consumo_kwh_100",
                "temp_externa_c",
                "marcha",
                "carregando",
                "potencia_carga_kw",
                "modo_energia",
                "modo_conducao"
            ).joinToString(",")
        )

        fun fmt(v: Float, decimals: Int = 2): String =
            if (v.isNaN() || v.isInfinite()) "" else String.format(Locale.US, "%.${decimals}f", v)

        fun esc(value: String): String =
            if (value.contains(',') || value.contains('"') || value.contains('\n')) {
                "\"${value.replace("\"", "\"\"")}\""
            } else {
                value
            }

        samples.forEach { s ->
            sb.appendLine(
                listOf(
                    s.timestampMs.toString(),
                    iso.format(Date(s.timestampMs)),
                    s.socPercent.toString(),
                    fmt(s.socExactPercent, 1),
                    s.evRangeKm.toString(),
                    s.fuelRangeKm.toString(),
                    s.totalRangeKm.toString(),
                    s.fuelPercent.toString(),
                    fmt(s.battery12vVolts, 2),
                    fmt(s.powerKw, 1),
                    fmt(s.instantKmPerL, 2),
                    fmt(s.avg50KmPerL, 2),
                    fmt(s.consumptionKwhPer100, 2),
                    s.outsideTempC.toString(),
                    esc(s.gear),
                    s.isCharging.toString(),
                    fmt(s.chargingPowerKw, 1),
                    esc(s.evHevMode),
                    esc(s.driveMode)
                ).joinToString(",")
            )
        }
        return sb.toString()
    }

    private fun loadAllInternal(): MutableList<AutonomySample> {
        cachedSamples?.let { return it.toMutableList() }
        val loaded = if (!storageFile.exists()) {
            mutableListOf()
        } else {
            runCatching {
                val arr = JSONArray(storageFile.readText(Charsets.UTF_8))
                MutableList(arr.length()) { AutonomySample.fromJson(arr.getJSONObject(it)) }
                    .sortedBy { it.timestampMs }
                    .toMutableList()
            }.getOrElse { mutableListOf() }
        }
        cachedSamples = loaded.toMutableList()
        return loaded
    }

    private fun saveTrimmed(samples: List<AutonomySample>) {
        if (!rootDir.exists()) rootDir.mkdirs()
        val trimmed = if (samples.size > MAX_SAMPLES) samples.takeLast(MAX_SAMPLES) else samples
        cachedSamples = trimmed.toMutableList()
        val arr = JSONArray()
        trimmed.forEach { arr.put(it.toJson()) }
        storageFile.writeText(arr.toString(), Charsets.UTF_8)
    }
}
