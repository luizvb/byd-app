package br.com.songplus.companion.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Snapshot of active navigation state collected from Waze (`com.waze`) via Accessibility,
 * NotificationListener, or recent `waze_navigate` intents.
 */
data class WazeRouteInfo(
    val destination: String? = null,
    val etaClockText: String? = null,
    val etaEpochMs: Long? = null,
    val remainingMinutes: Int? = null,
    val remainingDistanceKm: Float? = null,
    val rawSnippets: List<String> = emptyList(),
    val source: String = SOURCE_NONE,
    val capturedAtMs: Long = System.currentTimeMillis()
) {
    val hasRouteData: Boolean
        get() = remainingMinutes != null || remainingDistanceKm != null || !etaClockText.isNullOrBlank()

    fun isFresh(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = DEFAULT_MAX_AGE_MS): Boolean =
        capturedAtMs > 0L && (nowMs - capturedAtMs) <= maxAgeMs

    companion object {
        const val SOURCE_NONE = "none"
        const val SOURCE_ACCESSIBILITY = "waze_accessibility"
        const val SOURCE_NOTIFICATION = "waze_notification"
        const val SOURCE_INTENT_HISTORY = "waze_intent_history"
        const val DEFAULT_MAX_AGE_MS = 180_000L
    }
}

data class LastWazeDestination(
    val query: String,
    val requestedAtMs: Long
)

/**
 * Pure parser for Waze PT-BR / EN UI texts and notification lines.
 * Extracts ETA clock time, remaining duration, remaining distance, and destination hints
 * while ignoring UI chrome and speed readouts (e.g. `60 km/h`).
 */
object WazeRouteParser {

    // Matches "1 h 25 min", "1h25min", "2h 05", "1 hr 10 min", "1 hora e 15 min"
    private val HOURS_AND_MIN_REGEX = Regex(
        """\b(\d{1,2})\s*(?:h|hr|hrs|hora|horas)\s*(?:e\s*)?(\d{1,2})\s*(?:min|mins|m|minuto|minutos)?\b""",
        RegexOption.IGNORE_CASE
    )
    private val HOURS_ONLY_REGEX = Regex(
        """\b(\d{1,2})\s*(?:h|hr|hrs|hora|horas)\b(?!\s*/|\s*\d)""",
        RegexOption.IGNORE_CASE
    )
    private val MINUTES_ONLY_REGEX = Regex(
        """\b(\d{1,3})\s*(?:min|mins|minuto|minutos)\b""",
        RegexOption.IGNORE_CASE
    )
    private val LESS_THAN_MIN_REGEX = Regex(
        """(?:<|menos\s+de)\s*1\s*(?:min|minuto)""",
        RegexOption.IGNORE_CASE
    )

    // Matches "8,5 km", "14 km", "12.4 km" — excludes "km/h"
    private val DISTANCE_KM_REGEX = Regex(
        """\b(\d{1,4}(?:[.,]\d{1,2})?)\s*km\b(?!\s*/\s*h)""",
        RegexOption.IGNORE_CASE
    )
    private val DISTANCE_M_REGEX = Regex(
        """\b(\d{2,4})\s*m\b(?!\s*/|in|s\b|es\b)""",
        RegexOption.IGNORE_CASE
    )

    // Matches "20:15" clock ETA (00:00..23:59)
    private val CLOCK_ETA_REGEX = Regex(
        """\b([01]?\d|2[0-3]):([0-5]\d)\b"""
    )

    private val DEST_PREFIX_REGEX = Regex(
        """^(?:para|indo\s+para|destino(?:\s*:|\s+para)?|rota\s+para|heading\s+to|to)\s+(.{2,80})$""",
        RegexOption.IGNORE_CASE
    )

    // Turn-by-turn instruction lines whose distances (e.g. "Vire à direita em 200 m") must NOT overwrite total trip distance
    private val MANEUVER_LINE_REGEX = Regex(
        """\b(?:vire|mantenha(?:-se)?|siga(?:\s+em\s+frente)?|pegue|entre|saia|rotat[oó]ria|retorno|em\s+\d+(?:[.,]\d+)?\s*(?:m|km)|turn|keep|take|head|merge|exit|roundabout|continue|in\s+\d+(?:[.,]\d+)?\s*(?:m|km))\b""",
        RegexOption.IGNORE_CASE
    )

    private val ETA_HINT_REGEX = Regex(
        """\b(?:chegada|chega|eta|arrival|arriving)\b""",
        RegexOption.IGNORE_CASE
    )

