package br.com.songplus.companion.launcher

import android.content.Context
import br.com.songplus.companion.data.LayoutContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class WidgetType(
    val defaultTitle: String,
    val description: String,
    val defaultSpan: Int,
    val defaultAccentHex: String
) {
    ECONOMY_ENERGY(
        defaultTitle = "Economia & Energia",
        description = "Modo Eco, consumo médio, autonomia e regeneração",
        defaultSpan = 1,
        defaultAccentHex = "#4EDEA3"
    ),
    DRIVE_MODES(
        defaultTitle = "Modos de Condução",
        description = "Eco / Normal / Sport + direção e freio",
        defaultSpan = 1,
        defaultAccentHex = "#4EDEA3"
    ),
    LANE_KEEP(
        defaultTitle = "Assistente de Faixa",
        description = "LKA / LDW / Alerta de saída de faixa",
        defaultSpan = 1,
        defaultAccentHex = "#4EDEA3"
    ),
    SENSORS(
        defaultTitle = "Sensores",
        description = "Bateria SoC, TPMS, ponto cego e estacionamento",
        defaultSpan = 1,
        defaultAccentHex = "#F59E0B"
    ),
    ALERTS(
        defaultTitle = "Alertas & ADAS",
        description = "Alerta de limite de velocidade (SLW / TSR)",
        defaultSpan = 2,
        defaultAccentHex = "#F43F5E"
    ),
    QUICK_SPLIT(
        defaultTitle = "Split Waze + YouTube",
        description = "Múltiplos presets de tela dividida livre",
        defaultSpan = 1,
        defaultAccentHex = "#38BDF8"
    ),
    AUDIO_BASS(
        defaultTitle = "Bass Booster & EQ",
        description = "Liga/desliga e ajuste rápido de grave",
        defaultSpan = 1,
        defaultAccentHex = "#A855F7"
    ),
    CLIMATE_COMFORT(
        defaultTitle = "Clima & Conforto",
        description = "Hot Day Start, bancos, cortina e Manter Wi-Fi",
        defaultSpan = 2,
        defaultAccentHex = "#06B6D4"
    ),
    TELEMETRY_TRIPS(
        defaultTitle = "Telemetria, Viagens & SOH",
        description = "Resumo de viagens, economia DM-i e saúde da bateria",
        defaultSpan = 2,
        defaultAccentHex = "#4EDEA3"
    ),
    SENTRY_DASHCAM(
        defaultTitle = "Câmeras & Dashcam (D → P)",
        description = "Gravação automática em loop ao dirigir (D → P) e biblioteca MP4",
        defaultSpan = 1,
        defaultAccentHex = "#22D3EE"
    ),
    REMOTE_CONNECTED(
        defaultTitle = "Conectado (Web / MQTT / TG)",
        description = "Painel celular local, Home Assistant e Telegram",
        defaultSpan = 1,
        defaultAccentHex = "#38BDF8"
    ),
    CARPLAY_PROJECTION(
        defaultTitle = "CarPlay / Android Auto",
        description = "Detecta e abre DiPlay, DiAuto ou CarLink na central",
        defaultSpan = 1,
        defaultAccentHex = "#818CF8"
    ),
    VOICE_MAINTENANCE(
        defaultTitle = "Voz, Backup & OTA",
        description = "Comandos PT-BR, backup JSON e checar atualizações",
        defaultSpan = 1,
        defaultAccentHex = "#FFB95F"
    )
}

data class WidgetInstance(
    val id: String = UUID.randomUUID().toString(),
    val type: WidgetType,
    var title: String = type.defaultTitle,
    var colSpan: Int = type.defaultSpan, // 1 = half width, 2 = full width
    var accentHex: String = type.defaultAccentHex
)

class WidgetRepository(context: Context) {

    private val prefs = context.getSharedPreferences("song_plus_launcher_widgets", Context.MODE_PRIVATE)

    private fun keyFor(layoutContext: LayoutContext): String {
        return when (layoutContext) {
            LayoutContext.PARKED -> "widgets_json" // backward-compatible key for PARKED
            LayoutContext.DRIVING -> "widgets_json_driving"
            LayoutContext.CHARGING -> "widgets_json_charging"
        }
    }

