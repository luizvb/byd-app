package br.com.songplus.companion.features

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class OpenMeteoForecast(
    val latitude: Double,
    val longitude: Double,
    val currentTempC: Float,
    val currentHumidityPercent: Int,
    val currentPrecipitationMm: Float,
    val currentWeatherCode: Int,
    val currentUvIndex: Float,
    val nextHourRainProbabilityPercent: Int,
    val nextHourPrecipitationMm: Float,
    val fetchedAtMs: Long
) {
    /** True when WMO weather code indicates drizzle, rain, showers, or thunderstorm. */
    val isRainingNow: Boolean
        get() = currentPrecipitationMm >= 0.2f || currentWeatherCode in 51..67 || currentWeatherCode in 80..99

    val rainImminent: Boolean
        get() = isRainingNow || nextHourRainProbabilityPercent >= 60 || nextHourPrecipitationMm >= 0.5f

    val highUv: Boolean
        get() = currentUvIndex >= 6f
}

/**
 * Lightweight HTTP client for Open-Meteo Forecast & Elevation APIs (open-source, no API key).
 * Uses short timeouts and spatial/temporal in-memory caching to avoid unnecessary requests.
 */
class OpenMeteoClient(
    private val forecastBaseUrl: String = "https://api.open-meteo.com",
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val FORECAST_CACHE_TTL_MS = 15L * 60_000L
        const val ELEVATION_CACHE_TTL_MS = 6L * 3_600_000L
        private const val FORECAST_COORD_EPSILON_DEG = 0.03 // ~3 km

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    @Volatile
    private var cachedForecast: OpenMeteoForecast? = null

    private val elevationCacheLock = Any()
    private val elevationCache = LinkedHashMap<String, Pair<Long, List<Double>>>(16, 0.75f, true)

    suspend fun fetchForecast(
        latitude: Double,
        longitude: Double,
        forceRefresh: Boolean = false
    ): Result<OpenMeteoForecast> = withContext(Dispatchers.IO) {
        val now = clockMs()
        val existing = cachedForecast
        if (!forceRefresh && existing != null &&
            (now - existing.fetchedAtMs) < FORECAST_CACHE_TTL_MS &&
            abs(existing.latitude - latitude) < FORECAST_COORD_EPSILON_DEG &&
            abs(existing.longitude - longitude) < FORECAST_COORD_EPSILON_DEG
        ) {
            return@withContext Result.success(existing)
        }

        runCatching {
            val url = String.format(
                Locale.US,
                "%s/v1/forecast?latitude=%.4f&longitude=%.4f" +
                    "&current=temperature_2m,relative_humidity_2m,precipitation,weather_code,uv_index" +
                    "&hourly=precipitation_probability,precipitation&forecast_hours=2&timezone=auto",
                forecastBaseUrl.trimEnd('/'),
                latitude,
                longitude
            )
            val body = executeGet(url)
            val parsed = parseForecastJson(body, latitude, longitude, now)
            cachedForecast = parsed
            parsed
        }
    }

    /**
     * Fetches DEM 90m elevation values (meters) for a list of (latitude, longitude) samples.
     * Open-Meteo supports up to 100 coordinates per call; we clamp safely to 100.
     */
    suspend fun fetchElevations(
        points: List<Pair<Double, Double>>,
        forceRefresh: Boolean = false
    ): Result<List<Double>> = withContext(Dispatchers.IO) {
        if (points.isEmpty()) return@withContext Result.success(emptyList())
        val capped = points.take(100)
        val lats = capped.joinToString(",") { String.format(Locale.US, "%.4f", it.first) }
        val lons = capped.joinToString(",") { String.format(Locale.US, "%.4f", it.second) }
        val cacheKey = "$lats|$lons"
        val now = clockMs()

        if (!forceRefresh) {
            synchronized(elevationCacheLock) {
                val hit = elevationCache[cacheKey]
                if (hit != null && (now - hit.first) < ELEVATION_CACHE_TTL_MS) {
                    return@withContext Result.success(hit.second)
                }
            }
        }

        runCatching {
            val url = "${forecastBaseUrl.trimEnd('/')}/v1/elevation?latitude=$lats&longitude=$lons"
            val body = executeGet(url)
            val parsed = parseElevationJson(body)
            synchronized(elevationCacheLock) {
                elevationCache[cacheKey] = now to parsed
                while (elevationCache.size > 24) {
                    val firstKey = elevationCache.entries.first().key
                    elevationCache.remove(firstKey)
                }
            }
            parsed
        }
    }

    /** Clears in-memory caches (useful on unit tests or manual refresh). */
    fun clearCache() {
        cachedForecast = null
        synchronized(elevationCacheLock) { elevationCache.clear() }
    }

    private fun executeGet(url: String): String {
        val req = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", "SongPlusCompanion/3.2 (Android DiLink 3.0)")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Open-Meteo HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) error("Resposta vazia do Open-Meteo")
            return body
        }
    }

    internal fun parseForecastJson(
        rawJson: String,
        lat: Double,
        lon: Double,
        fetchedAtMs: Long
    ): OpenMeteoForecast {
        val root = JSONObject(rawJson)
        val current = root.optJSONObject("current") ?: error("Campo 'current' ausente no Open-Meteo")
        val hourly = root.optJSONObject("hourly")
        val probArr = hourly?.optJSONArray("precipitation_probability")
        val precipArr = hourly?.optJSONArray("precipitation")

        var maxNextProb = 0
        var maxNextPrecip = 0f
        if (probArr != null) {
            for (i in 0 until minOf(2, probArr.length())) {
                if (!probArr.isNull(i)) maxNextProb = maxOf(maxNextProb, probArr.optInt(i, 0))
            }
        }
        if (precipArr != null) {
            for (i in 0 until minOf(2, precipArr.length())) {
                if (!precipArr.isNull(i)) {
                    maxNextPrecip = maxOf(maxNextPrecip, precipArr.optDouble(i, 0.0).toFloat())
                }
            }
        }

        return OpenMeteoForecast(
            latitude = root.optDouble("latitude", lat),
            longitude = root.optDouble("longitude", lon),
            currentTempC = current.optDouble("temperature_2m", 0.0).toFloat(),
            currentHumidityPercent = current.optInt("relative_humidity_2m", 0),
            currentPrecipitationMm = current.optDouble("precipitation", 0.0).toFloat(),
            currentWeatherCode = current.optInt("weather_code", 0),
            currentUvIndex = current.optDouble("uv_index", 0.0).toFloat(),
            nextHourRainProbabilityPercent = maxNextProb.coerceIn(0, 100),
            nextHourPrecipitationMm = maxNextPrecip.coerceAtLeast(0f),
            fetchedAtMs = fetchedAtMs
        )
    }

    internal fun parseElevationJson(rawJson: String): List<Double> {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("elevation") ?: error("Campo 'elevation' ausente no Open-Meteo")
        val result = ArrayList<Double>(arr.length())
        for (i in 0 until arr.length()) {
            if (!arr.isNull(i)) result.add(arr.optDouble(i))
        }
        return result
    }
}
