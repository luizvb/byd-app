package br.com.songplus.companion.connected

import br.com.songplus.companion.data.AppPrefs
import java.util.ArrayDeque

enum class ProximityEvent {
    NONE,
    UNLOCK,
    LOCK
}

/**
 * Evaluates trusted Bluetooth phone RSSI readings with moving-average smoothing,
 * minimum dwell time, hysteresis, and cooldown to prevent rapid lock/unlock flapping.
 *
 * Conservative default: [allowUnlock] is `false` so a MAC/RSSI reading alone never
 * unlocks doors automatically (use [shouldAlertApproach] or lock-on-departure instead).
 */
class ProximityManager(
    private val prefs: AppPrefs,
    private val windowSize: Int = 3,
    private val minDwellMs: Long = 3_000L,
    private val cooldownMs: Long = 15_000L,
    private val allowUnlock: Boolean = false
) {
    private var currentlyNear: Boolean? = null
    private val rssiWindow = ArrayDeque<Int>()
    private var candidateState: Boolean? = null
    private var candidateSinceMs: Long = 0L
    private var lastEventAtMs: Long = 0L
    private var lastApproachAlertAtMs: Long = 0L

    private fun trustedMacSet(): Set<String> {
        return prefs.proximityTrustedMacs
            .split(",")
            .map { it.trim().uppercase() }
            .filter { MAC_REGEX.matches(it) }
            .toSet()
    }

    fun isTrusted(mac: String): Boolean {
        val normalized = mac.trim().uppercase()
        return MAC_REGEX.matches(normalized) && trustedMacSet().contains(normalized)
    }

    fun smoothedRssi(): Int? {
        if (rssiWindow.isEmpty()) return null
        return rssiWindow.sum() / rssiWindow.size
    }

    fun onReading(
        mac: String,
        rssiDbm: Int,
        nowMs: Long = System.currentTimeMillis()
    ): ProximityEvent {
        if (!prefs.proximityEnabled || !isTrusted(mac)) return ProximityEvent.NONE
        if (rssiDbm !in -127..20) return ProximityEvent.NONE

        val effectiveWindow = windowSize.coerceAtLeast(1)
        if (rssiWindow.size >= effectiveWindow) rssiWindow.removeFirst()
        rssiWindow.addLast(rssiDbm)
        if (rssiWindow.size < effectiveWindow) return ProximityEvent.NONE

        val avgRssi = rssiWindow.sum() / rssiWindow.size
        val unlockAt = prefs.proximityUnlockRssi // e.g. -68 (stronger / closer)
        val lockAt = prefs.proximityLockRssi // e.g. -85 (weaker / farther)

        val desiredNear: Boolean? = when {
            avgRssi >= unlockAt -> true
            avgRssi <= lockAt -> false
            else -> null // hysteresis deadband
        }
        if (desiredNear == null || desiredNear == currentlyNear) {
            candidateState = null
            return ProximityEvent.NONE
        }

        if (candidateState != desiredNear) {
            candidateState = desiredNear
            candidateSinceMs = nowMs
            if (minDwellMs > 0L) return ProximityEvent.NONE
        }
        if (nowMs - candidateSinceMs < minDwellMs) return ProximityEvent.NONE
        if (lastEventAtMs > 0L && nowMs - lastEventAtMs < cooldownMs) return ProximityEvent.NONE

        candidateState = null
        currentlyNear = desiredNear
        return if (desiredNear) {
            if (!allowUnlock) {
                ProximityEvent.NONE
            } else {
                lastEventAtMs = nowMs
                ProximityEvent.UNLOCK
            }
        } else {
            lastEventAtMs = nowMs
            ProximityEvent.LOCK
        }
    }

    /**
     * Returns true when a trusted device stays close long enough to trigger a safe
     * non-destructive approach alert (instead of automatically unlocking doors).
     */
    fun shouldAlertApproach(
        mac: String,
        rssiDbm: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!prefs.proximityEnabled || !isTrusted(mac)) return false
        if (rssiDbm < prefs.proximityUnlockRssi) return false
        if (lastApproachAlertAtMs > 0L && nowMs - lastApproachAlertAtMs < cooldownMs) return false
        val avg = smoothedRssi() ?: rssiDbm
        if (avg >= prefs.proximityUnlockRssi) {
            lastApproachAlertAtMs = nowMs
            return true
        }
        return false
    }

    fun reset() {
        currentlyNear = null
        rssiWindow.clear()
        candidateState = null
        candidateSinceMs = 0L
        lastEventAtMs = 0L
        lastApproachAlertAtMs = 0L
    }

    companion object {
        private val MAC_REGEX = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
    }
}