    fun load(layoutContext: LayoutContext = LayoutContext.PARKED): MutableList<WidgetInstance> {
        val raw = prefs.getString(keyFor(layoutContext), null)
        if (raw.isNullOrBlank()) {
            return defaultWidgets(layoutContext).also { save(it, layoutContext) }
        }
        return parseJson(raw).ifEmpty {
            defaultWidgets(layoutContext).also { save(it, layoutContext) }
        }
    }

    fun save(widgets: List<WidgetInstance>, layoutContext: LayoutContext = LayoutContext.PARKED) {
        val arr = JSONArray()
        for (w in widgets) {
            arr.put(
                JSONObject().apply {
                    put("id", w.id)
                    put("type", w.type.name)
                    put("title", w.title)
                    put("colSpan", w.colSpan.coerceIn(1, 2))
                    put("accentHex", w.accentHex)
                }
            )
        }
        prefs.edit().putString(keyFor(layoutContext), arr.toString()).apply()
    }

    fun importJson(raw: String, layoutContext: LayoutContext) {
        val parsed = parseJson(raw)
        if (parsed.isNotEmpty()) {
            save(parsed, layoutContext)
        }
    }

    fun resetToDefault(layoutContext: LayoutContext = LayoutContext.PARKED): MutableList<WidgetInstance> {
        val defaults = defaultWidgets(layoutContext)
        save(defaults, layoutContext)
        return defaults
    }

    private fun parseJson(raw: String): MutableList<WidgetInstance> {
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<WidgetInstance>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val typeName = obj.optString("type")
                val mappedName = if (typeName == "CLUSTER_CARPLAY") "CARPLAY_PROJECTION" else typeName
                val type = runCatching { WidgetType.valueOf(mappedName) }.getOrNull() ?: continue
                list.add(
                    WidgetInstance(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        type = type,
                        title = obj.optString("title", type.defaultTitle),
                        colSpan = obj.optInt("colSpan", type.defaultSpan).coerceIn(1, 2),
                        accentHex = obj.optString("accentHex", type.defaultAccentHex)
                    )
                )
            }
            list
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun defaultWidgets(layoutContext: LayoutContext): MutableList<WidgetInstance> = when (layoutContext) {
        LayoutContext.PARKED -> mutableListOf(
            WidgetInstance(type = WidgetType.ECONOMY_ENERGY, colSpan = 1),
            WidgetInstance(type = WidgetType.DRIVE_MODES, colSpan = 1),
            WidgetInstance(type = WidgetType.LANE_KEEP, colSpan = 1),
            WidgetInstance(type = WidgetType.SENSORS, colSpan = 1),
            WidgetInstance(type = WidgetType.ALERTS, colSpan = 2),
            WidgetInstance(type = WidgetType.QUICK_SPLIT, colSpan = 1),
            WidgetInstance(type = WidgetType.AUDIO_BASS, colSpan = 1)
        )
        LayoutContext.DRIVING -> mutableListOf(
            WidgetInstance(type = WidgetType.QUICK_SPLIT, colSpan = 1),
            WidgetInstance(type = WidgetType.AUDIO_BASS, colSpan = 1),
            WidgetInstance(type = WidgetType.DRIVE_MODES, colSpan = 1),
            WidgetInstance(type = WidgetType.LANE_KEEP, colSpan = 1),
            WidgetInstance(type = WidgetType.TELEMETRY_TRIPS, colSpan = 2),
            WidgetInstance(type = WidgetType.CARPLAY_PROJECTION, colSpan = 1),
            WidgetInstance(type = WidgetType.VOICE_MAINTENANCE, colSpan = 1)
        )
        LayoutContext.CHARGING -> mutableListOf(
            WidgetInstance(type = WidgetType.TELEMETRY_TRIPS, colSpan = 2),
            WidgetInstance(type = WidgetType.SENTRY_DASHCAM, colSpan = 1),
            WidgetInstance(type = WidgetType.REMOTE_CONNECTED, colSpan = 1),
            WidgetInstance(type = WidgetType.CLIMATE_COMFORT, colSpan = 2),
            WidgetInstance(type = WidgetType.VOICE_MAINTENANCE, colSpan = 1),
            WidgetInstance(type = WidgetType.AUDIO_BASS, colSpan = 1)
        )
    }
}
