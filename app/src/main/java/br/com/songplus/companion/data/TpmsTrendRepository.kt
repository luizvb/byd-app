package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

data class TpmsSample(
    val timestampMs: Long,
    val psiFl: Float,
    val psiFr: Float,
    val psiRl: Float,
    val psiRr: Float,
    val outsideTempC: Int? = null
) {
    fun wheel(index: Int): Float = when (index) {
        0 -> psiFl
        1 -> psiFr
        2 -> psiRl
        else -> psiRr
    }

    /** Compensates tire pressure to 25°C reference (~0.178 PSI per °C, ~1 PSI / 5.6°C). */
    fun compensatedPsiAt25C(index: Int): Float {
        val raw = wheel(index)
        val temp = outsideTempC ?: return raw
        return raw + (TpmsTrendRepository.REF_TEMP_C - temp) * TpmsTrendRepository.PSI_PER_DEG_C
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("ts", timestampMs)
        put("fl", psiFl.toDouble())
        put("fr", psiFr.toDouble())
        put("rl", psiRl.toDouble())
        put("rr", psiRr.toDouble())
        outsideTempC?.let { put("t", it) }
    }

    companion object {
        fun fromJson(obj: JSONObject): TpmsSample = TpmsSample(
            timestampMs = obj.optLong("ts", System.currentTimeMillis()),
            psiFl = obj.optDouble("fl", 0.0).toFloat(),
            psiFr = obj.optDouble("fr", 0.0).toFloat(),
            psiRl = obj.optDouble("rl", 0.0).toFloat(),
            psiRr = obj.optDouble("rr", 0.0).toFloat(),
            outsideTempC = if (obj.has("t") && !obj.isNull("t")) obj.optInt("t") else null
        )
    }
}

data class TpmsWheelTrend(
    val wheelCode: String,
    val labelPt: String,
    val currentPsi: Float,
    val compensated25cPsi: Float,
    val deltaPsiPerWeek: Float?,
    val slowLeakSuspected: Boolean
)

data class TpmsHealthReport(
    val sampleCount: Int,
    val wheels: List<TpmsWheelTrend>,
    val frontAxleDiffPsi: Float,
    val rearAxleDiffPsi: Float,
    val frontAxleAsymmetry: Boolean,
    val rearAxleAsymmetry: Boolean,
    val alertLevel: HealthAlertLevel,
    val alertsPt: List<String>
)

/**
 * Local 30-day TPMS trend tracker with outside-temperature compensation,
 * slow-puncture detection (> 2 PSI/week), and axle asymmetry alerts (> 3 PSI).
 */
class TpmsTrendRepository(private val rootDir: File) {

    companion object {
        const val RETENTION_MS = 30L * 24L * 3600_000L
        const val MAX_SAMPLES = 500
        const val REF_TEMP_C = 25.0f
        const val PSI_PER_DEG_C = 0.178f // ~1 PSI per 5.6°C
        const val SLOW_LEAK_PSI_PER_WEEK = 2.0f
        const val AXLE_ASYMMETRY_PSI = 3.0f
        const val LOW_PRESSURE_PSI = 30.0f
        private const val MIN_RECORD_INTERVAL_MS = 10L * 60_000L
        private val WHEEL_CODES = listOf("FL", "FR", "RL", "RR")
        private val WHEEL_LABELS = listOf("Diant. Esq.", "Diant. Dir.", "Tras. Esq.", "Tras. Dir.")
    }

    constructor(context: Context) : this(File(context.filesDir, "health"))

    private val storageFile: File get() = File(rootDir, "tpms_trend.json")
    private var cached: MutableList<TpmsSample>? = null

