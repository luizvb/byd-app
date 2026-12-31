package br.com.songplus.companion.camera

/**
 * Pure-Kotlin frozen-feed detector inspired by OverDrive's `FrozenFeedDetector` (MIT).
 *
 * On BYD DiLink 3.0 AVM HAL, the sensor/ISP side can stall and repeatedly emit the exact same
 * frame buffer while frame callbacks keep arriving. A frame-stall watchdog alone won't catch this.
 * Computing a strided 64-bit FNV-1a hash every [sampleIntervalMs] detects bit-identical repeated
 * buffers with zero allocations on the hot path.
 */
class FrozenFeedDetector(
    private val sampleIntervalMs: Long = DEFAULT_SAMPLE_INTERVAL_MS,
    private val identicalSamplesToTrip: Int = DEFAULT_IDENTICAL_SAMPLES_TO_TRIP,
    private val listener: Listener? = null
) {
    interface Listener {
        fun onFrozenFeed(identicalSamples: Int, frozenForMs: Long)
        fun onFeedRecovered(totalFrozenMs: Long)
    }

    private var lastSampleMs: Long = 0L
    private var lastHash: Long = 0L
    private var hasLastHash: Boolean = false
    private var consecutiveIdentical: Int = 0
    private var firstIdenticalMs: Long = 0L
    @Volatile
    var isFrozen: Boolean = false
        private set

    fun observe(data: ByteArray, size: Int, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (size <= 0 || data.isEmpty()) return isFrozen
        if (lastSampleMs != 0L && nowMs - lastSampleMs < sampleIntervalMs) return isFrozen
        lastSampleMs = nowMs

        val safeSize = minOf(size, data.size)
        val hash = fnv1aStrided(data, safeSize, STRIDE)
        if (!hasLastHash) {
            hasLastHash = true
            lastHash = hash
            consecutiveIdentical = 0
            firstIdenticalMs = nowMs
            return false
        }

        if (hash == lastHash) {
            if (consecutiveIdentical == 0) {
                firstIdenticalMs = nowMs
            }
            consecutiveIdentical++
            if (!isFrozen && consecutiveIdentical >= identicalSamplesToTrip) {
                isFrozen = true
                listener?.onFrozenFeed(consecutiveIdentical, (nowMs - firstIdenticalMs).coerceAtLeast(0L))
            }
        } else {
            val wasFrozen = isFrozen
            val frozenDuration = (nowMs - firstIdenticalMs).coerceAtLeast(0L)
            lastHash = hash
            consecutiveIdentical = 0
            firstIdenticalMs = nowMs
            isFrozen = false
            if (wasFrozen) {
                listener?.onFeedRecovered(frozenDuration)
            }
        }
        return isFrozen
    }

    fun reset() {
        lastSampleMs = 0L
        lastHash = 0L
        hasLastHash = false
        consecutiveIdentical = 0
        firstIdenticalMs = 0L
        isFrozen = false
    }

    companion object {
        const val STRIDE = 97 // prime stride avoids locking onto row widths
        const val DEFAULT_SAMPLE_INTERVAL_MS = 2_000L
        const val DEFAULT_IDENTICAL_SAMPLES_TO_TRIP = 5

        private const val FNV_OFFSET_BASIS = -0x340d631b7bdddcdbL // 0xcbf29ce484222325UL
        private const val FNV_PRIME = 0x100000001b3L

        fun fnv1aStrided(data: ByteArray, size: Int, stride: Int = STRIDE): Long {
            val step = stride.coerceAtLeast(1)
            val limit = minOf(size, data.size)
            var hash = FNV_OFFSET_BASIS
            var i = 0
            while (i < limit) {
                hash = hash xor (data[i].toLong() and 0xFFL)
                hash *= FNV_PRIME
                i += step
            }
            return hash
        }
    }
}
