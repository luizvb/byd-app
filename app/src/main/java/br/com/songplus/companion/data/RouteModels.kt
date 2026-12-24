package br.com.songplus.companion.data

import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Metric used to color the route polyline and overlay chart on the internal map.
 */
enum class RouteColorMetric(
    val labelPt: String,
    val shortLabel: String,
    val legendLow: String,
    val legendHigh: String
) {
    CONSUMPTION("Consumo", "Consumo", "Eficiente / Regen", "Alto consumo"),
    SLOPE("Inclinação (%)", "Inclinação", "Descida", "Subida íngreme"),
    POWER_KW("Potência (kW)", "Potência kW", "Regen (-kW)", "Alta potência (+kW)"),
    SPEED("Velocidade", "Velocidade", "0–40 km/h", "100+ km/h"),
    SOC("Bateria SoC", "SoC %", "Baixa", "Cheia");

    companion object {
        fun fromName(name: String?): RouteColorMetric =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: CONSUMPTION
    }
}

/**
 * Single telemetry-enriched GPS point along a recorded vehicle route.
 * Captures position, altitude, road slope/grade (% and °), optional sensor pitch/roll,
 * speed, power, battery SoC, and fuel/electric consumption (with measured vs estimated flag).
 */
data class RoutePoint(
    val timestampMs: Long,
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Float? = null,
    val altitudeM: Double? = null,
    val bearingDeg: Float? = null,
    val distanceKm: Float = 0f,
    val speedKmh: Float = 0f,
    val elevationDeltaM: Float? = null,
    val slopePercent: Float? = null,
    val slopeDegrees: Float? = null,
    val verticalSpeedMps: Float? = null,
    val pitchDegrees: Float? = null,
    val rollDegrees: Float? = null,
    val powerKw: Float? = null,
    val socExactPercent: Float? = null,
    val evRangeKm: Int? = null,
    val fuelRangeKm: Int? = null,
    val fuelLPer100Km: Float? = null,
    val kmPerL: Float? = null,
    val elecKwhPer100Km: Float? = null,
    val consumptionEstimated: Boolean = false,
    val driveMode: String? = null,
    val evHevMode: String? = null,
    val gear: String? = null,
    val highRegen: Boolean? = null,
    val outsideTempC: Int? = null,
    val acOn: Boolean? = null,
    val battery12vVolts: Float? = null
) {
    /**
     * Classifies road inclination for quick driver glance.
     */
    fun slopeCategoryPt(): String {
        val s = slopePercent ?: return "Plano / N/D"
        return when {
            s >= 8f -> "Subida íngreme"
            s >= 3f -> "Subida moderada"
            s >= 1f -> "Subida leve"
            s <= -8f -> "Descida íngreme"
            s <= -3f -> "Descida moderada"
            s <= -1f -> "Descida leve"
            else -> "Plano"
        }
    }

    fun slopeArrow(): String {
        val s = slopePercent ?: return "•"
        return when {
            s >= 1f -> "↗"
            s <= -1f -> "↘"
            else -> "→"
        }
    }

    fun formattedSlopeCompact(locale: Locale = Locale("pt", "BR")): String {
        val s = slopePercent ?: return "--"
        val sign = if (s > 0.05f) "+" else ""
        return "$sign${"%.1f".format(locale, s)}%"
    }

    fun formattedSlope(locale: Locale = Locale("pt", "BR")): String {
        val s = slopePercent ?: return "--"
        val deg = slopeDegrees ?: RouteGeometry.slopePercentToDegrees(s)
        val sign = if (s > 0.05f) "+" else ""
        return "${slopeArrow()} $sign${"%.1f".format(locale, s)}% ($sign${"%.1f".format(locale, deg)}°)"
    }

    fun formattedConsumption(showKmPerLiter: Boolean, locale: Locale = Locale("pt", "BR")): String {
        val suffix = if (consumptionEstimated) " (est.)" else ""
        return when {
            kmPerL != null && kmPerL > 0.1f && showKmPerLiter ->
                "${"%.1f".format(locale, kmPerL)} km/L$suffix"
            fuelLPer100Km != null && fuelLPer100Km > 0.1f ->
                "${"%.1f".format(locale, fuelLPer100Km)} L/100km$suffix"
            elecKwhPer100Km != null -> {
                if (elecKwhPer100Km < 0f) {
                    "Regen ${"%.1f".format(locale, abs(elecKwhPer100Km))} kWh/100$suffix"
                } else {
                    "${"%.1f".format(locale, elecKwhPer100Km)} kWh/100$suffix"
                }
            }
            powerKw != null -> {
                if (powerKw < -0.5f) "Regen ${"%.1f".format(locale, abs(powerKw))} kW"
                else "${"%.1f".format(locale, powerKw)} kW"
            }
            else -> "--"
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("ts", timestampMs)
        put("lat", latitude)
        put("lon", longitude)
        accuracyM?.let { put("acc", it.toDouble()) }
        altitudeM?.let { put("alt", it) }
        bearingDeg?.let { put("brg", it.toDouble()) }
        put("dist", distanceKm.toDouble())
        put("spd", speedKmh.toDouble())
        elevationDeltaM?.let { put("dAlt", it.toDouble()) }
        slopePercent?.let { put("slpPct", it.toDouble()) }
        slopeDegrees?.let { put("slpDeg", it.toDouble()) }
        verticalSpeedMps?.let { put("vSpd", it.toDouble()) }
        pitchDegrees?.let { put("pitch", it.toDouble()) }
        rollDegrees?.let { put("roll", it.toDouble()) }
        powerKw?.let { put("kw", it.toDouble()) }
        socExactPercent?.let { put("soc", it.toDouble()) }
        evRangeKm?.let { put("evKm", it) }
        fuelRangeKm?.let { put("fuelKm", it) }
        fuelLPer100Km?.let { put("l100", it.toDouble()) }
        kmPerL?.let { put("kmL", it.toDouble()) }
        elecKwhPer100Km?.let { put("kwh100", it.toDouble()) }
        if (consumptionEstimated) put("est", true)
        driveMode?.let { put("drv", it) }
        evHevMode?.let { put("pwr", it) }
        gear?.let { put("gear", it) }
        highRegen?.let { put("hReg", it) }
        outsideTempC?.let { put("outC", it) }
        acOn?.let { put("ac", it) }
        battery12vVolts?.let { put("v12", it.toDouble()) }
    }

    companion object {
        private fun JSONObject.optFloatOrNull(key: String): Float? =
            if (has(key) && !isNull(key)) {
                val d = optDouble(key)
                if (d.isNaN() || d.isInfinite()) null else d.toFloat()
            } else null

        private fun JSONObject.optDoubleOrNull(key: String): Double? =
            if (has(key) && !isNull(key)) {
                val d = optDouble(key)
                if (d.isNaN() || d.isInfinite()) null else d
            } else null

        private fun JSONObject.optIntOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) optInt(key) else null

        private fun JSONObject.optBoolOrNull(key: String): Boolean? =
            if (has(key) && !isNull(key)) optBoolean(key) else null

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null

        fun fromJson(obj: JSONObject): RoutePoint = RoutePoint(
            timestampMs = obj.optLong("ts", System.currentTimeMillis()),
            latitude = obj.optDouble("lat", 0.0),
            longitude = obj.optDouble("lon", 0.0),
            accuracyM = obj.optFloatOrNull("acc"),
            altitudeM = obj.optDoubleOrNull("alt"),
            bearingDeg = obj.optFloatOrNull("brg"),
            distanceKm = obj.optDouble("dist", 0.0).toFloat(),
            speedKmh = obj.optDouble("spd", 0.0).toFloat(),
            elevationDeltaM = obj.optFloatOrNull("dAlt"),
            slopePercent = obj.optFloatOrNull("slpPct"),
            slopeDegrees = obj.optFloatOrNull("slpDeg"),
            verticalSpeedMps = obj.optFloatOrNull("vSpd"),
            pitchDegrees = obj.optFloatOrNull("pitch"),
            rollDegrees = obj.optFloatOrNull("roll"),
            powerKw = obj.optFloatOrNull("kw"),
            socExactPercent = obj.optFloatOrNull("soc"),
            evRangeKm = obj.optIntOrNull("evKm"),
            fuelRangeKm = obj.optIntOrNull("fuelKm"),
            fuelLPer100Km = obj.optFloatOrNull("l100"),
            kmPerL = obj.optFloatOrNull("kmL"),
            elecKwhPer100Km = obj.optFloatOrNull("kwh100"),
            consumptionEstimated = obj.optBoolean("est", false),
            driveMode = obj.optStringOrNull("drv"),
            evHevMode = obj.optStringOrNull("pwr"),
            gear = obj.optStringOrNull("gear"),
            highRegen = obj.optBoolOrNull("hReg"),
            outsideTempC = obj.optIntOrNull("outC"),
            acOn = obj.optBoolOrNull("ac"),
            battery12vVolts = obj.optFloatOrNull("v12")
        )
    }
}

