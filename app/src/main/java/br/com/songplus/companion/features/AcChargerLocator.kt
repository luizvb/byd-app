package br.com.songplus.companion.features

import android.content.Context
import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class AcChargerStation(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val distanceKm: Float,
    val stationPowerKw: Float,
    val effectivePowerKw: Float,
    val type2SocketCount: Int,
    val operator: String?,
    val feeTag: String?,
    val openingHours: String?,
    val estMinutesToFull: Int?
) {
    fun wazeUrl(): String =
        String.format(Locale.US, "https://waze.com/ul?ll=%.6f,%.6f&navigate=yes", latitude, longitude)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("latitude", latitude)
        put("longitude", longitude)
        put("distanceKm", distanceKm.toDouble())
        put("stationPowerKw", stationPowerKw.toDouble())
        put("effectivePowerKw", effectivePowerKw.toDouble())
        put("type2SocketCount", type2SocketCount)
        operator?.let { put("operator", it) }
        feeTag?.let { put("feeTag", it) }
        openingHours?.let { put("openingHours", it) }
        estMinutesToFull?.let { put("estMinutesToFull", it) }
    }
}

/**
 * Finds **AC Type 2 only** charging stations via OpenStreetMap Overpass API (`socket:type2`).
 *
 * Strictly enforces `CAPABILITIES_SONG_PLUS_2024.md`:
 * - DC fast-charge-only stations (CCS2 / CHAdeMO / GB/T DC without Type 2 AC) are EXCLUDED.
 * - Effective charging power is capped at 6.6 kW (Song Plus DM-i 2024 AC onboard charger limit).
 */
