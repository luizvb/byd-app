package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Crash-safe atomic text write (writes sibling `.tmp`, calls `fd.sync()`, then renames).
 */
internal fun File.writeTextAtomic(content: String) {
    parentFile?.let { if (!it.exists()) it.mkdirs() }
    val tmp = File(parentFile, "$name.tmp")
    FileOutputStream(tmp).use { out ->
        out.write(content.toByteArray(Charsets.UTF_8))
        out.flush()
        runCatching { out.fd.sync() }
    }
    if (!tmp.renameTo(this)) {
        runCatching {
            copyTo(File(parentFile, "$name.bak"), overwrite = true)
        }
        tmp.copyTo(this, overwrite = true)
        tmp.delete()
    }
}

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
 * Thread-safe, crash-safe file-backed history of vehicle autonomy & battery snapshots
 * with tiered downsampling rollups so 7d / 30d / ALL views never starve after 500 samples:
 *   - Raw tier: `autonomy_history.json` (up to [MAX_SAMPLES], pruned into hourly rollup past 7d)
 *   - Hourly tier: `autonomy_hourly.json` (90 days retention, 1 avg sample/hour)
 *   - Daily tier: `autonomy_daily.json` (long-term 1 avg sample/day)
 */
class AutonomyHistoryRepository(private val rootDir: File) {

    companion object {
        const val MAX_SAMPLES = 2000
        private const val RAW_RETENTION_MS = 7L * 24L * 3600_000L
        private const val HOURLY_RETENTION_MS = 90L * 24L * 3600_000L
        private const val HOUR_MS = 3_600_000L
        private const val DAY_MS = 24L * HOUR_MS
    }

    constructor(context: Context) : this(File(context.filesDir, "autonomy"))

    private val storageFile: File get() = File(rootDir, "autonomy_history.json")
    private val hourlyFile: File get() = File(rootDir, "autonomy_hourly.json")
    private val dailyFile: File get() = File(rootDir, "autonomy_daily.json")

    private var cachedSamples: MutableList<AutonomySample>? = null
    private var cachedHourly: MutableList<AutonomySample>? = null
    private var cachedDaily: MutableList<AutonomySample>? = null

