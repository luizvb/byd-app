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
    companion object {
        const val STALE_SESSION_TIMEOUT_MS = 30L * 60_000L
        private const val MAX_SPEED_INTEGRATION_DT_SEC = 120f
        private const val MAX_CONTINUOUS_GAP_SEC = 30f
        private const val MAX_PLAUSIBLE_SPEED_KMH = 200f
        private const val ODO_ROUNDING_ALLOWANCE_KM = 1.5f
        private const val MIN_PLAUSIBLE_ODO_STEP_KM = 1.5f
        private const val MAX_ODO_TO_SPEED_RATIO = 3.5f
        private const val START_BACKFILL_MAX_DIST_KM = 0.3f
    }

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
        var existing = _activeTrip.value

        // If an earlier session was never closed (e.g., car powered off before P poll or ADB dropped),
        // finalize it at its last real sample instead of merging hours/km of untracked driving into a new trip.
        if (existing != null && nowMs - existing.lastSampleAtMs > STALE_SESSION_TIMEOUT_MS) {
            closeStaleSession(existing)
            existing = null
        }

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
                val record = finalizeSession(updated, max(updated.lastSampleAtMs, nowMs))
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

    private fun closeStaleSession(stale: ActiveTripSession) {
        val record = finalizeSession(stale, stale.lastSampleAtMs)
        if (record.distanceKm >= 0.1f || record.durationSec >= 30) {
            tripRepo.saveTripRecord(record)
        }
        tripRepo.clearActiveTrip()
        _activeTrip.value = null
        stateStore.update {
            it.copy(
                tripActive = false,
                tripDistanceKm = 0f,
                tripFuelLiters = 0f,
                tripElectricKwh = 0f,
                tripStartedAtMs = stale.lastSampleAtMs
            )
        }
    }

    /**
     * Manually closes the active trip (if any) and returns the saved [TripRecord].
     */
    @Synchronized
    fun endActiveTripManually(nowMs: Long = System.currentTimeMillis()): TripRecord? {
        val existing = _activeTrip.value ?: return null
        val record = finalizeSession(existing, max(existing.lastSampleAtMs, nowMs))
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

    private fun sanitizeRemainKwh(rawRemainKwh: Float?, socExact: Float?): Float? {
        val maxPlausible = prefs.batteryNominalKwh.coerceAtLeast(1f) * 1.15f
        val validRaw = rawRemainKwh?.takeIf { it.isFinite() && it >= 0f && it <= maxPlausible }
        // Ignore transient 0 kWh readings when SoC is unknown or reports meaningful battery charge
        if (validRaw != null && !(validRaw <= 0.05f && (socExact == null || socExact > 2f))) {
            return validRaw
        }
        return socExact?.takeIf { it.isFinite() && it in 0f..100f }?.let {
            prefs.batteryNominalKwh * (it / 100f)
        }
    }

    private fun sanitizeOdometerKm(raw: Float?): Float? =
        raw?.takeIf { it.isFinite() && it in 0f..2_000_000f }

    private fun createSession(r: LiveTelemetryReading, nowMs: Long): ActiveTripSession {
        val s = stateStore.current
        val socPct = r.socPercent ?: s.socPercent.takeIf { s.telemetryLive }
        val socExact = r.socExactPercent ?: r.socPercent?.toFloat() ?: s.socExactPercent.takeIf { s.telemetryLive }
        val fuelPct = r.fuelPercent ?: s.fuelPercent.takeIf { s.telemetryLive }
        val evRange = r.evRangeKm ?: s.evRangeKm.takeIf { s.telemetryLive }
        val fuelRange = r.fuelRangeKm ?: s.fuelRangeKm.takeIf { s.telemetryLive }
        // Never add 0 for a transiently missing range component (causes phantom ±800 km deltas)
        val totalRange = when {
            evRange != null && fuelRange != null -> evRange + fuelRange
            s.telemetryLive && s.totalRangeKm > 0 -> s.totalRangeKm
            else -> null
        }
        val remainKwh = sanitizeRemainKwh(r.remainKwh, socExact)
        val startOdo = sanitizeOdometerKm(r.odometerKm)?.takeIf { it > 0f }
        val startSpeed = r.speedKmh?.takeIf { it.isFinite() && it in 0f..300f }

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
            startOdometerKm = startOdo,
            lastOdometerKm = startOdo,
            speedSumKmh = startSpeed ?: 0f,
            speedSamples = if (startSpeed != null) 1 else 0,
            lastSpeedKmh = startSpeed,
            driveMode = r.driveMode ?: s.driveMode,
            evHevMode = r.evHevMode ?: s.evHevMode
        )
    }

    private fun accumulateSample(
        prev: ActiveTripSession,
        r: LiveTelemetryReading,
        nowMs: Long
    ): ActiveTripSession {
        val rawDtSec = if (nowMs > prev.lastSampleAtMs) {
            (nowMs - prev.lastSampleAtMs) / 1000f
        } else {
            0f
        }
        val dtSec = rawDtSec.coerceIn(0f, MAX_SPEED_INTEGRATION_DT_SEC)
        val dtHours = dtSec / 3600f
        val nextMaxGapSec = max(prev.maxGapSec, rawDtSec)

        // Validate odometer reading against physically plausible travel distance for the elapsed time.
        // Rejected spikes must NOT overwrite lastOdometerKm or startOdometerKm.
        val rawOdo = sanitizeOdometerKm(r.odometerKm)
        val prevOdo = prev.lastOdometerKm
        val odoUsable = rawOdo != null && !(rawOdo == 0f && (prevOdo ?: 0f) > 0f)
        val maxPlausibleOdoDelta = max(
            MIN_PLAUSIBLE_ODO_STEP_KM,
            (rawDtSec / 3600f) * MAX_PLAUSIBLE_SPEED_KMH + ODO_ROUNDING_ALLOWANCE_KM
        )

        var acceptedOdoDelta: Float? = null
        var nextStartOdo = prev.startOdometerKm
        var nextLastOdo = prevOdo
        var nextRejectedSpikes = prev.rejectedOdometerSpikes

        if (odoUsable && rawOdo != null) {
            when {
                prevOdo == null -> {
                    if (rawOdo > 0f) {
                        nextStartOdo = prev.startOdometerKm ?: rawOdo
                        nextLastOdo = rawOdo
                    }
                }
                rawOdo < prevOdo -> {
                    nextRejectedSpikes += 1
                }
                rawOdo - prevOdo > maxPlausibleOdoDelta -> {
                    nextRejectedSpikes += 1
                }
                else -> {
                    acceptedOdoDelta = rawOdo - prevOdo
                    nextStartOdo = prev.startOdometerKm ?: rawOdo
                    nextLastOdo = rawOdo
                }
            }
        }

        val nextAcceptedOdoDist = prev.acceptedOdometerDistanceKm + (acceptedOdoDelta ?: 0f)

        val speed = r.speedKmh?.takeIf { it.isFinite() && it in 0f..300f }
        val effectiveSpeed = when {
            speed == null -> null
            prev.lastSpeedKmh != null && rawDtSec <= MAX_SPEED_INTEGRATION_DT_SEC -> (prev.lastSpeedKmh + speed) / 2f
            else -> speed
        }
        val stepSpeedDistKm = if (effectiveSpeed != null && effectiveSpeed > 0.5f && dtHours > 0f) {
            effectiveSpeed * dtHours
        } else 0f
        val nextSpeedDist = prev.speedDistanceKm + stepSpeedDistKm

        // Integrate instantaneous consumption against the current interval's movement without
        // double-counting quick polls (which carry speed) and full polls (which carry odometer ticks).
        val consumptionDistKm = when {
            acceptedOdoDelta != null && acceptedOdoDelta > stepSpeedDistKm && stepSpeedDistKm < 0.05f -> acceptedOdoDelta
            stepSpeedDistKm > 0f -> stepSpeedDistKm
            else -> 0f
        }

        val instFuelL100 = r.instantFuelLPer100Km?.takeIf { it.isFinite() && it in 0.1f..50f }
        val deltaFuelL = if (instFuelL100 != null && consumptionDistKm > 0f) {
            (instFuelL100 * consumptionDistKm) / 100f
        } else 0f

        val instElecKwh100 = r.instantElecKwhPer100Km?.takeIf { it.isFinite() && it in 0.5f..80f }
        val deltaElecKwh = if (instElecKwh100 != null && consumptionDistKm > 0f) {
            (instElecKwh100 * consumptionDistKm) / 100f
        } else 0f

        val isHevStep = instFuelL100 != null && instFuelL100 > 0.1f
        val nextEvDist = prev.evDistanceKm + if (!isHevStep) consumptionDistKm else 0f
        val nextHevDist = prev.hevDistanceKm + if (isHevStep) consumptionDistKm else 0f
        val nextActiveMovingSec = prev.activeMovingSec + if (rawDtSec in 0f..MAX_CONTINUOUS_GAP_SEC) rawDtSec else 0f

        val nextSoc = r.socPercent ?: prev.lastSocPercent
        val nextSocExact = r.socExactPercent ?: r.socPercent?.toFloat() ?: prev.lastSocExactPercent
        val nextFuelPct = r.fuelPercent ?: prev.lastFuelPercent
        val nextEvRange = r.evRangeKm ?: prev.lastEvRangeKm
        val nextFuelRange = r.fuelRangeKm ?: prev.lastFuelRangeKm
        val nextTotalRange = if (nextEvRange != null && nextFuelRange != null) {
            nextEvRange + nextFuelRange
        } else {
            prev.lastTotalRangeKm
        }

        val nextRemainKwh = sanitizeRemainKwh(r.remainKwh, nextSocExact) ?: prev.lastRemainingBatteryKwh

        val nearStart = max(nextAcceptedOdoDist, nextSpeedDist) < START_BACKFILL_MAX_DIST_KM
        val startSoc = prev.startSocPercent ?: if (nearStart) r.socPercent else null
        val startSocExact = prev.startSocExactPercent ?: if (nearStart) (r.socExactPercent ?: r.socPercent?.toFloat()) else null
        val startFuelPct = prev.startFuelPercent ?: if (nearStart) r.fuelPercent else null
        val startEv = prev.startEvRangeKm ?: if (nearStart) r.evRangeKm else null
        val startFuel = prev.startFuelRangeKm ?: if (nearStart) r.fuelRangeKm else null
        val startTotal = prev.startTotalRangeKm ?: if (nearStart && nextEvRange != null && nextFuelRange != null) {
            nextEvRange + nextFuelRange
        } else null
        val startRemain = prev.startRemainingBatteryKwh ?: if (nearStart) nextRemainKwh else null

        val provisional = prev.copy(
            lastSampleAtMs = max(prev.lastSampleAtMs, nowMs),
            startSocPercent = startSoc,
            startSocExactPercent = startSocExact,
            lastSocPercent = nextSoc,
            lastSocExactPercent = nextSocExact,
            startFuelPercent = startFuelPct,
            lastFuelPercent = nextFuelPct,
            startEvRangeKm = startEv,
            lastEvRangeKm = nextEvRange,
            startFuelRangeKm = startFuel,
            lastFuelRangeKm = nextFuelRange,
            startTotalRangeKm = startTotal,
            lastTotalRangeKm = nextTotalRange,
            startRemainingBatteryKwh = startRemain,
            lastRemainingBatteryKwh = nextRemainKwh,
            startOdometerKm = nextStartOdo,
            lastOdometerKm = nextLastOdo,
            acceptedOdometerDistanceKm = nextAcceptedOdoDist,
            speedDistanceKm = nextSpeedDist,
            lastSpeedKmh = speed ?: prev.lastSpeedKmh,
            maxGapSec = nextMaxGapSec,
            rejectedOdometerSpikes = nextRejectedSpikes,
            accumulatedFuelLiters = prev.accumulatedFuelLiters + deltaFuelL,
            accumulatedElectricKwh = prev.accumulatedElectricKwh + deltaElecKwh,
            speedSumKmh = prev.speedSumKmh + (speed ?: 0f),
            speedSamples = prev.speedSamples + if (speed != null) 1 else 0,
            fuelRateSumL100 = prev.fuelRateSumL100 + (instFuelL100 ?: 0f),
            fuelRateSamples = prev.fuelRateSamples + if (instFuelL100 != null) 1 else 0,
            elecRateSumKwh100 = prev.elecRateSumKwh100 + (instElecKwh100 ?: 0f),
            elecRateSamples = prev.elecRateSamples + if (instElecKwh100 != null) 1 else 0,
            driveMode = r.driveMode ?: prev.driveMode,
            evHevMode = r.evHevMode ?: prev.evHevMode,
            evDistanceKm = nextEvDist,
            hevDistanceKm = nextHevDist,
            activeMovingSec = nextActiveMovingSec
        )
        return provisional.copy(accumulatedDistanceKm = resolveTripDistanceKm(provisional))
    }

    private fun resolveTripDistanceKm(s: ActiveTripSession): Float {
        val odoDist = s.acceptedOdometerDistanceKm
        val speedDist = s.speedDistanceKm
        val hasHighSpeedCoverage = s.speedSamples >= 3 && s.maxGapSec <= MAX_CONTINUOUS_GAP_SEC
        return when {
            odoDist > 0f && hasHighSpeedCoverage && speedDist >= 0.3f &&
                odoDist > max(speedDist * MAX_ODO_TO_SPEED_RATIO, speedDist + 3f) -> speedDist
            odoDist > 0f -> odoDist
            speedDist > 0f -> speedDist
            else -> s.accumulatedDistanceKm
        }.coerceAtLeast(0f)
    }

    private fun finalizeSession(s: ActiveTripSession, endedAtMs: Long): TripRecord {
        val safeEndedAtMs = max(s.startedAtMs, endedAtMs)
        val wallDurationSec = ((safeEndedAtMs - s.startedAtMs) / 1000L).coerceAtLeast(0L).toInt()
        // Discount idle/sleep gaps >30s from average speed calculation when active moving time was tracked
        val durationSec = wallDurationSec
        val speedDurationSec = if (s.activeMovingSec >= 10f) s.activeMovingSec.toInt() else wallDurationSec
        val durationMin = if (durationSec >= 30) max(1, (durationSec + 30) / 60) else 0

        val totalDistKm = resolveTripDistanceKm(s)
        val splitSum = s.evDistanceKm + s.hevDistanceKm
        val (evDistKm, hevDistKm) = if (splitSum > 0.05f && totalDistKm > 0f) {
            val scale = totalDistKm / splitSum
            (s.evDistanceKm * scale) to (s.hevDistanceKm * scale)
        } else if (s.accumulatedFuelLiters >= 0.01f) {
            0f to totalDistKm
        } else {
            totalDistKm to 0f
        }

        // Guard against 1% integer tank quantization noise (~0.60 L step on 60 L tank)
        val fuelPctDrop = if (s.startFuelPercent != null && s.lastFuelPercent != null) {
            s.startFuelPercent - s.lastFuelPercent
        } else 0
        val tankDropLiters = if (fuelPctDrop >= 2 && totalDistKm >= 2.0f) {
            (fuelPctDrop / 100f) * prefs.fuelTankCapacityLiters
        } else 0f

        val fuelLiters = when {
            s.accumulatedFuelLiters >= 0.01f -> s.accumulatedFuelLiters
            tankDropLiters >= 0.01f -> tankDropLiters
            else -> 0f
        }

        // Signed net battery energy: positive = discharged, negative = engine recharged Blade in HEV/Save Battery
        val signedBatteryDeltaKwh = if (s.startRemainingBatteryKwh != null && s.lastRemainingBatteryKwh != null) {
            s.startRemainingBatteryKwh - s.lastRemainingBatteryKwh
        } else null

        val electricKwhNet = when {
            signedBatteryDeltaKwh != null && kotlin.math.abs(signedBatteryDeltaKwh) >= 0.05f -> signedBatteryDeltaKwh
            s.accumulatedElectricKwh >= 0.02f -> s.accumulatedElectricKwh
            else -> 0f
        }
        val electricKwh = electricKwhNet.coerceAtLeast(0f)

        val avgFuelKmPerL = when {
            totalDistKm >= 0.1f && fuelLiters >= 0.01f -> (totalDistKm / fuelLiters).coerceAtMost(99.9f)
            s.fuelRateSamples > 0 -> {
                val avgL100 = s.fuelRateSumL100 / s.fuelRateSamples
                if (avgL100 > 0.1f) (100f / avgL100).coerceAtMost(99.9f) else null
            }
            else -> null
        }

        val avgElecKwhPer100 = when {
            evDistKm >= 0.1f && electricKwh >= 0.02f -> (electricKwh / evDistKm) * 100f
            totalDistKm >= 0.1f && electricKwh >= 0.02f -> (electricKwh / totalDistKm) * 100f
            s.elecRateSamples > 0 -> s.elecRateSumKwh100 / s.elecRateSamples
            else -> null
        }

        val kwhPerL = tripRepo.fuelEnergyKwhPerL
        val equivLiters = fuelLiters + (electricKwhNet / kwhPerL)
        val combinedKmLEquiv = if (totalDistKm >= 0.1f && equivLiters >= 0.01f) {
            (totalDistKm / equivLiters).coerceAtMost(199.9f)
        } else null

        val avgSpeed = if (speedDurationSec >= 10 && totalDistKm > 0.05f) {
            totalDistKm / (speedDurationSec / 3600f)
        } else if (s.speedSamples > 0) {
            s.speedSumKmh / s.speedSamples
        } else null

        val electricCost = electricKwhNet * prefs.acTariffBrl
        val fuelCost = fuelLiters * prefs.gasPriceBrl
        val baselineGasCost = (totalDistKm / prefs.gasBaselineKmPerL.coerceAtLeast(1f)) * prefs.gasPriceBrl
        val savings = baselineGasCost - (electricCost + fuelCost)

        return TripRecord(
            id = s.id,
            timestampMs = safeEndedAtMs,
            startedAtMs = s.startedAtMs,
            endedAtMs = safeEndedAtMs,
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
            evHevMode = s.evHevMode,
            electricKwhNet = electricKwhNet,
            evDistanceKm = evDistKm,
            hevDistanceKm = hevDistKm,
            fuelEnergyKwhPerL = kwhPerL,
            formulaVersion = 2
        )
    }

    private fun syncStateStoreFromSession(s: ActiveTripSession) {
        val dist = resolveTripDistanceKm(s)
        val signedBatteryDeltaKwh = if (s.startRemainingBatteryKwh != null && s.lastRemainingBatteryKwh != null) {
            s.startRemainingBatteryKwh - s.lastRemainingBatteryKwh
        } else null
        val netKwh = signedBatteryDeltaKwh ?: s.accumulatedElectricKwh

        stateStore.update {
            it.copy(
                tripActive = true,
                tripStartedAtMs = s.startedAtMs,
                tripDistanceKm = dist,
                tripFuelLiters = s.accumulatedFuelLiters,
                tripElectricKwh = max(netKwh.coerceAtLeast(0f), s.accumulatedElectricKwh),
                tripElectricKwhNet = netKwh,
                evTripDistanceKm = s.evDistanceKm,
                hevTripDistanceKm = s.hevDistanceKm
            )
        }
    }
}
