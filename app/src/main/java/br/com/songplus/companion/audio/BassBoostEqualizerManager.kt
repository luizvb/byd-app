package br.com.songplus.companion.audio

import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.data.AppPrefs
import java.util.Locale

data class EqBandInfo(
    val index: Short,
    val centerFreqHz: Int,
    val minMb: Short,
    val maxMb: Short,
    val currentMb: Short
)

enum class MbcMode(val labelPt: String) {
    OFF("Desligado"),
    GENTLE("Suave"),
    NIGHT("Noite")
}

/**
 * Single-engine, thread-safe audio DSP manager designed for Android 10 DiLink 3.0 (API 29):
 *
 * 1. Uses [DynamicsProcessing] exclusively whenever available (`InputGain` auto-preamp,
 *    10-band `PreEQ` 31 Hz..16 kHz, 3-band gentle `MBC`, 10-band `PostEQ` bass shelf with
 *    vocal-clarity lift, and brickwall `-1.5 dBFS` `Limiter`).
 * 2. Falls back to legacy [Equalizer] / [BassBoost] / [LoudnessEnhancer] ONLY if
 *    [DynamicsProcessing] cannot be instantiated on a session.
 * 3. Eliminates double processing between global output mix (`session 0`) and specific media
 *    sessions (`session > 0`): whenever at least one active per-app media session is attached,
 *    `session 0` is bypassed/disabled automatically and re-enabled only as global fallback.
 * 4. Blocks navigation, voice-assistant, dialer, TTS, and host app packages from DSP attachment.
 * 5. Caches `AudioEffect.queryEffects()` to avoid Binder IPC spikes while dragging SeekBars.
 */
class BassBoostEqualizerManager(private val prefs: AppPrefs) {