    private val NOISE_EXACT = setOf(
        "ok", "parar", "stop", "ir", "go", "rotas", "routes", "visão geral", "overview",
        "relatar", "report", "buscar", "search", "waze", "cancelar", "cancel",
        "opções", "options", "eta", "chegada", "arrival", "saída", "exit", "iniciar",
        "silenciar", "mute", "recentralizar", "recenter", "mais", "more", "fechar", "close"
    )

    fun parseTexts(
        texts: List<String>,
        nowMs: Long = System.currentTimeMillis(),
        fallbackDestination: String? = null,
        source: String = WazeRouteInfo.SOURCE_ACCESSIBILITY
    ): WazeRouteInfo? {
        val cleaned = texts
            .map { it.replace('\n', ' ').replace(Regex("""\s+"""), " ").trim() }
            .filter { it.isNotEmpty() && it.length <= 140 }
            .distinct()

        if (cleaned.isEmpty()) return null

        // Process summary-looking lines (containing separators like ·/•/| or ETA hints) before maneuver lines
        val ordered = cleaned.sortedBy { line ->
            when {
                isSummaryLine(line) -> 0
                isManeuverLine(line) -> 2
                else -> 1
            }
        }

        var remainingMinutes: Int? = null
        var remainingDistanceKm: Float? = null
        var etaClockText: String? = null
        var etaClockHasHint = false
        var detectedDestination: String? = null

        for (line in ordered) {
            val isManeuver = isManeuverLine(line) && !isSummaryLine(line)
            val lineHasEtaHint = ETA_HINT_REGEX.containsMatchIn(line)

            if (remainingMinutes == null && !isManeuver) {
                remainingMinutes = extractDurationMinutes(line)
            }
            if (remainingDistanceKm == null && !isManeuver) {
                remainingDistanceKm = extractDistanceKm(line)
            }

            val candidateClock = extractClockEta(line)
            if (candidateClock != null) {
                val clockCoherentWithDuration = remainingMinutes == null || lineHasEtaHint ||
                    isClockCoherentWithMinutes(candidateClock, remainingMinutes, nowMs)
                if (clockCoherentWithDuration && (etaClockText == null || (lineHasEtaHint && !etaClockHasHint))) {
                    etaClockText = candidateClock
                    etaClockHasHint = lineHasEtaHint
                }
            }

            if (detectedDestination == null && !isManeuver) {
                detectedDestination = extractDestination(line)
            }
        }

        // Reject unhinted bare clock strings when there is no duration, distance, or destination
        if (etaClockText != null && !etaClockHasHint && remainingMinutes == null && remainingDistanceKm == null && detectedDestination == null) {
            etaClockText = null
        }

        // Cross-fill missing ETA clock from duration or vice versa
        var etaEpochMs: Long? = null
        if (etaClockText != null) {
            etaEpochMs = resolveClockToEpochMs(etaClockText, nowMs)
            if (remainingMinutes == null) {
                val diffMin = ((etaEpochMs - nowMs) / 60_000.0).roundToInt()
                if (diffMin in 0..720) {
                    remainingMinutes = diffMin
                }
            }
        } else if (remainingMinutes != null) {
            etaEpochMs = nowMs + (remainingMinutes * 60_000L)
            etaClockText = formatClock(etaEpochMs)
        }

        val hasSignal = remainingMinutes != null || remainingDistanceKm != null || etaClockText != null
        if (!hasSignal && detectedDestination == null) {
            return null
        }

        val finalDest = detectedDestination ?: fallbackDestination?.trim()?.takeIf { it.isNotEmpty() }
        val relevantSnippets = ordered
            .filter { s ->
                s.lowercase(Locale.ROOT) !in NOISE_EXACT &&
                    !(isManeuverLine(s) && !isSummaryLine(s)) &&
                    (CLOCK_ETA_REGEX.containsMatchIn(s) ||
                        MINUTES_ONLY_REGEX.containsMatchIn(s) ||
                        HOURS_AND_MIN_REGEX.containsMatchIn(s) ||
                        DISTANCE_KM_REGEX.containsMatchIn(s) ||
                        DEST_PREFIX_REGEX.containsMatchIn(s))
            }
            .take(6)

        return WazeRouteInfo(
            destination = finalDest,
            etaClockText = etaClockText,
            etaEpochMs = etaEpochMs,
            remainingMinutes = remainingMinutes,
            remainingDistanceKm = remainingDistanceKm,
            rawSnippets = relevantSnippets,
            source = source,
            capturedAtMs = nowMs
        )
    }

    internal fun isManeuverLine(line: String): Boolean = MANEUVER_LINE_REGEX.containsMatchIn(line)

