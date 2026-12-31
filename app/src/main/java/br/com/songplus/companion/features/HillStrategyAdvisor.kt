package br.com.songplus.companion.features

import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class HillStrategyType {
    NONE,
    UPHILL_SAVE_BATTERY,
    DOWNHILL_REGEN
}

data class HillStrategyRecommendation(
    val type: HillStrategyType,
    val suggestedActions: List<VehicleAction>,
    val elevationDeltaM: Double,
    val distanceKm: Float?,
    val source: String,
    val headlinePt: String,
    val messagePt: String,
    val createdAtMs: Long
) {
    val hasActionableAdvice: Boolean get() = type != HillStrategyType.NONE && suggestedActions.isNotEmpty()
}

/**
 * ABRP-inspired DM-i elevation strategy for Serra do Mar / Imigrantes / Mantiqueira.
 *
 * Uses [OpenMeteoClient.fetchElevations] (90m DEM, no API key) along the route from current GPS
 * to destination, with a reactive fallback using [VehicleSnapshot.routeSlopePercent].
 */
class HillStrategyAdvisor(
    private val prefs: AppPrefs,
    private val openMeteoClient: OpenMeteoClient,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val UPHILL_GAIN_THRESHOLD_M = 300.0
        const val DOWNHILL_DROP_THRESHOLD_M = -250.0
        const val LIVE_CLIMB_SLOPE_PERCENT = 4.0f
        const val LIVE_DESCENT_SLOPE_PERCENT = -4.0f
        const val LIVE_SLOPE_SAMPLES_REQUIRED = 3
        const val ALERT_COOLDOWN_MS = 15L * 60_000L
        const val DEFAULT_LOOKAHEAD_SAMPLES = 12
    }

    private var consecutiveClimbSamples = 0
    private var consecutiveDescentSamples = 0
    private var lastUphillAlertMs = 0L
    private var lastDownhillAlertMs = 0L

    /**
     * Fetches elevation samples between current location and destination and evaluates whether
     * to recommend `SOC_TARGET_70 + HEV_MODE` (climb) or `REGEN_HIGH` (descent).
     */
    suspend fun evaluateRoute(
        startLat: Double,
        startLon: Double,
        destLat: Double,
        destLon: Double,
        snapshot: VehicleSnapshot,
        sampleCount: Int = DEFAULT_LOOKAHEAD_SAMPLES
    ): HillStrategyRecommendation? {
        if (!prefs.hillStrategyEnabled) return null
        val count = sampleCount.coerceIn(3, 40)
        val totalDistanceKm = (haversineMeters(startLat, startLon, destLat, destLon) / 1000.0).toFloat()
        if (totalDistanceKm < 2f) return evaluateWithLiveSlope(snapshot)

        val points = (0 until count).map { i ->
            val t = i.toDouble() / (count - 1).toDouble()
            val lat = startLat + (destLat - startLat) * t
            val lon = startLon + (destLon - startLon) * t
            lat to lon
        }

        val elevResult = openMeteoClient.fetchElevations(points)
        val elevations = elevResult.getOrNull()
        if (elevations.isNullOrEmpty() || elevations.size < 2) {
            return evaluateWithLiveSlope(snapshot)
        }

        return evaluateWithElevationProfile(
            snapshot = snapshot,
            elevationsM = elevations,
            distanceKmAhead = totalDistanceKm
        )
    }

    /**
     * Pure evaluator from an ordered list of elevation samples (meters).
     */
    fun evaluateWithElevationProfile(
        snapshot: VehicleSnapshot,
        elevationsM: List<Double>,
        distanceKmAhead: Float?,
        respectCooldown: Boolean = true
    ): HillStrategyRecommendation? {
        if (!prefs.hillStrategyEnabled || elevationsM.size < 2) return null
        val now = clockMs()

        val startElev = elevationsM.first()
        val maxElev = elevationsM.maxOrNull() ?: startElev
        val minElev = elevationsM.minOrNull() ?: startElev
        val netGain = maxElev - startElev
        val netDrop = minElev - maxElev

        val endElev = elevationsM.last()
        val endDelta = endElev - startElev
        val distTxt = distanceKmAhead?.let { " em %.0f km".format(Locale("pt", "BR"), it) }.orEmpty()

        // Prefer climb warning if there is a major ascent ahead from current altitude
        if (netGain >= UPHILL_GAIN_THRESHOLD_M && endDelta >= UPHILL_GAIN_THRESHOLD_M * 0.4) {
            if (respectCooldown && (now - lastUphillAlertMs) < ALERT_COOLDOWN_MS) return null
            val actions = buildList {
                if (snapshot.socTargetPercent < 70) add(VehicleAction.SOC_TARGET_70)
                if (!snapshot.evHevMode.equals("HEV", ignoreCase = true)) add(VehicleAction.HEV_MODE)
            }
            if (actions.isEmpty()) return null
            lastUphillAlertMs = now
            return HillStrategyRecommendation(
                type = HillStrategyType.UPHILL_SAVE_BATTERY,
                suggestedActions = actions,
                elevationDeltaM = netGain,
                distanceKm = distanceKmAhead,
                source = "open_meteo_elevation",
                headlinePt = "Subida de serra à frente (+${netGain.toInt()} m)",
                messagePt = "Subida forte detectada$distTxt (+${netGain.toInt()} m). Recomendo ativar Meta SoC 70% e modo HEV para preservar bateria e fôlego do motor.",
                createdAtMs = now
            )
        }

        // Major descent from current elevation (or after crest)
        val dropFromStart = minElev - startElev
        if (dropFromStart <= DOWNHILL_DROP_THRESHOLD_M || (netDrop <= DOWNHILL_DROP_THRESHOLD_M && endDelta <= DOWNHILL_DROP_THRESHOLD_M * 0.5)) {
            if (respectCooldown && (now - lastDownhillAlertMs) < ALERT_COOLDOWN_MS) return null
            val actions = buildList {
                if (!snapshot.highRegen) add(VehicleAction.REGEN_HIGH)
                if (snapshot.socTargetPercent > 0) add(VehicleAction.SOC_TARGET_OFF)
            }
            if (actions.isEmpty()) return null
            val shownDrop = if (dropFromStart <= DOWNHILL_DROP_THRESHOLD_M) dropFromStart else endDelta
            lastDownhillAlertMs = now
            return HillStrategyRecommendation(
                type = HillStrategyType.DOWNHILL_REGEN,
                suggestedActions = actions,
                elevationDeltaM = shownDrop,
                distanceKm = distanceKmAhead,
                source = "open_meteo_elevation",
                headlinePt = "Descida à frente (${shownDrop.toInt()} m)",
                messagePt = "Descida acentuada$distTxt (${shownDrop.toInt()} m). Recomendo Regeneração Elevada e desligar Meta SoC para aproveitar o freio regenerativo.",
                createdAtMs = now
            )
        }

        return null
    }

    /**
     * Reactive fallback when destination coordinates or internet are unavailable:
     * triggers on sustained [VehicleSnapshot.routeSlopePercent].
     */
    fun evaluateWithLiveSlope(snapshot: VehicleSnapshot): HillStrategyRecommendation? {
        if (!prefs.hillStrategyEnabled) return null
        val slope = snapshot.routeSlopePercent ?: run {
            consecutiveClimbSamples = 0
            consecutiveDescentSamples = 0
            return null
        }

        val now = clockMs()
        when {
            slope >= LIVE_CLIMB_SLOPE_PERCENT -> {
                consecutiveClimbSamples++
                consecutiveDescentSamples = 0
            }
            slope <= LIVE_DESCENT_SLOPE_PERCENT -> {
                consecutiveDescentSamples++
                consecutiveClimbSamples = 0
            }
            else -> {
                consecutiveClimbSamples = 0
                consecutiveDescentSamples = 0
            }
        }

        if (consecutiveClimbSamples >= LIVE_SLOPE_SAMPLES_REQUIRED &&
            (now - lastUphillAlertMs) >= ALERT_COOLDOWN_MS
        ) {
            val actions = buildList {
                if (snapshot.socTargetPercent < 70) add(VehicleAction.SOC_TARGET_70)
                if (!snapshot.evHevMode.equals("HEV", ignoreCase = true)) add(VehicleAction.HEV_MODE)
            }
            if (actions.isNotEmpty()) {
                lastUphillAlertMs = now
                consecutiveClimbSamples = 0
                return HillStrategyRecommendation(
                    type = HillStrategyType.UPHILL_SAVE_BATTERY,
                    suggestedActions = actions,
                    elevationDeltaM = abs(slope.toDouble()) * 100.0,
                    distanceKm = null,
                    source = "live_slope",
                    headlinePt = "Subida sustentada (+${"%.1f".format(Locale("pt", "BR"), slope)}%)",
                    messagePt = "Inclinação contínua detectada. Quer ativar Meta SoC 70% e modo HEV para poupar a bateria?",
                    createdAtMs = now
                )
            }
        }

        if (consecutiveDescentSamples >= LIVE_SLOPE_SAMPLES_REQUIRED &&
            (now - lastDownhillAlertMs) >= ALERT_COOLDOWN_MS
        ) {
            val actions = buildList {
                if (!snapshot.highRegen) add(VehicleAction.REGEN_HIGH)
                if (snapshot.socTargetPercent > 0) add(VehicleAction.SOC_TARGET_OFF)
            }
            if (actions.isNotEmpty()) {
                lastDownhillAlertMs = now
                consecutiveDescentSamples = 0
                return HillStrategyRecommendation(
                    type = HillStrategyType.DOWNHILL_REGEN,
                    suggestedActions = actions,
                    elevationDeltaM = slope.toDouble() * 100.0,
                    distanceKm = null,
                    source = "live_slope",
                    headlinePt = "Descida sustentada (${"%.1f".format(Locale("pt", "BR"), slope)}%)",
                    messagePt = "Aproveite a descida com Regeneração Elevada e Meta SoC desligada.",
                    createdAtMs = now
                )
            }
        }

        return null
    }

    fun resetState() {
        consecutiveClimbSamples = 0
        consecutiveDescentSamples = 0
        lastUphillAlertMs = 0L
        lastDownhillAlertMs = 0L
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