    init {
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    @Synchronized
    fun recordSample(
        tpmsPsi: List<Int>,
        outsideTempC: Int? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (tpmsPsi.size < 4) return false
        val vals = tpmsPsi.take(4).map { it.toFloat() }
        if (vals.any { !it.isFinite() || it !in 10f..65f }) return false
        return recordFloatSample(vals, outsideTempC, nowMs)
    }

    @Synchronized
    fun recordBarSample(
        tpmsBar: List<Float>,
        outsideTempC: Int? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (tpmsBar.size < 4) return false
        val psi = tpmsBar.take(4).map { it * 14.5038f }
        if (psi.any { !it.isFinite() || it !in 10f..65f }) return false
        return recordFloatSample(psi, outsideTempC, nowMs)
    }

    private fun recordFloatSample(psi: List<Float>, outsideTempC: Int?, nowMs: Long): Boolean {
        val list = loadInternal()
        val last = list.lastOrNull()
        val changed = last == null ||
            (nowMs - last.timestampMs >= MIN_RECORD_INTERVAL_MS) ||
            (0..3).any { abs(psi[it] - last.wheel(it)) >= 1.0f }
        if (!changed) return false
        list.add(TpmsSample(nowMs, psi[0], psi[1], psi[2], psi[3], outsideTempC))
        saveTrimmed(list, nowMs)
        return true
    }

    @Synchronized
    fun analyze(nowMs: Long = System.currentTimeMillis()): TpmsHealthReport? {
        val cutoff = nowMs - RETENTION_MS
        val samples = loadInternal().filter { it.timestampMs >= cutoff }
        val latest = samples.lastOrNull() ?: return null

        val alerts = mutableListOf<String>()
        val wheels = (0..3).map { idx ->
            val rate = computePsiPerWeek(samples, idx)
            val leak = rate != null && rate < -SLOW_LEAK_PSI_PER_WEEK
            val curr = latest.wheel(idx)
            val comp = latest.compensatedPsiAt25C(idx)
            if (leak && rate != null) {
                alerts.add("Possível furo lento em ${WHEEL_LABELS[idx]} (${"%.1f".format(rate)} PSI/sem, comp. 25°C).")
            } else if (curr < LOW_PRESSURE_PSI) {
                alerts.add("Pressão baixa em ${WHEEL_LABELS[idx]} (${"%.0f".format(curr)} PSI).")
            }
            TpmsWheelTrend(
                wheelCode = WHEEL_CODES[idx],
                labelPt = WHEEL_LABELS[idx],
                currentPsi = curr,
                compensated25cPsi = comp,
                deltaPsiPerWeek = rate,
                slowLeakSuspected = leak
            )
        }

        val frontDiff = abs(latest.compensatedPsiAt25C(0) - latest.compensatedPsiAt25C(1))
        val rearDiff = abs(latest.compensatedPsiAt25C(2) - latest.compensatedPsiAt25C(3))
        val frontAsym = frontDiff > AXLE_ASYMMETRY_PSI
        val rearAsym = rearDiff > AXLE_ASYMMETRY_PSI
        if (frontAsym) {
            alerts.add("Assimetria eixo dianteiro (${"%.1f".format(frontDiff)} PSI entre FL e FR).")
        }
        if (rearAsym) {
            alerts.add("Assimetria eixo traseiro (${"%.1f".format(rearDiff)} PSI entre RL e RR).")
        }

        val level = when {
            wheels.any { it.slowLeakSuspected || it.currentPsi < 26f } -> HealthAlertLevel.CRITICO
            alerts.isNotEmpty() -> HealthAlertLevel.ATENCAO
            else -> HealthAlertLevel.OK
        }

        return TpmsHealthReport(
            sampleCount = samples.size,
            wheels = wheels,
            frontAxleDiffPsi = frontDiff,
            rearAxleDiffPsi = rearDiff,
            frontAxleAsymmetry = frontAsym,
            rearAxleAsymmetry = rearAsym,
            alertLevel = level,
            alertsPt = alerts
        )
    }

    private fun computePsiPerWeek(samples: List<TpmsSample>, wheelIdx: Int): Float? {
        if (samples.size < 3) return null
        val t0 = samples.first().timestampMs
        val weekMs = 7.0 * 24.0 * 3600_000.0
        val spanWeeks = (samples.last().timestampMs - t0) / weekMs
        if (spanWeeks < 2.0 / 7.0) return null // Need at least 2 days of readings
        val xs = samples.map { (it.timestampMs - t0) / weekMs }
        val ys = samples.map { it.compensatedPsiAt25C(wheelIdx).toDouble() }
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

    private fun loadInternal(): MutableList<TpmsSample> {
        cached?.let { return it.toMutableList() }
        val loaded = if (!storageFile.exists()) {
            mutableListOf()
        } else {
            runCatching {
                val arr = JSONArray(storageFile.readText(Charsets.UTF_8))
                MutableList(arr.length()) { TpmsSample.fromJson(arr.getJSONObject(it)) }
                    .sortedBy { it.timestampMs }
                    .toMutableList()
            }.getOrElse { mutableListOf() }
        }
        cached = loaded.toMutableList()
        return loaded
    }

    private fun saveTrimmed(list: List<TpmsSample>, nowMs: Long) {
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