    internal fun isSummaryLine(line: String): Boolean =
        ETA_HINT_REGEX.containsMatchIn(line) ||
            ((line.contains('·') || line.contains('•') || line.contains('|')) &&
                (MINUTES_ONLY_REGEX.containsMatchIn(line) ||
                    HOURS_AND_MIN_REGEX.containsMatchIn(line) ||
                    DISTANCE_KM_REGEX.containsMatchIn(line)))

    private fun isClockCoherentWithMinutes(clockText: String, remainingMinutes: Int, nowMs: Long): Boolean {
        val etaEpoch = resolveClockToEpochMs(clockText, nowMs)
        val diffMin = ((etaEpoch - nowMs) / 60_000.0).roundToInt()
        return kotlin.math.abs(diffMin - remainingMinutes) <= 15
    }

    internal fun extractDurationMinutes(text: String): Int? {
        if (LESS_THAN_MIN_REGEX.containsMatchIn(text)) return 1
        HOURS_AND_MIN_REGEX.find(text)?.let { match ->
            val h = match.groupValues[1].toIntOrNull() ?: return@let
            val m = match.groupValues[2].toIntOrNull() ?: 0
            if (h in 0..23 && m in 0..59) return h * 60 + m
        }
        MINUTES_ONLY_REGEX.find(text)?.let { match ->
            val m = match.groupValues[1].toIntOrNull() ?: return@let
            if (m in 0..720) return m
        }
        HOURS_ONLY_REGEX.find(text)?.let { match ->
            val h = match.groupValues[1].toIntOrNull() ?: return@let
            if (h in 1..23) return h * 60
        }
        return null
    }

    internal fun extractDistanceKm(text: String): Float? {
        DISTANCE_KM_REGEX.find(text)?.let { match ->
            val raw = match.groupValues[1].replace(',', '.')
            val km = raw.toFloatOrNull() ?: return@let
            if (km in 0.01f..2000f) return km
        }
        DISTANCE_M_REGEX.find(text)?.let { match ->
            val meters = match.groupValues[1].toFloatOrNull() ?: return@let
            if (meters in 10f..9999f) return meters / 1000f
        }
        return null
    }

    internal fun extractClockEta(text: String): String? {
        val match = CLOCK_ETA_REGEX.find(text) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return String.format(Locale.US, "%02d:%02d", hour, minute)
    }

    internal fun extractDestination(line: String): String? {
        val lower = line.lowercase(Locale.ROOT)
        if (lower in NOISE_EXACT) return null
        val match = DEST_PREFIX_REGEX.find(line) ?: return null
        val candidate = match.groupValues[1]
            .trim()
            .trimEnd('.', '·', '-', '•', ',', ':')
            .trim()
        if (candidate.length < 2) return null
        if (candidate.lowercase(Locale.ROOT) in NOISE_EXACT) return null
        if (CLOCK_ETA_REGEX.matches(candidate) || DISTANCE_KM_REGEX.matches(candidate) || MINUTES_ONLY_REGEX.matches(candidate)) {
            return null
        }
        return candidate
    }

    fun resolveClockToEpochMs(clockText: String, nowMs: Long): Long {
        val parts = clockText.split(':')
        val h = parts.getOrNull(0)?.toIntOrNull() ?: return nowMs
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return nowMs
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, h.coerceIn(0, 23))
            set(Calendar.MINUTE, m.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        // If clock time appears more than 1 hour in the past, assume next day (overnight trip)
        if (cal.timeInMillis < nowMs - 3_600_000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    fun formatClock(epochMs: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = epochMs }
        return String.format(
            Locale.US,
            "%02d:%02d",
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE)
        )
    }
}

/**
 * In-memory shared store fed by [SongPlusAccessibilityService], [WazeNotificationListenerService],
 * and [br.com.songplus.companion.extras.ExternalAppNavigator].
 */
object WazeRouteMonitor {

    private const val DEST_HISTORY_TTL_MS = 6 * 3_600_000L // 6 hours
    private const val ACCESSIBILITY_PRECEDENCE_WINDOW_MS = 10_000L

    private val _latestRoute = MutableStateFlow<WazeRouteInfo?>(null)
    val latestRoute: StateFlow<WazeRouteInfo?> = _latestRoute.asStateFlow()

    private val _lastRequestedDestination = MutableStateFlow<LastWazeDestination?>(null)
    val lastRequestedDestination: StateFlow<LastWazeDestination?> = _lastRequestedDestination.asStateFlow()