/**
 * Summary metadata for a recorded route session stored in `filesDir/routes/index.json`.
 */
data class RouteSession(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "Rota",
    val startedAtMs: Long = System.currentTimeMillis(),
    val endedAtMs: Long? = null,
    val isActive: Boolean = true,
    val tripId: String? = null,
    val pointCount: Int = 0,
    val distanceKm: Float = 0f,
    val durationSec: Int = 0,
    val elevationGainM: Float = 0f,
    val elevationLossM: Float = 0f,
    val minAltitudeM: Double? = null,
    val maxAltitudeM: Double? = null,
    val maxUphillSlopePercent: Float? = null,
    val maxDownhillSlopePercent: Float? = null,
    val avgSlopePercent: Float? = null,
    val maxSpeedKmh: Float = 0f,
    val avgSpeedKmh: Float = 0f,
    val maxPowerKw: Float? = null,
    val maxRegenKw: Float? = null,
    val startSocPercent: Float? = null,
    val endSocPercent: Float? = null,
    val avgKmPerL: Float? = null,
    val avgKwhPer100Km: Float? = null,
    val maxPitchDeg: Float? = null,
    val maxRollDeg: Float? = null
) {
    fun formattedDuration(): String {
        val total = durationSec.coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return when {
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m ${s}s"
            else -> "${s}s"
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("startedAtMs", startedAtMs)
        endedAtMs?.let { put("endedAtMs", it) }
        put("isActive", isActive)
        tripId?.let { put("tripId", it) }
        put("pointCount", pointCount)
        put("distanceKm", distanceKm.toDouble())
        put("durationSec", durationSec)
        put("elevationGainM", elevationGainM.toDouble())
        put("elevationLossM", elevationLossM.toDouble())
        minAltitudeM?.let { put("minAltitudeM", it) }
        maxAltitudeM?.let { put("maxAltitudeM", it) }
        maxUphillSlopePercent?.let { put("maxUphillSlopePercent", it.toDouble()) }
        maxDownhillSlopePercent?.let { put("maxDownhillSlopePercent", it.toDouble()) }
        avgSlopePercent?.let { put("avgSlopePercent", it.toDouble()) }
        put("maxSpeedKmh", maxSpeedKmh.toDouble())
        put("avgSpeedKmh", avgSpeedKmh.toDouble())
        maxPowerKw?.let { put("maxPowerKw", it.toDouble()) }
        maxRegenKw?.let { put("maxRegenKw", it.toDouble()) }
        startSocPercent?.let { put("startSocPercent", it.toDouble()) }
        endSocPercent?.let { put("endSocPercent", it.toDouble()) }
        avgKmPerL?.let { put("avgKmPerL", it.toDouble()) }
        avgKwhPer100Km?.let { put("avgKwhPer100Km", it.toDouble()) }
        maxPitchDeg?.let { put("maxPitchDeg", it.toDouble()) }
        maxRollDeg?.let { put("maxRollDeg", it.toDouble()) }
    }

    companion object {
        private fun JSONObject.optFloatOrNull(key: String): Float? =
            if (has(key) && !isNull(key)) {
                val d = optDouble(key)
                if (d.isNaN() || d.isInfinite()) null else d.toFloat()
            } else null

        private fun JSONObject.optDoubleOrNull(key: String): Double? =
            if (has(key) && !isNull(key)) {
                val d = optDouble(key)
                if (d.isNaN() || d.isInfinite()) null else d
            } else null

        private fun JSONObject.optLongOrNull(key: String): Long? =
            if (has(key) && !isNull(key)) optLong(key) else null

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null

        fun fromJson(obj: JSONObject): RouteSession = RouteSession(
            id = obj.optString("id", UUID.randomUUID().toString()),
            name = obj.optString("name", "Rota"),
            startedAtMs = obj.optLong("startedAtMs", System.currentTimeMillis()),
            endedAtMs = obj.optLongOrNull("endedAtMs"),
            isActive = obj.optBoolean("isActive", false),
            tripId = obj.optStringOrNull("tripId"),
            pointCount = obj.optInt("pointCount", 0),
            distanceKm = obj.optDouble("distanceKm", 0.0).toFloat(),
            durationSec = obj.optInt("durationSec", 0),
            elevationGainM = obj.optDouble("elevationGainM", 0.0).toFloat(),
            elevationLossM = obj.optDouble("elevationLossM", 0.0).toFloat(),
            minAltitudeM = obj.optDoubleOrNull("minAltitudeM"),
            maxAltitudeM = obj.optDoubleOrNull("maxAltitudeM"),
            maxUphillSlopePercent = obj.optFloatOrNull("maxUphillSlopePercent"),
            maxDownhillSlopePercent = obj.optFloatOrNull("maxDownhillSlopePercent"),
            avgSlopePercent = obj.optFloatOrNull("avgSlopePercent"),
            maxSpeedKmh = obj.optDouble("maxSpeedKmh", 0.0).toFloat(),
            avgSpeedKmh = obj.optDouble("avgSpeedKmh", 0.0).toFloat(),
            maxPowerKw = obj.optFloatOrNull("maxPowerKw"),
            maxRegenKw = obj.optFloatOrNull("maxRegenKw"),
            startSocPercent = obj.optFloatOrNull("startSocPercent"),
            endSocPercent = obj.optFloatOrNull("endSocPercent"),
            avgKmPerL = obj.optFloatOrNull("avgKmPerL"),
            avgKwhPer100Km = obj.optFloatOrNull("avgKwhPer100Km"),
            maxPitchDeg = obj.optFloatOrNull("maxPitchDeg"),
            maxRollDeg = obj.optFloatOrNull("maxRollDeg")
        )
    }
}

/**
 * Pure geometry, elevation/slope math, consumption estimation, color mapping, and GPX/JSON export.
 */
object RouteGeometry {
    private const val EARTH_RADIUS_M = 6_371_000.0
    const val MIN_SLOPE_HORIZONTAL_DIST_M = 10.0
    const val MAX_ABS_SLOPE_PERCENT = 45.0f
    const val ELEVATION_HYSTERESIS_M = 2.0

    /**
     * Great-circle distance between two coordinates in meters (Haversine formula).
     */
    fun haversineDistanceMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(rLat1) * cos(rLat2) * sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return EARTH_RADIUS_M * c
    }

    /**
     * Forward azimuth / bearing from point 1 to point 2 in degrees [0, 360).
     */
    fun bearingDegrees(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Float {
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(rLat2)
        val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLon)
        val brg = Math.toDegrees(atan2(y, x))
        return ((brg + 360.0) % 360.0).toFloat()
    }

    /**
     * Exponential Moving Average smoothing for noisy automotive GPS altitude values.
     */
    fun smoothAltitude(previousSmoothed: Double?, rawAltitude: Double, alpha: Double = 0.35): Double {
        if (previousSmoothed == null) return rawAltitude
        val a = alpha.coerceIn(0.05, 1.0)
        return previousSmoothed + a * (rawAltitude - previousSmoothed)
    }

    fun slopePercentToDegrees(slopePercent: Float): Float =
        Math.toDegrees(atan(slopePercent / 100.0)).toFloat()

    /**
     * Computes road grade (% and degrees) from elevation change and horizontal distance.
     * Returns null if horizontal distance is too short to avoid GPS vertical jitter spikes.
     */
    fun computeSlope(
        deltaAltM: Double,
        horizontalDistM: Double,
        minDistM: Double = MIN_SLOPE_HORIZONTAL_DIST_M
    ): Pair<Float, Float>? {
        if (horizontalDistM < minDistM || deltaAltM.isNaN() || horizontalDistM.isNaN()) return null
        val pct = ((deltaAltM / horizontalDistM) * 100.0)
            .toFloat()
            .coerceIn(-MAX_ABS_SLOPE_PERCENT, MAX_ABS_SLOPE_PERCENT)
        val deg = slopePercentToDegrees(pct)
        return pct to deg
    }

    /**
     * Estimates instantaneous electrical consumption in kWh/100km from power (kW) and speed (km/h).
     * Negative values represent regenerative braking recovery.
     */
    fun estimateElecKwhPer100Km(powerKw: Float?, speedKmh: Float): Float? {
        if (powerKw == null || speedKmh < 5f) return null
        return ((powerKw / speedKmh) * 100f).coerceIn(-60f, 120f)
    }

    /**
     * Estimates electrical consumption in kWh/100km between two points using exact SoC delta.
     */
    fun computeDeltaKwhPer100Km(
        prevSocPercent: Float?,
        currSocPercent: Float?,
        nominalKwh: Float,
        deltaDistKm: Float
    ): Float? {
        if (prevSocPercent == null || currSocPercent == null || deltaDistKm < 0.05f || nominalKwh <= 0f) {
            return null
        }
        val deltaKwh = ((prevSocPercent - currSocPercent) / 100f) * nominalKwh
        return ((deltaKwh / deltaDistKm) * 100f).coerceIn(-60f, 120f)
    }

    /**
     * Recomputes aggregate statistics for a session from its ordered points.
     */
    fun computeSessionStats(base: RouteSession, points: List<RoutePoint>): RouteSession {
        if (points.isEmpty()) {
            return base.copy(pointCount = 0)
        }
        val first = points.first()
        val last = points.last()
        val endMs = base.endedAtMs ?: last.timestampMs
        val durationSec = ((endMs - base.startedAtMs) / 1000L).coerceAtLeast(0L).toInt()
        val distKm = last.distanceKm.coerceAtLeast(0f)

        var gainM = 0.0
        var lossM = 0.0
        var minAlt: Double? = null
        var maxAlt: Double? = null
        var lastRefAlt: Double? = null

        var maxUpSlope: Float? = null
        var maxDownSlope: Float? = null
        var slopeSum = 0f
        var slopeCount = 0

        var maxSpeed = 0f
        var speedSum = 0f
        var maxPowerKw: Float? = null
        var maxRegenKw: Float? = null
        var maxPitch: Float? = null
        var maxRoll: Float? = null

        var kmLSum = 0f
        var kmLCount = 0
        var kwhSum = 0f
        var kwhCount = 0

        for (p in points) {
            p.altitudeM?.let { alt ->
                minAlt = if (minAlt == null) alt else min(minAlt!!, alt)
                maxAlt = if (maxAlt == null) alt else max(maxAlt!!, alt)
                if (lastRefAlt == null) {
                    lastRefAlt = alt
                } else {
                    val d = alt - lastRefAlt!!
                    if (abs(d) >= ELEVATION_HYSTERESIS_M) {
                        if (d > 0) gainM += d else lossM += abs(d)
                        lastRefAlt = alt
                    }
                }
            }

            p.slopePercent?.let { s ->
                if (maxUpSlope == null || s > maxUpSlope!!) maxUpSlope = s
                if (maxDownSlope == null || s < maxDownSlope!!) maxDownSlope = s
                slopeSum += abs(s)
                slopeCount++
            }

            if (p.speedKmh > maxSpeed) maxSpeed = p.speedKmh
            speedSum += p.speedKmh

            p.powerKw?.let { kw ->
                if (kw >= 0f) {
                    maxPowerKw = if (maxPowerKw == null) kw else max(maxPowerKw!!, kw)
                } else {
                    val regen = abs(kw)
                    maxRegenKw = if (maxRegenKw == null) regen else max(maxRegenKw!!, regen)
                }
            }

            p.pitchDegrees?.let { pitch ->
                val a = abs(pitch)
                maxPitch = if (maxPitch == null) a else max(maxPitch!!, a)
            }
            p.rollDegrees?.let { roll ->
                val a = abs(roll)
                maxRoll = if (maxRoll == null) a else max(maxRoll!!, a)
            }

            p.kmPerL?.takeIf { it in 0.5f..99.9f }?.let {
                kmLSum += it
                kmLCount++
            }
            p.elecKwhPer100Km?.takeIf { it in -60f..120f }?.let {
                kwhSum += it
                kwhCount++
            }
        }

        val avgSpeed = if (durationSec >= 10 && distKm > 0.05f) {
            distKm / (durationSec / 3600f)
        } else {
            speedSum / points.size
        }

        return base.copy(
            pointCount = points.size,
            distanceKm = distKm,
            durationSec = durationSec,
            elevationGainM = gainM.toFloat(),
            elevationLossM = lossM.toFloat(),
            minAltitudeM = minAlt,
            maxAltitudeM = maxAlt,
            maxUphillSlopePercent = maxUpSlope,
            maxDownhillSlopePercent = maxDownSlope,
            avgSlopePercent = if (slopeCount > 0) slopeSum / slopeCount else null,
            maxSpeedKmh = maxSpeed,
            avgSpeedKmh = avgSpeed,
            maxPowerKw = maxPowerKw,
            maxRegenKw = maxRegenKw,
            startSocPercent = first.socExactPercent ?: base.startSocPercent,
            endSocPercent = last.socExactPercent ?: base.endSocPercent,
            avgKmPerL = if (kmLCount > 0) kmLSum / kmLCount else null,
            avgKwhPer100Km = if (kwhCount > 0) kwhSum / kwhCount else null,
            maxPitchDeg = maxPitch,
            maxRollDeg = maxRoll
        )
    }

    /**
     * Maps a route point to an Ocean Spatial palette color (#22D3EE cyan, #34D399 mint, #38BDF8 cruise blue, #F59E0B amber).
     */
    fun colorForOceanPoint(point: RoutePoint, metric: RouteColorMetric): Int {
        val cyan = Color.parseColor("#22D3EE")
        val mint = Color.parseColor("#34D399")
        val cruiseBlue = Color.parseColor("#38BDF8")
        val amber = Color.parseColor("#F59E0B")
        val coral = Color.parseColor("#FB7185")
        return when (metric) {
            RouteColorMetric.CONSUMPTION -> when {
                (point.elecKwhPer100Km != null && point.elecKwhPer100Km < -0.5f) ||
                    (point.powerKw != null && point.powerKw < -1.5f) -> cyan
                point.kmPerL != null && point.kmPerL > 0.1f -> when {
                    point.kmPerL >= 18.5f -> mint
                    point.kmPerL >= 12.5f -> cruiseBlue
                    point.kmPerL >= 9.5f -> amber
                    else -> coral
                }
                point.elecKwhPer100Km != null -> when {
                    point.elecKwhPer100Km <= 14.5f -> mint
                    point.elecKwhPer100Km <= 21f -> cruiseBlue
                    point.elecKwhPer100Km <= 27f -> amber
                    else -> coral
                }
                point.powerKw != null -> when {
                    point.powerKw <= 16f -> mint
                    point.powerKw <= 38f -> cruiseBlue
                    else -> amber
                }
                else -> cyan
            }
            RouteColorMetric.SLOPE -> {
                val s = point.slopePercent ?: return cruiseBlue
                when {
                    s <= -1.5f -> cyan
                    s < 2.5f -> mint
                    s < 6f -> amber
                    else -> coral
                }
            }
            RouteColorMetric.POWER_KW -> {
                val kw = point.powerKw ?: return cruiseBlue
                when {
                    kw < -1f -> cyan
                    kw <= 18f -> mint
                    kw <= 42f -> cruiseBlue
                    else -> amber
                }
            }
            RouteColorMetric.SPEED -> {
                val sp = point.speedKmh
                when {
                    sp < 30f -> cyan
                    sp < 70f -> mint
                    sp < 100f -> cruiseBlue
                    else -> amber
                }
            }
            RouteColorMetric.SOC -> {
                val soc = point.socExactPercent ?: return cyan
                when {
                    soc >= 55f -> mint
                    soc >= 30f -> cyan
                    soc >= 18f -> amber
                    else -> coral
                }
            }
        }
    }

    /**
     * Maps a route point to an ARGB color for the selected visualization metric.
     */
    fun colorForPoint(point: RoutePoint, metric: RouteColorMetric): Int {
        return when (metric) {
            RouteColorMetric.CONSUMPTION -> {
                when {
                    // Regen / negative power or negative kWh/100km -> electric cyan
                    (point.elecKwhPer100Km != null && point.elecKwhPer100Km < -0.5f) ||
                        (point.powerKw != null && point.powerKw < -1.5f) -> Color.parseColor("#38BDF8")
                    // Fuel economy available
                    point.kmPerL != null && point.kmPerL > 0.1f -> when {
                        point.kmPerL >= 20f -> Color.parseColor("#22C55E")
                        point.kmPerL >= 14f -> Color.parseColor("#84CC16")
                        point.kmPerL >= 10f -> Color.parseColor("#F59E0B")
                        else -> Color.parseColor("#F43F5E")
                    }
                    // Electric consumption (kWh/100km)
                    point.elecKwhPer100Km != null -> when {
                        point.elecKwhPer100Km <= 13f -> Color.parseColor("#22C55E")
                        point.elecKwhPer100Km <= 18f -> Color.parseColor("#84CC16")
                        point.elecKwhPer100Km <= 25f -> Color.parseColor("#F59E0B")
                        else -> Color.parseColor("#F43F5E")
                    }
                    // Fallback by power kW
                    point.powerKw != null -> when {
                        point.powerKw <= 15f -> Color.parseColor("#22C55E")
                        point.powerKw <= 40f -> Color.parseColor("#F59E0B")
                        else -> Color.parseColor("#F43F5E")
                    }
                    else -> Color.parseColor("#38BDF8")
                }
            }

            RouteColorMetric.SLOPE -> {
                val s = point.slopePercent ?: return Color.parseColor("#75777D")
                when {
                    s <= -7f -> Color.parseColor("#38BDF8")   // steep downhill (high regen)
                    s <= -2.5f -> Color.parseColor("#38BDF8") // moderate downhill
                    s < 2.5f -> Color.parseColor("#22C55E")   // flat
                    s < 6f -> Color.parseColor("#F59E0B")     // moderate uphill
                    s < 10f -> Color.parseColor("#F97316")    // strong uphill
                    else -> Color.parseColor("#F43F5E")       // steep uphill
                }
            }

            RouteColorMetric.POWER_KW -> {
                val kw = point.powerKw ?: return Color.parseColor("#75777D")
                when {
                    kw < -10f -> Color.parseColor("#38BDF8")
                    kw < -1f -> Color.parseColor("#38BDF8")
                    kw <= 15f -> Color.parseColor("#22C55E")
                    kw <= 45f -> Color.parseColor("#F59E0B")
                    else -> Color.parseColor("#F43F5E")
                }
            }

            RouteColorMetric.SPEED -> {
                val sp = point.speedKmh
                when {
                    sp < 25f -> Color.parseColor("#38BDF8")
                    sp < 60f -> Color.parseColor("#22C55E")
                    sp < 95f -> Color.parseColor("#F59E0B")
                    else -> Color.parseColor("#F43F5E")
                }
            }

            RouteColorMetric.SOC -> {
                val soc = point.socExactPercent ?: return Color.parseColor("#75777D")
                when {
                    soc >= 60f -> Color.parseColor("#22C55E")
                    soc >= 35f -> Color.parseColor("#84CC16")
                    soc >= 20f -> Color.parseColor("#F59E0B")
                    else -> Color.parseColor("#F43F5E")
                }
            }
        }
    }

    /**
     * Generates a GPX 1.1 XML string with BYD Song Plus DM-i extensions (slope, kW, SoC, consumption).
     */
    fun exportToGpx(session: RouteSession, points: List<RoutePoint>): String {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val sb = StringBuilder()
        sb.appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        sb.appendLine("""<gpx version="1.1" creator="Song Plus Companion" xmlns="http://www.topografix.com/GPX/1/1" xmlns:byd="http://songplus.local/gpx/1">""")
        sb.appendLine("  <metadata>")
        sb.appendLine("    <name>${xmlEscape(session.name)}</name>")
        sb.appendLine("    <time>${iso.format(Date(session.startedAtMs))}</time>")
        sb.appendLine("  </metadata>")
        sb.appendLine("  <trk>")
        sb.appendLine("    <name>${xmlEscape(session.name)}</name>")
        sb.appendLine("    <trkseg>")
        for (p in points) {
            sb.appendLine("""      <trkpt lat="${String.format(Locale.US, "%.7f", p.latitude)}" lon="${String.format(Locale.US, "%.7f", p.longitude)}">""")
            p.altitudeM?.let { sb.appendLine("        <ele>${String.format(Locale.US, "%.2f", it)}</ele>") }
            sb.appendLine("        <time>${iso.format(Date(p.timestampMs))}</time>")
            sb.appendLine("        <extensions>")
            sb.appendLine("          <byd:speedKmh>${String.format(Locale.US, "%.1f", p.speedKmh)}</byd:speedKmh>")
            p.slopePercent?.let { sb.appendLine("          <byd:slopePercent>${String.format(Locale.US, "%.2f", it)}</byd:slopePercent>") }
            p.slopeDegrees?.let { sb.appendLine("          <byd:slopeDegrees>${String.format(Locale.US, "%.2f", it)}</byd:slopeDegrees>") }
            p.pitchDegrees?.let { sb.appendLine("          <byd:pitchDegrees>${String.format(Locale.US, "%.2f", it)}</byd:pitchDegrees>") }
            p.rollDegrees?.let { sb.appendLine("          <byd:rollDegrees>${String.format(Locale.US, "%.2f", it)}</byd:rollDegrees>") }
            p.powerKw?.let { sb.appendLine("          <byd:powerKw>${String.format(Locale.US, "%.1f", it)}</byd:powerKw>") }
            p.socExactPercent?.let { sb.appendLine("          <byd:socPercent>${String.format(Locale.US, "%.1f", it)}</byd:socPercent>") }
            p.kmPerL?.let { sb.appendLine("          <byd:kmPerL>${String.format(Locale.US, "%.2f", it)}</byd:kmPerL>") }
            p.fuelLPer100Km?.let { sb.appendLine("          <byd:fuelLPer100Km>${String.format(Locale.US, "%.2f", it)}</byd:fuelLPer100Km>") }
            p.elecKwhPer100Km?.let { sb.appendLine("          <byd:elecKwhPer100Km>${String.format(Locale.US, "%.2f", it)}</byd:elecKwhPer100Km>") }
            p.driveMode?.let { sb.appendLine("          <byd:driveMode>${xmlEscape(it)}</byd:driveMode>") }
            p.evHevMode?.let { sb.appendLine("          <byd:evHevMode>${xmlEscape(it)}</byd:evHevMode>") }
            p.gear?.let { sb.appendLine("          <byd:gear>${xmlEscape(it)}</byd:gear>") }
            sb.appendLine("        </extensions>")
            sb.appendLine("      </trkpt>")
        }
        sb.appendLine("    </trkseg>")
        sb.appendLine("  </trk>")
        sb.appendLine("</gpx>")
        return sb.toString()
    }

    fun exportToJson(session: RouteSession, points: List<RoutePoint>): String {
        val arr = JSONArray()
        points.forEach { arr.put(it.toJson()) }
        return JSONObject().apply {
            put("schemaVersion", 1)
            put("session", session.toJson())
            put("points", arr)
        }.toString(2)
    }

    private fun xmlEscape(raw: String): String =
        raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
}
