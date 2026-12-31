package br.com.songplus.companion.camera

/**
 * Uniform frame-rate decimation gate inspired by OverDrive's `CaptureCadenceGate` (MIT).
 *
 * BYD's HAL runs natively near 25/30 fps and its internal rate limiter can introduce uneven
 * 33/67/100 ms intervals. Decimating by monotonic HAL timestamps keeps recording cadence
 * uniform (e.g. 15 fps = every 2nd frame from 30 fps) without bursting after stalls.
 */
class CaptureCadenceGate(
    @Volatile var targetFps: Int = DEFAULT_TARGET_FPS
) {
    private var nextDueNs: Long = 0L
    private var lastAcceptedNs: Long = 0L
    private var configuredFps: Int = 0

    fun shouldAccept(frameTimestampNs: Long): Boolean {
        val fps = targetFps.coerceIn(1, 60)
        val intervalNs = 1_000_000_000L / fps
        // Allow up to 25% early arrival so a 30 fps sensor cleanly yields 15 fps even with minor HAL wobble.
        val earlyToleranceNs = (intervalNs / 4L).coerceAtLeast(1_000_000L)
        val minSpacingNs = (intervalNs - earlyToleranceNs).coerceAtLeast(1_000_000L)

        if (configuredFps != fps || nextDueNs == 0L || frameTimestampNs <= 0L) {
            configuredFps = fps
            lastAcceptedNs = frameTimestampNs
            nextDueNs = frameTimestampNs + intervalNs
            return true
        }

        // Guard against HAL timestamp reset or wrap-around.
        if (frameTimestampNs < lastAcceptedNs) {
            lastAcceptedNs = frameTimestampNs
            nextDueNs = frameTimestampNs + intervalNs
            return true
        }

        if (frameTimestampNs + earlyToleranceNs < nextDueNs) {
            return false
        }
        if (frameTimestampNs - lastAcceptedNs < minSpacingNs) {
            return false
        }

        lastAcceptedNs = frameTimestampNs
        // If frame arrived very late (gap > 1.5 intervals), re-anchor to avoid burst catch-up.
        nextDueNs = if (frameTimestampNs > nextDueNs + intervalNs / 2L) {
            frameTimestampNs + intervalNs
        } else {
            nextDueNs + intervalNs
        }
        return true
    }

    fun reset() {
        nextDueNs = 0L
        lastAcceptedNs = 0L
        configuredFps = 0
    }

    companion object {
        const val DEFAULT_TARGET_FPS = 15
    }
}
