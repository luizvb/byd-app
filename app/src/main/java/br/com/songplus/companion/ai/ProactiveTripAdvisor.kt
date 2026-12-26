package br.com.songplus.companion.ai

import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.service.WazeRouteInfo
import br.com.songplus.companion.service.WazeRouteParser
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class EvCoverageStatus {
    EV_ONLY_SUFFICIENT,
    HYBRID_NEEDED,
    INSUFFICIENT_TOTAL,
    UNKNOWN
}

enum class AutonomyMarginStatus {
    COMFORTABLE,
    TIGHT,
    INSUFFICIENT,
    UNKNOWN
}

data class ProactiveTripBriefing(
    val destination: String?,
    val hasActiveWazeRoute: Boolean,
    val wazeSource: String,
    val routeDataFresh: Boolean,
    val etaClockText: String?,
    val remainingMinutes: Int?,
    val remainingDistanceKm: Float?,
    val evRangeKm: Int,
    val fuelRangeKm: Int,
    val totalRangeKm: Int,
    val socPercent: Int,
    val fuelPercent: Int,
    val evHevMode: String,
    val estimatedRemainingKmAfterArrival: Float?,
    val evCoverageStatus: EvCoverageStatus,
    val autonomyMarginStatus: AutonomyMarginStatus,
    val predictionBasis: String,
    val spokenSummaryPt: String,
    val capturedAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        destination?.let { put("destination", it) }
        put("hasActiveWazeRoute", hasActiveWazeRoute)
        put("wazeSource", wazeSource)
        put("routeDataFresh", routeDataFresh)
        etaClockText?.let { put("etaClockText", it) }
        remainingMinutes?.let { put("remainingMinutes", it) }
        remainingDistanceKm?.let { put("remainingDistanceKm", (it * 10f).roundToInt() / 10.0) }
        put("evRangeKm", evRangeKm)
        put("fuelRangeKm", fuelRangeKm)
        put("totalRangeKm", totalRangeKm)
        put("socPercent", socPercent)
        put("fuelPercent", fuelPercent)
        put("evHevMode", evHevMode)
        estimatedRemainingKmAfterArrival?.let { put("estimatedRemainingKmAfterArrival", (it * 10f).roundToInt() / 10.0) }
        put("evCoverageStatus", evCoverageStatus.name)
        put("autonomyMarginStatus", autonomyMarginStatus.name)
        put("predictionBasis", predictionBasis)
        put("spokenSummaryPt", spokenSummaryPt)
        put("capturedAtMs", capturedAtMs)
    }
}

data class ProactiveUpdateSnapshot(
    val destination: String?,
    val hasActiveWazeRoute: Boolean,
    val remainingMinutes: Int?,
    val etaEpochMs: Long?,
    val autonomyMarginStatus: AutonomyMarginStatus,
    val emittedAtMs: Long
) {
    companion object {
        fun fromBriefing(briefing: ProactiveTripBriefing, route: WazeRouteInfo?, nowMs: Long): ProactiveUpdateSnapshot =
            ProactiveUpdateSnapshot(
                destination = briefing.destination,
                hasActiveWazeRoute = briefing.hasActiveWazeRoute,
                remainingMinutes = briefing.remainingMinutes,
                etaEpochMs = route?.etaEpochMs,
                autonomyMarginStatus = briefing.autonomyMarginStatus,
                emittedAtMs = nowMs
            )
    }
}

/**
 * Combines live Waze route data with BYD Song Plus DM-i 2024 electric + fuel autonomy
 * to build arrival predictions and decide when Gemini Live should proactively speak.
 */
object ProactiveTripAdvisor {

    const val DEFAULT_INTERVAL_SEC = 300
    const val MIN_INTERVAL_SEC = 60
    const val MAX_INTERVAL_SEC = 1_800
    const val MIN_COOLDOWN_MS = 30_000L
    const val ETA_SHIFT_THRESHOLD_MIN = 5
    private const val FALLBACK_URBAN_SPEED_KMH = 45f

