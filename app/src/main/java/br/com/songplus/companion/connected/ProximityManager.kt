package br.com.songplus.companion.connected

import br.com.songplus.companion.data.AppPrefs

enum class ProximityEvent {
    NONE,
    UNLOCK,
    LOCK
}

/**
 * Evaluates trusted Bluetooth phone RSSI readings with hysteresis to prevent rapid lock/unlock flapping.
 */
class ProximityManager(private val prefs: AppPrefs) {

    private var currentlyNear: Boolean? = null

    private fun trustedMacSet(): Set<String> {
        return prefs.proximityTrustedMacs
            .split(",")
            .map { it.trim().uppercase() }
            .filter { it.isNotBlank() }
            .toSet()
    }

    fun isTrusted(mac: String): Boolean = trustedMacSet().contains(mac.trim().uppercase())

    fun onReading(mac: String, rssiDbm: Int): ProximityEvent {
        if (!prefs.proximityEnabled || !isTrusted(mac)) return ProximityEvent.NONE
        val unlockAt = prefs.proximityUnlockRssi // e.g. -68 (stronger / closer)
        val lockAt = prefs.proximityLockRssi // e.g. -85 (weaker / farther)

        return when {
            rssiDbm >= unlockAt && currentlyNear != true -> {
                currentlyNear = true
                ProximityEvent.UNLOCK
            }
            rssiDbm <= lockAt && currentlyNear != false -> {
                currentlyNear = false
                ProximityEvent.LOCK
            }
            else -> ProximityEvent.NONE
        }
    }

    fun reset() {
        currentlyNear = null
    }
}
