package br.com.songplus.companion.data

import br.com.songplus.companion.automation.LiveTelemetryReading
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.UUID
import kotlin.math.max

data class ActiveChargeSession(
    val id: String = UUID.randomUUID().toString(),
    val startedAtMs: Long,
    val lastSampleAtMs: Long,
    val startSocPercent: Int,
    val lastSocPercent: Int,
    val startRemainKwh: Float?,
    val lastRemainKwh: Float?,
    val integratedGridKwh: Float = 0f,
    val powerSumKw: Float = 0f,
    val powerSamples: Int = 0,
    val peakPowerKw: Float = 0f,
    val lastRestMinutes: Int? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("startedAtMs", startedAtMs)
        put("lastSampleAtMs", lastSampleAtMs)
        put("startSocPercent", startSocPercent)
        put("lastSocPercent", lastSocPercent)
        startRemainKwh?.let { put("startRemainKwh", it.toDouble()) }
        lastRemainKwh?.let { put("lastRemainKwh", it.toDouble()) }
        put("integratedGridKwh", integratedGridKwh.toDouble())
        put("powerSumKw", powerSumKw.toDouble())
        put("powerSamples", powerSamples)
        put("peakPowerKw", peakPowerKw.toDouble())
        lastRestMinutes?.let { put("lastRestMinutes", it) }
    }

    companion object {
        fun fromJson(obj: JSONObject): ActiveChargeSession = ActiveChargeSession(
            id = obj.optString("id", UUID.randomUUID().toString()),
            startedAtMs = obj.optLong("startedAtMs", System.currentTimeMillis()),
            lastSampleAtMs = obj.optLong("lastSampleAtMs", System.currentTimeMillis()),
            startSocPercent = obj.optInt("startSocPercent", 0),
            lastSocPercent = obj.optInt("lastSocPercent", 0),
            startRemainKwh = if (obj.has("startRemainKwh") && !obj.isNull("startRemainKwh")) obj.optDouble("startRemainKwh").toFloat() else null,
            lastRemainKwh = if (obj.has("lastRemainKwh") && !obj.isNull("lastRemainKwh")) obj.optDouble("lastRemainKwh").toFloat() else null,
            integratedGridKwh = obj.optDouble("integratedGridKwh", 0.0).toFloat(),
            powerSumKw = obj.optDouble("powerSumKw", 0.0).toFloat(),
            powerSamples = obj.optInt("powerSamples", 0),
            peakPowerKw = obj.optDouble("peakPowerKw", 0.0).toFloat(),
            lastRestMinutes = if (obj.has("lastRestMinutes") && !obj.isNull("lastRestMinutes")) obj.optInt("lastRestMinutes") else null
        )
    }
}

/**
 * Automatic AC charging session detector for BYD Song Plus DM-i 2024 Brasil
 * (18.3 kWh Blade LFP battery, AC Type 2 ONLY, up to 6.6 kW).
 *
 * Detects `isCharging` transitions (`false → true → false`), separates net energy stored
 * in the Blade pack (`batteryKwh`) from estimated grid draw (`gridKwh = batteryKwh / etaObc`),
 * and feeds [TripAndBatteryRepository.saveChargeSession] so SOH and charging cost are updated automatically.
 */
