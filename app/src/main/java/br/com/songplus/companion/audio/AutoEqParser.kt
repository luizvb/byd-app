package br.com.songplus.companion.audio

import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin parser for AutoEq `.txt` exports (`GraphicEQ:` and Equalizer APO `ParametricEQ`).
 *
 * Converts arbitrary frequency-response specifications onto the 10 canonical octave bands
 * (`31 Hz .. 16 kHz`) used by [BassBoostEqualizerManager]'s `DynamicsProcessing` PreEQ stage
 * and computes a safe negative preamp value to prevent digital clipping.
 */
object AutoEqParser {

    val CANONICAL_BAND_FREQS_HZ: FloatArray = floatArrayOf(
        31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
    )

    const val MIN_GAIN_DB = -15f
    const val MAX_GAIN_DB = 15f
    const val DEFAULT_SAMPLE_RATE_HZ = 48_000.0

    private val PREAMP_REGEX = Regex(
        """^\s*Preamp\s*:\s*([+-]?\d+(?:\.\d+)?)\s*dB""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )
    private val GRAPHIC_EQ_LINE_REGEX = Regex(
        """GraphicEQ\s*:\s*(.+)""",
        RegexOption.IGNORE_CASE
    )
    private val GRAPHIC_PAIR_REGEX = Regex(
        """(\d+(?:\.\d+)?)\s+([+-]?\d+(?:\.\d+)?)"""
    )
    private val PARAMETRIC_FILTER_REGEX = Regex(
        """^\s*Filter(?:\s+\d+)?\s*:\s*(ON|OFF)\s+(PK|PEQ|LS|LSC|HS|HSC)\s+Fc\s+(\d+(?:\.\d+)?)\s*Hz\s+Gain\s+([+-]?\d+(?:\.\d+)?)\s*dB(?:\s+Q\s+(\d+(?:\.\d+)?))?(?:\s+Slope\s+(\d+(?:\.\d+)?)\s*dB/oct)?""",
        RegexOption.IGNORE_CASE
    )

    enum class FilterType {
        PEAKING,
        LOW_SHELF,
        HIGH_SHELF
    }

    data class ParametricFilter(
        val type: FilterType,
        val freqHz: Double,
        val gainDb: Double,
        val q: Double = defaultQFor(type)
    )

    data class AutoEqProfile(
        val name: String,
        val bandsDb: FloatArray,
        val preampDb: Float,
        val sourceFormat: String
    ) {
        fun toBandMillibels(): List<Short> = bandsDb.map { db ->
            (db.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB) * 100f).toInt().toShort()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AutoEqProfile) return false
            return name == other.name &&
                bandsDb.contentEquals(other.bandsDb) &&
                preampDb == other.preampDb &&
                sourceFormat == other.sourceFormat
        }

        override fun hashCode(): Int {
            var result = name.hashCode()
            result = 31 * result + bandsDb.contentHashCode()
            result = 31 * result + preampDb.hashCode()
            result = 31 * result + sourceFormat.hashCode()
            return result
        }
    }

    /**
     * Parses either `GraphicEQ:` or `ParametricEQ` (Equalizer APO) text exported by AutoEq.
     */
    fun parse(rawText: String, profileName: String = "AutoEq"): AutoEqProfile? {
        if (rawText.isBlank()) return null
        val cleanName = profileName.trim().ifEmpty { "AutoEq" }
        parseGraphicEq(rawText, cleanName)?.let { return it }
        return parseParametricEq(rawText, cleanName)
    }

    /**
     * Parses an AutoEq `GraphicEQ: f1 g1; f2 g2; ...` specification using log-frequency
     * linear interpolation onto [CANONICAL_BAND_FREQS_HZ].
     */
    fun parseGraphicEq(rawText: String, profileName: String = "AutoEq"): AutoEqProfile? {
        val lineMatch = GRAPHIC_EQ_LINE_REGEX.find(rawText) ?: return null
        val payload = lineMatch.groupValues[1].substringBefore('\n').substringBefore('\r')
        val points = GRAPHIC_PAIR_REGEX.findAll(payload)
            .mapNotNull { m ->
                val freq = m.groupValues[1].toDoubleOrNull() ?: return@mapNotNull null
                val gain = m.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
                if (freq <= 0.0 || !gain.isFinite()) null else freq to gain
            }
            .sortedBy { it.first }
            .toList()
        if (points.isEmpty()) return null

        val bands = FloatArray(CANONICAL_BAND_FREQS_HZ.size) { idx ->
            val targetFreq = CANONICAL_BAND_FREQS_HZ[idx].toDouble()
            interpolateLogFreq(points, targetFreq).toFloat().coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        }
        val explicitPreamp = extractPreampDb(rawText)
        val preamp = (explicitPreamp ?: calculateAutoPreampDb(bands)).coerceIn(MIN_GAIN_DB, 0f)
        return AutoEqProfile(
            name = profileName.trim().ifEmpty { "AutoEq" },
            bandsDb = bands,
            preampDb = preamp,
            sourceFormat = "GraphicEQ"
        )
    }

    /**
     * Parses Equalizer APO / AutoEq `ParametricEQ` filter lines and evaluates their combined
     * RBJ biquad magnitude response at [CANONICAL_BAND_FREQS_HZ].
     */
    fun parseParametricEq(
        rawText: String,
        profileName: String = "AutoEq",
        sampleRateHz: Double = DEFAULT_SAMPLE_RATE_HZ
    ): AutoEqProfile? {
        val filters = mutableListOf<ParametricFilter>()
        for (line in rawText.lineSequence()) {
            val match = PARAMETRIC_FILTER_REGEX.find(line) ?: continue
            val enabled = match.groupValues[1].equals("ON", ignoreCase = true)
            if (!enabled) continue
            val type = when (match.groupValues[2].uppercase(Locale.ROOT)) {
                "LS", "LSC" -> FilterType.LOW_SHELF
                "HS", "HSC" -> FilterType.HIGH_SHELF
                else -> FilterType.PEAKING
            }
            val fc = match.groupValues[3].toDoubleOrNull() ?: continue
            val gainDb = match.groupValues[4].toDoubleOrNull() ?: continue
            if (fc <= 0.0 || fc >= sampleRateHz * 0.495 || !gainDb.isFinite()) continue
            val rawQ = match.groupValues.getOrNull(5)?.toDoubleOrNull()
            val rawSlope = match.groupValues.getOrNull(6)?.toDoubleOrNull()
            val q = when {
                rawQ != null && rawQ > 0.0 -> rawQ.coerceIn(0.1, 20.0)
                rawSlope != null && rawSlope > 0.0 && type != FilterType.PEAKING ->
                    slopeToShelfQ(rawSlope, gainDb)
                else -> defaultQFor(type)
            }
            filters.add(ParametricFilter(type = type, freqHz = fc, gainDb = gainDb, q = q))
        }
        if (filters.isEmpty()) return null

        val bands = FloatArray(CANONICAL_BAND_FREQS_HZ.size) { idx ->
            val targetFreq = CANONICAL_BAND_FREQS_HZ[idx].toDouble()
            val totalDb = filters.sumOf { sampleBiquadGainDb(targetFreq, it, sampleRateHz) }
            totalDb.toFloat().coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        }
        val explicitPreamp = extractPreampDb(rawText)
        val preamp = (explicitPreamp ?: calculateAutoPreampDb(bands)).coerceIn(MIN_GAIN_DB, 0f)
        return AutoEqProfile(
            name = profileName.trim().ifEmpty { "AutoEq" },
            bandsDb = bands,
            preampDb = preamp,
            sourceFormat = "ParametricEQ"
        )
    }

    /**
     * Returns the negative headroom preamp (`<= 0 dB`) needed so the highest positive band
     * stays at `0 dBFS` before limiting.
     */
    fun calculateAutoPreampDb(bandsDb: FloatArray): Float {
        val peak = bandsDb.maxOrNull() ?: 0f
        return if (peak > 0f) (-peak).coerceIn(MIN_GAIN_DB, 0f) else 0f
    }

    /**
     * Evaluates the magnitude response (in dB) of a single RBJ peaking or shelving biquad filter
     * at [freqHz].
     */
    fun sampleBiquadGainDb(
        freqHz: Double,
        filter: ParametricFilter,
        sampleRateHz: Double = DEFAULT_SAMPLE_RATE_HZ
    ): Double {
        if (freqHz <= 0.0 || filter.freqHz <= 0.0 || filter.q <= 0.0 || kotlin.math.abs(filter.gainDb) < 1e-6) {
            return 0.0
        }
        val a = 10.0.pow(filter.gainDb / 40.0)
        val omega = 2.0 * PI * (filter.freqHz / sampleRateHz)
        val sn = sin(omega)
        val cs = cos(omega)
        val alpha = sn / (2.0 * filter.q)

        val b0: Double
        val b1: Double
        val b2: Double
        val a0: Double
        val a1: Double
        val a2: Double

        when (filter.type) {
            FilterType.PEAKING -> {
                b0 = 1.0 + alpha * a
                b1 = -2.0 * cs
                b2 = 1.0 - alpha * a
                a0 = 1.0 + alpha / a
                a1 = -2.0 * cs
                a2 = 1.0 - alpha / a
            }
            FilterType.LOW_SHELF -> {
                val beta = 2.0 * sqrt(a) * alpha
                b0 = a * ((a + 1.0) - (a - 1.0) * cs + beta)
                b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cs)
                b2 = a * ((a + 1.0) - (a - 1.0) * cs - beta)
                a0 = (a + 1.0) + (a - 1.0) * cs + beta
                a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cs)
                a2 = (a + 1.0) + (a - 1.0) * cs - beta
            }
            FilterType.HIGH_SHELF -> {
                val beta = 2.0 * sqrt(a) * alpha
                b0 = a * ((a + 1.0) + (a - 1.0) * cs + beta)
                b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cs)
                b2 = a * ((a + 1.0) + (a - 1.0) * cs - beta)
                a0 = (a + 1.0) - (a - 1.0) * cs + beta
                a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cs)
                a2 = (a + 1.0) - (a - 1.0) * cs - beta
            }
        }

        val w = 2.0 * PI * (freqHz / sampleRateHz)
        val c1 = cos(w)
        val s1 = sin(w)
        val c2 = cos(2.0 * w)
        val s2 = sin(2.0 * w)

        val numRe = b0 + b1 * c1 + b2 * c2
        val numIm = -(b1 * s1 + b2 * s2)
        val denRe = a0 + a1 * c1 + a2 * c2
        val denIm = -(a1 * s1 + a2 * s2)

        val numMagSq = numRe * numRe + numIm * numIm
        val denMagSq = denRe * denRe + denIm * denIm
        if (denMagSq <= 1e-18) return 0.0
        val magSq = numMagSq / denMagSq
        if (magSq <= 1e-18) return MIN_GAIN_DB.toDouble()
        return 10.0 * log10(magSq)
    }

    private fun extractPreampDb(rawText: String): Float? =
        PREAMP_REGEX.find(rawText)?.groupValues?.getOrNull(1)?.toFloatOrNull()

    private fun interpolateLogFreq(points: List<Pair<Double, Double>>, targetFreqHz: Double): Double {
        if (targetFreqHz <= points.first().first) return points.first().second
        if (targetFreqHz >= points.last().first) return points.last().second
        val targetLog = ln(targetFreqHz)
        for (i in 0 until points.lastIndex) {
            val (f0, g0) = points[i]
            val (f1, g1) = points[i + 1]
            if (targetFreqHz in f0..f1) {
                val log0 = ln(f0)
                val log1 = ln(f1)
                val span = log1 - log0
                if (span <= 1e-9) return (g0 + g1) * 0.5
                val t = (targetLog - log0) / span
                return g0 + (g1 - g0) * t
            }
        }
        return points.last().second
    }

    private fun defaultQFor(type: FilterType): Double =
        if (type == FilterType.PEAKING) 1.41 else 0.7071

    private fun slopeToShelfQ(slopeDbPerOct: Double, gainDb: Double): Double {
        val s = (slopeDbPerOct / 12.0).coerceIn(0.15, 2.0)
        val a = 10.0.pow(gainDb / 40.0)
        val inner = (a + 1.0 / a) * (1.0 / s - 1.0) + 2.0
        return if (inner > 1e-6) (1.0 / sqrt(inner)).coerceIn(0.2, 4.0) else 0.7071
    }
}
