package br.com.songplus.companion.camera

import kotlin.math.abs

@Deprecated("Parked Sentry mode was retired in commit 625b738; kept only for legacy SongPlusV2FeaturesTest compatibility.")
object MotionDetector {

    /**
     * Computes percentage (0..100) of sampled luma/byte positions whose absolute difference
     * exceeds [pixelDeltaThreshold]. Safe for empty or mismatched buffers.
     */
    fun computeFrameDiffPercent(
        prev: ByteArray,
        curr: ByteArray,
        pixelDeltaThreshold: Int = 20
    ): Float {
        val len = minOf(prev.size, curr.size)
        if (len == 0) return 0f
        var changed = 0
        for (i in 0 until len) {
            val p = prev[i].toInt() and 0xFF
            val c = curr[i].toInt() and 0xFF
            if (abs(c - p) >= pixelDeltaThreshold) {
                changed++
            }
        }
        return (changed * 100f) / len.toFloat()
    }

    fun isMotionTriggered(diffPercent: Float, thresholdPercent: Float): Boolean {
        return diffPercent >= thresholdPercent
    }
}
