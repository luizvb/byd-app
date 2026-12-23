package br.com.songplus.companion.audio

import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.data.AppPrefs

data class EqBandInfo(
    val index: Short,
    val centerFreqHz: Int,
    val minMb: Short,
    val maxMb: Short,
    val currentMb: Short
)

/**
 * Multi-engine, multi-session audio processor designed specifically for Android 10 DiLink 3.0:
 * 1. Uses high-priority [DynamicsProcessing] (API 28+, 10-band PreEQ + Input Gain + Limiter)
 *    which runs inside AudioFlinger even when legacy Qualcomm BassBoost/Equalizer are no-ops.
 * 2. Also attaches high-priority [BassBoost], [Equalizer], and [LoudnessEnhancer] as reinforcement.
 * 3. Attaches to BOTH global output mix (session 0) AND active per-app media sessions
 *    (YouTube ReVanced, Spotify, MediaCenter) discovered via broadcasts or local ADB.
 * 4. Always persists settings in [AppPrefs] regardless of whether legacy HAL Equalizer exists.
 */
class BassBoostEqualizerManager(private val prefs: AppPrefs) {

    private class SessionChain(
        val sessionId: Int,
        var dynamics: DynamicsProcessing? = null,
        var equalizer: Equalizer? = null,
        var bassBoost: BassBoost? = null,
        var loudness: LoudnessEnhancer? = null
    ) {
        fun release() {
            runCatching { dynamics?.release() }
            runCatching { equalizer?.release() }
            runCatching { bassBoost?.release() }
            runCatching { loudness?.release() }
            dynamics = null
            equalizer = null
            bassBoost = null
            loudness = null
        }
    }

    private val chains = linkedMapOf<Int, SessionChain>()

    var lastStatusMessage: String = "Áudio: aguardando inicialização"
        private set