    private val clearExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "waze-route-clear").apply { isDaemon = true }
    }
    private val clearLock = Any()
    private var pendingClearFuture: java.util.concurrent.ScheduledFuture<*>? = null

    fun recordRequestedDestination(query: String, nowMs: Long = System.currentTimeMillis()) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        _lastRequestedDestination.value = LastWazeDestination(query = clean, requestedAtMs = nowMs)
    }

    /**
     * Schedules clearing a notification-sourced route after [debounceMs] so Waze notification
     * re-posts do not cause flicker, while canceled/ended trips stop reporting stale ETAs.
     */
    fun onNotificationCleared(debounceMs: Long = 4_000L) {
        synchronized(clearLock) {
            pendingClearFuture?.cancel(false)
            val scheduledAt = System.currentTimeMillis()
            pendingClearFuture = clearExecutor.schedule({
                val current = _latestRoute.value
                if (current != null &&
                    current.source == WazeRouteInfo.SOURCE_NOTIFICATION &&
                    current.capturedAtMs <= scheduledAt
                ) {
                    _latestRoute.value = null
                }
            }, debounceMs.coerceAtLeast(0L), java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    fun cancelPendingClear() {
        synchronized(clearLock) {
            pendingClearFuture?.cancel(false)
            pendingClearFuture = null
        }
    }

    fun updateFromTexts(
        texts: List<String>,
        source: String,
        nowMs: Long = System.currentTimeMillis()
    ): WazeRouteInfo? {
        if (source == WazeRouteInfo.SOURCE_NOTIFICATION) {
            cancelPendingClear()
        }
        val fallbackDest = getActiveDestinationHint(nowMs)
        val parsed = WazeRouteParser.parseTexts(
            texts = texts,
            nowMs = nowMs,
            fallbackDestination = fallbackDest,
            source = source
        ) ?: return null

        val prev = _latestRoute.value
        val prevIsFreshA11y = prev != null &&
            prev.source == WazeRouteInfo.SOURCE_ACCESSIBILITY &&
            (nowMs - prev.capturedAtMs) <= ACCESSIBILITY_PRECEDENCE_WINDOW_MS

        val merged = if (parsed.hasRouteData) {
            val keepPrevDetails = prev != null && prev.isFresh(nowMs) &&
                (parsed.destination == null || parsed.destination == prev.destination)
            val preferPrevOverNotif = source == WazeRouteInfo.SOURCE_NOTIFICATION && prevIsFreshA11y
            parsed.copy(
                destination = parsed.destination ?: if (keepPrevDetails) prev?.destination else fallbackDest,
                remainingDistanceKm = if (preferPrevOverNotif) {
                    prev?.remainingDistanceKm ?: parsed.remainingDistanceKm
                } else {
                    parsed.remainingDistanceKm ?: if (keepPrevDetails) prev?.remainingDistanceKm else null
                },
                remainingMinutes = if (preferPrevOverNotif) {
                    prev?.remainingMinutes ?: parsed.remainingMinutes
                } else {
                    parsed.remainingMinutes ?: if (keepPrevDetails) prev?.remainingMinutes else null
                },
                etaClockText = if (preferPrevOverNotif) {
                    prev?.etaClockText ?: parsed.etaClockText
                } else {
                    parsed.etaClockText ?: if (keepPrevDetails) prev?.etaClockText else null
                },
                etaEpochMs = if (preferPrevOverNotif) {
                    prev?.etaEpochMs ?: parsed.etaEpochMs
                } else {
                    parsed.etaEpochMs ?: if (keepPrevDetails) prev?.etaEpochMs else null
                },
                source = if (preferPrevOverNotif) prev!!.source else source
            )
        } else if (prev != null && prev.isFresh(nowMs) && parsed.destination != null) {
            prev.copy(destination = parsed.destination, capturedAtMs = nowMs, source = source)
        } else {
            parsed
        }

        _latestRoute.value = merged
        return merged
    }

    /**
     * Returns the freshest available Waze route info. Falls back to the last requested
     * `waze_navigate` destination (with no ETA/distance) if live UI/notification data is absent.
     */
    fun getEffectiveRoute(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = WazeRouteInfo.DEFAULT_MAX_AGE_MS
    ): WazeRouteInfo? {
        val live = _latestRoute.value
        if (live != null && live.isFresh(nowMs, maxAgeMs)) {
            return live
        }
        val dest = getActiveDestinationHint(nowMs)
        if (!dest.isNullOrBlank()) {
            return WazeRouteInfo(
                destination = dest,
                source = WazeRouteInfo.SOURCE_INTENT_HISTORY,
                capturedAtMs = _lastRequestedDestination.value?.requestedAtMs ?: nowMs
            )
        }
        return null
    }

    private fun getActiveDestinationHint(nowMs: Long): String? {
        val last = _lastRequestedDestination.value ?: return null
        return if ((nowMs - last.requestedAtMs) <= DEST_HISTORY_TTL_MS) last.query else null
    }

    fun clear() {
        cancelPendingClear()
        _latestRoute.value = null
        _lastRequestedDestination.value = null
    }
}