class AcChargerLocator(
    context: Context,
    private val prefs: AppPrefs,
    private val overpassUrl: String = "https://overpass-api.de/api/interpreter",
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val SONG_PLUS_MAX_AC_KW = 6.6f
        const val CACHE_TTL_MS = 24L * 3_600_000L
        const val DEFAULT_RADIUS_METERS = 15_000
        private const val PREF_NAME = "song_plus_ac_chargers_cache"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val cache = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    suspend fun findNearbyType2Chargers(
        latitude: Double,
        longitude: Double,
        currentSocPercent: Int,
        radiusMeters: Int = DEFAULT_RADIUS_METERS,
        forceRefresh: Boolean = false
    ): Result<List<AcChargerStation>> = withContext(Dispatchers.IO) {
        val clampedRadius = radiusMeters.coerceIn(1_000, 50_000)
        val gridKey = String.format(Locale.US, "%.2f_%.2f_%d", latitude, longitude, clampedRadius)
        val now = clockMs()

        if (!forceRefresh) {
            val cachedAt = cache.getLong("${gridKey}_ts", 0L)
            val cachedBody = cache.getString("${gridKey}_body", null)
            if (cachedBody != null && (now - cachedAt) < CACHE_TTL_MS) {
                val parsed = runCatching {
                    parseAndFilterOverpassJson(cachedBody, latitude, longitude, currentSocPercent)
                }.getOrNull()
                if (parsed != null) return@withContext Result.success(parsed)
            }
        }

        runCatching {
            val ql = buildOverpassQuery(latitude, longitude, clampedRadius)
            val encoded = URLEncoder.encode(ql, Charsets.UTF_8.name())
            val req = Request.Builder()
                .url("$overpassUrl?data=$encoded")
                .get()
                .header("User-Agent", "SongPlusCompanion/3.2 (Android DiLink 3.0)")
                .build()
            val body = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Overpass HTTP ${resp.code}")
                resp.body?.string().orEmpty()
            }
            if (body.isBlank()) error("Resposta vazia do Overpass")
            cache.edit()
                .putLong("${gridKey}_ts", now)
                .putString("${gridKey}_body", body)
                .apply()
            parseAndFilterOverpassJson(body, latitude, longitude, currentSocPercent)
        }
    }

    internal fun buildOverpassQuery(lat: Double, lon: Double, radiusMeters: Int): String =
        String.format(
            Locale.US,
            "[out:json][timeout:12];(" +
                "node[\"amenity\"=\"charging_station\"][\"socket:type2\"](around:%d,%.5f,%.5f);" +
                "way[\"amenity\"=\"charging_station\"][\"socket:type2\"](around:%d,%.5f,%.5f);" +
                ");out center tags;",
            radiusMeters, lat, lon,
            radiusMeters, lat, lon
        )

    /**
     * Pure parser that drops DC-only stations (CCS2 / CHAdeMO / GB/T DC without AC Type 2)
     * and computes ETA to 100% capped at 6.6 kW.
     */
    internal fun parseAndFilterOverpassJson(
        rawJson: String,
        originLat: Double,
        originLon: Double,
        currentSocPercent: Int
    ): List<AcChargerStation> {
        val root = JSONObject(rawJson)
        val elements = root.optJSONArray("elements") ?: return emptyList()
        val stations = mutableListOf<AcChargerStation>()
        val seenIds = mutableSetOf<String>()

        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val tags = el.optJSONObject("tags") ?: continue
            val rawType2 = tags.optString("socket:type2", "").trim().lowercase(Locale.ROOT)
            if (rawType2.isEmpty() || rawType2 == "no" || rawType2 == "0") {
                // Anti-CCS2 filter: reject stations lacking explicit AC Type 2 socket
                continue
            }
            val type2Count = rawType2.toIntOrNull()?.coerceAtLeast(1) ?: 1

            val lat = when {
                el.has("lat") -> el.optDouble("lat", Double.NaN)
                el.has("center") -> el.optJSONObject("center")?.optDouble("lat", Double.NaN) ?: Double.NaN
                else -> Double.NaN
            }
            val lon = when {
                el.has("lon") -> el.optDouble("lon", Double.NaN)
                el.has("center") -> el.optJSONObject("center")?.optDouble("lon", Double.NaN) ?: Double.NaN
                else -> Double.NaN
            }
            if (lat.isNaN() || lon.isNaN()) continue

            val id = "${el.optString("type", "n")}_${el.optLong("id", 0L)}"
            if (!seenIds.add(id)) continue

            val parsedPower = parsePowerKw(tags.optString("socket:type2:output", "")) ?: 7.0f
            val effectiveKw = minOf(parsedPower, SONG_PLUS_MAX_AC_KW)
            val distKm = (haversineMeters(originLat, originLon, lat, lon) / 1000.0).toFloat()
            val etaMin = estimateMinutesToFull(currentSocPercent, effectiveKw)
            val name = tags.optString("name", "").trim()
                .ifBlank { tags.optString("operator", "").trim() }
                .ifBlank { "Eletroposto AC Tipo 2" }

            stations.add(
                AcChargerStation(
                    id = id,
                    name = name,
                    latitude = lat,
                    longitude = lon,
                    distanceKm = distKm,
                    stationPowerKw = parsedPower,
                    effectivePowerKw = effectiveKw,
                    type2SocketCount = type2Count,
                    operator = tags.optString("operator", "").trim().takeIf { it.isNotEmpty() },
                    feeTag = tags.optString("fee", "").trim().takeIf { it.isNotEmpty() },
                    openingHours = tags.optString("opening_hours", "").trim().takeIf { it.isNotEmpty() },
                    estMinutesToFull = etaMin
                )
            )
        }

        return stations.sortedBy { it.distanceKm }
    }

    fun estimateMinutesToFull(currentSocPercent: Int, effectiveAcKw: Float): Int? {
        val soc = currentSocPercent.coerceIn(0, 100)
        if (soc >= 100) return 0
        val usableKw = effectiveAcKw.coerceIn(0.5f, SONG_PLUS_MAX_AC_KW)
        val eta = prefs.etaObc.coerceIn(0.5f, 1.0f)
        val neededKwh = ((100 - soc) / 100f) * prefs.batteryNominalKwh / eta
        return ((neededKwh / usableKw) * 60f).roundToInt().coerceAtLeast(1)
    }

    fun clearCache() {
        cache.edit().clear().apply()
    }

    private fun parsePowerKw(raw: String): Float? {
        val clean = raw.trim().lowercase(Locale.ROOT).replace(",", ".")
        if (clean.isEmpty()) return null
        val number = Regex("""(\d+(?:\.\d+)?)""").find(clean)?.groupValues?.get(1)?.toFloatOrNull() ?: return null
        return when {
            clean.contains("kw") -> number
            clean.endsWith("w") && number >= 500f -> number / 1000f
            else -> number
        }.takeIf { it in 1f..50f }
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = (lat2 - lat1) * PI / 180.0
        val dLon = (lon2 - lon1) * PI / 180.0
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(lat1 * PI / 180.0) * cos(lat2 * PI / 180.0) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2.0 * r * atan2(sqrt(a), sqrt(1.0 - a))
    }
}