    companion object {
        // 10-band cutoff frequencies (Hz) for DynamicsProcessing PreEQ
        private val DP_CUTOFF_HZ = floatArrayOf(
            31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
        )

        // Fallback 5-band metadata when legacy Equalizer HAL is absent (still drives DynamicsProcessing)
        private val DEFAULT_5_BAND_FREQS_HZ = listOf(60, 230, 910, 3600, 14000)
        private const val DEFAULT_MIN_MB: Short = -1500
        private const val DEFAULT_MAX_MB: Short = 1500

        /**
         * Parses active AudioTrack playback session IDs (> 0) from `dumpsys media.audio_flinger`.
         */
        fun parseActiveSessionIds(audioFlingerDump: String): List<Int> {
            val found = linkedSetOf<Int>()
            // Pattern 1: "sessionId=49" or "sessionId: 49" or "session=49"
            Regex("""session(?:Id)?\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
                .findAll(audioFlingerDump)
                .forEach { m ->
                    val id = m.groupValues[1].toIntOrNull() ?: 0
                    if (id > 0) found.add(id)
                }

            // Pattern 2: Android 10 AudioFlinger Tracks table rows:
            //   "  yes  00051  10069   49 ..." (Active=yes, Track, Client/Uid, Session)
            //   or "  F  yes  ..."
            var inTracksTable = false
            for (line in audioFlingerDump.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.contains("Session") && (trimmed.contains("Active") || trimmed.contains("Client"))) {
                    inTracksTable = true
                    continue
                }
                if (inTracksTable) {
                    if (trimmed.isEmpty() || trimmed.startsWith("Output") || trimmed.startsWith("Standby")) {
                        inTracksTable = false
                        continue
                    }
                    if (trimmed.contains(" yes ", ignoreCase = true) || trimmed.startsWith("yes ", ignoreCase = true)) {
                        val tokens = trimmed.split(Regex("\\s+"))
                        val yesIdx = tokens.indexOfFirst { it.equals("yes", ignoreCase = true) }
                        // Typical Android 10 track row: [Name] [Active=yes] [Client] [Session] ...
                        if (yesIdx >= 0) {
                            val candidateIdxs = listOf(yesIdx + 2, yesIdx + 3, yesIdx + 1)
                            for (idx in candidateIdxs) {
                                val v = tokens.getOrNull(idx)?.toIntOrNull()
                                if (v != null && v in 1..99999 && v !in 1000..19999) {
                                    // Filter out typical Linux UIDs (1000..19999) when session is small int
                                    found.add(v)
                                    break
                                }
                            }
                        }
                    }
                }
            }
            return found.take(6)
        }
    }

    fun initAndApply() {
        attachSession(0)
        applyAllFromPrefs()
    }

    fun attachSession(sessionId: Int) {
        if (sessionId < 0) return
        if (chains.containsKey(sessionId)) {
            applyChain(chains[sessionId]!!)
            updateStatusMessage()
            return
        }
        val chain = SessionChain(sessionId)
        chain.dynamics = createDynamicsProcessing(sessionId)
        chain.equalizer = createHighPriorityEqualizer(sessionId)
        chain.bassBoost = createHighPriorityBassBoost(sessionId)
        chain.loudness = runCatching { LoudnessEnhancer(sessionId) }.getOrNull()
        chains[sessionId] = chain
        applyChain(chain)
        updateStatusMessage()
    }

    fun detachSession(sessionId: Int) {
        if (sessionId == 0) return // Keep global session 0 alive
        chains.remove(sessionId)?.release()
        updateStatusMessage()
    }

    /**
     * Scans AudioFlinger via local ADB for active media playback sessions (YouTube ReVanced,
     * Spotify, MediaCenter) and attaches the DSP + BassBoost + EQ chain directly to each session.
     */
    suspend fun scanAndAttachActiveSessions(adb: LocalAdbClient, host: String, port: Int): List<Int> {
        val dump = adb.shell("dumpsys media.audio_flinger", host, port).output
        val activeIds = parseActiveSessionIds(dump)
        // Release stale non-zero sessions that are no longer active
        val stale = chains.keys.filter { it != 0 && it !in activeIds }
        stale.forEach { detachSession(it) }
        activeIds.forEach { attachSession(it) }
        applyAllFromPrefs()
        return activeIds
    }

    fun applyAllFromPrefs() {
        if (chains.isEmpty()) {
            attachSession(0)
        } else {
            chains.values.forEach { applyChain(it) }
            updateStatusMessage()
        }
    }

    fun setEnabled(enabled: Boolean) {
        prefs.eqEnabled = enabled
        applyAllFromPrefs()
    }

    fun setBassStrength(strength: Int) {
        val clamped = strength.coerceIn(0, 1000)
        prefs.bassBoostStrength = clamped
        applyAllFromPrefs()
    }

    fun setLoudnessGain(gainMb: Int) {
        val clamped = gainMb.coerceIn(0, 1000)
        prefs.loudnessGainMb = clamped
        applyAllFromPrefs()
    }

    fun setBandLevel(bandIndex: Short, levelMb: Short) {
        prefs.setBandLevel(bandIndex.toInt(), levelMb)
        prefs.eqPreset = "Custom"
        applyAllFromPrefs()
    }

    fun applyPreset(presetName: String) {
        val range = getPrimaryBandRange()
        val minMb = range.first.toInt()
        val maxMb = range.second.toInt()
        val count = getBands().size.coerceAtLeast(5)

        // Relative curve (-1.0..1.0) scaled to device band range
        val curve = when (presetName) {
            "Flat" -> listOf(0.0, 0.0, 0.0, 0.0, 0.0)
            "Bass" -> listOf(0.85, 0.55, 0.0, 0.15, 0.25)
            "Vocal" -> listOf(-0.15, 0.1, 0.55, 0.45, 0.1)
            "Rock" -> listOf(0.60, 0.25, -0.1, 0.35, 0.55)
            else -> return
        }

        val bassPreset = when (presetName) {
            "Flat" -> 0
            "Bass" -> 750
            "Vocal" -> 150
            "Rock" -> 500
            else -> prefs.bassBoostStrength
        }

        for (i in 0 until count) {
            val weight = curve.getOrElse(i) { curve.last() }
            val value = if (weight >= 0) {
                (weight * maxMb).toInt()
            } else {
                (-weight * minMb).toInt()
            }.coerceIn(minMb, maxMb).toShort()
            prefs.setBandLevel(i, value)
        }

        prefs.eqPreset = presetName
        prefs.bassBoostStrength = bassPreset
        applyAllFromPrefs()
    }

    fun getBands(): List<EqBandInfo> {
        val eq = chains.values.firstNotNullOfOrNull { it.equalizer }
        if (eq != null) {
            val res = runCatching {
                val range = eq.bandLevelRange
                val minMb = range[0]
                val maxMb = range[1]
                (0 until eq.numberOfBands.toInt()).map { idx ->
                    val i = idx.toShort()
                    val freqHz = eq.getCenterFreq(i) / 1000
                    val level = prefs.getBandLevel(idx, runCatching { eq.getBandLevel(i) }.getOrDefault(0))
                        .coerceIn(minMb, maxMb)
                    EqBandInfo(
                        index = i,
                        centerFreqHz = freqHz,
                        minMb = minMb,
                        maxMb = maxMb,
                        currentMb = level
                    )
                }
            }.getOrNull()
            if (!res.isNullOrEmpty()) return res
        }

        // Always expose 5 virtual bands backed by DynamicsProcessing when legacy Equalizer is absent
        return DEFAULT_5_BAND_FREQS_HZ.mapIndexed { idx, freq ->
            EqBandInfo(
                index = idx.toShort(),
                centerFreqHz = freq,
                minMb = DEFAULT_MIN_MB,
                maxMb = DEFAULT_MAX_MB,
                currentMb = prefs.getBandLevel(idx, 0).coerceIn(DEFAULT_MIN_MB, DEFAULT_MAX_MB)
            )
        }
    }

    fun getAttachedSessionIds(): List<Int> = chains.keys.toList()

    fun release() {
        chains.values.forEach { it.release() }
        chains.clear()
    }

    private fun getPrimaryBandRange(): Pair<Short, Short> {
        val eq = chains.values.firstNotNullOfOrNull { it.equalizer }
        if (eq != null) {
            val r = runCatching { eq.bandLevelRange }.getOrNull()
            if (r != null && r.size >= 2) return Pair(r[0], r[1])
        }
        return Pair(DEFAULT_MIN_MB, DEFAULT_MAX_MB)
    }

    private fun applyChain(chain: SessionChain) {
        val enabled = prefs.eqEnabled
        val bassFrac = prefs.bassBoostStrength.coerceIn(0, 1000) / 1000f
        val loudnessDb = prefs.loudnessGainMb.coerceIn(0, 1000) / 100f

        // 1. DynamicsProcessing (primary modern engine on Android 10 DiLink 3.0)
        runCatching {
            chain.dynamics?.let { dp ->
                dp.setInputGainAllChannelsTo(if (enabled) loudnessDb else 0f)
                val preEq = DynamicsProcessing.Eq(true, true, DP_CUTOFF_HZ.size)
                val b0 = prefs.getBandLevel(0, 0) / 100f // ~60 Hz
                val b1 = prefs.getBandLevel(1, 0) / 100f // ~230 Hz
                val b2 = prefs.getBandLevel(2, 0) / 100f // ~910 Hz
                val b3 = prefs.getBandLevel(3, 0) / 100f // ~3.6 kHz
                val b4 = prefs.getBandLevel(4, 0) / 100f // ~14 kHz

                // Combine user 5-band EQ with punchy sub-bass/bass shelf from Bass Boost slider
                val dpGains = floatArrayOf(
                    (b0 + bassFrac * 14.0f).coerceIn(-15f, 15f), // 31 Hz
                    (b0 + bassFrac * 12.0f).coerceIn(-15f, 15f), // 62 Hz
                    (b0 * 0.6f + b1 * 0.4f + bassFrac * 7.0f).coerceIn(-15f, 15f), // 125 Hz
                    (b1 + bassFrac * 2.5f).coerceIn(-15f, 15f), // 250 Hz
                    (b1 * 0.4f + b2 * 0.6f).coerceIn(-15f, 15f), // 500 Hz
                    b2.coerceIn(-15f, 15f), // 1 kHz
                    (b2 * 0.4f + b3 * 0.6f).coerceIn(-15f, 15f), // 2 kHz
                    b3.coerceIn(-15f, 15f), // 4 kHz
                    (b3 * 0.4f + b4 * 0.6f).coerceIn(-15f, 15f), // 8 kHz
                    b4.coerceIn(-15f, 15f)  // 16 kHz
                )
                for (i in DP_CUTOFF_HZ.indices) {
                    val band = DynamicsProcessing.EqBand(true, DP_CUTOFF_HZ[i], if (enabled) dpGains[i] else 0f)
                    preEq.setBand(i, band)
                }
                dp.setPreEqAllChannelsTo(preEq)
                dp.enabled = enabled
            }
        }

        // 2. Legacy Equalizer (reinforcement)
        runCatching {
            chain.equalizer?.let { eq ->
                eq.enabled = enabled
                val count = eq.numberOfBands.toInt()
                val range = eq.bandLevelRange
                val minMb = range[0]
                val maxMb = range[1]
                for (i in 0 until count) {
                    val saved = prefs.getBandLevel(i, 0).coerceIn(minMb, maxMb)
                    eq.setBandLevel(i.toShort(), saved)
                }
            }
        }

        // 3. Legacy BassBoost (reinforcement)
        runCatching {
            chain.bassBoost?.let { bb ->
                if (bb.strengthSupported) {
                    bb.setStrength(prefs.bassBoostStrength.coerceIn(0, 1000).toShort())
                }
                bb.enabled = enabled && prefs.bassBoostStrength > 0
            }
        }

        // 4. LoudnessEnhancer (reinforcement)
        runCatching {
            chain.loudness?.let { le ->
                le.setTargetGain(prefs.loudnessGainMb.coerceIn(0, 1000))
                le.enabled = enabled && prefs.loudnessGainMb > 0
            }
        }
    }

    private fun createDynamicsProcessing(sessionId: Int): DynamicsProcessing? {
        val config = runCatching {
            DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true, DP_CUTOFF_HZ.size,
                false, 0,
                false, 0,
                true // built-in limiter prevents clipping on BYD door speakers
            ).build().apply {
                setLimiterAllChannelsTo(
                    DynamicsProcessing.Limiter(
                        true,
                        true,
                        0,
                        1f,    // attack 1ms
                        60f,   // release 60ms
                        10f,   // ratio 10:1
                        -1.0f, // threshold -1 dB
                        0f     // post-gain 0 dB
                    )
                )
            }
        }.getOrNull() ?: return null

        for (priority in listOf(Int.MAX_VALUE, 100, 0)) {
            val dp = runCatching { DynamicsProcessing(priority, sessionId, config) }.getOrNull()
            if (dp != null) return dp
        }
        return null
    }

    private fun createHighPriorityEqualizer(sessionId: Int): Equalizer? {
        for (priority in listOf(Int.MAX_VALUE, 100, 0)) {
            val eq = runCatching { Equalizer(priority, sessionId) }.getOrNull()
            if (eq != null) return eq
        }
        return null
    }

    private fun createHighPriorityBassBoost(sessionId: Int): BassBoost? {
        for (priority in listOf(Int.MAX_VALUE, 100, 0)) {
            val bb = runCatching { BassBoost(priority, sessionId) }.getOrNull()
            if (bb != null) return bb
        }
        return null
    }

    private fun updateStatusMessage() {
        val totalHalEffects = runCatching { AudioEffect.queryEffects()?.size ?: 0 }.getOrDefault(0)
        val hasDp = chains.values.any { it.dynamics != null }
        val hasEq = chains.values.any { it.equalizer != null }
        val hasBb = chains.values.any { it.bassBoost != null }
        val hasLe = chains.values.any { it.loudness != null }
        val dpCtrl = chains.values.any { runCatching { it.dynamics?.hasControl() == true }.getOrDefault(false) }
        val sessions = chains.keys.joinToString(", ")

        val stateLabel = if (prefs.eqEnabled) "ATIVO" else "DESATIVADO"
        val engines = buildList {
            if (hasDp) add("DSP10(${if (dpCtrl) "ctrl" else "ok"})")
            if (hasBb) add("Bass")
            if (hasEq) add("EQ")
            if (hasLe) add("Loud")
        }.ifEmpty { listOf("nenhum efeito HAL suportado") }

        lastStatusMessage = "Áudio $stateLabel · Motores: ${engines.joinToString("+")} · Sessões: [$sessions] · HAL: $totalHalEffects"
    }
}