class ChargeSessionTracker(
    private val tripRepo: TripAndBatteryRepository,
    private val stateStore: VehicleStateStore,
    private val prefs: AppPrefs
) {
    companion object {
        const val MAX_AC_POWER_KW = 6.6f
        const val PORTABLE_AC_THRESHOLD_KW = 2.4f
        const val STALE_SESSION_TIMEOUT_MS = 12L * 3600_000L
        private const val MIN_SESSION_DURATION_SEC = 60
        private const val MIN_BATTERY_KWH_ADDED = 0.10f
        private const val MAX_INTEGRATION_DT_SEC = 300f
    }

    private val _activeCharge = MutableStateFlow<ActiveChargeSession?>(loadSavedActive())
    val activeCharge: StateFlow<ActiveChargeSession?> = _activeCharge.asStateFlow()

    private val _chargeStartedEvents = MutableSharedFlow<ActiveChargeSession>(extraBufferCapacity = 4)
    val chargeStartedEvents: SharedFlow<ActiveChargeSession> = _chargeStartedEvents.asSharedFlow()

    private val _chargeCompletedEvents = MutableSharedFlow<ChargeSession>(extraBufferCapacity = 4)
    val chargeCompletedEvents: SharedFlow<ChargeSession> = _chargeCompletedEvents.asSharedFlow()

    private fun loadSavedActive(): ActiveChargeSession? {
        val raw = tripRepo.loadActiveChargeJson() ?: return null
        return runCatching { ActiveChargeSession.fromJson(JSONObject(raw)) }.getOrNull()
    }

    private fun persistActive(session: ActiveChargeSession) {
        tripRepo.saveActiveChargeJson(session.toJson().toString())
    }

    /**
     * Feeds a live telemetry reading into the AC charging state machine.
     * Optional [chargingPowerKw] and [chargingRestMinutes] can be supplied from Wave 2 CAN bridge probes.
     */
    @Synchronized
    fun onLiveTelemetry(
        reading: LiveTelemetryReading,
        nowMs: Long = System.currentTimeMillis(),
        chargingPowerKw: Float? = null,
        chargingRestMinutes: Int? = null
    ) {
        val charging = reading.isCharging ?: return
        val safePowerKw = chargingPowerKw
            ?.takeIf { it.isFinite() && it in 0f..(MAX_AC_POWER_KW + 1.0f) }
            ?.coerceAtMost(MAX_AC_POWER_KW)

        var existing = _activeCharge.value
        if (existing != null && nowMs - existing.lastSampleAtMs > STALE_SESSION_TIMEOUT_MS) {
            finalizeAndClear(existing, existing.lastSampleAtMs)
            existing = null
        }

        val soc = reading.socPercent ?: stateStore.current.socPercent
        val remainKwh = reading.remainKwh?.takeIf { it.isFinite() && it in 0f..(prefs.batteryNominalKwh * 1.15f) }

        when {
            existing == null && charging -> {
                val started = ActiveChargeSession(
                    startedAtMs = nowMs,
                    lastSampleAtMs = nowMs,
                    startSocPercent = soc.coerceIn(0, 100),
                    lastSocPercent = soc.coerceIn(0, 100),
                    startRemainKwh = remainKwh,
                    lastRemainKwh = remainKwh,
                    powerSumKw = safePowerKw ?: 0f,
                    powerSamples = if (safePowerKw != null) 1 else 0,
                    peakPowerKw = safePowerKw ?: 0f,
                    lastRestMinutes = chargingRestMinutes
                )
                _activeCharge.value = started
                persistActive(started)
                stateStore.update {
                    it.copy(
                        isCharging = true,
                        chargingPowerKw = safePowerKw ?: it.chargingPowerKw,
                        chargingRestMinutes = chargingRestMinutes ?: it.chargingRestMinutes,
                        chargeEtaMin = chargingRestMinutes ?: it.chargeEtaMin
                    )
                }
                _chargeStartedEvents.tryEmit(started)
            }

            existing != null && charging -> {
                val dtSec = ((nowMs - existing.lastSampleAtMs) / 1000f).coerceIn(0f, MAX_INTEGRATION_DT_SEC)
                val stepGridKwh = if (safePowerKw != null && dtSec > 0f) {
                    safePowerKw * (dtSec / 3600f)
                } else 0f
                val updated = existing.copy(
                    lastSampleAtMs = max(existing.lastSampleAtMs, nowMs),
                    lastSocPercent = soc.coerceIn(0, 100),
                    lastRemainKwh = remainKwh ?: existing.lastRemainKwh,
                    integratedGridKwh = existing.integratedGridKwh + stepGridKwh,
                    powerSumKw = existing.powerSumKw + (safePowerKw ?: 0f),
                    powerSamples = existing.powerSamples + if (safePowerKw != null) 1 else 0,
                    peakPowerKw = max(existing.peakPowerKw, safePowerKw ?: 0f),
                    lastRestMinutes = chargingRestMinutes ?: existing.lastRestMinutes
                )
                _activeCharge.value = updated
                persistActive(updated)
                stateStore.update {
                    it.copy(
                        isCharging = true,
                        chargingPowerKw = safePowerKw ?: it.chargingPowerKw,
                        chargingRestMinutes = chargingRestMinutes ?: it.chargingRestMinutes,
                        chargeEtaMin = chargingRestMinutes ?: it.chargeEtaMin
                    )
                }
            }

            existing != null && !charging -> {
                val updated = existing.copy(
                    lastSampleAtMs = max(existing.lastSampleAtMs, nowMs),
                    lastSocPercent = soc.coerceIn(0, 100),
                    lastRemainKwh = remainKwh ?: existing.lastRemainKwh,
                    lastRestMinutes = null
                )
                finalizeAndClear(updated, nowMs)
            }
        }
    }

    @Synchronized
    fun closeActiveManually(nowMs: Long = System.currentTimeMillis()): ChargeSession? {
        val existing = _activeCharge.value ?: return null
        return finalizeAndClear(existing, nowMs)
    }

    private fun finalizeAndClear(session: ActiveChargeSession, endedAtMs: Long): ChargeSession? {
        tripRepo.clearActiveChargeJson()
        _activeCharge.value = null
        stateStore.update {
            it.copy(
                isCharging = false,
                chargingPowerKw = 0f,
                chargingRestMinutes = null,
                chargeEtaMin = 0
            )
        }

        val durationSec = ((max(session.startedAtMs, endedAtMs) - session.startedAtMs) / 1000L).toInt()
        val avgPowerKw = if (session.powerSamples > 0) {
            (session.powerSumKw / session.powerSamples).coerceIn(0f, MAX_AC_POWER_KW)
        } else null

        val remainDelta = if (session.startRemainKwh != null && session.lastRemainKwh != null) {
            (session.lastRemainKwh - session.startRemainKwh).coerceAtLeast(0f)
        } else 0f
        val socDelta = (session.lastSocPercent - session.startSocPercent).coerceAtLeast(0)
        val socKwh = (socDelta / 100f) * prefs.batteryNominalKwh

        // Select AC On-Board Charger efficiency (~85% portable ≤2.2 kW, ~90% wallbox 3.3–6.6 kW)
        val refPowerKw = avgPowerKw ?: session.peakPowerKw.takeIf { it > 0.2f }
        val obcEfficiency = if (refPowerKw != null && refPowerKw <= PORTABLE_AC_THRESHOLD_KW) {
            TripAndBatteryRepository.DEFAULT_OBC_EFFICIENCY_PORTABLE
        } else {
            TripAndBatteryRepository.DEFAULT_OBC_EFFICIENCY_HIGH_AC
        }

        val batteryKwhAdded = when {
            remainDelta >= 0.05f -> remainDelta
            socKwh >= 0.05f -> socKwh
            session.integratedGridKwh >= 0.05f -> session.integratedGridKwh * obcEfficiency
            else -> 0f
        }

        // Ignore fleeting relay glitches
        if (durationSec < MIN_SESSION_DURATION_SEC && batteryKwhAdded < MIN_BATTERY_KWH_ADDED) {
            return null
        }

        val gridKwhEstimated = if (session.integratedGridKwh >= batteryKwhAdded) {
            session.integratedGridKwh
        } else {
            batteryKwhAdded / obcEfficiency
        }
        val costBrl = gridKwhEstimated * prefs.acTariffBrl
        val sohEst = tripRepo.estimateSohPercent(
            startSoc = session.startSocPercent,
            endSoc = session.lastSocPercent,
            kwhAdded = batteryKwhAdded,
            nominalKwh = prefs.batteryNominalKwh,
            energySource = ChargeSession.SOURCE_BMS_PACK,
            obcEfficiency = obcEfficiency
        )
        val sohConf = tripRepo.classifySohConfidence(socDelta, session.lastSocPercent)

        val record = ChargeSession(
            id = session.id,
            timestampMs = endedAtMs,
            type = "AC",
            startSoc = session.startSocPercent,
            endSoc = session.lastSocPercent,
            kwhAdded = batteryKwhAdded,
            costBrl = costBrl,
            durationSec = durationSec,
            avgPowerKw = avgPowerKw,
            gridKwh = gridKwhEstimated,
            batteryKwh = batteryKwhAdded,
            obcEfficiency = obcEfficiency,
            energySource = ChargeSession.SOURCE_BMS_PACK,
            estimatedSohPercent = sohEst,
            sohConfidence = sohConf,
            autoDetected = true
        )
        val saved = tripRepo.saveChargeSession(record)
        _chargeCompletedEvents.tryEmit(saved)
        return saved
    }
}
