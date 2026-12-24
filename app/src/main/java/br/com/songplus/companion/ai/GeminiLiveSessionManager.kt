package br.com.songplus.companion.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.mcp.McpAuditEntry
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

    private val _bootCountdownSec = MutableStateFlow<Int?>(null)
    val bootCountdownSec: StateFlow<Int?> = _bootCountdownSec.asStateFlow()

    val mcpAuditLog: StateFlow<List<McpAuditEntry>>
        get() = mcpServer.auditLog

    val mcpToolCount: Int
        get() = mcpServer.listTools().size

    val driverDisplayName: String
        get() = prefs.driverDisplayName

    private var watchdogJob: Job? = null
    private var toolExecutionJob: Job? = null
    private var autoCloseJob: Job? = null
    private var reopenListeningJob: Job? = null
    private var bootCountdownJob: Job? = null
    private var bootGreetingTimeoutJob: Job? = null

    @Volatile
    private var lastActivityMs: Long = 0L

    @Volatile
    private var setupCompleted: Boolean = false

    @Volatile
    private var pendingAutoCloseAfterTurn: Boolean = false

    @Volatile
    private var isBootModeSession: Boolean = false

    @Volatile
    private var awaitingUserAfterBootGreeting: Boolean = false

    @Volatile
    private var pendingBootPrompt: String? = null

    @Volatile
    private var bootSilenceSec: Int = 3

    @Volatile
    private var currentConfig: GeminiLiveConfig? = null

    private val audioChannelGate = AudioChannelGate()

    private val audioEngine = GeminiLiveAudioEngine(
        context = appContext,
        onAudioChunkBase64 = { chunk ->
            if (setupCompleted && !audioChannelGate.isMicGated()) {
                liveClient.sendAudioChunk(chunk)
            }
        },
        onMicLevel = { level ->
            _micLevel.value = level
            if (level >= GeminiLiveAudioEngine.SPEECH_RMS_THRESHOLD) {
                lastActivityMs = System.currentTimeMillis()
                if (awaitingUserAfterBootGreeting && !audioChannelGate.isMicGated() && _state.value is GeminiLiveState.Listening) {
                    cancelBootSilenceCountdown()
                }
            }
        },
        channelGate = audioChannelGate
    )

    fun isSessionActive(): Boolean = _state.value.isActive

    fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun startSession(
        bootMode: Boolean = false,
        bootPrompt: String? = null,
        bootSilenceTimeoutSec: Int = prefs.geminiLiveBootSilenceSec,
        bootSystemAddendum: String? = null
    ) {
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
        isBootModeSession = bootMode && !bootPrompt.isNullOrBlank()
        pendingBootPrompt = if (isBootModeSession) bootPrompt else null
        awaitingUserAfterBootGreeting = isBootModeSession
        bootSilenceSec = bootSilenceTimeoutSec.coerceIn(2, 30)
        _bootCountdownSec.value = null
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
        val systemInstruction = GeminiLivePromptBuilder.buildSystemInstruction(bootAddendum = bootSystemAddendum)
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
        cancelBootSilenceCountdown()
        reopenListeningJob?.cancel()
        lastActivityMs = System.currentTimeMillis()
        appendTranscript("user", trimmed)
        _state.value = GeminiLiveState.Thinking
        liveClient.sendTextTurn(trimmed)
    }

    fun interruptAndListen() {
        cancelBootSilenceCountdown()
        reopenListeningJob?.cancel()
        val tailMs = audioEngine.interruptPlayback()
        lastActivityMs = System.currentTimeMillis()
        if (setupCompleted) {
            if (tailMs > 0L) {
                scheduleReopenListening(tailMs)
            } else {
                _state.value = GeminiLiveState.Listening
            }
        }
    }

    fun stopSession(resetState: Boolean = true) {
        setupCompleted = false
        pendingAutoCloseAfterTurn = false
        isBootModeSession = false
        awaitingUserAfterBootGreeting = false
        pendingBootPrompt = null
        _bootCountdownSec.value = null
        bootCountdownJob?.cancel()
        bootCountdownJob = null
        bootGreetingTimeoutJob?.cancel()
        bootGreetingTimeoutJob = null
        reopenListeningJob?.cancel()
        reopenListeningJob = null
        autoCloseJob?.cancel()
        autoCloseJob = null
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
                    val bootPrompt = pendingBootPrompt
                    pendingBootPrompt = null
                    if (isBootModeSession && !bootPrompt.isNullOrBlank()) {
                        _state.value = GeminiLiveState.Thinking
                        liveClient.sendTextTurn(bootPrompt)
                        bootGreetingTimeoutJob?.cancel()
                        bootGreetingTimeoutJob = scope.launch {
                            delay(12_000L)
                            if (awaitingUserAfterBootGreeting && _state.value is GeminiLiveState.Thinking) {
                                stopSession(resetState = true)
                            }
                        }
                    } else {
                        _state.value = GeminiLiveState.Listening
                    }
                } else {
                    val msg = captureRes.exceptionOrNull()?.message ?: "Falha ao abrir microfone."
                    stopSession(resetState = false)
                    emitFallbackOrError(msg)
                }
            }

            is GeminiLiveProtocol.ServerEvent.AudioChunk -> {
                bootGreetingTimeoutJob?.cancel()
                reopenListeningJob?.cancel()
                if (_state.value !is GeminiLiveState.Speaking) {
                    _state.value = GeminiLiveState.Speaking
                }
                val bytes = runCatching { GeminiLiveProtocol.decodeBase64Audio(event.pcm24kBase64) }.getOrNull()
                if (bytes != null) {
                    val gateJustClosed = audioEngine.writePcmOutput(bytes)
                    if (gateJustClosed) {
                        liveClient.sendAudioStreamEnd()
                    }
                }
            }

            is GeminiLiveProtocol.ServerEvent.ModelText -> {
                appendTranscript("assistant", event.text)
            }

            is GeminiLiveProtocol.ServerEvent.InputTranscript -> {
                if (awaitingUserAfterBootGreeting) {
                    cancelBootSilenceCountdown()
                }
                appendTranscript("user", event.text)
            }

            is GeminiLiveProtocol.ServerEvent.OutputTranscript -> {
                appendTranscript("assistant", event.text)
            }

            GeminiLiveProtocol.ServerEvent.Interrupted -> {
                val tailMs = audioEngine.interruptPlayback()
                if (setupCompleted) {
                    scheduleReopenListening(tailMs)
                }
            }

            GeminiLiveProtocol.ServerEvent.TurnComplete -> {
                val remainingMs = audioEngine.onTurnComplete()
                if (pendingAutoCloseAfterTurn) {
                    scheduleAutoClose(delayMs = maxOf(450L, remainingMs))
                } else if (setupCompleted) {
                    scheduleReopenListening(delayMs = remainingMs)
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
            var shouldAutoCloseForMedia = false
            val responses = calls.map { call ->
                val result = mcpServer.callTool(
                    name = call.name,
                    arguments = call.args,
                    source = "gemini_live"
                )
                if (call.name == br.com.songplus.companion.extras.ExternalAppNavigator.TOOL_YOUTUBE_SEARCH_MUSIC && !result.isError) {
                    shouldAutoCloseForMedia = true
                }
                GeminiLiveProtocol.FunctionResponseItem(
                    id = call.id,
                    name = call.name,
                    output = result.toGeminiResponsePayload()
                )
            }
            if (shouldAutoCloseForMedia) {
                pendingAutoCloseAfterTurn = true
                // Safety fallback in case the model doesn't send TurnComplete promptly
                scheduleAutoClose(delayMs = 4_500L)
            }
            liveClient.sendToolResponses(responses)
            lastActivityMs = System.currentTimeMillis()
            if (setupCompleted && !audioEngine.isMicGated()) {
                _state.value = GeminiLiveState.Thinking
            }
        }
    }

    private fun scheduleReopenListening(delayMs: Long) {
        reopenListeningJob?.cancel()
        reopenListeningJob = scope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            if (!setupCompleted || !_state.value.isActive) return@launch
            val extraMs = audioEngine.remainingGateMs()
            if (extraMs > 0L && extraMs < Long.MAX_VALUE) {
                delay(extraMs)
            }
            if (setupCompleted && _state.value.isActive && !audioEngine.isMicGated()) {
                lastActivityMs = System.currentTimeMillis()
                _state.value = GeminiLiveState.Listening
                if (awaitingUserAfterBootGreeting) {
                    startBootSilenceCountdown(bootSilenceSec)
                }
            }
        }
    }

    private fun startBootSilenceCountdown(timeoutSec: Int) {
        bootCountdownJob?.cancel()
        val total = timeoutSec.coerceIn(2, 30)
        bootCountdownJob = scope.launch {
            for (remaining in total downTo 1) {
                if (!awaitingUserAfterBootGreeting || !_state.value.isActive) {
                    _bootCountdownSec.value = null
                    return@launch
                }
                _bootCountdownSec.value = remaining
                delay(1_000L)
            }
            if (awaitingUserAfterBootGreeting && _state.value.isActive) {
                _bootCountdownSec.value = null
                stopSession(resetState = true)
            }
        }
    }

    private fun cancelBootSilenceCountdown() {
        awaitingUserAfterBootGreeting = false
        bootGreetingTimeoutJob?.cancel()
        bootGreetingTimeoutJob = null
        bootCountdownJob?.cancel()
        bootCountdownJob = null
        _bootCountdownSec.value = null
    }

    private fun scheduleAutoClose(delayMs: Long) {
        autoCloseJob?.cancel()
        autoCloseJob = scope.launch {
            delay(delayMs)
            if (pendingAutoCloseAfterTurn && _state.value.isActive) {
                stopSession(resetState = true)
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