    init {
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    @Synchronized
    fun recordIfChanged(
        snapshot: VehicleSnapshot,
        nowMs: Long = System.currentTimeMillis(),
        minIntervalMs: Long = 60_000L
    ): Boolean {
        val current = loadRawInternal()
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
        saveTrimmedAndRollup(current, nowMs)
        return true
    }

    @Synchronized
    fun recordSample(sample: AutonomySample) {
        val current = loadRawInternal()
        current.add(sample)
        saveTrimmedAndRollup(current, maxOf(sample.timestampMs, System.currentTimeMillis()))
    }

    @Synchronized
    fun loadSamples(limit: Int = MAX_SAMPLES, sinceMs: Long? = null): List<AutonomySample> {
        val raw = loadRawInternal()
        val merged: List<AutonomySample> = if (sinceMs != null && raw.isNotEmpty() && sinceMs >= raw.first().timestampMs) {
            raw.filter { it.timestampMs >= sinceMs }
        } else {
            val rawStart = raw.firstOrNull()?.timestampMs ?: Long.MAX_VALUE
            val hourly = loadTierInternal(hourlyFile, isDaily = false)
            val hourlyStart = hourly.firstOrNull()?.timestampMs ?: rawStart
            val olderDaily = loadTierInternal(dailyFile, isDaily = true)
                .filter { it.timestampMs < hourlyStart && (sinceMs == null || it.timestampMs >= sinceMs) }
            val olderHourly = hourly
                .filter { it.timestampMs < rawStart && (sinceMs == null || it.timestampMs >= sinceMs) }
            val recentRaw = raw.filter { sinceMs == null || it.timestampMs >= sinceMs }
            (olderDaily + olderHourly + recentRaw).sortedBy { it.timestampMs }
        }
        val safeLimit = limit.coerceIn(1, MAX_SAMPLES)
        return if (merged.size > safeLimit) merged.takeLast(safeLimit) else merged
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
            put("schemaVersion", 2)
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

    private fun loadRawInternal(): MutableList<AutonomySample> {
        cachedSamples?.let { return it.toMutableList() }
        val loaded = readJsonList(storageFile)
        cachedSamples = loaded.toMutableList()
        return loaded
    }

    private fun loadTierInternal(file: File, isDaily: Boolean): MutableList<AutonomySample> {
        val cached = if (isDaily) cachedDaily else cachedHourly
        if (cached != null) return cached.toMutableList()
        val loaded = readJsonList(file)
        if (isDaily) cachedDaily = loaded.toMutableList() else cachedHourly = loaded.toMutableList()
        return loaded
    }

    private fun readJsonList(file: File): MutableList<AutonomySample> {
        if (!file.exists()) return mutableListOf()
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            MutableList(arr.length()) { AutonomySample.fromJson(arr.getJSONObject(it)) }
                .sortedBy { it.timestampMs }
                .toMutableList()
        }.getOrElse { mutableListOf() }
    }

    private fun writeJsonListAtomic(file: File, items: List<AutonomySample>) {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        file.writeTextAtomic(arr.toString())
    }

    private fun saveTrimmedAndRollup(samples: List<AutonomySample>, refNowMs: Long) {
        if (!rootDir.exists()) rootDir.mkdirs()
        val sorted = samples.sortedBy { it.timestampMs }
        val rawCutoff = refNowMs - RAW_RETENTION_MS

        val overflowByCount = if (sorted.size > MAX_SAMPLES) sorted.take(sorted.size - MAX_SAMPLES) else emptyList()
        val overflowByAge = sorted.takeWhile { it.timestampMs < rawCutoff }
        val toRollup = (overflowByCount + overflowByAge).distinctBy { it.timestampMs }
        val keepRaw = if (sorted.size > MAX_SAMPLES) {
            sorted.takeLast(MAX_SAMPLES).filter { it.timestampMs >= rawCutoff }.ifEmpty { sorted.takeLast(MAX_SAMPLES) }
        } else {
            sorted.filter { it.timestampMs >= rawCutoff }.ifEmpty { sorted.takeLast(1) }
        }

        if (toRollup.isNotEmpty()) {
            val existingHourly = loadTierInternal(hourlyFile, isDaily = false)
            val mergedHourly = aggregateByBucket(existingHourly + toRollup, HOUR_MS)
            val hourlyCutoff = refNowMs - HOURLY_RETENTION_MS
            val oldHourly = mergedHourly.filter { it.timestampMs < hourlyCutoff }
            val keepHourly = mergedHourly.filter { it.timestampMs >= hourlyCutoff }
            cachedHourly = keepHourly.toMutableList()
            writeJsonListAtomic(hourlyFile, keepHourly)

            if (oldHourly.isNotEmpty()) {
                val existingDaily = loadTierInternal(dailyFile, isDaily = true)
                val mergedDaily = aggregateByBucket(existingDaily + oldHourly, DAY_MS)
                cachedDaily = mergedDaily.toMutableList()
                writeJsonListAtomic(dailyFile, mergedDaily)
            }
        }

        cachedSamples = keepRaw.toMutableList()
        writeJsonListAtomic(storageFile, keepRaw)
    }

    private fun aggregateByBucket(samples: List<AutonomySample>, bucketMs: Long): List<AutonomySample> {
        if (samples.isEmpty()) return emptyList()
        return samples.groupBy { it.timestampMs / bucketMs }
            .toSortedMap()
            .values
            .map { bucket ->
                val last = bucket.maxByOrNull { it.timestampMs } ?: bucket.last()
                val avgSocExact = bucket.map { it.socExactPercent.toDouble() }.average().toFloat()
                val avgEv = bucket.map { it.evRangeKm }.average().toInt()
                val avgFuelRange = bucket.map { it.fuelRangeKm }.average().toInt()
                val avgFuelPct = bucket.map { it.fuelPercent }.average().toInt()
                val avgTotal = bucket.map { it.totalRangeKm }.average().toInt()
                val avg12v = bucket.map { it.battery12vVolts.toDouble() }.average().toFloat()
                val avgKw = bucket.map { it.powerKw.toDouble() }.average().toFloat()
                val validInst = bucket.map { it.instantKmPerL.toDouble() }.filter { it > 0.1 }
                val valid50 = bucket.map { it.avg50KmPerL.toDouble() }.filter { it > 0.1 }
                val validElec = bucket.map { it.consumptionKwhPer100.toDouble() }.filter { it > 0.1 }
                val avgTemp = bucket.map { it.outsideTempC }.average().toInt()
                AutonomySample(
                    timestampMs = last.timestampMs,
                    socPercent = avgSocExact.toInt().coerceIn(0, 100),
                    socExactPercent = avgSocExact,
                    evRangeKm = avgEv,
                    fuelRangeKm = avgFuelRange,
                    fuelPercent = avgFuelPct,
                    totalRangeKm = avgTotal,
                    battery12vVolts = avg12v,
                    powerKw = avgKw,
                    instantKmPerL = if (validInst.isNotEmpty()) validInst.average().toFloat() else 0f,
                    avg50KmPerL = if (valid50.isNotEmpty()) valid50.average().toFloat() else 0f,
                    consumptionKwhPer100 = if (validElec.isNotEmpty()) validElec.average().toFloat() else 0f,
                    outsideTempC = avgTemp,
                    gear = last.gear,
                    isCharging = bucket.any { it.isCharging },
                    chargingPowerKw = bucket.maxOf { it.chargingPowerKw },
                    evHevMode = last.evHevMode,
                    driveMode = last.driveMode
                )
            }
    }
}
