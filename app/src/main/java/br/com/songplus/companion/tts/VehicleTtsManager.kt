package br.com.songplus.companion.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import br.com.songplus.companion.automation.AutomationReport
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates Gemini Text-to-Speech (PT-BR) playback for vehicle actions on BYD DiLink 3.0.
 *
 * Features:
 * - Synthesizes natural PT-BR speech via [GeminiTtsClient] (OkHttp HTTP/2 + 20 MB LRU WAV cache)
 * - Plays short PCM16 clips directly from memory via `AudioTrack(MODE_STATIC)` for near-zero latency
 *   with `MediaPlayer` fallback for larger/non-PCM files
 * - Ducks media audio reactively via `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` (aborts on `LOSS*`)
 * - Falls back gracefully to Android [TextToSpeech] (`pt-BR`) when offline or without API key
 */
class VehicleTtsManager(
    context: Context,
    private val prefs: AppPrefs,
    val client: GeminiTtsClient = GeminiTtsClient(File(context.cacheDir, "gemini_tts_cache")),
    private val useAssistantUsage: Boolean = false
) {
    companion object {
        private const val STATIC_TRACK_MAX_BYTES = 512 * 1024 // ~10.9 s @ 24 kHz PCM16 mono
    }

    private data class ParsedPcmWav(
        val sampleRateHz: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val pcmOffset: Int,
        val pcmLength: Int
    )

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Volatile
    private var assistantUsageEnabled: Boolean = useAssistantUsage

    private fun buildSpeechAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(
            if (assistantUsageEnabled) AudioAttributes.USAGE_ASSISTANT
            else AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        )
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusLock = Any()
    private var focusRequest: AudioFocusRequest? = null

    @Volatile
    private var hasFocus: Boolean = false

    private val playerLock = Any()
    private var mediaPlayer: MediaPlayer? = null
    private var staticAudioTrack: AudioTrack? = null
    private var staticTrackReleaseJob: Job? = null
    private var currentSpeechJob: Job? = null
    private var prewarmJob: Job? = null
    private val generationCounter = AtomicLong(0L)

    @Volatile
    private var androidTts: TextToSpeech? = null
    @Volatile
    private var androidTtsReady: Boolean = false
    @Volatile
    private var pendingFallbackText: String? = null
    @Volatile
    private var pendingFallbackGen: Long = -1L

    private val _status = MutableStateFlow("Voz Gemini: pronta")
    val status: StateFlow<String> = _status.asStateFlow()

    val lastStatusMessage: String
        get() = _status.value

    fun setUseAssistantUsage(enabled: Boolean) {
        if (assistantUsageEnabled == enabled) return
        assistantUsageEnabled = enabled
        synchronized(focusLock) {
            focusRequest = null
        }
    }

    fun onActionExecuted(
        action: VehicleAction,
        report: AutomationReport,
        snapshot: VehicleSnapshot?
    ) {
        if (!prefs.ttsEnabled) return
        val phrase = VehicleActionSpeechMapper.phraseForActionResult(
            action = action,
            report = report,
            snapshot = snapshot,
            onlyOnSuccess = prefs.ttsSpeakOnlyOnSuccess
        ) ?: return
        speakInternal(phrase, bypassEnabledCheck = false, forceRefresh = false)
    }

    fun onClimateExecuted(
        cmd: ClimateCommand,
        report: AutomationReport
    ) {
        if (!prefs.ttsEnabled) return
        val phrase = VehicleActionSpeechMapper.phraseForClimateResult(
            cmd = cmd,
            report = report,
            onlyOnSuccess = prefs.ttsSpeakOnlyOnSuccess
        ) ?: return
        speakInternal(phrase, bypassEnabledCheck = false, forceRefresh = false)
    }

    fun speakIfEnabled(text: String) {
        if (!prefs.ttsEnabled) return
        speakInternal(text, bypassEnabledCheck = false, forceRefresh = false)
    }

    fun speakPreview(text: String, forceRefresh: Boolean = false) {
        speakInternal(text, bypassEnabledCheck = true, forceRefresh = forceRefresh)
    }

    private fun speakInternal(
        rawText: String,
        bypassEnabledCheck: Boolean,
        forceRefresh: Boolean
    ) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        if (!bypassEnabledCheck && !prefs.ttsEnabled) return

        val gen = generationCounter.incrementAndGet()
        currentSpeechJob?.cancel()
        stopPlayback()

        currentSpeechJob = scope.launch {
            val apiKey = prefs.geminiApiKey.trim()
            val model = prefs.geminiTtsModel
            val voice = prefs.geminiTtsVoice
            val style = prefs.geminiTtsStyle
            val useCache = prefs.ttsCacheEnabled

            val canCheckCache = useCache && !forceRefresh &&
                client.cacheFileFor(model, voice, style, text).let { it.exists() && it.length() > 44L }

            if (apiKey.isNotEmpty() || canCheckCache) {
                _status.value = if (canCheckCache) {
                    "Reproduzindo (cache): \"$text\""
                } else {
                    "Sintetizando via Gemini ($voice): \"$text\"..."
                }

                val result = client.getOrSynthesizeWav(
                    apiKey = apiKey,
                    text = text,
                    model = model,
                    voiceName = voice,
                    style = style,
                    useCache = useCache,
                    forceRefresh = forceRefresh
                )

                if (generationCounter.get() != gen) return@launch

                if (result.isSuccess) {
                    val audio = result.getOrThrow()
                    val origin = if (audio.fromCache) "cache offline" else "Gemini $voice"
                    _status.value = "Falando ($origin): \"$text\""
                    if (!tryPlayStaticPcmWav(audio.wavBytes, gen)) {
                        playWavFile(audio.file, gen)
                    }
                    return@launch
                }

                val errMsg = result.exceptionOrNull()?.message ?: "erro desconhecido"
                if (prefs.ttsFallbackAndroid) {
                    _status.value = "Gemini indisponível ($errMsg) · usando voz Android"
                    speakWithAndroidTts(text, gen)
                } else {
                    _status.value = errMsg
                }
            } else if (prefs.ttsFallbackAndroid) {
                _status.value = "Sem chave Gemini · usando voz Android: \"$text\""
                speakWithAndroidTts(text, gen)
            } else {
                _status.value = "Configure sua chave da API Gemini para ativar o TTS."
            }
        }
    }

    private fun tryPlayStaticPcmWav(wavBytes: ByteArray, gen: Long): Boolean {
        if (generationCounter.get() != gen) return true
        val parsed = parsePcmWavHeader(wavBytes) ?: return false
        if (parsed.bitsPerSample != 16 || parsed.pcmLength <= 0 || parsed.pcmLength > STATIC_TRACK_MAX_BYTES) {
            return false
        }
        val channelMask = when (parsed.channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            else -> return false
        }
        val attrs = buildSpeechAttributes()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(parsed.sampleRateHz)
            .setChannelMask(channelMask)
            .build()

        synchronized(playerLock) {
            if (generationCounter.get() != gen) return true
            releasePlayerLocked()
            requestAudioFocus()
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(parsed.pcmLength)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
            }.getOrNull() ?: run {
                abandonAudioFocus()
                return false
            }

            val written = runCatching {
                track.write(wavBytes, parsed.pcmOffset, parsed.pcmLength)
            }.getOrDefault(-1)
            if (written <= 0) {
                runCatching { track.release() }
                abandonAudioFocus()
                return false
            }

            staticAudioTrack = track
            val bytesPerFrame = parsed.channels * 2
            val durationMs = ((written.toLong() / bytesPerFrame) * 1000L) / parsed.sampleRateHz
            runCatching {
                track.play()
            }.onFailure {
                releasePlayerLocked()
                abandonAudioFocus()
                return false
            }
            staticTrackReleaseJob = scope.launch {
                delay(durationMs + 160L)
                synchronized(playerLock) {
                    if (staticAudioTrack === track && generationCounter.get() == gen) {
                        releasePlayerLocked()
                        abandonAudioFocus()
                    }
                }
            }
            return true
        }
    }

    private fun parsePcmWavHeader(bytes: ByteArray): ParsedPcmWav? {
        if (bytes.size < 44) return null
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            return null
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var audioFormat = 0
        var dataOffset = -1
        var dataLen = 0

        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = bb.getInt(offset + 4)
            if (size < 0 || offset + 8 + size > bytes.size) break
            when (id) {
                "fmt " -> if (size >= 16) {
                    audioFormat = bb.getShort(offset + 8).toInt() and 0xFFFF
                    channels = bb.getShort(offset + 10).toInt() and 0xFFFF
                    sampleRate = bb.getInt(offset + 12)
                    bitsPerSample = bb.getShort(offset + 22).toInt() and 0xFFFF
                }
                "data" -> {
                    dataOffset = offset + 8
                    dataLen = size
                    break
                }
            }
            offset += 8 + size + (size and 1)
        }
        if (audioFormat != 1 || sampleRate !in 8_000..96_000 || dataOffset < 0 || dataLen <= 0) {
            return null
        }
        return ParsedPcmWav(sampleRate, channels, bitsPerSample, dataOffset, dataLen)
    }

    private fun playWavFile(file: File, gen: Long) {
        if (generationCounter.get() != gen || !file.exists()) return
        synchronized(playerLock) {
            releasePlayerLocked()
            requestAudioFocus()
            val mp = MediaPlayer()
            mediaPlayer = mp
            runCatching {
                mp.setAudioAttributes(buildSpeechAttributes())
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener {
                    synchronized(playerLock) {
                        if (mediaPlayer === mp) {
                            releasePlayerLocked()
                            abandonAudioFocus()
                        }
                    }
                }
                mp.setOnErrorListener { _, what, extra ->
                    synchronized(playerLock) {
                        if (mediaPlayer === mp) {
                            releasePlayerLocked()
                            abandonAudioFocus()
                        }
                    }
                    _status.value = "Erro ao reproduzir áudio ($what/$extra)."
                    true
                }
                mp.prepare()
                if (generationCounter.get() == gen) {
                    mp.start()
                } else {
                    releasePlayerLocked()
                    abandonAudioFocus()
                }
            }.onFailure { err ->
                releasePlayerLocked()
                abandonAudioFocus()
                _status.value = "Falha na reprodução: ${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    private suspend fun speakWithAndroidTts(text: String, gen: Long) = withContext(Dispatchers.Main) {
        if (generationCounter.get() != gen) return@withContext
        val existing = androidTts
        if (existing != null && androidTtsReady) {
            requestAudioFocus()
            val utteranceId = "songplus_${UUID.randomUUID()}"
            existing.setAudioAttributes(buildSpeechAttributes())
            existing.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            return@withContext
        }

        pendingFallbackText = text
        pendingFallbackGen = gen

        if (existing == null) {
            androidTts = runCatching {
                TextToSpeech(appContext) { initStatus ->
                    val tts = androidTts ?: return@TextToSpeech
                    if (initStatus == TextToSpeech.SUCCESS) {
                        val langRes = tts.setLanguage(Locale("pt", "BR"))
                        tts.setAudioAttributes(buildSpeechAttributes())
                        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}
                            override fun onDone(utteranceId: String?) {
                                abandonAudioFocus()
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                abandonAudioFocus()
                            }
                        })
                        androidTtsReady = langRes != TextToSpeech.LANG_MISSING_DATA &&
                            langRes != TextToSpeech.LANG_NOT_SUPPORTED
                        val pending = pendingFallbackText
                        val pendingGen = pendingFallbackGen
                        pendingFallbackText = null
                        if (androidTtsReady && !pending.isNullOrBlank() && generationCounter.get() == pendingGen) {
                            requestAudioFocus()
                            tts.speak(pending, TextToSpeech.QUEUE_FLUSH, null, "songplus_${UUID.randomUUID()}")
                        } else if (!androidTtsReady) {
                            _status.value = "Voz Android pt-BR não instalada nesta central."
                        }
                    } else {
                        androidTtsReady = false
                        _status.value = "TTS nativo do Android indisponível."
                    }
                }
            }.getOrNull()
        }
    }

    fun prewarmCommonPhrases(
        onProgress: (done: Int, total: Int, phrase: String, fromCache: Boolean) -> Unit,
        onComplete: (ok: Int, failed: Int, lastError: String?) -> Unit
    ) {
        prewarmJob?.cancel()
        val apiKey = prefs.geminiApiKey.trim()
        if (apiKey.isEmpty()) {
            onComplete(0, 0, "Configure sua chave da API Gemini antes de pré-gerar as frases.")
            return
        }
        val phrases = VehicleActionSpeechMapper.COMMON_PREWARM_PHRASES
        val model = prefs.geminiTtsModel
        val voice = prefs.geminiTtsVoice
        val style = prefs.geminiTtsStyle

        prewarmJob = scope.launch {
            var ok = 0
            var failed = 0
            var lastError: String? = null
            phrases.forEachIndexed { idx, phrase ->
                val res = client.getOrSynthesizeWav(
                    apiKey = apiKey,
                    text = phrase,
                    model = model,
                    voiceName = voice,
                    style = style,
                    useCache = true,
                    forceRefresh = false
                )
                if (res.isSuccess) {
                    ok++
                    val fromCache = res.getOrThrow().fromCache
                    _status.value = "Pré-gerando ${idx + 1}/${phrases.size}: \"$phrase\""
                    withContext(Dispatchers.Main) {
                        onProgress(idx + 1, phrases.size, phrase, fromCache)
                    }
                } else {
                    failed++
                    lastError = res.exceptionOrNull()?.message
                    withContext(Dispatchers.Main) {
                        onProgress(idx + 1, phrases.size, phrase, false)
                    }
                }
            }
            _status.value = "Pré-geração concluída: $ok ok" + if (failed > 0) " · $failed erro(s)" else ""
            withContext(Dispatchers.Main) {
                onComplete(ok, failed, lastError)
            }
        }
    }

    fun getCacheStats(): TtsCacheStats = client.getCacheStats()

    fun clearCache(): Int {
        val removed = client.clearCache()
        _status.value = "Cache de voz limpo ($removed arquivo(s) removido(s))."
        return removed
    }

    fun stopPlayback() {
        synchronized(playerLock) {
            releasePlayerLocked()
        }
        runCatching { androidTts?.stop() }
        abandonAudioFocus()
    }

    fun release() {
        generationCounter.incrementAndGet()
        prewarmJob?.cancel()
        currentSpeechJob?.cancel()
        stopPlayback()
        runCatching {
            androidTts?.shutdown()
        }
        androidTts = null
        androidTtsReady = false
        scope.cancel()
    }

    private fun releasePlayerLocked() {
        staticTrackReleaseJob?.cancel()
        staticTrackReleaseJob = null
        val track = staticAudioTrack
        staticAudioTrack = null
        if (track != null) {
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
            }
            runCatching { track.release() }
        }
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
            }
            runCatching { mp.release() }
        }
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        synchronized(focusLock) {
            if (hasFocus) return
            val req = focusRequest ?: runCatching {
                AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(buildSpeechAttributes())
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { change ->
                        when (change) {
                            AudioManager.AUDIOFOCUS_LOSS,
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                                hasFocus = false
                                generationCounter.incrementAndGet()
                                currentSpeechJob?.cancel()
                                synchronized(playerLock) { releasePlayerLocked() }
                                runCatching { androidTts?.stop() }
                            }
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                                synchronized(playerLock) {
                                    runCatching { staticAudioTrack?.setVolume(0.35f) }
                                    runCatching { mediaPlayer?.setVolume(0.35f, 0.35f) }
                                }
                            }
                            AudioManager.AUDIOFOCUS_GAIN -> {
                                synchronized(playerLock) {
                                    runCatching { staticAudioTrack?.setVolume(1.0f) }
                                    runCatching { mediaPlayer?.setVolume(1.0f, 1.0f) }
                                }
                            }
                        }
                    }
                    .build()
            }.getOrNull()?.also { focusRequest = it } ?: return
            val res = runCatching { am.requestAudioFocus(req) }.getOrNull()
            hasFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        synchronized(focusLock) {
            val req = focusRequest ?: return
            if (!hasFocus) return
            runCatching { am.abandonAudioFocusRequest(req) }
            hasFocus = false
        }
    }
}
