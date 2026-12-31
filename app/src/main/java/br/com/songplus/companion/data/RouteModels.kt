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
    /** Recommended sliding-window baseline for automotive GPS grade to avoid ±30% jitter spikes. */
    const val SLIDING_SLOPE_MIN_DIST_M = 50.0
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
    fun smoothAltitude(previousSmoothed: Double?, rawAltitude: Double, alpha: Double = 0.25): Double {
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
     * Pure-Kotlin Ramer-Douglas-Peucker simplification for map polyline rendering (zero Play Services).
     * Always preserves start and end points.
     */
    fun simplifyRdp(points: List<RoutePoint>, epsilonMeters: Double): List<RoutePoint> {
        if (points.size <= 2 || epsilonMeters <= 0.0) return points
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.lastIndex] = true

        // Iterative stack prevents StackOverflowError on long highway drives
        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.addLast(0 to points.lastIndex)

        while (stack.isNotEmpty()) {
            val (start, end) = stack.removeLast()
            if (end - start <= 1) continue
            val a = points[start]
            val b = points[end]
            var maxDist = -1.0
            var splitIdx = -1
            for (i in (start + 1) until end) {
                val d = perpendicularDistanceMeters(points[i], a, b)
                if (d > maxDist) {
                    maxDist = d
                    splitIdx = i
                }
            }
            if (maxDist > epsilonMeters && splitIdx > start && splitIdx < end) {
                keep[splitIdx] = true
                stack.addLast(start to splitIdx)
                stack.addLast(splitIdx to end)
            }
        }

        val out = ArrayList<RoutePoint>()
        for (i in points.indices) {
            if (keep[i]) out.add(points[i])
        }
        return out
    }

    private fun perpendicularDistanceMeters(p: RoutePoint, a: RoutePoint, b: RoutePoint): Double {
        val midLatRad = Math.toRadians((a.latitude + b.latitude) * 0.5)
        val mPerDegLat = 111_132.92
        val mPerDegLon = 111_412.84 * cos(midLatRad)
        val ax = a.longitude * mPerDegLon
        val ay = a.latitude * mPerDegLat
        val bx = b.longitude * mPerDegLon
        val by = b.latitude * mPerDegLat
        val px = p.longitude * mPerDegLon
        val py = p.latitude * mPerDegLat
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-6) return sqrt((px - ax) * (px - ax) + (py - ay) * (py - ay))
        val t = (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0.0, 1.0)
        val projX = ax + t * dx
        val projY = ay + t * dy
        return sqrt((px - projX) * (px - projX) + (py - projY) * (py - projY))
    }

    /**
     * Recomputes aggregate statistics for a session from its ordered points.
     * Uses distance-weighted harmonic mean for km/L and distance-weighted mean for kWh/100km
     * so low-speed/idle stops don't distort trip fuel economy.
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

        var kmLWeightedDist = 0.0
        var kmLLitersSum = 0.0
        var kmLSumFallback = 0.0
        var kmLCount = 0

        var kwhWeightedDist = 0.0
        var kwhEnergySum = 0.0
        var kwhSumFallback = 0.0
        var kwhCount = 0

        var prevDistKm = points.first().distanceKm

        for (i in points.indices) {
            val p = points[i]
            val segDistKm = if (i == 0) 0.0 else (p.distanceKm - prevDistKm).toDouble().coerceAtLeast(0.0)
            prevDistKm = p.distanceKm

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

            p.kmPerL?.takeIf { it.isFinite() && it in 0.5f..99.9f }?.let { kmL ->
                kmLSumFallback += kmL
                kmLCount++
                if (segDistKm > 0.001) {
                    kmLWeightedDist += segDistKm
                    kmLLitersSum += segDistKm / kmL
                }
            }
            p.elecKwhPer100Km?.takeIf { it.isFinite() && it in -60f..120f }?.let { kwh100 ->
                kwhSumFallback += kwh100
                kwhCount++
                if (segDistKm > 0.001) {
                    kwhWeightedDist += segDistKm
                    kwhEnergySum += kwh100 * segDistKm
                }
            }
        }

        val avgSpeed = if (durationSec >= 10 && distKm > 0.05f) {
            distKm / (durationSec / 3600f)
        } else {
            speedSum / points.size
        }

        val avgKmPerL = when {
            kmLWeightedDist > 0.01 && kmLLitersSum > 1e-5 -> (kmLWeightedDist / kmLLitersSum).toFloat().coerceIn(0.5f, 99.9f)
            kmLCount > 0 -> (kmLSumFallback / kmLCount).toFloat()
            else -> null
        }
        val avgKwhPer100 = when {
            kwhWeightedDist > 0.01 -> (kwhEnergySum / kwhWeightedDist).toFloat()
            kwhCount > 0 -> (kwhSumFallback / kwhCount).toFloat()
            else -> null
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
            avgKmPerL = avgKmPerL,
            avgKwhPer100Km = avgKwhPer100,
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
                    (point.elecKwhPer100Km != null && point.elecKwhPer100Km < -0.5f) ||
                        (point.powerKw != null && point.powerKw < -1.5f) -> Color.parseColor("#38BDF8")
                    point.kmPerL != null && point.kmPerL > 0.1f -> when {
                        point.kmPerL >= 20f -> Color.parseColor("#22C55E")
                        point.kmPerL >= 14f -> Color.parseColor("#84CC16")
                        point.kmPerL >= 10f -> Color.parseColor("#F59E0B")
                        else -> Color.parseColor("#F43F5E")
                    }
                    point.elecKwhPer100Km != null -> when {
                        point.elecKwhPer100Km <= 13f -> Color.parseColor("#22C55E")
                        point.elecKwhPer100Km <= 18f -> Color.parseColor("#84CC16")
                        point.elecKwhPer100Km <= 25f -> Color.parseColor("#F59E0B")
                        else -> Color.parseColor("#F43F5E")
                    }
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
                    s <= -7f -> Color.parseColor("#38BDF8")
                    s <= -2.5f -> Color.parseColor("#38BDF8")
                    s < 2.5f -> Color.parseColor("#22C55E")
                    s < 6f -> Color.parseColor("#F59E0B")
                    s < 10f -> Color.parseColor("#F97316")
                    else -> Color.parseColor("#F43F5E")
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
     * Generates a NaN/Infinity-safe GPX 1.1 XML string with BYD Song Plus DM-i extensions.
     */
    fun exportToGpx(session: RouteSession, points: List<RoutePoint>): String {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        fun fmtF(v: Float, dec: Int): String? =
            if (v.isFinite()) String.format(Locale.US, "%.${dec}f", v) else null
        fun fmtD(v: Double, dec: Int): String? =
            if (v.isFinite()) String.format(Locale.US, "%.${dec}f", v) else null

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
            if (!p.latitude.isFinite() || !p.longitude.isFinite()) continue
            sb.appendLine("""      <trkpt lat="${fmtD(p.latitude, 7)}" lon="${fmtD(p.longitude, 7)}">""")
            p.altitudeM?.let { fmtD(it, 2) }?.let { sb.appendLine("        <ele>$it</ele>") }
            sb.appendLine("        <time>${iso.format(Date(p.timestampMs))}</time>")
            sb.appendLine("        <extensions>")
            fmtF(p.speedKmh, 1)?.let { sb.appendLine("          <byd:speedKmh>$it</byd:speedKmh>") }
            p.slopePercent?.let { fmtF(it, 2) }?.let { sb.appendLine("          <byd:slopePercent>$it</byd:slopePercent>") }
            p.slopeDegrees?.let { fmtF(it, 2) }?.let { sb.appendLine("          <byd:slopeDegrees>$it</byd:slopeDegrees>") }
            p.pitchDegrees?.let { fmtF(it, 2) }?.let { sb.appendLine("          <byd:pitchDegrees>$it</byd:pitchDegrees>") }
            p.rollDegrees?.let { fmtF(it, 2) }?.let { sb.appendLine("          <byd:rollDegrees>$it</byd:rollDegrees>") }
            p.powerKw?.let { fmtF(it, 1) }?.let { sb.appendLine("          <byd:powerKw>$it</byd:powerKw>") }
            p.socExactPercent?.let { fmtF(it, 1) }?.let { sb.appendLine("          <byd:socPercent>$it</byd:socPercent>") }
            p.kmPerL?.let { fmtF(it, 2) }?.let { sb.appendLine("          <byd:kmPerL>$it</byd:kmPerL>") }
            p.fuelLPer100Km?.let { fmtF(it, 2) }?.let { sb.appendLine("          <byd:fuelLPer100Km>$it</byd:fuelLPer100Km>") }
            p.elecKwhPer100Km?.let { fmtF(it, 2) }?.let { sb.appendLine("          <byd:elecKwhPer100Km>$it</byd:elecKwhPer100Km>") }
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

    /**
     * Generates an RFC 7946 GeoJSON FeatureCollection with the full route LineString and
     * per-segment telemetry Features (for QGIS, MapLibre, geojson.io, etc.).
     */
    fun exportToGeoJson(session: RouteSession, points: List<RoutePoint>): String {
        val valid = points.filter { it.latitude.isFinite() && it.longitude.isFinite() }
        val features = JSONArray()

        if (valid.size >= 2) {
            val coords = JSONArray()
            valid.forEach { p ->
                val c = JSONArray()
                c.put(p.longitude)
                c.put(p.latitude)
                p.altitudeM?.takeIf { it.isFinite() }?.let { c.put(it) }
                coords.put(c)
            }
            features.put(JSONObject().apply {
                put("type", "Feature")
                put("geometry", JSONObject().apply {
                    put("type", "LineString")
                    put("coordinates", coords)
                })
                put("properties", session.toJson().apply {
                    put("kind", "route")
                })
            })

            for (i in 1 until valid.size) {
                val p0 = valid[i - 1]
                val p1 = valid[i]
                val segCoords = JSONArray().apply {
                    put(JSONArray().apply {
                        put(p0.longitude); put(p0.latitude)
                        p0.altitudeM?.takeIf { it.isFinite() }?.let { put(it) }
                    })
                    put(JSONArray().apply {
                        put(p1.longitude); put(p1.latitude)
                        p1.altitudeM?.takeIf { it.isFinite() }?.let { put(it) }
                    })
                }
                features.put(JSONObject().apply {
                    put("type", "Feature")
                    put("geometry", JSONObject().apply {
                        put("type", "LineString")
                        put("coordinates", segCoords)
                    })
                    put("properties", JSONObject().apply {
                        put("kind", "segment")
                        put("idx", i)
                        put("ts", p1.timestampMs)
                        put("speedKmh", p1.speedKmh.toDouble())
                        p1.altitudeM?.takeIf { it.isFinite() }?.let { put("elevationM", it) }
                        p1.slopePercent?.takeIf { it.isFinite() }?.let { put("slopePercent", it.toDouble()) }
                        p1.powerKw?.takeIf { it.isFinite() }?.let { put("powerKw", it.toDouble()) }
                        p1.socExactPercent?.takeIf { it.isFinite() }?.let { put("socPercent", it.toDouble()) }
                        p1.kmPerL?.takeIf { it.isFinite() }?.let { put("kmPerL", it.toDouble()) }
                        p1.elecKwhPer100Km?.takeIf { it.isFinite() }?.let { put("elecKwhPer100Km", it.toDouble()) }
                        p1.driveMode?.let { put("driveMode", it) }
                        p1.evHevMode?.let { put("evHevMode", it) }
                    })
                })
            }
        }

        return JSONObject().apply {
            put("type", "FeatureCollection")
            put("features", features)
        }.toString(2)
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

    /**
     * Recomputes sliding-window slope (≥50 m baseline) across an ordered list of points.
     */
    fun recomputeSlidingSlopes(
        points: List<RoutePoint>,
        minDistM: Double = SLIDING_SLOPE_MIN_DIST_M
    ): List<RoutePoint> {
        if (points.size < 2) return points
        val out = ArrayList<RoutePoint>(points.size)
        var refIdx = 0
        for (i in points.indices) {
            val curr = points[i]
            val currAlt = curr.altitudeM
            if (currAlt == null) {
                out.add(curr)
                continue
            }
            while (refIdx < i) {
                val ref = points[refIdx]
                val dist = haversineDistanceMeters(ref.latitude, ref.longitude, curr.latitude, curr.longitude)
                val nextDist = if (refIdx + 1 < i) {
                    haversineDistanceMeters(
                        points[refIdx + 1].latitude, points[refIdx + 1].longitude,
                        curr.latitude, curr.longitude
                    )
                } else 0.0
                if (nextDist >= minDistM) {
                    refIdx++
                } else {
                    if (dist >= minDistM && ref.altitudeM != null) {
                        val dAlt = currAlt - ref.altitudeM
                        val computed = computeSlope(dAlt, dist, minDistM)
                        val dt = ((curr.timestampMs - ref.timestampMs) / 1000.0).coerceAtLeast(0.1)
                        val dPrev = out.lastOrNull()?.altitudeM?.let { (currAlt - it).toFloat() }
                        out.add(
                            curr.copy(
                                elevationDeltaM = dPrev,
                                slopePercent = computed?.first,
                                slopeDegrees = computed?.second,
                                verticalSpeedMps = (dAlt / dt).toFloat().coerceIn(-15f, 15f)
                            )
                        )
                    } else {
                        out.add(curr)
                    }
                    break
                }
            }
            if (out.size <= i) out.add(curr)
        }
        return out
    }

    private fun xmlEscape(raw: String): String =
        raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
}

/**
 * Optional asynchronous elevation enrichment via Open-Meteo Elevation API (Copernicus GLO-90,
 * CC BY 4.0 data). Batches up to 100 coordinates per request with atomic local caching.
 * Safe to skip when offline; never blocks local GPS tracking.
 */
object OpenMeteoElevationHelper {
    private const val ENDPOINT = "https://api.open-meteo.com/v1/elevation"
    private const val MAX_BATCH = 100
    private const val TIMEOUT_MS = 8_000

    private fun cacheKey(lat: Double, lon: Double): String =
        String.format(Locale.US, "%.4f,%.4f", lat, lon)

    /**
     * Fetches DEM elevations for [points] (using [cacheFile] if available), fills `altitudeM`,
     * and recomputes ≥50 m sliding-window slopes. Returns Result with updated points.
     */
    fun enrichPointsBlocking(
        points: List<RoutePoint>,
        cacheFile: java.io.File? = null
    ): Result<List<RoutePoint>> = runCatching {
        if (points.isEmpty()) return@runCatching points
        val cache = mutableMapOf<String, Double>()
        if (cacheFile != null && cacheFile.exists()) {
            runCatching {
                val obj = JSONObject(cacheFile.readText(Charsets.UTF_8))
                obj.keys().forEach { k ->
                    val v = obj.optDouble(k)
                    if (v.isFinite()) cache[k] = v
                }
            }
        }

        val missingKeys = linkedMapOf<String, Pair<Double, Double>>()
        for (p in points) {
            if (!p.latitude.isFinite() || !p.longitude.isFinite()) continue
            val k = cacheKey(p.latitude, p.longitude)
            if (!cache.containsKey(k)) {
                missingKeys[k] = p.latitude to p.longitude
            }
        }

        var fetchedAny = false
        val entries = missingKeys.entries.toList()
        var offset = 0
        while (offset < entries.size) {
            val chunk = entries.subList(offset, minOf(offset + MAX_BATCH, entries.size))
            val lats = chunk.joinToString(",") { String.format(Locale.US, "%.5f", it.value.first) }
            val lons = chunk.joinToString(",") { String.format(Locale.US, "%.5f", it.value.second) }
            val url = java.net.URL("$ENDPOINT?latitude=$lats&longitude=$lons")
            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", "SongPlusCompanion/3.2")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Open-Meteo HTTP $code")
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val elevArr = JSONObject(body).optJSONArray("elevation")
                    ?: throw IllegalStateException("Resposta Open-Meteo sem campo elevation")
                for (i in chunk.indices) {
                    val v = elevArr.optDouble(i)
                    if (v.isFinite()) {
                        cache[chunk[i].key] = v
                        fetchedAny = true
                    }
                }
            } finally {
                conn.disconnect()
            }
            offset += MAX_BATCH
        }

        if (fetchedAny && cacheFile != null) {
            val json = JSONObject()
            cache.forEach { (k, v) -> json.put(k, v) }
            cacheFile.writeTextAtomic(json.toString())
        }

        val updated = points.map { p ->
            val dem = cache[cacheKey(p.latitude, p.longitude)]
            if (dem != null) p.copy(altitudeM = dem) else p
        }
        RouteGeometry.recomputeSlidingSlopes(updated, RouteGeometry.SLIDING_SLOPE_MIN_DIST_M)
    }
}