    private class SessionChain(
        val sessionId: Int,
        val packageName: String? = null,
        var dynamics: DynamicsProcessing? = null,
        var equalizer: Equalizer? = null,
        var bassBoost: BassBoost? = null,
        var loudness: LoudnessEnhancer? = null,
        val preEqStaging: DynamicsProcessing.Eq? = null,
        val postEqStaging: DynamicsProcessing.Eq? = null,
        val mbcStaging: DynamicsProcessing.Mbc? = null
    ) {
        val usesDynamicsProcessing: Boolean
            get() = dynamics != null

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

    private val lock = Any()
    private val chains = linkedMapOf<Int, SessionChain>()

    @Volatile
    private var hostPackageName: String = DEFAULT_HOST_PACKAGE

    @Volatile
    private var bypassed: Boolean = false

    @Volatile
    private var speedCompensationDb: Float = 0f

    @Volatile
    private var manualPreampDb: Float = 0f

    @Volatile
    private var mbcMode: MbcMode = MbcMode.GENTLE

    @Volatile
    private var cachedHalEffectsCount: Int = -1

    @Volatile
    private var lastAutoPreampDb: Float = 0f

    @Volatile
    private var lastEffectError: String? = null

    @Volatile
    var lastStatusMessage: String = "Áudio: aguardando inicialização"
        private set

    val isBypassed: Boolean
        get() = bypassed

    companion object {
        const val DEFAULT_HOST_PACKAGE = "br.com.songplus.companion"

        // 10 canonical octave-spaced bands (Hz) shared by PreEQ, PostEQ, AutoEqParser, and UI
        val CANONICAL_BAND_FREQS_HZ: List<Int> = listOf(
            31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000
        )
        private val DP_CUTOFF_HZ: FloatArray = CANONICAL_BAND_FREQS_HZ.map { it.toFloat() }.toFloatArray()
        private val MBC_CUTOFF_HZ: FloatArray = floatArrayOf(180f, 3500f, 20000f)

        // PostEQ bass-boost shelf weights (dB at strength = 1000), plus slight vocal-clarity lift
        private val BASS_SHELF_DB_AT_MAX: FloatArray = floatArrayOf(
            8.0f, 6.5f, 3.8f, 1.4f, 0.0f, 0.6f, 1.0f, 0.6f, 0.0f, 0.0f
        )

        private const val LIMITER_THRESHOLD_DBFS = -1.5f
        private const val LIMITER_RATIO = 20f
        private const val LIMITER_ATTACK_MS = 1f
        private const val LIMITER_RELEASE_MS = 60f

        private const val DEFAULT_MIN_MB: Short = -1500
        private const val DEFAULT_MAX_MB: Short = 1500
        private const val MIN_GAIN_DB = -15f
        private const val MAX_GAIN_DB = 15f
        private const val MAX_INPUT_GAIN_DB = 10f

        // Real 10-band curves (dB) aligned to CANONICAL_BAND_FREQS_HZ
        val PRESET_CURVES_DB: Map<String, FloatArray> = linkedMapOf(
            "Flat" to floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            "Bass" to floatArrayOf(7.5f, 6.5f, 4.0f, 1.5f, 0f, 0.5f, 1.0f, 1.0f, 1.5f, 1.5f),
            "Vocal" to floatArrayOf(-2.0f, -1.5f, -0.5f, 1.0f, 2.5f, 4.0f, 3.5f, 2.0f, 0.5f, 0f),
            "Rock" to floatArrayOf(5.0f, 4.0f, 2.0f, -0.5f, -1.5f, -0.5f, 2.0f, 3.5f, 4.5f, 4.5f),
            "Electronic" to floatArrayOf(7.0f, 6.0f, 3.5f, 0f, -1.5f, 0f, 1.5f, 3.5f, 5.0f, 4.5f),
            "Podcast" to floatArrayOf(-4.0f, -3.5f, -1.5f, 1.5f, 3.5f, 4.5f, 4.0f, 1.5f, -1.0f, -2.0f),
            "Cabine" to floatArrayOf(4.5f, 3.5f, 1.0f, -1.0f, 0f, 1.0f, 2.0f, 1.5f, 2.0f, 2.5f),
            "Estrada" to floatArrayOf(5.5f, 4.5f, 2.5f, 0.5f, 0.5f, 1.5f, 2.5f, 2.5f, 2.0f, 2.0f)
        )

        private val PRESET_BASS_STRENGTH: Map<String, Int> = mapOf(
            "Flat" to 0,
            "Bass" to 750,
            "Vocal" to 150,
            "Rock" to 500,
            "Electronic" to 650,
            "Podcast" to 0,
            "Cabine" to 350,
            "Estrada" to 400
        )

        private val BLOCKED_PACKAGES: Set<String> = setOf(
            DEFAULT_HOST_PACKAGE,
            "com.waze",
            "com.google.android.apps.maps",
            "com.google.android.tts",
            "com.google.android.googlequicksearchbox",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.server.telecom",
            "com.android.incallui",
            "com.byd.btphone",
            "com.byd.voiceassistant",
            "com.byd.speech",
            "com.iflytek.cutefly.speechclient.hmi"
        )

        private val SESSION_KV_REGEX = Regex("""session(?:Id)?\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val WHITESPACE_REGEX = Regex("""\s+""")

        fun getAvailablePresets(): List<String> = PRESET_CURVES_DB.keys.toList()

        fun resolveCanonicalPresetName(presetName: String): String? {
            val trimmed = presetName.trim()
            return PRESET_CURVES_DB.keys.firstOrNull { it.equals(trimmed, ignoreCase = true) }
        }

        fun hasPreset(presetName: String): Boolean = resolveCanonicalPresetName(presetName) != null

        /**
         * Strictly parses active AudioTrack playback session IDs (`> 0`) from
         * `dumpsys media.audio_flinger`, using the real `Session` header column offset
         * so session IDs `>= 1000` are preserved without picking up Linux UIDs (`Client`).
         */
        fun parseActiveSessionIds(audioFlingerDump: String): List<Int> {
            val found = linkedSetOf<Int>()

            // Pattern 1: explicit key/value occurrences ("sessionId=49", "sessionId: 1234", "session=49")
            SESSION_KV_REGEX.findAll(audioFlingerDump).forEach { m ->
                val id = m.groupValues[1].toIntOrNull() ?: 0
                if (id > 0) found.add(id)
            }

            // Pattern 2: Android 10 AudioFlinger Tracks table rows parsed strictly by header offset
            var inTracksTable = false
            var sessionOffsetFromActive: Int? = null
            for (line in audioFlingerDump.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.contains("Session", ignoreCase = true) &&
                    (trimmed.contains("Active", ignoreCase = true) || trimmed.contains("Client", ignoreCase = true))
                ) {
                    val headerTokens = trimmed.split(WHITESPACE_REGEX)
                    val activeCol = headerTokens.indexOfFirst { it.equals("Active", ignoreCase = true) }
                    val sessionCol = headerTokens.indexOfFirst { it.equals("Session", ignoreCase = true) }
                    sessionOffsetFromActive = if (activeCol >= 0 && sessionCol > activeCol) {
                        sessionCol - activeCol
                    } else {
                        null
                    }
                    inTracksTable = sessionOffsetFromActive != null
                    continue
                }
                if (!inTracksTable) continue
                if (trimmed.isEmpty() ||
                    trimmed.startsWith("Output", ignoreCase = true) ||
                    trimmed.startsWith("Standby", ignoreCase = true) ||
                    trimmed.startsWith("Effect", ignoreCase = true) ||
                    trimmed.startsWith("Notification", ignoreCase = true)
                ) {
                    inTracksTable = false
                    sessionOffsetFromActive = null
                    continue
                }
                val offset = sessionOffsetFromActive ?: continue
                val tokens = trimmed.split(WHITESPACE_REGEX)
                val activeIdx = tokens.indexOfFirst { it.equals("yes", ignoreCase = true) }
                if (activeIdx < 0) continue
                val sessionToken = tokens.getOrNull(activeIdx + offset) ?: continue
                val sessionId = sessionToken.toIntOrNull() ?: continue
                if (sessionId > 0) {
                    found.add(sessionId)
                }
            }
            return found.toList()
        }
    }

    fun setHostPackageName(pkg: String) {
        if (pkg.isNotBlank()) {
            hostPackageName = pkg.trim().lowercase(Locale.ROOT)
        }
    }

    fun isBlockedPackage(pkg: String?): Boolean {
        val lower = pkg?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (lower.isEmpty()) return false
        return lower == hostPackageName || lower in BLOCKED_PACKAGES
    }

    fun initAndApply() {
        synchronized(lock) {
            refreshHalEffectsCountLocked()
            attachSessionLocked(0, null)
            applyAllLocked()
        }
    }

    fun attachSession(sessionId: Int) {
        attachSession(sessionId, null)
    }

    fun attachSession(sessionId: Int, packageName: String?) {
        if (sessionId < 0) return
        if (sessionId > 0 && isBlockedPackage(packageName)) return
        synchronized(lock) {
            refreshHalEffectsCountLocked()
            attachSessionLocked(sessionId, packageName)
            applyAllLocked()
        }
    }

    fun detachSession(sessionId: Int) {
        if (sessionId == 0) return // Keep global session 0 slot alive as fallback
        synchronized(lock) {
            chains.remove(sessionId)?.release()
            refreshHalEffectsCountLocked()
            applyAllLocked()
        }
    }

    /**
     * Scans AudioFlinger via local ADB for active media playback sessions and attaches the DSP
     * chain directly to each session. Runs the suspending ADB shell call outside the lock.
     */
    suspend fun scanAndAttachActiveSessions(adb: LocalAdbClient, host: String, port: Int): List<Int> {
        val dump = adb.shell("dumpsys media.audio_flinger", host, port).output
        val activeIds = parseActiveSessionIds(dump)
        synchronized(lock) {
            val stale = chains.keys.filter { it != 0 && it !in activeIds }
            stale.forEach { chains.remove(it)?.release() }
            activeIds.forEach { attachSessionLocked(it, null) }
            refreshHalEffectsCountLocked()
            applyAllLocked()
        }
        return activeIds
    }

    fun applyAllFromPrefs() {
        synchronized(lock) {
            if (chains.isEmpty()) {
                refreshHalEffectsCountLocked()
                attachSessionLocked(0, null)
            }
            applyAllLocked()
        }
    }

    fun setEnabled(enabled: Boolean) {
        prefs.eqEnabled = enabled
        applyAllFromPrefs()
    }

    /**
     * Instant A/B comparison bypass: disables DSP output without releasing AudioEffect sessions.
     */
    fun setBypass(bypassed: Boolean) {
        this.bypassed = bypassed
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

    fun setSpeedCompensationDb(db: Float) {
        val clamped = if (db.isFinite()) db.coerceIn(0f, 3.0f) else 0f
        if (kotlin.math.abs(clamped - speedCompensationDb) < 0.01f) return
        speedCompensationDb = clamped
        applyAllFromPrefs()
    }

    fun setManualPreampDb(db: Float) {
        val clamped = if (db.isFinite()) db.coerceIn(-12f, 6f) else 0f
        manualPreampDb = clamped
        applyAllFromPrefs()
    }

    fun setMbcMode(mode: MbcMode) {
        mbcMode = mode
        applyAllFromPrefs()
    }

    fun getMbcMode(): MbcMode = mbcMode

    fun getCurrentAutoPreampDb(): Float = lastAutoPreampDb

    fun isSingleEngineDpActive(): Boolean = synchronized(lock) {
        chains.values.any { it.usesDynamicsProcessing }
    }

    fun refreshDiagnostics() {
        synchronized(lock) {
            refreshHalEffectsCountLocked()
            updateStatusMessageLocked()
        }
    }

    fun setBandLevel(bandIndex: Short, levelMb: Short) {
        val clamped = levelMb.coerceIn(DEFAULT_MIN_MB, DEFAULT_MAX_MB)
        prefs.setBandLevel(bandIndex.toInt(), clamped)
        prefs.eqPreset = "Custom"
        applyAllFromPrefs()
    }

    fun applyPreset(presetName: String) {
        applyPresetChecked(presetName)
    }

    fun applyPresetChecked(presetName: String): Boolean {
        val canonicalName = resolveCanonicalPresetName(presetName) ?: return false
        val curveDb = PRESET_CURVES_DB[canonicalName] ?: return false
        val bassPreset = PRESET_BASS_STRENGTH[canonicalName] ?: prefs.bassBoostStrength

        for (i in CANONICAL_BAND_FREQS_HZ.indices) {
            val mb = (curveDb[i] * 100f).toInt().coerceIn(DEFAULT_MIN_MB.toInt(), DEFAULT_MAX_MB.toInt()).toShort()
            prefs.setBandLevel(i, mb)
        }
        prefs.eqPreset = canonicalName
        prefs.bassBoostStrength = bassPreset.coerceIn(0, 1000)
        applyAllFromPrefs()
        return true
    }

    fun applyAutoEqProfile(profile: AutoEqParser.AutoEqProfile) {
        val bandsMb = profile.toBandMillibels()
        for (i in CANONICAL_BAND_FREQS_HZ.indices) {
            val mb = bandsMb.getOrElse(i) { 0 }.coerceIn(DEFAULT_MIN_MB, DEFAULT_MAX_MB)
            prefs.setBandLevel(i, mb)
        }
        manualPreampDb = profile.preampDb.coerceIn(-12f, 0f)
        prefs.eqPreset = "AutoEq:${profile.name.take(24)}"
        applyAllFromPrefs()
    }

    /**
     * Exposes the 10 canonical octave bands (`31 Hz .. 16 kHz`) backed by `DynamicsProcessing`,
     * or falls back to the legacy hardware `Equalizer` band layout when `DP` is unavailable.
     */
    fun getBands(): List<EqBandInfo> = synchronized(lock) {
        val hasDp = chains.values.any { it.usesDynamicsProcessing }
        val legacyEqOnly = if (!hasDp) {
            chains.values.firstNotNullOfOrNull { it.equalizer }
        } else {
            null
        }
        if (legacyEqOnly != null) {
            val hwBands = runCatching {
                val range = legacyEqOnly.bandLevelRange
                val minMb = range[0]
                val maxMb = range[1]
                (0 until legacyEqOnly.numberOfBands.toInt()).map { idx ->
                    val i = idx.toShort()
                    val freqHz = legacyEqOnly.getCenterFreq(i) / 1000
                    val fallbackLevel = runCatching { legacyEqOnly.getBandLevel(i) }.getOrDefault(0)
                    EqBandInfo(
                        index = i,
                        centerFreqHz = freqHz,
                        minMb = minMb,
                        maxMb = maxMb,
                        currentMb = prefs.getBandLevel(idx, fallbackLevel).coerceIn(minMb, maxMb)
                    )
                }
            }.getOrNull()
            if (!hwBands.isNullOrEmpty()) return@synchronized hwBands
        }

        CANONICAL_BAND_FREQS_HZ.mapIndexed { idx, freqHz ->
            EqBandInfo(
                index = idx.toShort(),
                centerFreqHz = freqHz,
                minMb = DEFAULT_MIN_MB,
                maxMb = DEFAULT_MAX_MB,
                currentMb = prefs.getBandLevel(idx, 0).coerceIn(DEFAULT_MIN_MB, DEFAULT_MAX_MB)
            )
        }
    }

    fun getAttachedSessionIds(): List<Int> = synchronized(lock) { chains.keys.toList() }

    fun release() {
        synchronized(lock) {
            chains.values.forEach { it.release() }
            chains.clear()
            lastEffectError = null
        }
    }

    private fun attachSessionLocked(sessionId: Int, packageName: String?) {
        if (chains.containsKey(sessionId)) return
        val dp = createDynamicsProcessing(sessionId)
        val chain = if (dp != null) {
            // Single-Engine mode: do NOT stack legacy Equalizer / BassBoost / LoudnessEnhancer over DP
            SessionChain(
                sessionId = sessionId,
                packageName = packageName,
                dynamics = dp,
                preEqStaging = runCatching { DynamicsProcessing.Eq(true, true, DP_CUTOFF_HZ.size) }.getOrNull(),
                postEqStaging = runCatching { DynamicsProcessing.Eq(true, true, DP_CUTOFF_HZ.size) }.getOrNull(),
                mbcStaging = runCatching { DynamicsProcessing.Mbc(true, true, MBC_CUTOFF_HZ.size) }.getOrNull()
            )
        } else {
            // Fallback only when DynamicsProcessing is unsupported on this session
            SessionChain(
                sessionId = sessionId,
                packageName = packageName,
                equalizer = createHighPriorityEqualizer(sessionId),
                bassBoost = createHighPriorityBassBoost(sessionId),
                loudness = runCatching { LoudnessEnhancer(sessionId) }.getOrNull()
            )
        }
        chains[sessionId] = chain
    }

    private fun applyAllLocked() {
        val hasPerAppSession = chains.keys.any { it > 0 }
        lastEffectError = null
        chains.values.forEach { chain ->
            // Prevent double processing: suspend session 0 whenever specific app session(s) exist
            val suppressForPerApp = chain.sessionId == 0 && hasPerAppSession
            applyChainLocked(chain, suppress = suppressForPerApp)
        }
        updateStatusMessageLocked()
    }

    private fun applyChainLocked(chain: SessionChain, suppress: Boolean) {
        val active = prefs.eqEnabled && !bypassed && !suppress
        val bassFrac = prefs.bassBoostStrength.coerceIn(0, 1000) / 1000f
        val loudnessDb = prefs.loudnessGainMb.coerceIn(0, 1000) / 100f

        val preEqGains = FloatArray(DP_CUTOFF_HZ.size) { idx ->
            (prefs.getBandLevel(idx, 0) / 100f).coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        }
        val postEqGains = FloatArray(DP_CUTOFF_HZ.size) { idx ->
            (BASS_SHELF_DB_AT_MAX[idx] * bassFrac).coerceIn(0f, MAX_GAIN_DB)
        }

        // Auto-Preamp protects internal DP stages from clipping across combined PreEQ + PostEQ peaks
        var peakCombinedDb = 0f
        for (i in DP_CUTOFF_HZ.indices) {
            val sum = preEqGains[i] + postEqGains[i]
            if (sum > peakCombinedDb) peakCombinedDb = sum
        }
        val autoPreampDb = if (peakCombinedDb > 0f) -peakCombinedDb else 0f
        lastAutoPreampDb = autoPreampDb

        val targetInputGainDb = if (active) {
            (autoPreampDb + loudnessDb + speedCompensationDb + manualPreampDb)
                .coerceIn(MIN_GAIN_DB, MAX_INPUT_GAIN_DB)
        } else {
            0f
        }

        val dp = chain.dynamics
        if (dp != null) {
            runCatching {
                dp.setInputGainAllChannelsTo(targetInputGainDb)

                val preEq = chain.preEqStaging ?: DynamicsProcessing.Eq(true, active, DP_CUTOFF_HZ.size)
                preEq.isEnabled = active
                for (i in DP_CUTOFF_HZ.indices) {
                    preEq.setBand(
                        i,
                        DynamicsProcessing.EqBand(true, DP_CUTOFF_HZ[i], if (active) preEqGains[i] else 0f)
                    )
                }
                dp.setPreEqAllChannelsTo(preEq)

                val postEq = chain.postEqStaging ?: DynamicsProcessing.Eq(true, active, DP_CUTOFF_HZ.size)
                val postActive = active && bassFrac > 0.001f
                postEq.isEnabled = postActive
                for (i in DP_CUTOFF_HZ.indices) {
                    postEq.setBand(
                        i,
                        DynamicsProcessing.EqBand(true, DP_CUTOFF_HZ[i], if (postActive) postEqGains[i] else 0f)
                    )
                }
                dp.setPostEqAllChannelsTo(postEq)

                val mbc = chain.mbcStaging ?: DynamicsProcessing.Mbc(true, true, MBC_CUTOFF_HZ.size)
                configureMbc(mbc, mode = if (active) mbcMode else MbcMode.OFF)
                dp.setMbcAllChannelsTo(mbc)

                dp.setLimiterAllChannelsTo(
                    DynamicsProcessing.Limiter(
                        true,
                        active,
                        0,
                        LIMITER_ATTACK_MS,
                        LIMITER_RELEASE_MS,
                        LIMITER_RATIO,
                        LIMITER_THRESHOLD_DBFS,
                        0f
                    )
                )
                applyEnabledState(dp, active, "DP#${chain.sessionId}")
            }.onFailure { err ->
                lastEffectError = "DP#${chain.sessionId}: ${err.message ?: err.javaClass.simpleName}"
            }
            return
        }

        // Legacy fallback chain (executed ONLY when DynamicsProcessing == null)
        runCatching {
            chain.equalizer?.let { eq ->
                val count = eq.numberOfBands.toInt()
                val range = eq.bandLevelRange
                val minMb = range[0]
                val maxMb = range[1]
                for (i in 0 until count) {
                    val saved = prefs.getBandLevel(i, 0).coerceIn(minMb, maxMb)
                    eq.setBandLevel(i.toShort(), if (active) saved else 0)
                }
                applyEnabledState(eq, active, "EQ#${chain.sessionId}")
            }
        }

        runCatching {
            chain.bassBoost?.let { bb ->
                if (bb.strengthSupported) {
                    bb.setStrength(prefs.bassBoostStrength.coerceIn(0, 1000).toShort())
                }
                applyEnabledState(bb, active && prefs.bassBoostStrength > 0, "BB#${chain.sessionId}")
            }
        }

        runCatching {
            chain.loudness?.let { le ->
                le.setTargetGain(prefs.loudnessGainMb.coerceIn(0, 1000))
                applyEnabledState(le, active && prefs.loudnessGainMb > 0, "LE#${chain.sessionId}")
            }
        }
    }

    private fun configureMbc(mbc: DynamicsProcessing.Mbc, mode: MbcMode) {
        val enabled = mode != MbcMode.OFF
        mbc.isEnabled = enabled
        val (lowRatio, midRatio, highRatio, threshOffset) = when (mode) {
            MbcMode.OFF -> floatArrayOf(1f, 1f, 1f, 0f)
            MbcMode.GENTLE -> floatArrayOf(1.8f, 1.4f, 1.4f, 0f)
            MbcMode.NIGHT -> floatArrayOf(3.2f, 2.5f, 2.2f, -6f)
        }
        val bands = listOf(
            // Sub/bass speaker-excursion guard
            DynamicsProcessing.MbcBand(
                enabled, MBC_CUTOFF_HZ[0], 20f, 180f, lowRatio, -10f + threshOffset, 6f, -90f, 1f, 0f, 0f
            ),
            // Mids / vocals smoothing
            DynamicsProcessing.MbcBand(
                enabled, MBC_CUTOFF_HZ[1], 15f, 140f, midRatio, -12f + threshOffset, 6f, -90f, 1f, 0f, 0f
            ),
            // Highs / sibilance control
            DynamicsProcessing.MbcBand(
                enabled, MBC_CUTOFF_HZ[2], 10f, 110f, highRatio, -12f + threshOffset, 6f, -90f, 1f, 0f, 0f
            )
        )
        bands.forEachIndexed { idx, band -> mbc.setBand(idx, band) }
    }

    private fun applyEnabledState(effect: AudioEffect, targetEnabled: Boolean, tag: String): Boolean {
        val rc = effect.setEnabled(targetEnabled)
        val ok = rc == AudioEffect.SUCCESS || rc == AudioEffect.ALREADY_EXISTS
        if (!ok) {
            lastEffectError = "$tag setEnabled($targetEnabled) rc=$rc"
        }
        return ok
    }

    private fun createDynamicsProcessing(sessionId: Int): DynamicsProcessing? {
        val config = runCatching {
            DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true, DP_CUTOFF_HZ.size,
                true, MBC_CUTOFF_HZ.size,
                true, DP_CUTOFF_HZ.size,
                true // brickwall -1.5 dBFS limiter at end of single DP pipeline
            ).build().apply {
                setLimiterAllChannelsTo(
                    DynamicsProcessing.Limiter(
                        true,
                        true,
                        0,
                        LIMITER_ATTACK_MS,
                        LIMITER_RELEASE_MS,
                        LIMITER_RATIO,
                        LIMITER_THRESHOLD_DBFS,
                        0f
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

    private fun refreshHalEffectsCountLocked() {
        cachedHalEffectsCount = runCatching { AudioEffect.queryEffects()?.size ?: 0 }.getOrDefault(0)
    }

    private fun updateStatusMessageLocked() {
        val totalHalEffects = if (cachedHalEffectsCount >= 0) cachedHalEffectsCount else 0
        val hasDp = chains.values.any { it.usesDynamicsProcessing }
        val hasPerApp = chains.keys.any { it > 0 }
        val dpCtrl = chains.values.any { runCatching { it.dynamics?.hasControl() == true }.getOrDefault(false) }
        val activeSessions = if (hasPerApp) {
            chains.keys.filter { it > 0 }.joinToString(", ")
        } else {
            chains.keys.joinToString(", ")
        }
        val modeTag = if (hasPerApp) "por-app" else "global"

        val stateLabel = when {
            !prefs.eqEnabled -> "DESATIVADO"
            bypassed -> "BYPASS A/B"
            else -> "ATIVO"
        }
        val engines = buildList {
            if (hasDp) {
                add("DP10+MBC+Lim(${if (dpCtrl) "ctrl" else "ok"})")
            } else {
                if (chains.values.any { it.bassBoost != null }) add("Bass")
                if (chains.values.any { it.equalizer != null }) add("EQ")
                if (chains.values.any { it.loudness != null }) add("Loud")
            }
        }.ifEmpty { listOf("nenhum efeito HAL suportado") }

        val preampTxt = if (prefs.eqEnabled && !bypassed) {
            " · Preamp: ${String.format(Locale.US, "%.1f", lastAutoPreampDb)} dB"
        } else {
            ""
        }
        val svcTxt = if (speedCompensationDb > 0.05f && prefs.eqEnabled && !bypassed) {
            " · SVC: +${String.format(Locale.US, "%.1f", speedCompensationDb)} dB"
        } else {
            ""
        }
        val errTxt = lastEffectError?.let { " · Aviso: $it" }.orEmpty()

        lastStatusMessage =
            "Áudio $stateLabel ($modeTag) · Motores: ${engines.joinToString("+")} · Sessões: [$activeSessions]$preampTxt$svcTxt · HAL: $totalHalEffects$errTxt"
    }
}
