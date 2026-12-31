package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs

enum class Battery12vReadingType {
    /** Resting voltage (ignition off / wake before READY DC-DC boost). */
    REST,
    /** READY / charging DC-DC active voltage (~13.2–14.5 V). */
    READY_CHARGING
}

data class Battery12vSample(
    val id: String = UUID.randomUUID().toString(),
    val timestampMs: Long,
    val volts: Float,
    val type: Battery12vReadingType,
    val outsideTempC: Int? = null,
    val gear: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestampMs", timestampMs)
        put("volts", volts.toDouble())
        put("type", type.name)
        outsideTempC?.let { put("outsideTempC", it) }
        gear?.let { put("gear", it) }
    }

    companion object {
        fun fromJson(obj: JSONObject): Battery12vSample = Battery12vSample(
            id = obj.optString("id", UUID.randomUUID().toString()),
            timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
            volts = obj.optDouble("volts", 0.0).toFloat(),
            type = runCatching { Battery12vReadingType.valueOf(obj.optString("type")) }
                .getOrDefault(Battery12vReadingType.REST),
            outsideTempC = if (obj.has("outsideTempC") && !obj.isNull("outsideTempC")) obj.optInt("outsideTempC") else null,
            gear = if (obj.has("gear") && !obj.isNull("gear")) obj.optString("gear").takeIf { it.isNotBlank() } else null
        )
    }
}

enum class HealthAlertLevel { OK, ATENCAO, CRITICO }

data class Battery12vHealthReport(
    val sampleCount14d: Int,
    val restSampleCount14d: Int,
    val readySampleCount14d: Int,
    val avgRestVolts: Float?,
    val minRestVolts: Float?,
    val avgReadyVolts: Float?,
    val restDropCountBelowThreshold: Int,
    val slopeMvPerDay: Float?,
    val alertLevel: HealthAlertLevel,
    val messagePt: String
)

/**
 * Local 14-day trend tracker for the 12V auxiliary battery of BYD Song Plus DM-i 2024.
 * Separates wake/resting readings from DC-DC READY (~13.7 V) so true battery degradation
 * isn't masked by the active inverter.
 */
class Battery12vTrendRepository(private val rootDir: File) {

    companion object {
        const val RETENTION_MS = 14L * 24L * 3600_000L
        const val MAX_SAMPLES = 1000
        const val LOW_REST_THRESHOLD_V = 12.1f
        const val CRITICAL_REST_THRESHOLD_V = 11.8f
        const val MIN_DROPS_FOR_ALERT = 3
        private const val MIN_RECORD_INTERVAL_MS = 60_000L
    }

    constructor(context: Context) : this(File(context.filesDir, "health"))

    private val storageFile: File get() = File(rootDir, "battery_12v_trend.json")
    private var cached: MutableList<Battery12vSample>? = null

    init {
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    @Synchronized
    fun recordSample(
        volts: Float,
        gear: String? = null,
        isCharging: Boolean = false,
        powerKw: Float = 0f,
        outsideTempC: Int? = null,
        isWakeReading: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!volts.isFinite() || volts !in 6.0f..16.5f) return false
        val type = classifyReading(volts, gear, isCharging, powerKw, isWakeReading)
        val list = loadInternal()
        val lastSameType = list.lastOrNull { it.type == type }
        val shouldStore = when {
            isWakeReading -> true
            lastSameType == null -> true
            nowMs - lastSameType.timestampMs >= MIN_RECORD_INTERVAL_MS -> true
            abs(volts - lastSameType.volts) >= 0.15f -> true
            else -> false
        }
        if (!shouldStore) return false
        list.add(
            Battery12vSample(
                timestampMs = nowMs,
                volts = volts,
                type = type,
                outsideTempC = outsideTempC,
                gear = gear
            )
        )
        saveTrimmed(list, nowMs)
        return true
    }

    fun classifyReading(
        volts: Float,
        gear: String?,
        isCharging: Boolean,
        powerKw: Float,
        isWakeReading: Boolean
    ): Battery12vReadingType = when {
        isWakeReading && volts < 13.0f -> Battery12vReadingType.REST
        isCharging || volts >= 13.15f -> Battery12vReadingType.READY_CHARGING
        (gear == null || gear.equals("P", ignoreCase = true)) && abs(powerKw) < 0.5f -> Battery12vReadingType.REST
        else -> Battery12vReadingType.READY_CHARGING
    }

    @Synchronized
    fun loadSamples(sinceMs: Long? = null): List<Battery12vSample> {
        val list = loadInternal()
        return if (sinceMs == null) list else list.filter { it.timestampMs >= sinceMs }
    }