    fun buildBriefing(
        snapshot: VehicleSnapshot,
        route: WazeRouteInfo?,
        nowMs: Long = System.currentTimeMillis()
    ): ProactiveTripBriefing {
        val evKm = snapshot.evRangeKm.coerceAtLeast(0)
        val fuelKm = snapshot.fuelRangeKm.coerceAtLeast(0)
        val totalKm = if (snapshot.totalRangeKm > 0) snapshot.totalRangeKm else (evKm + fuelKm)
        val freshRoute = route?.takeIf { it.isFresh(nowMs) }
        val hasLiveRoute = freshRoute?.hasRouteData == true
        val destination = route?.destination?.trim()?.takeIf { it.isNotEmpty() }
        val source = route?.source ?: WazeRouteInfo.SOURCE_NONE
        val distKm = freshRoute?.remainingDistanceKm

        var remainingMin = freshRoute?.remainingMinutes
        var etaClock = freshRoute?.etaClockText
        val predictionBasis: String

        when {
            !etaClock.isNullOrBlank() && freshRoute?.source != WazeRouteInfo.SOURCE_INTENT_HISTORY -> {
                predictionBasis = "waze_eta"
                if (remainingMin == null) {
                    val etaEpoch = freshRoute?.etaEpochMs ?: WazeRouteParser.resolveClockToEpochMs(etaClock, nowMs)
                    val diff = ((etaEpoch - nowMs) / 60_000.0).roundToInt()
                    if (diff in 0..720) remainingMin = diff
                }
            }
            remainingMin != null -> {
                predictionBasis = "waze_duration"
                etaClock = WazeRouteParser.formatClock(nowMs + remainingMin * 60_000L)
            }
            distKm != null -> {
                predictionBasis = "distance_and_speed"
                val speed = if (snapshot.speedKmh >= 20f) {
                    (snapshot.speedKmh * 0.6f) + (FALLBACK_URBAN_SPEED_KMH * 0.4f)
                } else {
                    FALLBACK_URBAN_SPEED_KMH
                }
                val estMinutes = ((distKm / speed) * 60f).roundToInt().coerceAtLeast(1)
                remainingMin = estMinutes
                etaClock = WazeRouteParser.formatClock(nowMs + estMinutes * 60_000L)
            }
            else -> {
                predictionBasis = "none"
            }
        }

        val remainingAfterArrival: Float?
        val evCoverage: EvCoverageStatus
        val marginStatus: AutonomyMarginStatus

        if (distKm != null) {
            val spareKm = totalKm - distKm
            remainingAfterArrival = spareKm
            evCoverage = when {
                evKm >= distKm -> EvCoverageStatus.EV_ONLY_SUFFICIENT
                totalKm >= distKm -> EvCoverageStatus.HYBRID_NEEDED
                else -> EvCoverageStatus.INSUFFICIENT_TOTAL
            }
            val bufferRatio = if (distKm > 0f) spareKm / distKm else 1f
            marginStatus = when {
                spareKm < 0f -> AutonomyMarginStatus.INSUFFICIENT
                spareKm < 30f && bufferRatio < 0.25f -> AutonomyMarginStatus.TIGHT
                else -> AutonomyMarginStatus.COMFORTABLE
            }
        } else {
            remainingAfterArrival = null
            evCoverage = EvCoverageStatus.UNKNOWN
            marginStatus = when {
                totalKm <= 30 -> AutonomyMarginStatus.INSUFFICIENT
                totalKm <= 80 -> AutonomyMarginStatus.TIGHT
                else -> AutonomyMarginStatus.UNKNOWN
            }
        }

        val spoken = buildSpokenSummaryPt(
            destination = destination,
            hasActiveWazeRoute = hasLiveRoute,
            etaClock = etaClock,
            remainingMin = remainingMin,
            distKm = distKm,
            evKm = evKm,
            fuelKm = fuelKm,
            totalKm = totalKm,
            socPercent = snapshot.socPercent,
            fuelPercent = snapshot.fuelPercent,
            evCoverage = evCoverage,
            marginStatus = marginStatus
        )

        return ProactiveTripBriefing(
            destination = destination,
            hasActiveWazeRoute = hasLiveRoute,
            wazeSource = source,
            routeDataFresh = freshRoute != null,
            etaClockText = etaClock,
            remainingMinutes = remainingMin,
            remainingDistanceKm = distKm,
            evRangeKm = evKm,
            fuelRangeKm = fuelKm,
            totalRangeKm = totalKm,
            socPercent = snapshot.socPercent,
            fuelPercent = snapshot.fuelPercent,
            evHevMode = snapshot.evHevMode,
            estimatedRemainingKmAfterArrival = remainingAfterArrival,
            evCoverageStatus = evCoverage,
            autonomyMarginStatus = marginStatus,
            predictionBasis = predictionBasis,
            spokenSummaryPt = spoken,
            capturedAtMs = nowMs
        )
    }

