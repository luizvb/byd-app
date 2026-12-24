package br.com.songplus.companion.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.mcp.VehicleMcpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Orchestrates continuous hands-free Gemini Live sessions on BYD DiLink 3.0.
 *
 * Once started with a single tap, the session stays open for multi-turn conversation:
 * the driver can issue multiple commands in one sentence (parallel MCP tool calls) or
 * back-to-back across turns without tapping again, and can interrupt speech at any time
 * (barge-in). Closes cleanly on user tap or after configurable silence timeout (`0` = no timeout).
 */
class GeminiLiveSessionManager(
    context: Context,
    private val prefs: AppPrefs,
    private val mcpServer: VehicleMcpServer,
    private val liveClient: GeminiLiveClient = GeminiLiveClient()
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<GeminiLiveState>(GeminiLiveState.Idle)
    val state: StateFlow<GeminiLiveState> = _state.asStateFlow()

    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    private val _transcript = MutableStateFlow<List<GeminiTranscriptItem>>(emptyList())
    val transcript: StateFlow<List<GeminiTranscriptItem>> = _transcript.asStateFlow()

    private var watchdogJob: Job? = null
    private var toolExecutionJob: Job? = null

    @Volatile
    private var lastActivityMs: Long = 0L

    @Volatile
    private var setupCompleted: Boolean = false

    @Volatile
    private var currentConfig: GeminiLiveConfig? = null

    private val audioEngine = GeminiLiveAudioEngine(
        context = appContext,
        onAudioChunkBase64 = { chunk ->
            if (setupCompleted) {
                liveClient.sendAudioChunk(chunk)
            }
        },
        onMicLevel = { level ->
            _micLevel.value = level
            if (level >= GeminiLiveAudioEngine.SPEECH_RMS_THRESHOLD) {
                lastActivityMs = System.currentTimeMillis()
            }
        }
    )

    fun isSessionActive(): Boolean = _state.value.isActive

    fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun startSession() {
        val apiKey = prefs.geminiApiKey.trim()
        if (apiKey.isEmpty()) {
            emitFallbackOrError("Chave Gemini API não configurada.")
            return
        }
        if (!hasAudioPermission()) {
            _state.value = GeminiLiveState.Error("Permissão de microfone necessária.")
            return
        }

        stopSession(resetState = false)
        _transcript.value = emptyList()
        setupCompleted = false
        lastActivityMs = System.currentTimeMillis()

        val config = GeminiLiveConfig(
            apiKey = apiKey,
            model = prefs.geminiLiveModel,
            voiceName = prefs.geminiLiveVoice,
            idleTimeoutSec = prefs.geminiLiveIdleTimeoutSec,
            autoFallbackOffline = prefs.geminiLiveFallbackOffline
        )
        currentConfig = config
        _state.value = GeminiLiveState.Connecting

        audioEngine.startOutput()
        val systemInstruction = GeminiLivePromptBuilder.buildSystemInstruction()
        val toolDeclarations = mcpServer.listGeminiFunctionDeclarations()

        liveClient.connect(
            config = config,
            systemInstruction = systemInstruction,
            functionDeclarations = toolDeclarations,
            listener = object : GeminiLiveClient.Listener {
                override fun onEvent(event: GeminiLiveProtocol.ServerEvent) {
                    handleServerEvent(event)
                }

                override fun onClosed(code: Int, reason: String) {
                    if (_state.value.isActive) {
                        stopSession(resetState = true)
                    }
                }

                override fun onFailure(error: Throwable, httpCode: Int?) {
                    val detail = buildString {
                        if (httpCode != null) append("HTTP $httpCode · ")
                        append(error.message ?: error::class.simpleName)
                    }
                    stopSession(resetState = false)
                    if (!setupCompleted && config.autoFallbackOffline) {
                        _state.value = GeminiLiveState.FallbackOffline(detail)
                    } else {
                        _state.value = GeminiLiveState.Error(detail)
                    }
                }
            }
        )

        startIdleWatchdog(config.idleTimeoutSec)
    }

    fun sendTextTurn(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        lastActivityMs = System.currentTimeMillis()
        appendTranscript("user", trimmed)
        _state.value = GeminiLiveState.Thinking
        liveClient.sendTextTurn(trimmed)
    }

    fun interruptAndListen() {
        audioEngine.interruptPlayback()
        lastActivityMs = System.currentTimeMillis()
        if (setupCompleted) {
            _state.value = GeminiLiveState.Listening
        }
    }

    fun stopSession(resetState: Boolean = true) {
        setupCompleted = false
        watchdogJob?.cancel()
        watchdogJob = null
        toolExecutionJob?.cancel()
        toolExecutionJob = null
        liveClient.disconnect()
        audioEngine.stopAll()
        if (resetState) {
            _state.value = GeminiLiveState.Idle
        }
    }

    fun release() {
        stopSession(resetState = true)
        scope.cancel()
    }

    private fun handleServerEvent(event: GeminiLiveProtocol.ServerEvent) {
        lastActivityMs = System.currentTimeMillis()
        when (event) {
            GeminiLiveProtocol.ServerEvent.SetupComplete -> {
                setupCompleted = true
                val captureRes = audioEngine.startCapture(scope)
                if (captureRes.isSuccess) {
                    _state.value = GeminiLiveState.Listening
                } else {
                    val msg = captureRes.exceptionOrNull()?.message ?: "Falha ao abrir microfone."
                    stopSession(resetState = false)
                    emitFallbackOrError(msg)
                }
            }

            is GeminiLiveProtocol.ServerEvent.AudioChunk -> {
                if (_state.value !is GeminiLiveState.Speaking) {
                    _state.value = GeminiLiveState.Speaking
                }
                val bytes = runCatching { GeminiLiveProtocol.decodeBase64Audio(event.pcm24kBase64) }.getOrNull()
                if (bytes != null) audioEngine.writePcmOutput(bytes)
            }

            is GeminiLiveProtocol.ServerEvent.ModelText -> {
                appendTranscript("assistant", event.text)
            }

            is GeminiLiveProtocol.ServerEvent.InputTranscript -> {
                appendTranscript("user", event.text)
            }

            is GeminiLiveProtocol.ServerEvent.OutputTranscript -> {
                appendTranscript("assistant", event.text)
            }

            GeminiLiveProtocol.ServerEvent.Interrupted -> {
                audioEngine.interruptPlayback()
                _state.value = GeminiLiveState.Listening
            }

            GeminiLiveProtocol.ServerEvent.TurnComplete -> {
                if (setupCompleted) {
                    _state.value = GeminiLiveState.Listening
                }
            }

            is GeminiLiveProtocol.ServerEvent.ToolCalls -> {
                executeToolCalls(event.calls)
            }

            is GeminiLiveProtocol.ServerEvent.GoAway -> {
                appendTranscript("tool", "Sessão atingiu limite do servidor (${event.timeLeft}). Reabra para continuar.")
            }

            is GeminiLiveProtocol.ServerEvent.Unknown -> Unit
        }
    }

    private fun executeToolCalls(calls: List<GeminiLiveProtocol.ParsedFunctionCall>) {
        if (calls.isEmpty()) return
        val names = calls.map { it.name }
        _state.value = GeminiLiveState.ToolExecuting(names)
        appendTranscript("tool", "MCP: ${names.joinToString(", ")}")

        toolExecutionJob = scope.launch {
            val responses = calls.map { call ->
                val result = mcpServer.callTool(
                    name = call.name,
                    arguments = call.args,
                    source = "gemini_live"
                )
                GeminiLiveProtocol.FunctionResponseItem(
                    id = call.id,
                    name = call.name,
                    output = result.toGeminiResponsePayload()
                )
            }
            liveClient.sendToolResponses(responses)
            lastActivityMs = System.currentTimeMillis()
            if (setupCompleted) {
                _state.value = GeminiLiveState.Thinking
            }
        }
    }

    private fun startIdleWatchdog(idleTimeoutSec: Int) {
        watchdogJob?.cancel()
        if (idleTimeoutSec <= 0) return // 0 = no automatic timeout until user taps Close
        val timeoutMs = idleTimeoutSec * 1_000L
        watchdogJob = scope.launch {
            while (isActive && _state.value.isActive) {
                delay(2_000L)
                val idleFor = System.currentTimeMillis() - lastActivityMs
                if (idleFor >= timeoutMs) {
                    stopSession(resetState = true)
                    break
                }
            }
        }
    }

    private fun appendTranscript(role: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val list = _transcript.value
        val last = list.lastOrNull()
        val updated = if (last != null && last.role == role && role != "tool" &&
            (System.currentTimeMillis() - last.timestampMs) < 3_500L
        ) {
            list.dropLast(1) + last.copy(text = (last.text + " " + clean).trim())
        } else {
            (list + GeminiTranscriptItem(role = role, text = clean)).takeLast(14)
        }
        _transcript.value = updated
    }

    private fun emitFallbackOrError(reason: String) {
        _state.value = if (prefs.geminiLiveFallbackOffline) {
            GeminiLiveState.FallbackOffline(reason)
        } else {
            GeminiLiveState.Error(reason)
        }
    }
}
