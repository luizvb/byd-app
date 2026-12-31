package br.com.songplus.companion.features

import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SunroofState
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.WindowState

/**
 * Result of evaluating garage arrival ("Esqueci de Plugar!") and departure readiness checklists.
 * Zero 12V drain: evaluated once on `D -> P` (before head-unit sleep) or on explicit check.
 */
data class GarageReminderAlert(
    val type: AlertType,
    val titlePt: String,
    val messagePt: String,
    val triggeredAtMs: Long,
    val atHomeWifi: Boolean,
    val socPercent: Int,
    val issues: List<String>
) {
    enum class AlertType {
        FORGOT_TO_PLUG_IN,
        OPEN_BODY_AT_HOME,
        LOW_TPMS_BEFORE_DEPARTURE
    }

    fun formatTelegramText(): String = buildString {
        appendLine("🏠 $titlePt")
        append(messagePt)
    }
}

/**
 * Detects when the BYD Song Plus DM-i 2024 is parked at home (`homeWifiSsid`) with low SoC and
 * cable unplugged, plus open windows/sunroof or low tire pressure alerts.
 */
class GarageReminderManager(
    private val prefs: AppPrefs,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_DELAY_MS = 20L * 60_000L
        const val DEFAULT_COOLDOWN_MS = 6L * 3_600_000L
        const val LOW_TPMS_THRESHOLD_PSI = 33
        const val MIN_VALID_TPMS_PSI = 10
    }

    @Volatile
    private var parkedAtHomeSinceMs: Long? = null

    @Volatile
    private var lastPlugAlertMs: Long = 0L

    @Volatile
    private var lastBodyAlertMs: Long = 0L

    @Volatile
    private var lastTpmsAlertMs: Long = 0L

    /**
     * Normalizes Android SSID values (strips surrounding quotes and rejects `<unknown ssid>`).
     */
    fun normalizeSsid(raw: String?): String {
        val cleaned = raw?.trim()?.trim('"')?.trim().orEmpty()
        if (cleaned.isBlank() || cleaned.equals("<unknown ssid>", ignoreCase = true)) return ""
        return cleaned
    }

    fun isHomeWifi(currentSsid: String?): Boolean {
        val target = normalizeSsid(prefs.homeWifiSsid)
        val current = normalizeSsid(currentSsid)
        return target.isNotEmpty() && current.equals(target, ignoreCase = true)
    }

    /**
     * Evaluates arrival/parked checklist. Call on gear transitions (`D -> P`) and periodic ticks
     * while the head unit is still awake.
     *
     * @param delayMs wait window after parking at home before reminding to plug in.
     * @param cooldownMs minimum interval between repeated alerts of the same type.
     */
    fun evaluateParked(
        snapshot: VehicleSnapshot,
        currentSsid: String?,
        delayMs: Long = DEFAULT_DELAY_MS,
        cooldownMs: Long = DEFAULT_COOLDOWN_MS
    ): GarageReminderAlert? {
        if (!prefs.garageReminderEnabled) {
            parkedAtHomeSinceMs = null
            return null
        }

        val now = clockMs()
        val inPark = snapshot.gear.equals("P", ignoreCase = true)
        val atHome = isHomeWifi(currentSsid)

        if (!inPark || !atHome) {
            parkedAtHomeSinceMs = null
            return null
        }

        if (snapshot.isCharging) {
            parkedAtHomeSinceMs = null
            return null
        }

        val parkedSince = parkedAtHomeSinceMs ?: now.also { parkedAtHomeSinceMs = it }
        val openIssues = collectOpenBodyIssues(snapshot)

        if (openIssues.isNotEmpty() && (now - lastBodyAlertMs) >= cooldownMs) {
            lastBodyAlertMs = now
            return GarageReminderAlert(
                type = GarageReminderAlert.AlertType.OPEN_BODY_AT_HOME,
                titlePt = "Checklist de Garagem — Aberto!",
                messagePt = "Estacionado em casa com: ${openIssues.joinToString(", ")}. SoC: ${snapshot.socPercent}%.",
                triggeredAtMs = now,
                atHomeWifi = true,
                socPercent = snapshot.socPercent,
                issues = openIssues
            )
        }

        val threshold = prefs.garageReminderSocThreshold
        val waitedEnough = (now - parkedSince) >= delayMs.coerceAtLeast(0L)
        if (waitedEnough && snapshot.socPercent < threshold && (now - lastPlugAlertMs) >= cooldownMs) {
            lastPlugAlertMs = now
            val issues = buildList {
                add("Bateria em ${snapshot.socPercent}% (meta ≥ $threshold%) e cabo AC desconectado")
                addAll(openIssues)
            }
            return GarageReminderAlert(
                type = GarageReminderAlert.AlertType.FORGOT_TO_PLUG_IN,
                titlePt = "Esqueci de plugar o cabo!",
                messagePt = "O Song Plus está em casa com ${snapshot.socPercent}% de bateria (EV ${snapshot.evRangeKm} km) e ainda não está carregando em AC. Conecte para evitar rodar em HEV amanhã.",
                triggeredAtMs = now,
                atHomeWifi = true,
                socPercent = snapshot.socPercent,
                issues = issues
            )
        }

        return null
    }

    /**
     * Evaluates a quick departure readiness checklist when switching out of Park or booting.
     */
    fun evaluateDepartureChecklist(
        snapshot: VehicleSnapshot,
        cooldownMs: Long = DEFAULT_COOLDOWN_MS
    ): GarageReminderAlert? {
        if (!prefs.garageReminderEnabled) return null
        val now = clockMs()
        val lowWheels = collectLowTpmsIssues(snapshot)
        if (lowWheels.isEmpty() || (now - lastTpmsAlertMs) < cooldownMs) return null

        lastTpmsAlertMs = now
        return GarageReminderAlert(
            type = GarageReminderAlert.AlertType.LOW_TPMS_BEFORE_DEPARTURE,
            titlePt = "Checklist de Saída — Pneu Baixo",
            messagePt = "Pressão baixa detectada antes de sair: ${lowWheels.joinToString(", ")}.",
            triggeredAtMs = now,
            atHomeWifi = false,
            socPercent = snapshot.socPercent,
            issues = lowWheels
        )
    }

    /**
     * Builds an immediate, side-effect-free checklist summary for UI or voice greeting.
     */
    fun buildInstantChecklist(snapshot: VehicleSnapshot, currentSsid: String?): List<String> {
        val items = mutableListOf<String>()
        if (isHomeWifi(currentSsid) && !snapshot.isCharging && snapshot.socPercent < prefs.garageReminderSocThreshold) {
            items.add("Conectar cabo AC (SoC ${snapshot.socPercent}%)")
        }
        items.addAll(collectOpenBodyIssues(snapshot))
        items.addAll(collectLowTpmsIssues(snapshot))
        return items
    }

    fun resetSession() {
        parkedAtHomeSinceMs = null
    }

    private fun collectOpenBodyIssues(snapshot: VehicleSnapshot): List<String> = buildList {
        when (snapshot.windowsState) {
            WindowState.OPEN -> add("vidros abertos")
            WindowState.VENTED -> add("vidros em fresta (15%)")
            WindowState.CLOSED -> Unit
        }
        when (snapshot.sunroofState) {
            SunroofState.OPEN -> add("teto solar aberto")
            SunroofState.TILTED -> add("teto solar basculado")
            SunroofState.CLOSED -> Unit
        }
        if (snapshot.trunkOpen) add("porta-malas aberto")
        if (!snapshot.doorsLocked) add("portas destravadas")
    }

    private fun collectLowTpmsIssues(snapshot: VehicleSnapshot): List<String> {
        val labels = listOf("DE", "DD", "TE", "TD")
        return snapshot.tpmsPsi.mapIndexedNotNull { idx, psi ->
            if (psi in MIN_VALID_TPMS_PSI until LOW_TPMS_THRESHOLD_PSI) {
                val label = labels.getOrElse(idx) { "R${idx + 1}" }
                "$label ${psi} PSI"
            } else {
                null
            }
        }
    }
}
