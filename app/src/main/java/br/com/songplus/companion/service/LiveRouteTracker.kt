package br.com.songplus.companion.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.RouteGeometry
import br.com.songplus.companion.data.RoutePoint
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.RouteSession
import br.com.songplus.companion.data.VehicleStateStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Real-time GPS route, altitude, road slope/inclination, and vehicle consumption tracker.
 * Runs inside [CompanionService] using native [LocationManager] on a dedicated background
 * [HandlerThread] (zero Main Thread I/O, zero Google Play Services dependency) plus optional
 * gravity/accelerometer pitch & roll.
 */
class LiveRouteTracker(
    private val context: Context,
    private val prefs: AppPrefs,
    private val stateStore: VehicleStateStore,
    val routeRepo: RouteRepository
) {
    companion object {
        private const val INDEX_DEBOUNCE_MS = 10_000L
        private const val SLOPE_WINDOW_MAX_POINTS = 24
    }

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val motionSensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var gpsThread: HandlerThread? = null
    private var gpsHandler: Handler? = null

    val hasMotionSensor: Boolean get() = motionSensor != null

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _activeSession = MutableStateFlow<RouteSession?>(null)
    val activeSession: StateFlow<RouteSession?> = _activeSession.asStateFlow()

    private val _activePoints = MutableStateFlow<List<RoutePoint>>(emptyList())
    val activePoints: StateFlow<List<RoutePoint>> = _activePoints.asStateFlow()

    private val _latestPoint = MutableStateFlow<RoutePoint?>(null)
    val latestPoint: StateFlow<RoutePoint?> = _latestPoint.asStateFlow()

    private val _gpsStatus = MutableStateFlow("GPS desligado")
    val gpsStatus: StateFlow<String> = _gpsStatus.asStateFlow()

    private val _livePitchDeg = MutableStateFlow<Float?>(null)
    val livePitchDeg: StateFlow<Float?> = _livePitchDeg.asStateFlow()

    private val _liveRollDeg = MutableStateFlow<Float?>(null)
    val liveRollDeg: StateFlow<Float?> = _liveRollDeg.asStateFlow()

    private var smoothedAltitudeM: Double? = null
    private var lastRawPitchDeg: Float? = null
    private var lastRawRollDeg: Float? = null
    private var lastAcceptedLocation: Location? = null
    private var lastGpsFixMs: Long = 0L
    private val slopeWindow = ArrayDeque<RoutePoint>()
    private var pointsBuffer = mutableListOf<RoutePoint>()
    private var statsAcc = IncrementalStats()

    /** O(1) incremental aggregator avoiding O(N) full-buffer scans on every GPS fix. */
    private class IncrementalStats {
        var count = 0
        var gainM = 0.0
        var lossM = 0.0
        var minAlt: Double? = null
        var maxAlt: Double? = null
        var lastRefAlt: Double? = null
        var maxUpSlope: Float? = null
        var maxDownSlope: Float? = null
        var slopeSum = 0.0
        var slopeCount = 0
        var maxSpeed = 0f
        var speedSum = 0.0
        var maxPowerKw: Float? = null
        var maxRegenKw: Float? = null
        var maxPitch: Float? = null
        var maxRoll: Float? = null
        var startSoc: Float? = null
        var endSoc: Float? = null
        var prevDistKm = 0f
        var kmLWeightedDist = 0.0
        var kmLLitersSum = 0.0
        var kmLSumFallback = 0.0
        var kmLCount = 0
        var kwhWeightedDist = 0.0
        var kwhEnergySum = 0.0
        var kwhSumFallback = 0.0
        var kwhCount = 0

        fun reset() {
            count = 0; gainM = 0.0; lossM = 0.0
            minAlt = null; maxAlt = null; lastRefAlt = null
            maxUpSlope = null; maxDownSlope = null; slopeSum = 0.0; slopeCount = 0
            maxSpeed = 0f; speedSum = 0.0
            maxPowerKw = null; maxRegenKw = null
            maxPitch = null; maxRoll = null
            startSoc = null; endSoc = null
            prevDistKm = 0f
            kmLWeightedDist = 0.0; kmLLitersSum = 0.0; kmLSumFallback = 0.0; kmLCount = 0
            kwhWeightedDist = 0.0; kwhEnergySum = 0.0; kwhSumFallback = 0.0; kwhCount = 0
        }

        fun addAndBuild(base: RouteSession, p: RoutePoint): RouteSession {
            val segDistKm = if (count == 0) 0.0 else (p.distanceKm - prevDistKm).toDouble().coerceAtLeast(0.0)
            prevDistKm = p.distanceKm
            count++

            if (startSoc == null && p.socExactPercent != null) startSoc = p.socExactPercent
            if (p.socExactPercent != null) endSoc = p.socExactPercent

            p.altitudeM?.let { alt ->
                minAlt = if (minAlt == null) alt else min(minAlt!!, alt)
                maxAlt = if (maxAlt == null) alt else max(maxAlt!!, alt)
                if (lastRefAlt == null) {
                    lastRefAlt = alt
                } else {
                    val d = alt - lastRefAlt!!
                    if (abs(d) >= RouteGeometry.ELEVATION_HYSTERESIS_M) {
                        if (d > 0) gainM += d else lossM += abs(d)
                        lastRefAlt = alt
                    }
                }
            }

            p.slopePercent?.let { s ->
                if (maxUpSlope == null || s > maxUpSlope!!) maxUpSlope = s
                if (maxDownSlope == null || s < maxDownSlope!!) maxDownSlope = s
                slopeSum += abs(s)
                slopeCount++
            }

            if (p.speedKmh > maxSpeed) maxSpeed = p.speedKmh
            speedSum += p.speedKmh

            p.powerKw?.let { kw ->
                if (kw >= 0f) {
                    maxPowerKw = if (maxPowerKw == null) kw else max(maxPowerKw!!, kw)
                } else {
                    val regen = abs(kw)
                    maxRegenKw = if (maxRegenKw == null) regen else max(maxRegenKw!!, regen)
                }
            }

            p.pitchDegrees?.let { pitch ->
                val a = abs(pitch)
                maxPitch = if (maxPitch == null) a else max(maxPitch!!, a)
            }
            p.rollDegrees?.let { roll ->
                val a = abs(roll)
                maxRoll = if (maxRoll == null) a else max(maxRoll!!, a)
            }

            p.kmPerL?.takeIf { it.isFinite() && it in 0.5f..99.9f }?.let { kmL ->
                kmLSumFallback += kmL
                kmLCount++
                if (segDistKm > 0.001) {
                    kmLWeightedDist += segDistKm
                    kmLLitersSum += segDistKm / kmL
                }
            }
            p.elecKwhPer100Km?.takeIf { it.isFinite() && it in -60f..120f }?.let { kwh100 ->
                kwhSumFallback += kwh100
                kwhCount++
                if (segDistKm > 0.001) {
                    kwhWeightedDist += segDistKm
                    kwhEnergySum += kwh100 * segDistKm
                }
            }

            val durSec = ((p.timestampMs - base.startedAtMs) / 1000L).coerceAtLeast(0L).toInt()
            val distKm = p.distanceKm.coerceAtLeast(0f)
            val avgSpeed = if (durSec >= 10 && distKm > 0.05f) {
                distKm / (durSec / 3600f)
            } else {
                (speedSum / count).toFloat()
            }
            val avgKmL = when {
                kmLWeightedDist > 0.01 && kmLLitersSum > 1e-5 -> (kmLWeightedDist / kmLLitersSum).toFloat().coerceIn(0.5f, 99.9f)
                kmLCount > 0 -> (kmLSumFallback / kmLCount).toFloat()
                else -> null
            }
            val avgKwh = when {
                kwhWeightedDist > 0.01 -> (kwhEnergySum / kwhWeightedDist).toFloat()
                kwhCount > 0 -> (kwhSumFallback / kwhCount).toFloat()
                else -> null
            }

            return base.copy(
                pointCount = count,
                distanceKm = distKm,
                durationSec = durSec,
                elevationGainM = gainM.toFloat(),
                elevationLossM = lossM.toFloat(),
                minAltitudeM = minAlt,
                maxAltitudeM = maxAlt,
                maxUphillSlopePercent = maxUpSlope,
                maxDownhillSlopePercent = maxDownSlope,
                avgSlopePercent = if (slopeCount > 0) (slopeSum / slopeCount).toFloat() else null,
                maxSpeedKmh = maxSpeed,
                avgSpeedKmh = avgSpeed,
                maxPowerKw = maxPowerKw,
                maxRegenKw = maxRegenKw,
                startSocPercent = startSoc ?: base.startSocPercent,
                endSocPercent = endSoc ?: base.endSocPercent,
                avgKmPerL = avgKmL,
                avgKwhPer100Km = avgKwh,
                maxPitchDeg = maxPitch,
                maxRollDeg = maxRoll
            )
        }
    }

    private fun ensureGpsLooper(): android.os.Looper {
        val existing = gpsThread
        if (existing != null && existing.isAlive) return existing.looper
        val t = HandlerThread("LiveRouteTracker-GPS").apply { start() }
        gpsThread = t
        gpsHandler = Handler(t.looper)
        return t.looper
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            handleLocation(location)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

        override fun onProviderEnabled(provider: String) {
            if (_isRecording.value) {
                _gpsStatus.value = "GPS ativo · aguardando sinal..."
            }
        }

        override fun onProviderDisabled(provider: String) {
            if (provider == LocationManager.GPS_PROVIDER && _isRecording.value) {
                _gpsStatus.value = "Provedor GPS desativado no Android"
            }
        }
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val v = event?.values ?: return
            if (v.size < 3) return
            val x = v[0]
            val y = v[1]
            val z = v[2]
            val norm = sqrt((x * x + y * y + z * z).toDouble())
            if (norm < 1.0) return

            val rawPitch = Math.toDegrees(atan2(y.toDouble(), sqrt((x * x + z * z).toDouble()))).toFloat()
            val rawRoll = Math.toDegrees(atan2(x.toDouble(), sqrt((y * y + z * z).toDouble()))).toFloat()

            val alpha = 0.15f
            val smPitch = lastRawPitchDeg?.let { it + alpha * (rawPitch - it) } ?: rawPitch
            val smRoll = lastRawRollDeg?.let { it + alpha * (rawRoll - it) } ?: rawRoll
            lastRawPitchDeg = smPitch
            lastRawRollDeg = smRoll

            _livePitchDeg.value = (smPitch - prefs.routePitchZeroDeg).coerceIn(-60f, 60f)
            _liveRollDeg.value = (smRoll - prefs.routeRollZeroDeg).coerceIn(-60f, 60f)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    init {
        routeRepo.closeOrphanedSessions()
    }

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun calibrateLevelNow(): Boolean {
        val p = lastRawPitchDeg ?: return false
        val r = lastRawRollDeg ?: return false
        prefs.routePitchZeroDeg = p
        prefs.routeRollZeroDeg = r
        _livePitchDeg.value = 0f
        _liveRollDeg.value = 0f
        return true
    }

    fun startSensorOnly() {
        val sensor = motionSensor ?: return
        runCatching {
            sensorManager?.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stopSensorIfIdle() {
        if (!_isRecording.value) {
            runCatching { sensorManager?.unregisterListener(sensorListener) }
        }
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun startTracking(customName: String? = null, tripId: String? = null): Pair<Boolean, String> {
        if (_isRecording.value) return true to "Rastreio de rota já está ativo."
        if (!hasLocationPermission()) {
            _gpsStatus.value = "Permissão de localização pendente"
            return false to "Conceda a permissão de Localização (GPS) para traçar a rota."
        }
        val lm = locationManager
        if (lm == null) {
            _gpsStatus.value = "GPS indisponível neste dispositivo"
            return false to "LocationManager indisponível na central."
        }

        val gpsEnabled = runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
        val netEnabled = runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)
        if (!gpsEnabled && !netEnabled) {
            _gpsStatus.value = "GPS desativado nas configurações do Android"
            return false to "Ative a Localização nas configurações da multimídia."
        }

        val session = routeRepo.createSession(name = customName, tripId = tripId)
        pointsBuffer = mutableListOf()
        slopeWindow.clear()
        statsAcc.reset()
        smoothedAltitudeM = null
        lastAcceptedLocation = null
        lastGpsFixMs = 0L

        _activeSession.value = session
        _activePoints.value = emptyList()
        _latestPoint.value = null
        _isRecording.value = true
        prefs.routeTrackingEnabled = true
        _gpsStatus.value = if (gpsEnabled) "Aguardando fix de satélite GPS..." else "Aguardando localização de rede..."

        stateStore.update {
            it.copy(
                routeRecording = true,
                routePointsCount = 0,
                routeDistanceKm = 0f,
                routeSlopePercent = null,
                routeAltitudeM = null
            )
        }

        val minTimeMs = (prefs.routeMinIntervalSec * 1000L).coerceAtLeast(1000L)
        val minDistM = prefs.routeMinDistanceM.toFloat().coerceAtLeast(5f)
        val gpsLooper = ensureGpsLooper()

        runCatching {
            if (gpsEnabled) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, minTimeMs, 2f, locationListener, gpsLooper)
            }
            if (netEnabled) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, maxOf(minTimeMs, 4000L), minDistM, locationListener, gpsLooper)
            }
        }
        startSensorOnly()

        // Seed on background GPS handler to avoid disk I/O on caller UI thread
        val seed = runCatching {
            (if (gpsEnabled) lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) else null)
                ?: (if (netEnabled) lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) else null)
        }.getOrNull()
        if (seed != null && (System.currentTimeMillis() - seed.time) < 120_000L) {
            gpsHandler?.post { handleLocation(seed) }
        }

        return true to "Rastreio de rota iniciado!"
    }

    @Synchronized
    fun stopTracking(save: Boolean = true): RouteSession? {
        runCatching { locationManager?.removeUpdates(locationListener) }
        runCatching { sensorManager?.unregisterListener(sensorListener) }

        val currentSession = _activeSession.value
        _isRecording.value = false
        prefs.routeTrackingEnabled = false
        _gpsStatus.value = "GPS desligado"

        val finalized = if (currentSession != null) {
            if (save && pointsBuffer.isNotEmpty()) {
                routeRepo.flushIndex()
                routeRepo.finishSession(currentSession.id)
            } else {
                routeRepo.deleteSession(currentSession.id)
                null
            }
        } else null

        _activeSession.value = null
        stateStore.update {
            it.copy(
                routeRecording = false,
                routeSlopePercent = null
            )
        }
        return finalized
    }

    fun release() {
        runCatching { locationManager?.removeUpdates(locationListener) }
        runCatching { sensorManager?.unregisterListener(sensorListener) }
        val active = _activeSession.value
        if (active != null) {
            if (pointsBuffer.isNotEmpty()) {
                routeRepo.flushIndex()
                routeRepo.finishSession(active.id)
            } else {
                routeRepo.deleteSession(active.id)
            }
        }
        gpsThread?.quitSafely()
        gpsThread = null
        gpsHandler = null
        _isRecording.value = false
    }

    @Synchronized
    private fun handleLocation(location: Location) {
        val session = _activeSession.value ?: return
        val nowMs = if (location.time > 0L) location.time else System.currentTimeMillis()

        val isGps = location.provider == LocationManager.GPS_PROVIDER
        if (isGps) {
            lastGpsFixMs = System.currentTimeMillis()
        } else if (System.currentTimeMillis() - lastGpsFixMs < 15_000L) {
            return
        }
        if (location.hasAccuracy() && location.accuracy > 120f && pointsBuffer.isNotEmpty()) {
            _gpsStatus.value = "Sinal fraco (±${location.accuracy.toInt()} m)"
            return
        }

        val prevPoint = pointsBuffer.lastOrNull()
        val prevLoc = lastAcceptedLocation
        val dtSec = if (prevPoint != null) ((nowMs - prevPoint.timestampMs) / 1000.0).coerceAtLeast(0.0) else 0.0
        val horizDistM = if (prevPoint != null) {
            RouteGeometry.haversineDistanceMeters(prevPoint.latitude, prevPoint.longitude, location.latitude, location.longitude)
        } else {
            0.0
        }

        val minInterval = prefs.routeMinIntervalSec.toDouble()
        val minDist = prefs.routeMinDistanceM.toDouble()
        if (prevPoint != null) {
            val movedEnough = horizDistM >= minDist && dtSec >= 1.0
            val intervalPassedAndMoved = dtSec >= minInterval && horizDistM >= 5.0
            val heartbeatStopped = dtSec >= 20.0
            if (!movedEnough && !intervalPassedAndMoved && !heartbeatStopped) {
                return
            }
        }

        val snap = stateStore.current
        val gpsSpeedKmh = if (location.hasSpeed()) (location.speed * 3.6f).coerceIn(0f, 300f) else 0f
        val effectiveSpeedKmh = if (snap.telemetryLive && snap.speedKmh >= 0f) snap.speedKmh else gpsSpeedKmh

        val totalDistKm = if (prevPoint != null) {
            val stepM = if (horizDistM < 4.0 && effectiveSpeedKmh < 1.5f) 0.0 else horizDistM
            prevPoint.distanceKm + (stepM / 1000.0).toFloat()
        } else {
            0f
        }

        val bearing = when {
            location.hasBearing() && location.bearing != 0f -> location.bearing
            prevLoc != null && horizDistM >= 5.0 ->
                RouteGeometry.bearingDegrees(prevLoc.latitude, prevLoc.longitude, location.latitude, location.longitude)
            else -> prevPoint?.bearingDeg
        }

        // Gentle EMA smoothing (alpha = 0.25) + sliding-window ≥50m slope baseline
        val rawAlt = if (location.hasAltitude()) location.altitude else null
        val smoothedAlt = if (rawAlt != null) {
            val next = RouteGeometry.smoothAltitude(smoothedAltitudeM, rawAlt, alpha = 0.25)
            smoothedAltitudeM = next
            next
        } else {
            smoothedAltitudeM
        }

        var elevDeltaM: Float? = null
        var slopePct: Float? = null
        var slopeDeg: Float? = null
        var verticalSpeedMps: Float? = null

        if (smoothedAlt != null && slopeWindow.isNotEmpty()) {
            // Find the most recent anchor in the sliding window at least 50m behind current fix
            var anchor: RoutePoint? = null
            for (idx in slopeWindow.indices.reversed()) {
                val cand = slopeWindow[idx]
                if (cand.altitudeM == null) continue
                val d = RouteGeometry.haversineDistanceMeters(cand.latitude, cand.longitude, location.latitude, location.longitude)
                if (d >= RouteGeometry.SLIDING_SLOPE_MIN_DIST_M) {
                    anchor = cand
                    break
                }
            }
            val anchorAlt = anchor?.altitudeM
            if (anchor != null && anchorAlt != null) {
                val dAlt = smoothedAlt - anchorAlt
                val refDistM = RouteGeometry.haversineDistanceMeters(anchor.latitude, anchor.longitude, location.latitude, location.longitude)
                val dTime = ((nowMs - anchor.timestampMs) / 1000.0).coerceAtLeast(0.1)
                val computed = RouteGeometry.computeSlope(dAlt, refDistM, RouteGeometry.SLIDING_SLOPE_MIN_DIST_M)
                if (computed != null) {
                    elevDeltaM = (smoothedAlt - (prevPoint?.altitudeM ?: anchorAlt)).toFloat()
                    slopePct = computed.first
                    slopeDeg = computed.second
                    verticalSpeedMps = (dAlt / dTime).toFloat().coerceIn(-15f, 15f)
                }
            }
        }

        var fuelL100: Float? = null
        var kmPerL: Float? = null
        var elecKwh100: Float? = null
        var isEstimated = false
        var powerKw: Float? = null
        var socExact: Float? = null
        var evRangeKm: Int? = null
        var fuelRangeKm: Int? = null
        var driveMode: String? = null
        var evHevMode: String? = null
        var gear: String? = null
        var highRegen: Boolean? = null
        var outsideTempC: Int? = null
        var acOn: Boolean? = null
        var battery12v: Float? = null

        if (snap.telemetryLive) {
            powerKw = snap.powerKw
            socExact = snap.socExactPercent
            evRangeKm = snap.evRangeKm
            fuelRangeKm = snap.fuelRangeKm
            driveMode = snap.driveMode
            evHevMode = snap.evHevMode
            gear = snap.gear
            highRegen = snap.highRegen
            outsideTempC = snap.outsideTempC
            acOn = snap.acOn
            battery12v = snap.battery12vVolts

            if (snap.instantFuelLPer100Km > 0.1f) {
                fuelL100 = snap.instantFuelLPer100Km
                kmPerL = (100f / snap.instantFuelLPer100Km).coerceAtMost(99.9f)
            }
            if (snap.consumptionKwhPer100 > 0.5f) {
                elecKwh100 = snap.consumptionKwhPer100
            }

            val estFromPower = RouteGeometry.estimateElecKwhPer100Km(snap.powerKw, effectiveSpeedKmh)
            val deltaDistKm = (totalDistKm - (prevPoint?.distanceKm ?: 0f)).coerceAtLeast(0f)
            val estFromSoc = RouteGeometry.computeDeltaKwhPer100Km(
                prevPoint?.socExactPercent,
                snap.socExactPercent,
                prefs.batteryNominalKwh,
                deltaDistKm
            )

            if (snap.powerKw < -1.0f && estFromPower != null) {
                elecKwh100 = estFromPower
                isEstimated = true
            } else if (elecKwh100 == null) {
                val fallback = estFromPower ?: estFromSoc
                if (fallback != null) {
                    elecKwh100 = fallback
                    isEstimated = true
                }
            }
        }

        val point = RoutePoint(
            timestampMs = nowMs,
            latitude = location.latitude,
            longitude = location.longitude,
            accuracyM = if (location.hasAccuracy()) location.accuracy else null,
            altitudeM = smoothedAlt,
            bearingDeg = bearing,
            distanceKm = totalDistKm,
            speedKmh = effectiveSpeedKmh,
            elevationDeltaM = elevDeltaM,
            slopePercent = slopePct,
            slopeDegrees = slopeDeg,
            verticalSpeedMps = verticalSpeedMps,
            pitchDegrees = _livePitchDeg.value,
            rollDegrees = _liveRollDeg.value,
            powerKw = powerKw,
            socExactPercent = socExact,
            evRangeKm = evRangeKm,
            fuelRangeKm = fuelRangeKm,
            fuelLPer100Km = fuelL100,
            kmPerL = kmPerL,
            elecKwhPer100Km = elecKwh100,
            consumptionEstimated = isEstimated,
            driveMode = driveMode,
            evHevMode = evHevMode,
            gear = gear,
            highRegen = highRegen,
            outsideTempC = outsideTempC,
            acOn = acOn,
            battery12vVolts = battery12v
        )

        pointsBuffer.add(point)
        lastAcceptedLocation = location
        if (smoothedAlt != null) {
            slopeWindow.addLast(point)
            while (slopeWindow.size > SLOPE_WINDOW_MAX_POINTS) {
                slopeWindow.removeFirst()
            }
        }

        val updatedSession = statsAcc.addAndBuild(session, point)
        routeRepo.appendPoint(session.id, point, updatedSession, debounceIndexMs = INDEX_DEBOUNCE_MS)

        _activeSession.value = updatedSession
        _activePoints.value = pointsBuffer.toList()
        _latestPoint.value = point

        val accTxt = if (location.hasAccuracy()) "±${location.accuracy.toInt()}m" else ""
        val srcTxt = if (isGps) "GPS" else "Rede"
        val slopeTxt = slopePct?.let { " · ${if (it >= 0f) "+" else ""}${"%.1f".format(it)}%" }.orEmpty()
        _gpsStatus.value = "$srcTxt $accTxt · ${pointsBuffer.size} pts$slopeTxt"

        stateStore.update {
            it.copy(
                routeRecording = true,
                routePointsCount = pointsBuffer.size,
                routeDistanceKm = updatedSession.distanceKm,
                routeSlopePercent = slopePct ?: it.routeSlopePercent,
                routeAltitudeM = smoothedAlt ?: it.routeAltitudeM
            )
        }
    }
}

