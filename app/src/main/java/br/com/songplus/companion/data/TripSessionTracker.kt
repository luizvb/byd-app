package br.com.songplus.companion.data

import br.com.songplus.companion.automation.LiveTelemetryReading
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max

/**
 * Automatic gear-driven trip tracker for BYD Song Plus DM-i:
 *   - Shift into `D` (with no active trip) -> automatically records trip start & snapshots autonomy/SoC/fuel.
 *   - While in `D` / `R` / `N` -> continuously accumulates distance, fuel (L), energy (kWh), speed and averages.
 *   - Shift into `P` (with active trip) -> closes trip, persists [TripRecord], clears active session,
 *     and emits completion event + pending summary so a dialog is shown immediately (foreground or return).
 */
class TripSessionTracker(
    private val tripRepo: TripAndBatteryRepository,
    private val stateStore: VehicleStateStore,
    private val prefs: AppPrefs
) {
    private val _activeTrip = MutableStateFlow<ActiveTripSession?>(tripRepo.loadActiveTrip())
    val activeTrip: StateFlow<ActiveTripSession?> = _activeTrip.asStateFlow()

    private val _pendingSummary = MutableStateFlow<TripRecord?>(null)
    val pendingSummary: StateFlow<TripRecord?> = _pendingSummary.asStateFlow()

    private val _tripStartedEvents = MutableSharedFlow<ActiveTripSession>(extraBufferCapacity = 4)
    val tripStartedEvents: SharedFlow<ActiveTripSession> = _tripStartedEvents.asSharedFlow()

    private val _tripCompletedEvents = MutableSharedFlow<TripRecord>(extraBufferCapacity = 4)
    val tripCompletedEvents: SharedFlow<TripRecord> = _tripCompletedEvents.asSharedFlow()

    init {
        _activeTrip.value?.let { session ->
            syncStateStoreFromSession(session)
        }
    }

    @Synchronized
    fun onLiveTelemetry(reading: LiveTelemetryReading, nowMs: Long = System.currentTimeMillis()) {
        val gear = reading.gear?.uppercase() ?: return
        val existing = _activeTrip.value

        when {
            existing == null && gear == "D" -> {
                if (!prefs.autoTripTrackingEnabled) return
                val started = createSession(reading, nowMs)
                _activeTrip.value = started
                tripRepo.saveActiveTrip(started)
                syncStateStoreFromSession(started)
                stateStore.update {
                    it.copy(lastActionStatus = "Viagem iniciada automaticamente · Modo D")
                }
                _tripStartedEvents.tryEmit(started)
            }

            existing != null && gear == "P" -> {
                val updated = accumulateSample(existing, reading, nowMs)
                val record = finalizeSession(updated, nowMs)
                tripRepo.saveTripRecord(record)
                tripRepo.clearActiveTrip()
                _activeTrip.value = null

                stateStore.update {
                    it.copy(
                        tripActive = false,
                        tripDistanceKm = record.distanceKm,
                        tripFuelLiters = record.fuelLiters,
                        tripElectricKwh = record.electricKwh,
                        tripStartedAtMs = record.startedAtMs,
                        lastActionStatus = "Viagem encerrada · ${"%.1f".format(record.distanceKm)} km · Modo P"
                    )
                }

                if (prefs.showTripSummaryOnPark) {
                    _pendingSummary.value = record
                }
                _tripCompletedEvents.tryEmit(record)
            }

            existing != null -> {
                // Keep trip active across D, R, and N (e.g. maneuvering or traffic stops)
                val updated = accumulateSample(existing, reading, nowMs)
                _activeTrip.value = updated
                tripRepo.saveActiveTrip(updated)
                syncStateStoreFromSession(updated)
            }
        }
    }

    /**
     * Manually closes the active trip (if any) and returns the saved [TripRecord].
     */
    @Synchronized
    fun endActiveTripManually(nowMs: Long = System.currentTimeMillis()): TripRecord? {
        val existing = _activeTrip.value ?: return null
        val record = finalizeSession(existing, nowMs)
        tripRepo.saveTripRecord(record)
        tripRepo.clearActiveTrip()
        _activeTrip.value = null
        stateStore.update {
            it.copy(
                tripActive = false,
                tripDistanceKm = record.distanceKm,
                tripFuelLiters = record.fuelLiters,
                tripElectricKwh = record.electricKwh,
                tripStartedAtMs = record.startedAtMs
            )
        }
        _pendingSummary.value = record
        _tripCompletedEvents.tryEmit(record)
        return record
    }

    @Synchronized
    fun resetActiveTrip() {
        tripRepo.clearActiveTrip()
        _activeTrip.value = null
        stateStore.update {
            it.copy(
                tripActive = false,
                tripDistanceKm = 0f,
                tripFuelLiters = 0f,
                tripElectricKwh = 0f,
                tripStartedAtMs = System.currentTimeMillis()
            )
        }
    }

    @Synchronized
    fun consumePendingSummary(): TripRecord? {
        val pending = _pendingSummary.value
        _pendingSummary.value = null
        return pending
    }

    fun setPendingSummary(record: TripRecord) {
        _pendingSummary.value = record
    }

    private fun createSession(r: LiveTelemetryReading, nowMs: Long): ActiveTripSession {
        val s = stateStore.current
        val socPct = r.socPercent ?: s.socPercent.takeIf { s.telemetryLive }
        val socExact = r.socExactPercent ?: r.socPercent?.toFloat() ?: s.socExactPercent.takeIf { s.telemetryLive }
        val fuelPct = r.fuelPercent ?: s.fuelPercent.takeIf { s.telemetryLive }
        val evRange = r.evRangeKm ?: s.evRangeKm.takeIf { s.telemetryLive }
        val fuelRange = r.fuelRangeKm ?: s.fuelRangeKm.takeIf { s.telemetryLive }
        val totalRange = if (evRange != null || fuelRange != null) {
            (evRange ?: 0) + (fuelRange ?: 0)
        } else {
            s.totalRangeKm.takeIf { s.telemetryLive }
        }
        val remainKwh = r.remainKwh ?: socExact?.let { prefs.batteryNominalKwh * (it / 100f) }

        return ActiveTripSession(
            startedAtMs = nowMs,
            lastSampleAtMs = nowMs,
            startSocPercent = socPct,
            startSocExactPercent = socExact,
            lastSocPercent = socPct,
            lastSocExactPercent = socExact,
            startFuelPercent = fuelPct,
            lastFuelPercent = fuelPct,
            startEvRangeKm = evRange,
            lastEvRangeKm = evRange,
            startFuelRangeKm = fuelRange,
            lastFuelRangeKm = fuelRange,
            startTotalRangeKm = totalRange,
            lastTotalRangeKm = totalRange,
            startRemainingBatteryKwh = remainKwh,
            lastRemainingBatteryKwh = remainKwh,
            startOdometerKm = r.odometerKm,
            lastOdometerKm = r.odometerKm,
            driveMode = r.driveMode ?: s.driveMode,
            evHevMode = r.evHevMode ?: s.evHevMode
        )
    }

    private fun accumulateSample(
        prev: ActiveTripSession,
        r: LiveTelemetryReading,
        nowMs: Long
    ): ActiveTripSession {
        val dtSec = ((nowMs - prev.lastSampleAtMs) / 1000f).coerceIn(0f, 120f)
        val dtHours = dtSec / 3600f

        val newOdo = r.odometerKm ?: prev.lastOdometerKm
        val deltaDistFromOdo = if (prev.lastOdometerKm != null && r.odometerKm != null && r.odometerKm >= prev.lastOdometerKm) {
            r.odometerKm - prev.lastOdometerKm
        } else null

        val speed = r.speedKmh
        val deltaDistKm = when {
            deltaDistFromOdo != null && deltaDistFromOdo <= 20f -> deltaDistFromOdo
            speed != null && speed > 0.5f && dtHours > 0f -> speed * dtHours
            else -> 0f
        }

        val nextAccumDist = prev.accumulatedDistanceKm + deltaDistKm

        val instFuelL100 = r.instantFuelLPer100Km?.takeIf { it in 0.1f..50f }
        val deltaFuelL = if (instFuelL100 != null && deltaDistKm > 0f) {
            (instFuelL100 * deltaDistKm) / 100f
        } else 0f

        val instElecKwh100 = r.instantElecKwhPer100Km?.takeIf { it in 0.5f..80f }
        val deltaElecKwh = if (instElecKwh100 != null && deltaDistKm > 0f) {
            (instElecKwh100 * deltaDistKm) / 100f
        } else 0f

        val nextSoc = r.socPercent ?: prev.lastSocPercent
        val nextSocExact = r.socExactPercent ?: r.socPercent?.toFloat() ?: prev.lastSocExactPercent
        val nextFuelPct = r.fuelPercent ?: prev.lastFuelPercent
        val nextEvRange = r.evRangeKm ?: prev.lastEvRangeKm
        val nextFuelRange = r.fuelRangeKm ?: prev.lastFuelRangeKm
        val nextTotalRange = if (nextEvRange != null || nextFuelRange != null) {
            (nextEvRange ?: 0) + (nextFuelRange ?: 0)
        } else prev.lastTotalRangeKm

        val nextRemainKwh = r.remainKwh
            ?: nextSocExact?.let { prefs.batteryNominalKwh * (it / 100f) }
            ?: prev.lastRemainingBatteryKwh

        return prev.copy(
            lastSampleAtMs = max(prev.lastSampleAtMs, nowMs),
            lastSocPercent = nextSoc,
            lastSocExactPercent = nextSocExact,
            lastFuelPercent = nextFuelPct,
            lastEvRangeKm = nextEvRange,
            lastFuelRangeKm = nextFuelRange,
            lastTotalRangeKm = nextTotalRange,
            lastRemainingBatteryKwh = nextRemainKwh,
            startOdometerKm = prev.startOdometerKm ?: r.odometerKm,
            lastOdometerKm = newOdo,
            accumulatedDistanceKm = nextAccumDist,
            accumulatedFuelLiters = prev.accumulatedFuelLiters + deltaFuelL,
            accumulatedElectricKwh = prev.accumulatedElectricKwh + deltaElecKwh,
            speedSumKmh = prev.speedSumKmh + (speed ?: 0f),
            speedSamples = prev.speedSamples + if (speed != null) 1 else 0,
            fuelRateSumL100 = prev.fuelRateSumL100 + (instFuelL100 ?: 0f),
            fuelRateSamples = prev.fuelRateSamples + if (instFuelL100 != null) 1 else 0,
            elecRateSumKwh100 = prev.elecRateSumKwh100 + (instElecKwh100 ?: 0f),
            elecRateSamples = prev.elecRateSamples + if (instElecKwh100 != null) 1 else 0,
            driveMode = r.driveMode ?: prev.driveMode,
            evHevMode = r.evHevMode ?: prev.evHevMode
        )
    }

    private fun finalizeSession(s: ActiveTripSession, endedAtMs: Long): TripRecord {
        val durationSec = ((endedAtMs - s.startedAtMs) / 1000L).coerceAtLeast(0L).toInt()
        val durationMin = if (durationSec >= 30) max(1, (durationSec + 30) / 60) else 0

        val totalDistKm = when {
            s.startOdometerKm != null && s.lastOdometerKm != null && s.lastOdometerKm >= s.startOdometerKm ->
                s.lastOdometerKm - s.startOdometerKm
            else -> s.accumulatedDistanceKm
        }.coerceAtLeast(0f)

        val tankDropLiters = if (s.startFuelPercent != null && s.lastFuelPercent != null && s.startFuelPercent > s.lastFuelPercent) {
            ((s.startFuelPercent - s.lastFuelPercent) / 100f) * prefs.fuelTankCapacityLiters
        } else 0f

        val fuelLiters = when {
            s.accumulatedFuelLiters >= 0.01f -> s.accumulatedFuelLiters
            tankDropLiters >= 0.01f -> tankDropLiters
            else -> 0f
        }

        val batteryDropKwh = if (s.startRemainingBatteryKwh != null && s.lastRemainingBatteryKwh != null) {
            (s.startRemainingBatteryKwh - s.lastRemainingBatteryKwh).coerceAtLeast(0f)
        } else 0f

        val electricKwh = when {
            batteryDropKwh >= 0.05f -> batteryDropKwh
            s.accumulatedElectricKwh >= 0.02f -> s.accumulatedElectricKwh
            else -> 0f
        }

        val avgFuelKmPerL = when {
            totalDistKm >= 0.1f && fuelLiters >= 0.01f -> (totalDistKm / fuelLiters).coerceAtMost(99.9f)
            s.fuelRateSamples > 0 -> {
                val avgL100 = s.fuelRateSumL100 / s.fuelRateSamples
                if (avgL100 > 0.1f) (100f / avgL100).coerceAtMost(99.9f) else null
            }
            else -> null
        }

        val avgElecKwhPer100 = when {
            totalDistKm >= 0.1f && electricKwh >= 0.02f -> (electricKwh / totalDistKm) * 100f
            s.elecRateSamples > 0 -> s.elecRateSumKwh100 / s.elecRateSamples
            else -> null
        }

        val equivLiters = fuelLiters + (electricKwh / 8.9f)
        val combinedKmLEquiv = if (totalDistKm >= 0.1f && equivLiters >= 0.01f) {
            (totalDistKm / equivLiters).coerceAtMost(199.9f)
        } else null

        val avgSpeed = if (durationSec >= 10 && totalDistKm > 0.05f) {
            totalDistKm / (durationSec / 3600f)
        } else if (s.speedSamples > 0) {
            s.speedSumKmh / s.speedSamples
        } else null

        val electricCost = electricKwh * prefs.acTariffBrl
        val fuelCost = fuelLiters * prefs.gasPriceBrl
        val baselineGasCost = (totalDistKm / prefs.gasBaselineKmPerL.coerceAtLeast(1f)) * prefs.gasPriceBrl
        val savings = baselineGasCost - (electricCost + fuelCost)

        return TripRecord(
            id = s.id,
            timestampMs = endedAtMs,
            startedAtMs = s.startedAtMs,
            endedAtMs = endedAtMs,
            distanceKm = totalDistKm,
            durationMin = durationMin,
            durationSec = durationSec,
            electricKwh = electricKwh,
            fuelLiters = fuelLiters,
            electricCostBrl = electricCost,
            fuelCostBrl = fuelCost,
            savingsVsGasBrl = savings,
            source = TripRecord.SOURCE_AUTO_GEAR,
            startSocPercent = s.startSocPercent,
            endSocPercent = s.lastSocPercent,
            startFuelPercent = s.startFuelPercent,
            endFuelPercent = s.lastFuelPercent,
            startEvRangeKm = s.startEvRangeKm,
            endEvRangeKm = s.lastEvRangeKm,
            startFuelRangeKm = s.startFuelRangeKm,
            endFuelRangeKm = s.lastFuelRangeKm,
            startTotalRangeKm = s.startTotalRangeKm,
            endTotalRangeKm = s.lastTotalRangeKm,
            avgFuelKmPerL = avgFuelKmPerL,
            avgElecKwhPer100Km = avgElecKwhPer100,
            combinedKmPerLEquiv = combinedKmLEquiv,
            avgSpeedKmh = avgSpeed,
            driveMode = s.driveMode,
            evHevMode = s.evHevMode
        )
    }

    private fun syncStateStoreFromSession(s: ActiveTripSession) {
        val dist = when {
            s.startOdometerKm != null && s.lastOdometerKm != null && s.lastOdometerKm >= s.startOdometerKm ->
                s.lastOdometerKm - s.startOdometerKm
            else -> s.accumulatedDistanceKm
        }.coerceAtLeast(0f)

        val batteryDropKwh = if (s.startRemainingBatteryKwh != null && s.lastRemainingBatteryKwh != null) {
            (s.startRemainingBatteryKwh - s.lastRemainingBatteryKwh).coerceAtLeast(0f)
        } else 0f

        stateStore.update {
            it.copy(
                tripActive = true,
                tripStartedAtMs = s.startedAtMs,
                tripDistanceKm = dist,
                tripFuelLiters = s.accumulatedFuelLiters,
                tripElectricKwh = max(batteryDropKwh, s.accumulatedElectricKwh)
            )
        }
    }
}