    @Synchronized
    fun analyze(nowMs: Long = System.currentTimeMillis()): Battery12vHealthReport {
        val cutoff = nowMs - RETENTION_MS
        val samples = loadInternal().filter { it.timestampMs >= cutoff }
        val rest = samples.filter { it.type == Battery12vReadingType.REST }
        val ready = samples.filter { it.type == Battery12vReadingType.READY_CHARGING }

        val avgRest = if (rest.isNotEmpty()) rest.map { it.volts.toDouble() }.average().toFloat() else null
        val minRest = rest.minOfOrNull { it.volts }
        val avgReady = if (ready.isNotEmpty()) ready.map { it.volts.toDouble() }.average().toFloat() else null
        val dropCount = rest.count { it.volts < LOW_REST_THRESHOLD_V }
        val slopeMvPerDay = computeSlopeMvPerDay(rest)

        val (level, msg) = when {
            minRest != null && minRest < CRITICAL_REST_THRESHOLD_V ->
                HealthAlertLevel.CRITICO to "Bateria 12V crítica em repouso (${"%.2f".format(minRest)} V). Risco de falha na partida."
            dropCount >= MIN_DROPS_FOR_ALERT ->
                HealthAlertLevel.CRITICO to "$dropCount quedas <12,1 V nos últimos 14 dias. Avalie substituição da 12V."
            minRest != null && minRest < LOW_REST_THRESHOLD_V ->
                HealthAlertLevel.ATENCAO to "Leitura de repouso baixa (${"%.2f".format(minRest)} V < 12,1 V). Monitore nos próximos dias."
            slopeMvPerDay != null && slopeMvPerDay < -15f && rest.size >= 4 ->
                HealthAlertLevel.ATENCAO to "Tendência de queda na 12V (${"%.0f".format(slopeMvPerDay)} mV/dia em 14d)."
            rest.isEmpty() ->
                HealthAlertLevel.OK to "Sem leituras de repouso ainda (apenas READY ~13,7 V)."
            else ->
                HealthAlertLevel.OK to "Bateria 12V saudável em repouso (méd. ${"%.2f".format(avgRest)} V)."
        }

        return Battery12vHealthReport(
            sampleCount14d = samples.size,
            restSampleCount14d = rest.size,
            readySampleCount14d = ready.size,
            avgRestVolts = avgRest,
            minRestVolts = minRest,
            avgReadyVolts = avgReady,
            restDropCountBelowThreshold = dropCount,
            slopeMvPerDay = slopeMvPerDay,
            alertLevel = level,
            messagePt = msg
        )
    }

    private fun computeSlopeMvPerDay(rest: List<Battery12vSample>): Float? {
        if (rest.size < 3) return null
        val t0 = rest.first().timestampMs
        val spanDays = (rest.last().timestampMs - t0) / (24.0 * 3600_000.0)
        if (spanDays < 0.5) return null
        val xs = rest.map { (it.timestampMs - t0) / (24.0 * 3600_000.0) }
        val ys = rest.map { it.volts * 1000.0 }
        val xMean = xs.average()
        val yMean = ys.average()
        var num = 0.0
        var den = 0.0
        for (i in xs.indices) {
            val dx = xs[i] - xMean
            num += dx * (ys[i] - yMean)
            den += dx * dx
        }
        return if (den > 1e-6) (num / den).toFloat() else null
    }

    private fun loadInternal(): MutableList<Battery12vSample> {
        cached?.let { return it.toMutableList() }
        val loaded = if (!storageFile.exists()) {
            mutableListOf()
        } else {
            runCatching {
                val arr = JSONArray(storageFile.readText(Charsets.UTF_8))
                MutableList(arr.length()) { Battery12vSample.fromJson(arr.getJSONObject(it)) }
                    .sortedBy { it.timestampMs }
                    .toMutableList()
            }.getOrElse { mutableListOf() }
        }
        cached = loaded.toMutableList()
        return loaded
    }

    private fun saveTrimmed(list: List<Battery12vSample>, nowMs: Long) {
        if (!rootDir.exists()) rootDir.mkdirs()
        val cutoff = nowMs - RETENTION_MS
        val trimmed = list
            .filter { it.timestampMs >= cutoff }
            .sortedBy { it.timestampMs }
            .takeLast(MAX_SAMPLES)
        cached = trimmed.toMutableList()
        val arr = JSONArray()
        trimmed.forEach { arr.put(it.toJson()) }
        storageFile.writeTextAtomic(arr.toString())
    }
}
