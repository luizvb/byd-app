package br.com.songplus.companion.features

import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import org.json.JSONObject
import java.util.Locale

data class EvccSolarTip(
    val surplusKw: Float,
    val pvPowerKw: Float,
    val shouldPlugNow: Boolean,
    val headlinePt: String,
    val receivedAtMs: Long
)

/**
 * Parses MQTT payloads from `evcc` (default topic `evcc/site/pvPower` in Watts) and emits
 * actionable hints when excess residential solar power is available for AC charging.
 */
class EvccSolarAdvisor(
    private val prefs: AppPrefs,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        /** Minimum Type 2 6A @ 220V charging power threshold (~1.32 kW). */
        const val MIN_SURPLUS_KW = 1.4f
        const val DEFAULT_BASE_LOAD_KW = 0.8f
        const val MAX_DATA_AGE_MS = 10L * 60_000L
    }

    private val ptBr = Locale("pt", "BR")

    @Volatile
    private var lastPvPowerKw: Float? = null

    @Volatile
    private var lastGridExportKw: Float? = null

    @Volatile
    private var lastUpdatedMs: Long = 0L

    fun topicToSubscribe(): String = prefs.evccPvPowerTopic.trim().ifBlank { "evcc/site/pvPower" }

    /**
     * Accepts numeric Watts (`"4200"`, `"-1800"`), kW suffix (`"4.2 kW"`), or JSON payloads
     * such as `{"pvPower": 4200, "gridPower": -2500}`.
     *
     * Note: in `evcc`, negative `gridPower` indicates surplus exported to the grid.
     */
    fun onMqttPayload(topic: String, payload: String): Float? {
        val raw = payload.trim()
        if (raw.isEmpty()) return null
        val now = clockMs()

        val parsed = runCatching {
            if (raw.startsWith("{")) {
                val obj = JSONObject(raw)
                val pvW = when {
                    obj.has("pvPower") -> obj.optDouble("pvPower", Double.NaN)
                    obj.has("power") -> obj.optDouble("power", Double.NaN)
                    else -> Double.NaN
                }
                if (!pvW.isNaN()) lastPvPowerKw = (pvW / 1000.0).toFloat().coerceAtLeast(0f)
                if (obj.has("gridPower")) {
                    val gridW = obj.optDouble("gridPower", Double.NaN)
                    if (!gridW.isNaN()) {
                        lastGridExportKw = if (gridW < 0.0) (-gridW / 1000.0).toFloat() else 0f
                    }
                }
                lastUpdatedMs = now
                lastPvPowerKw
            } else {
                val isKw = raw.lowercase(Locale.ROOT).contains("kw")
                val num = Regex("""(-?\d+(?:[.,]\d+)?)""").find(raw)
                    ?.groupValues?.get(1)
                    ?.replace(",", ".")
                    ?.toFloatOrNull() ?: return null
                val kw = if (isKw) num else num / 1000f
                if (topic.contains("gridPower", ignoreCase = true)) {
                    lastGridExportKw = if (kw < 0f) -kw else 0f
                } else {
                    lastPvPowerKw = kw.coerceAtLeast(0f)
                }
                lastUpdatedMs = now
                kw
            }
        }.getOrNull()

        return parsed
    }

    /**
     * Evaluates whether to display a solar charging suggestion.
     */
    fun evaluate(
        snapshot: VehicleSnapshot,
        estimatedBaseLoadKw: Float = DEFAULT_BASE_LOAD_KW
    ): EvccSolarTip? {
        val now = clockMs()
        if (lastUpdatedMs <= 0L || (now - lastUpdatedMs) > MAX_DATA_AGE_MS) return null
        val pvKw = lastPvPowerKw ?: 0f
        val surplusKw = lastGridExportKw ?: (pvKw - estimatedBaseLoadKw).coerceAtLeast(0f)

        val shouldPlug = surplusKw >= MIN_SURPLUS_KW &&
            !snapshot.isCharging &&
            snapshot.socPercent < 95 &&
            snapshot.gear.equals("P", ignoreCase = true)

        val fmtSurplus = "%.1f".format(ptBr, surplusKw)
        val headline = when {
            shouldPlug -> "☀️ Sobrando $fmtSurplus kW solares — plugue agora (R$ 0,00/kWh)"
            snapshot.isCharging && surplusKw >= 0.3f -> "☀️ Carregando com apoio solar ($fmtSurplus kW excedente)"
            pvKw > 0.2f -> "☀️ Geração solar: ${"%.1f".format(ptBr, pvKw)} kW"
            else -> return null
        }

        return EvccSolarTip(
            surplusKw = surplusKw,
            pvPowerKw = pvKw,
            shouldPlugNow = shouldPlug,
            headlinePt = headline,
            receivedAtMs = lastUpdatedMs
        )
    }

    fun reset() {
        lastPvPowerKw = null
        lastGridExportKw = null
        lastUpdatedMs = 0L
    }
}
