package br.com.songplus.companion.audio

import java.util.Locale
import kotlin.math.abs

/**
 * Opt-in Speed-Compensated Volume / Acoustic Contour controller (SVC / GALA) driven by live
 * vehicle speed (`km/h`) from `autoservice` or GPS fallback.
 *
 * Disabled by default so it never double-compensates alongside BYD DiLink's stock SVC setting.
 * Uses deadband (`< 15 km/h`), spike rejection, median-of-3 filtering, EMA smoothing,
 * automatic pause in `P`/`R`, and manual volume-change override.
 */
class SpeedCompensatedAudioController(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    var deadbandKmh: Float = DEFAULT_DEADBAND_KMH,
    var maxSpeedKmh: Float = DEFAULT_MAX_SPEED_KMH,
    var maxGainDb: Float = DEFAULT_MAX_GAIN_DB,
    var emaAlpha: Float = DEFAULT_EMA_ALPHA,
    var gainRampAlpha: Float = DEFAULT_GAIN_RAMP_ALPHA,
    var maxAccelMps2: Float = DEFAULT_MAX_ACCEL_MPS2
) {
    companion object {
        const val DEFAULT_DEADBAND_KMH = 15f
        const val DEFAULT_MAX_SPEED_KMH = 120f
        const val DEFAULT_MAX_GAIN_DB = 3.0f
        const val DEFAULT_EMA_ALPHA = 0.25f
        const val DEFAULT_GAIN_RAMP_ALPHA = 0.30f
        const val DEFAULT_MAX_ACCEL_MPS2 = 12.0f
        const val DEFAULT_MANUAL_PAUSE_MS = 120_000L
    }

    private val lock = Any()
    private val recentSamples = ArrayDeque<Float>(3)

    @Volatile
    var enabled: Boolean = false
        set(value) = synchronized(lock) {
            field = value
            if (!value) {
                resetLocked()
            }
        }

    /** User-selectable compensation curve intensity (`0f..1f`). */
    @Volatile
    var sensitivity: Float = 1.0f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    @Volatile
    var currentGainDb: Float = 0f
        private set

    @Volatile
    var filteredSpeedKmh: Float = 0f
        private set

    @Volatile
    var isPausedByManualVolume: Boolean = false
        private set

    @Volatile
    var isPausedByGear: Boolean = false
        private set

    private var lastAcceptedSpeedKmh: Float? = null
    private var lastSampleTimestampMs: Long = 0L
    private var manualPauseUntilMs: Long = 0L
    private var lastObservedVolume: Int? = null

    /**
     * Ingests a new speed/gear reading and returns the smoothed gain suggestion (`0f..maxGainDb`)
     * to feed into [BassBoostEqualizerManager.setSpeedCompensationDb].
     */
    fun onSpeedSample(
        speedKmh: Float,
        gear: String? = null,
        currentMediaVolume: Int? = null
    ): Float = synchronized(lock) {
        if (!enabled) {
            currentGainDb = 0f
            return 0f
        }
        val now = clockMs()

        // Pause if the driver adjusted volume manually via steering wheel / screen
        if (currentMediaVolume != null) {
            val prevVol = lastObservedVolume
            lastObservedVolume = currentMediaVolume
            if (prevVol != null && prevVol != currentMediaVolume) {
                manualPauseUntilMs = now + DEFAULT_MANUAL_PAUSE_MS
            }
        }
        isPausedByManualVolume = now < manualPauseUntilMs

        val normalizedGear = gear?.trim()?.uppercase(Locale.ROOT)
        isPausedByGear = normalizedGear == "P" || normalizedGear == "R"

        if (isPausedByManualVolume || isPausedByGear) {
            currentGainDb = rampToward(currentGainDb, 0f, gainRampAlpha)
            if (currentGainDb < 0.02f) currentGainDb = 0f
            return currentGainDb
        }

        if (!speedKmh.isFinite() || speedKmh < 0f) {
            return currentGainDb
        }

        // Reject physically implausible acceleration spikes (> 12 m/s^2)
        val prevSpeed = lastAcceptedSpeedKmh
        val dtSec = if (lastSampleTimestampMs > 0L) ((now - lastSampleTimestampMs) / 1000f) else 0f
        if (prevSpeed != null && dtSec >= 0.25f) {
            val accelMps2 = abs(speedKmh - prevSpeed) / (3.6f * dtSec)
            if (accelMps2 > maxAccelMps2) {
                return currentGainDb
            }
        }
        lastAcceptedSpeedKmh = speedKmh
        lastSampleTimestampMs = now

        if (recentSamples.size == 3) recentSamples.removeFirst()
        recentSamples.addLast(speedKmh)
        val medianSpeed = medianOf(recentSamples)

        val alpha = emaAlpha.coerceIn(0.05f, 1f)
        filteredSpeedKmh = if (filteredSpeedKmh <= 0.01f && medianSpeed > 0f) {
            medianSpeed
        } else {
            filteredSpeedKmh + alpha * (medianSpeed - filteredSpeedKmh)
        }

        val targetGainDb = computeTargetGainDb(filteredSpeedKmh)
        currentGainDb = rampToward(currentGainDb, targetGainDb, gainRampAlpha.coerceIn(0.05f, 1f))
            .coerceIn(0f, maxGainDb.coerceAtLeast(0f))
        if (currentGainDb < 0.02f) currentGainDb = 0f
        return currentGainDb
    }

    /**
     * Marks a manual volume change explicitly (e.g., from steering-wheel / dock volume buttons)
     * so SVC pauses automatically for [pauseDurationMs].
     */
    fun onManualVolumeChanged(
        newVolume: Int,
        pauseDurationMs: Long = DEFAULT_MANUAL_PAUSE_MS
    ) = synchronized(lock) {
        val now = clockMs()
        lastObservedVolume = newVolume
        manualPauseUntilMs = now + pauseDurationMs.coerceAtLeast(0L)
        isPausedByManualVolume = pauseDurationMs > 0L
    }

    fun clearManualOverride() = synchronized(lock) {
        manualPauseUntilMs = 0L
        isPausedByManualVolume = false
    }

    fun reset() = synchronized(lock) {
        resetLocked()
    }

    /**
     * Maps filtered speed to a smooth curve inside `0f..maxGainDb`:
     * flat `0 dB` below [deadbandKmh], progressive rise until [maxSpeedKmh].
     */
    fun computeTargetGainDb(speedKmh: Float): Float {
        if (!speedKmh.isFinite() || speedKmh < deadbandKmh) return 0f
        val span = (maxSpeedKmh - deadbandKmh).coerceAtLeast(1f)
        val norm = ((speedKmh - deadbandKmh) / span).coerceIn(0f, 1f)
        // Mild square-root curve matches logarithmic perceived road-noise rise at mid highway speeds
        val shaped = kotlin.math.sqrt(norm)
        return (shaped * maxGainDb * sensitivity).coerceIn(0f, maxGainDb.coerceAtLeast(0f))
    }

    private fun medianOf(values: Collection<Float>): Float {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun rampToward(current: Float, target: Float, alpha: Float): Float =
        current + alpha * (target - current)

    private fun resetLocked() {
        recentSamples.clear()
        filteredSpeedKmh = 0f
        currentGainDb = 0f
        lastAcceptedSpeedKmh = null
        lastSampleTimestampMs = 0L
        manualPauseUntilMs = 0L
        isPausedByManualVolume = false
        isPausedByGear = false
    }
}
