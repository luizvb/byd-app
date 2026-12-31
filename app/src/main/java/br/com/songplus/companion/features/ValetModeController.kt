package br.com.songplus.companion.features

import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class ValetProfile {
    OFF,
    CAR_WASH,
    VALET
}

data class ValetActivationResult(
    val ok: Boolean,
    val profile: ValetProfile,
    val recommendedActions: List<VehicleAction>,
    val messagePt: String
)

data class ValetViolationAlert(
    val kind: Kind,
    val messagePt: String,
    val speedKmh: Float,
    val distanceMeters: Double?
) {
    enum class Kind {
        GEOFENCE_EXCEEDED,
        SPEED_LIMIT_EXCEEDED
    }
}

/**
 * Manages **Modo Lava-Rápido** and **Modo Manobrista / Família** protected by PIN.
 *
 * Honest capability note: geofence & speed alerts run while the DiLink head unit is powered on
 * (`READY`/in route) with internet access; this is NOT a physical immobilizer or post-shutdown tracker.
 */
class ValetModeController(
    private val prefs: AppPrefs,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_GEOFENCE_RADIUS_M = 500.0
        const val DEFAULT_MAX_SPEED_KMH = 60f
        const val MAX_FAILED_PIN_ATTEMPTS = 5
        const val PIN_LOCKOUT_MS = 60_000L
        const val VIOLATION_COOLDOWN_MS = 3L * 60_000L

        private val CAR_WASH_BLOCKED_ACTIONS = setOf(
            VehicleAction.WINDOWS_OPEN_ALL,
            VehicleAction.WINDOWS_VENT,
            VehicleAction.WINDOW_FL_TOGGLE,
            VehicleAction.WINDOW_FR_TOGGLE,
            VehicleAction.WINDOW_RL_TOGGLE,
            VehicleAction.WINDOW_RR_TOGGLE,
            VehicleAction.SUNROOF_OPEN,
            VehicleAction.SUNROOF_TILT,
            VehicleAction.SUNSHADE_OPEN,
            VehicleAction.TRUNK_TOGGLE,
            VehicleAction.DOORS_UNLOCK
        )
    }

    @Volatile
    var activeProfile: ValetProfile = if (prefs.valetModeEnabled) ValetProfile.VALET else ValetProfile.OFF
        private set

    @Volatile
    var anchorLatitude: Double? = null
        private set

    @Volatile
    var anchorLongitude: Double? = null
        private set

    @Volatile
    var geofenceRadiusMeters: Double = DEFAULT_GEOFENCE_RADIUS_M
        private set

    @Volatile
    var maxSpeedKmh: Float = DEFAULT_MAX_SPEED_KMH
        private set

    private var failedAttempts = 0
    private var lockoutUntilMs = 0L
    private var lastGeofenceAlertMs = 0L
    private var lastSpeedAlertMs = 0L

    fun activateCarWash(): ValetActivationResult {
        activeProfile = ValetProfile.CAR_WASH
        prefs.valetModeEnabled = true
        return ValetActivationResult(
            ok = true,
            profile = ValetProfile.CAR_WASH,
            recommendedActions = listOf(
                VehicleAction.WINDOWS_CLOSE_ALL,
                VehicleAction.SUNROOF_CLOSE,
                VehicleAction.SUNSHADE_CLOSE
            ),
            messagePt = "Modo Lava-Rápido ativado: vidros/teto fechados e aberturas bloqueadas na tela."
        )
    }

    fun activateValet(
        anchorLat: Double?,
        anchorLon: Double?,
        radiusMeters: Double = DEFAULT_GEOFENCE_RADIUS_M,
        speedLimitKmh: Float = DEFAULT_MAX_SPEED_KMH
    ): ValetActivationResult {
        activeProfile = ValetProfile.VALET
        anchorLatitude = anchorLat
        anchorLongitude = anchorLon
        geofenceRadiusMeters = radiusMeters.coerceIn(100.0, 20_000.0)
        maxSpeedKmh = speedLimitKmh.coerceIn(20f, 160f)
        lastGeofenceAlertMs = 0L
        lastSpeedAlertMs = 0L
        prefs.valetModeEnabled = true
        return ValetActivationResult(
            ok = true,
            profile = ValetProfile.VALET,
            recommendedActions = listOf(
                VehicleAction.DRIVE_MODE_ECO,
                VehicleAction.REGEN_STANDARD
            ),
            messagePt = "Modo Manobrista ativo (Eco + Regen Padrão · limite ${maxSpeedKmh.toInt()} km/h · raio ${geofenceRadiusMeters.toInt()} m enquanto ligado)."
        )
    }

    /**
     * Attempts to deactivate the active mode. When `AppPrefs.valetPin` is configured, verifies
     * the PIN in constant time with lockout protection after 5 wrong tries.
     */
    fun deactivate(pinInput: String): ValetActivationResult {
        val now = clockMs()
        if (now < lockoutUntilMs) {
            val secs = ((lockoutUntilMs - now) / 1000L).coerceAtLeast(1L)
            return ValetActivationResult(
                ok = false,
                profile = activeProfile,
                recommendedActions = emptyList(),
                messagePt = "Muitas tentativas. Aguarde ${secs}s para tentar novamente."
            )
        }

        val configuredPin = prefs.valetPin.trim()
        if (configuredPin.isNotEmpty() && !constantTimeEquals(configuredPin, pinInput.trim())) {
            failedAttempts++
            if (failedAttempts >= MAX_FAILED_PIN_ATTEMPTS) {
                lockoutUntilMs = now + PIN_LOCKOUT_MS
                failedAttempts = 0
                return ValetActivationResult(
                    ok = false,
                    profile = activeProfile,
                    recommendedActions = emptyList(),
                    messagePt = "PIN incorreto 5 vezes. Bloqueado por 60s."
                )
            }
            return ValetActivationResult(
                ok = false,
                profile = activeProfile,
                recommendedActions = emptyList(),
                messagePt = "PIN incorreto ($failedAttempts/$MAX_FAILED_PIN_ATTEMPTS)."
            )
        }

        failedAttempts = 0
        lockoutUntilMs = 0L
        activeProfile = ValetProfile.OFF
        anchorLatitude = null
        anchorLongitude = null
        prefs.valetModeEnabled = false
        return ValetActivationResult(
            ok = true,
            profile = ValetProfile.OFF,
            recommendedActions = emptyList(),
            messagePt = "Modo restrito desativado."
        )
    }

    fun shouldPauseProximityLock(): Boolean = activeProfile == ValetProfile.CAR_WASH

    fun shouldHideSensitiveUi(): Boolean = activeProfile == ValetProfile.VALET

    fun isActionBlocked(action: VehicleAction): Boolean = when (activeProfile) {
        ValetProfile.CAR_WASH -> action in CAR_WASH_BLOCKED_ACTIONS
        ValetProfile.VALET -> action == VehicleAction.DRIVE_MODE_SPORT || action == VehicleAction.DOORS_UNLOCK
        ValetProfile.OFF -> false
    }

    fun evaluateTelemetry(
        snapshot: VehicleSnapshot,
        currentLat: Double?,
        currentLon: Double?
    ): ValetViolationAlert? {
        if (activeProfile != ValetProfile.VALET) return null
        val now = clockMs()

        val dist = if (anchorLatitude != null && anchorLongitude != null && currentLat != null && currentLon != null) {
            haversineMeters(anchorLatitude!!, anchorLongitude!!, currentLat, currentLon)
        } else {
            null
        }

        if (dist != null && dist > geofenceRadiusMeters && (now - lastGeofenceAlertMs) >= VIOLATION_COOLDOWN_MS) {
            lastGeofenceAlertMs = now
            return ValetViolationAlert(
                kind = ValetViolationAlert.Kind.GEOFENCE_EXCEEDED,
                messagePt = "🚨 Modo Manobrista: veículo saiu do raio de ${geofenceRadiusMeters.toInt()} m (distância atual: ${dist.toInt()} m).",
                speedKmh = snapshot.speedKmh,
                distanceMeters = dist
            )
        }

        if (snapshot.speedKmh > maxSpeedKmh && (now - lastSpeedAlertMs) >= VIOLATION_COOLDOWN_MS) {
            lastSpeedAlertMs = now
            return ValetViolationAlert(
                kind = ValetViolationAlert.Kind.SPEED_LIMIT_EXCEEDED,
                messagePt = "🚨 Modo Manobrista: velocidade ${snapshot.speedKmh.toInt()} km/h acima do limite (${maxSpeedKmh.toInt()} km/h).",
                speedKmh = snapshot.speedKmh,
                distanceMeters = dist
            )
        }

        return null
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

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