    /**
     * Returns a short reason code when Gemini Live should proactively speak an update,
     * or `null` when nothing notable has changed yet.
     */
    fun shouldEmitProactiveUpdate(
        previous: ProactiveUpdateSnapshot?,
        current: ProactiveTripBriefing,
        currentEtaEpochMs: Long?,
        intervalSec: Int,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        if (previous == null) return "initial"

        val elapsedMs = nowMs - previous.emittedAtMs
        val newDest = current.destination
        val destChanged = !newDest.isNullOrBlank() &&
            !newDest.equals(previous.destination, ignoreCase = true)

        if (destChanged && current.hasActiveWazeRoute) {
            return "new_destination"
        }

        if (elapsedMs < MIN_COOLDOWN_MS) {
            return null
        }

        if (!previous.hasActiveWazeRoute && current.hasActiveWazeRoute) {
            return "route_started"
        }

        val escalatedRisk = (previous.autonomyMarginStatus == AutonomyMarginStatus.COMFORTABLE ||
            previous.autonomyMarginStatus == AutonomyMarginStatus.UNKNOWN) &&
            (current.autonomyMarginStatus == AutonomyMarginStatus.TIGHT ||
                current.autonomyMarginStatus == AutonomyMarginStatus.INSUFFICIENT)
        if (escalatedRisk) {
            return "autonomy_alert"
        }

        if (current.hasActiveWazeRoute && previous.etaEpochMs != null && currentEtaEpochMs != null) {
            val shiftMin = abs(currentEtaEpochMs - previous.etaEpochMs) / 60_000L
            if (shiftMin >= ETA_SHIFT_THRESHOLD_MIN) {
                return "eta_shift"
            }
        } else if (current.hasActiveWazeRoute && previous.remainingMinutes != null && current.remainingMinutes != null) {
            val shiftMin = abs(current.remainingMinutes - previous.remainingMinutes)
            if (shiftMin >= ETA_SHIFT_THRESHOLD_MIN) {
                return "eta_shift"
            }
        }

        val clampedIntervalMs = intervalSec.coerceIn(MIN_INTERVAL_SEC, MAX_INTERVAL_SEC) * 1_000L
        if (current.hasActiveWazeRoute && elapsedMs >= clampedIntervalMs) {
            return "periodic"
        }

        return null
    }

    fun buildProactiveTurnPrompt(reason: String, briefing: ProactiveTripBriefing): String = buildString {
        val label = when (reason) {
            "new_destination" -> "novo destino detectado no Waze"
            "route_started" -> "nova rota ativa detectada no Waze"
            "eta_shift" -> "previsão de chegada alterada no Waze"
            "autonomy_alert" -> "alerta de autonomia"
            "periodic" -> "atualização periódica de viagem"
            else -> "resumo proativo solicitado"
        }
        append("[ATUALIZAÇÃO PROATIVA DE ROTA · $label] ")
        append("Comunique ao motorista em 1 a 2 frases curtas, naturais e seguras os dados exatos abaixo: ")
        append(briefing.spokenSummaryPt)
        append(" Não invente números diferentes dos informados nem mencione termos técnicos como 'tool' ou 'JSON'.")
    }

    private fun buildSpokenSummaryPt(
        destination: String?,
        hasActiveWazeRoute: Boolean,
        etaClock: String?,
        remainingMin: Int?,
        distKm: Float?,
        evKm: Int,
        fuelKm: Int,
        totalKm: Int,
        socPercent: Int,
        fuelPercent: Int,
        evCoverage: EvCoverageStatus,
        marginStatus: AutonomyMarginStatus
    ): String = buildString {
        if (hasActiveWazeRoute) {
            if (!destination.isNullOrBlank()) {
                append("Indo para $destination")
            } else {
                append("Rota ativa no Waze")
            }
            if (distKm != null) {
                append(" (${formatKm(distKm)})")
            }
            if (!etaClock.isNullOrBlank()) {
                append(", chegada prevista às $etaClock")
                if (remainingMin != null) {
                    append(" (${formatDurationPt(remainingMin)})")
                }
            } else if (remainingMin != null) {
                append(", faltam cerca de ${formatDurationPt(remainingMin)}")
            }
            append(". ")
        } else if (!destination.isNullOrBlank()) {
            append("Último destino informado: $destination, mas ainda sem ETA ao vivo do Waze. ")
        } else {
            append("Nenhuma rota ativa do Waze detectada no momento. ")
        }

        append("Autonomia ativa: $evKm km no elétrico ($socPercent%) e $fuelKm km no combustível ($fuelPercent%), total de $totalKm km")
        when (evCoverage) {
            EvCoverageStatus.EV_ONLY_SUFFICIENT -> append(" — dá para chegar só no elétrico.")
            EvCoverageStatus.HYBRID_NEEDED -> {
                if (marginStatus == AutonomyMarginStatus.TIGHT) {
                    append(" — vai precisar do modo híbrido e a margem está curta.")
                } else {
                    append(" — vai usar o modo híbrido, com folga.")
                }
            }
            EvCoverageStatus.INSUFFICIENT_TOTAL -> append(" — atenção: autonomia total menor que a distância restante!")
            EvCoverageStatus.UNKNOWN -> append(".")
        }
    }

    private fun formatKm(km: Float): String {
        val rounded = (km * 10f).roundToInt() / 10f
        return if (rounded == rounded.toInt().toFloat()) {
            "${rounded.toInt()} km"
        } else {
            String.format(Locale("pt", "BR"), "%.1f km", rounded)
        }
    }

    private fun formatDurationPt(minutes: Int): String {
        val safe = minutes.coerceAtLeast(0)
        val h = safe / 60
        val m = safe % 60
        return when {
            h > 0 && m > 0 -> "${h}h${String.format(Locale.US, "%02d", m)}"
            h > 0 -> "${h}h"
            else -> "$m min"
        }
    }
}
