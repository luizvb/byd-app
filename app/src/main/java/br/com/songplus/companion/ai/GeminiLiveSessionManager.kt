package br.com.songplus.companion.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.UserMemoryRepository
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.mcp.McpAuditEntry
import br.com.songplus.companion.mcp.McpToolDefinition
import br.com.songplus.companion.mcp.VehicleMcpServer
import br.com.songplus.companion.service.WazeRouteInfo
import br.com.songplus.companion.service.WazeRouteMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Orchestrates continuous hands-free Gemini Live sessions on BYD DiLink 3.0.
 *
 * Supports:
 * - Multi-turn hands-free conversation & parallel MCP tool execution (writes serialized via `Mutex`).
 * - Session resumption (`sessionResumptionUpdate`) & context window compression (`slidingWindow`).
 * - Exponential backoff + jitter reconnection on `GoAway`, abnormal close, or transient failure.
 * - `toolCallCancellation` handling and smart rolling-caption delta concatenation.
 */
class GeminiLiveSessionManager(
    context: Context,
    private val prefs: AppPrefs,
    private val mcpServer: VehicleMcpServer,
    private val liveClient: GeminiLiveClient = GeminiLiveClient(),
    private val vehicleStateFlow: StateFlow<VehicleSnapshot>? = null,
    private val routeInfoProvider: () -> WazeRouteInfo? = { WazeRouteMonitor.getEffectiveRoute() },
    private val onRefreshTelemetry: (suspend () -> Unit)? = null,
    private val onMicSessionChanged: ((Boolean) -> Unit)? = null,
    private val useVoiceCommunicationProvider: () -> Boolean = { false },
    private val memoryRepo: UserMemoryRepository = UserMemoryRepository(context.applicationContext, prefs)
) {
    companion object {
        private const val MAX_RECONNECT_ATTEMPTS = 3
        private const val BASE_BACKOFF_MS = 500L
        private const val MAX_TRANSCRIPT_ITEMS = 20
        private const val ROLLING_CAPTION_MERGE_WINDOW_MS = 3_000L
    }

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

    private val _proactiveModeActive = MutableStateFlow(false)
    val proactiveModeActive: StateFlow<Boolean> = _proactiveModeActive.asStateFlow()

    private val _webSearchChips = MutableStateFlow<List<GeminiWebSearchChip>>(emptyList())
    val webSearchChips: StateFlow<List<GeminiWebSearchChip>> = _webSearchChips.asStateFlow()

    val mcpAuditLog: StateFlow<List<McpAuditEntry>>
        get() = mcpServer.auditLog

    val mcpTools: List<McpToolDefinition>
        get() = mcpServer.listTools()

    val mcpToolCount: Int
        get() = mcpServer.listTools().size

    val hasHardwareAec: Boolean
        get() = audioEngine.hasHardwareAec

    val isGoogleSearchEnabled: Boolean
        get() = currentConfig?.googleSearchEnabled ?: prefs.geminiLiveGoogleSearchEnabled

    val driverDisplayName: String
        get() = memoryRepo.getDriverName(prefs.driverDisplayName)

    val userMemoryRepo: UserMemoryRepository
        get() = memoryRepo

    private var watchdogJob: Job? = null
    private var toolExecutionJob: Job? = null
    private var autoCloseJob: Job? = null
    private var reopenListeningJob: Job? = null
    private var bootCountdownJob: Job? = null
    private var bootGreetingTimeoutJob: Job? = null
    private var proactiveMonitorJob: Job? = null
    private var reconnectJob: Job? = null

    private val canWriteMutex = Mutex()
    private val cancelledToolCallIds: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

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
    private var pendingStartProactive: Boolean = false

    @Volatile
    private var proactiveIntervalSec: Int = ProactiveTripAdvisor.DEFAULT_INTERVAL_SEC

    @Volatile
    private var lastProactiveEmission: ProactiveUpdateSnapshot? = null

    @Volatile
    private var bootSilenceSec: Int = 3

    @Volatile
    private var currentConfig: GeminiLiveConfig? = null

    @Volatile
    private var currentSystemInstruction: String = ""

    @Volatile
    private var currentToolDeclarations: org.json.JSONArray = org.json.JSONArray()

    @Volatile
    private var sessionResumptionHandle: String? = null

    @Volatile
    private var sessionResumable: Boolean = false

    @Volatile
    private var reconnectAttempts: Int = 0

    @Volatile
    private var userRequestedStop: Boolean = false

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
        channelGate = audioChannelGate,
        useVoiceCommunication = false,
        onMicSessionChanged = { active -> onMicSessionChanged?.invoke(active) },
        onAudioFocusLost = {
            if (setupCompleted && _state.value is GeminiLiveState.Speaking) {
                scheduleReopenListening(250L)
            }
        }
    )

    fun isSessionActive(): Boolean = _state.value.isActive

    fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun startSession(
        bootMode: Boolean = false,
        bootPrompt: String? = null,
        bootSilenceTimeoutSec: Int = prefs.geminiLiveBootSilenceSec,
        bootSystemAddendum: String? = null,
        startProactive: Boolean = prefs.geminiLiveProactiveAutoStart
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
        userRequestedStop = false
        reconnectAttempts = 0
        sessionResumptionHandle = null
        sessionResumable = false
        cancelledToolCallIds.clear()
        _transcript.value = emptyList()
        _webSearchChips.value = emptyList()
        setupCompleted = false
        isBootModeSession = bootMode && !bootPrompt.isNullOrBlank()
        pendingBootPrompt = if (isBootModeSession) bootPrompt else null
        pendingStartProactive = startProactive
        proactiveIntervalSec = prefs.geminiLiveProactiveIntervalSec
        lastProactiveEmission = null
        awaitingUserAfterBootGreeting = isBootModeSession
        bootSilenceSec = bootSilenceTimeoutSec.coerceIn(2, 30)
        _bootCountdownSec.value = null
        lastActivityMs = System.currentTimeMillis()

        val useVoiceComm = runCatching { useVoiceCommunicationProvider() }.getOrDefault(false)
        val config = GeminiLiveConfig(
            apiKey = apiKey,
            model = prefs.geminiLiveModel,
            voiceName = prefs.geminiLiveVoice,
            idleTimeoutSec = prefs.geminiLiveIdleTimeoutSec,
            autoFallbackOffline = prefs.geminiLiveFallbackOffline,
            googleSearchEnabled = prefs.geminiLiveGoogleSearchEnabled,
            useVoiceCommunication = useVoiceComm
        )
        currentConfig = config
        val activeDriver = memoryRepo.getDriverName(prefs.driverDisplayName)
        val memText = memoryRepo.formatMemoriesForPrompt(activeDriver)
        val ctxText = memoryRepo.formatContextForPrompt(
            vehicle = vehicleStateFlow?.value,
            route = routeInfoProvider(),
            driverName = activeDriver
        )
        currentSystemInstruction = GeminiLivePromptBuilder.buildSystemInstruction(
            driverName = activeDriver,
            userMemoriesText = memText,
            vehicleContextText = ctxText,
            bootAddendum = bootSystemAddendum,
            googleSearchEnabled = config.googleSearchEnabled
        )
        currentToolDeclarations = GeminiLiveProtocol.withSessionTools(mcpServer.listGeminiFunctionDeclarations())

        _state.value = GeminiLiveState.Connecting
        audioEngine.setUseVoiceCommunication(useVoiceComm)
        audioEngine.startOutput()
        connectSocket(config, resumeHandle = null)
        startIdleWatchdog(config.idleTimeoutSec)
    }

    private fun connectSocket(config: GeminiLiveConfig, resumeHandle: String?) {
        liveClient.connect(
            config = config,
            systemInstruction = currentSystemInstruction,
            functionDeclarations = currentToolDeclarations,
            resumeHandle = resumeHandle,
            listener = object : GeminiLiveClient.Listener {
                override fun onEvent(event: GeminiLiveProtocol.ServerEvent) {
                    handleServerEvent(event)
                }

                override fun onClosed(code: Int, reason: String) {
                    if (userRequestedStop || !_state.value.isActive) return
                    if (code != 1000 && reconnectAttempts < MAX_RECONNECT_ATTEMPTS && currentConfig != null) {
                        scheduleReconnect(reason = "conexão encerrada ($code)")
                    } else {
                        stopSession(resetState = true)
                    }
                }

                override fun onFailure(error: Throwable, httpCode: Int?) {
                    if (userRequestedStop) return
                    val detail = buildString {
                        if (httpCode != null) append("HTTP $httpCode · ")
                        append(error.message ?: error::class.simpleName)
                    }
                    val nonRetryable = httpCode in setOf(400, 401, 403, 404)
                    if (!nonRetryable && reconnectAttempts < MAX_RECONNECT_ATTEMPTS && currentConfig != null) {
                        scheduleReconnect(reason = detail)
                        return
                    }
                    val hadSetup = setupCompleted
                    stopSession(resetState = false)
                    if (!hadSetup && config.autoFallbackOffline) {
                        _state.value = GeminiLiveState.FallbackOffline(detail)
                    } else {
                        _state.value = GeminiLiveState.Error(detail)
                    }
                }
            }
        )
    }

    private fun scheduleReconnect(reason: String, immediate: Boolean = false) {
        val cfg = currentConfig ?: return
        if (userRequestedStop || reconnectJob?.isActive == true) return
        val nextAttempt = reconnectAttempts + 1
        if (nextAttempt > MAX_RECONNECT_ATTEMPTS) {
            val hadSetup = setupCompleted
            stopSession(resetState = false)
            if (!hadSetup && cfg.autoFallbackOffline) {
                _state.value = GeminiLiveState.FallbackOffline(reason)
            } else {
                _state.value = GeminiLiveState.Error(reason)
            }
            return
        }
        reconnectAttempts = nextAttempt
        setupCompleted = false
        _state.value = GeminiLiveState.Reconnecting(nextAttempt, MAX_RECONNECT_ATTEMPTS, reason)
        appendTranscript("tool", "Reconectando ($nextAttempt/$MAX_RECONNECT_ATTEMPTS): $reason")

        val baseDelay = if (immediate) 150L else (BASE_BACKOFF_MS shl (nextAttempt - 1))
        val jitter = Random.nextLong(-(baseDelay / 5).coerceAtLeast(1L), (baseDelay / 5).coerceAtLeast(2L))
        val delayMs = (baseDelay + jitter).coerceAtLeast(120L)

        reconnectJob = scope.launch {
            delay(delayMs)
            if (userRequestedStop || !_state.value.isActive) return@launch
            val handle = if (sessionResumable) sessionResumptionHandle else null
            connectSocket(cfg, resumeHandle = handle)
        }
    }

    fun sendTextTurn(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        cancelBootSilenceCountdown()
        reopenListeningJob?.cancel()
        lastActivityMs = System.currentTimeMillis()
        appendTranscript("user", trimmed, allowSmartMerge = false)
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

    fun setProactiveMode(
        enabled: Boolean,
        announceNow: Boolean = true,
        intervalSec: Int = prefs.geminiLiveProactiveIntervalSec
    ) {
        proactiveIntervalSec = intervalSec.coerceIn(
            ProactiveTripAdvisor.MIN_INTERVAL_SEC,
            ProactiveTripAdvisor.MAX_INTERVAL_SEC
        )
        if (!enabled) {
            proactiveMonitorJob?.cancel()
            proactiveMonitorJob = null
            lastProactiveEmission = null
            pendingStartProactive = false
            _proactiveModeActive.value = false
            appendTranscript("tool", "Modo proativo desativado.")
            return
        }
        cancelBootSilenceCountdown()
        _proactiveModeActive.value = true
        lastActivityMs = System.currentTimeMillis()
        appendTranscript("tool", "Modo proativo ATIVO (Waze + autonomia)")
        startProactiveMonitor()
        if (announceNow && setupCompleted && _state.value.isActive) {
            triggerProactiveBriefingNow(reason = "initial")
        }
    }

    fun triggerProactiveBriefingNow(reason: String = "initial") {
        if (!setupCompleted || !_state.value.isActive) return
        scope.launch {
            runCatching { onRefreshTelemetry?.invoke() }
            val nowMs = System.currentTimeMillis()
            val route = routeInfoProvider()
            val snap = vehicleStateFlow?.value ?: VehicleSnapshot()
            val briefing = ProactiveTripAdvisor.buildBriefing(snap, route, nowMs)
            lastProactiveEmission = ProactiveUpdateSnapshot.fromBriefing(briefing, route, nowMs)
            if (setupCompleted && _state.value.isActive) {
                lastActivityMs = nowMs
                _state.value = GeminiLiveState.Thinking
                liveClient.sendTextTurn(ProactiveTripAdvisor.buildProactiveTurnPrompt(reason, briefing))
            }
        }
    }

    fun stopSession(resetState: Boolean = true) {
        userRequestedStop = true
        setupCompleted = false
        pendingAutoCloseAfterTurn = false
        isBootModeSession = false
        awaitingUserAfterBootGreeting = false
        pendingBootPrompt = null
        pendingStartProactive = false
        lastProactiveEmission = null
        sessionResumptionHandle = null
        sessionResumable = false
        cancelledToolCallIds.clear()
        _proactiveModeActive.value = false
        _webSearchChips.value = emptyList()
        _bootCountdownSec.value = null
        reconnectJob?.cancel()
        reconnectJob = null
        proactiveMonitorJob?.cancel()
        proactiveMonitorJob = null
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
                val isReconnect = reconnectAttempts > 0
                reconnectAttempts = 0
                setupCompleted = true
                val captureRes = audioEngine.startCapture(scope)
                if (captureRes.isSuccess) {
                    val bootPrompt = pendingBootPrompt
                    pendingBootPrompt = null
                    val shouldStartProactive = pendingStartProactive
                    pendingStartProactive = false
                    if (!isReconnect && isBootModeSession && !bootPrompt.isNullOrBlank()) {
                        _state.value = GeminiLiveState.Thinking
                        liveClient.sendTextTurn(bootPrompt)
                        bootGreetingTimeoutJob?.cancel()
                        bootGreetingTimeoutJob = scope.launch {
                            delay(12_000L)
                            if (awaitingUserAfterBootGreeting && _state.value is GeminiLiveState.Thinking) {
                                stopSession(resetState = true)
                            }
                        }
                        if (shouldStartProactive) {
                            setProactiveMode(enabled = true, announceNow = false, intervalSec = proactiveIntervalSec)
                        }
                    } else if (!isReconnect && shouldStartProactive) {
                        _state.value = GeminiLiveState.Listening
                        setProactiveMode(enabled = true, announceNow = true, intervalSec = proactiveIntervalSec)
                    } else {
                        _state.value = GeminiLiveState.Listening
                        if (isReconnect && _proactiveModeActive.value) {
                            startProactiveMonitor()
                        }
                    }
                } else {
                    val msg = captureRes.exceptionOrNull()?.message ?: "Falha ao abrir microfone."
                    stopSession(resetState = false)
                    emitFallbackOrError(msg)
                }
            }

            is GeminiLiveProtocol.ServerEvent.SessionResumptionUpdate -> {
                sessionResumable = event.resumable
                if (!event.newHandle.isNullOrBlank()) {
                    sessionResumptionHandle = event.newHandle
                }
            }

            is GeminiLiveProtocol.ServerEvent.ToolCallCancellation -> {
                cancelledToolCallIds.addAll(event.ids)
                if (toolExecutionJob?.isActive == true) {
                    appendTranscript("tool", "Ação cancelada pelo servidor.")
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
                    if (pendingAutoCloseAfterTurn) {
                        val rem = audioEngine.remainingGateMs()
                        if (rem in 0L until Long.MAX_VALUE) {
                            scheduleAutoClose(delayMs = maxOf(2_500L, rem + 2_000L))
                        }
                    }
                }
            }

            is GeminiLiveProtocol.ServerEvent.ModelText -> {
                appendTranscript("assistant", event.text, allowSmartMerge = true)
            }

            is GeminiLiveProtocol.ServerEvent.InputTranscript -> {
                if (awaitingUserAfterBootGreeting) {
                    cancelBootSilenceCountdown()
                }
                appendTranscript("user", event.text, allowSmartMerge = true)
            }

            is GeminiLiveProtocol.ServerEvent.OutputTranscript -> {
                appendTranscript("assistant", event.text, allowSmartMerge = true)
            }

            is GeminiLiveProtocol.ServerEvent.GroundingMetadata -> {
                val query = event.webSearchQueries.firstOrNull().orEmpty()
                    .ifBlank { event.sources.firstOrNull()?.title.orEmpty() }
                    .ifBlank { "Web" }
                val sourceCount = event.sources.size
                val nowMs = System.currentTimeMillis()
                val current = _webSearchChips.value
                val head = current.firstOrNull()
                val updated = if (head != null && head.query.equals(query, ignoreCase = true) && (nowMs - head.timestampMs) < 15_000L) {
                    listOf(head.copy(sourceCount = maxOf(head.sourceCount, sourceCount), timestampMs = nowMs)) + current.drop(1)
                } else {
                    (listOf(GeminiWebSearchChip(query = query, sourceCount = sourceCount, timestampMs = nowMs)) + current).take(4)
                }
                _webSearchChips.value = updated
                val suffix = if (sourceCount > 0) " ($sourceCount fonte${if (sourceCount == 1) "" else "s"})" else ""
                appendTranscript("tool", "Google Search: $query$suffix")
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
                if (sessionResumable && !sessionResumptionHandle.isNullOrBlank() && !userRequestedStop) {
                    scheduleReconnect(reason = "renovando sessão (${event.timeLeft})", immediate = true)
                } else {
                    appendTranscript("tool", "Sessão atingiu limite do servidor (${event.timeLeft}). Reabra para continuar.")
                }
            }

            is GeminiLiveProtocol.ServerEvent.Unknown -> Unit
        }
    }

    private fun executeToolCalls(calls: List<GeminiLiveProtocol.ParsedFunctionCall>) {
        if (calls.isEmpty()) return
        val sessionOnlyNames = setOf(
            GeminiLiveProtocol.END_CONVERSATION_TOOL_NAME,
            GeminiLiveProtocol.PROACTIVE_TRIP_MODE_TOOL_NAME
        )
        val mcpNames = calls.map { it.name }.filter { it !in sessionOnlyNames }
        val hasEndConversation = calls.any { it.name == GeminiLiveProtocol.END_CONVERSATION_TOOL_NAME }
        val hasProactiveToggle = calls.any { it.name == GeminiLiveProtocol.PROACTIVE_TRIP_MODE_TOOL_NAME }
        if (mcpNames.isNotEmpty()) {
            _state.value = GeminiLiveState.ToolExecuting(mcpNames)
            appendTranscript("tool", "MCP: ${mcpNames.joinToString(", ")}")
        } else if (hasProactiveToggle) {
            _state.value = GeminiLiveState.ToolExecuting(listOf("Modo proativo"))
        }
        if (hasEndConversation) {
            cancelBootSilenceCountdown()
            appendTranscript("tool", "Encerrando conversa…")
        }

        toolExecutionJob = scope.launch {
            val shouldAutoCloseForMedia = AtomicBoolean(false)
            val shouldAutoCloseForEnd = AtomicBoolean(false)

            // Read-only & external app tools run in parallel; CAN/hardware writes serialize via Mutex
            val responses = calls.map { call ->
                async {
                    if (call.id in cancelledToolCallIds) return@async null
                    when (call.name) {
                        GeminiLiveProtocol.END_CONVERSATION_TOOL_NAME -> {
                            shouldAutoCloseForEnd.set(true)
                            val reason = call.args.optString("reason", "user_request").ifBlank { "user_request" }
                            GeminiLiveProtocol.FunctionResponseItem(
                                id = call.id,
                                name = call.name,
                                output = org.json.JSONObject()
                                    .put("ok", true)
                                    .put("closing", true)
                                    .put("reason", reason)
                                    .put("message", "Sessão de voz será encerrada após sua despedida breve.")
                            )
                        }
                        GeminiLiveProtocol.PROACTIVE_TRIP_MODE_TOOL_NAME -> {
                            handleProactiveToolCall(call)
                        }
                        GeminiLiveProtocol.USER_MEMORY_TOOL_NAME,
                        "user_preference_save",
                        "save_user_memory",
                        "user_memory_save" -> {
                            handleUserMemoryToolCall(call)
                        }
                        else -> {
                            val toolDef = mcpServer.getTool(call.name)
                            val isReadOnly = toolDef?.annotations?.readOnlyHint == true
                            val isExternalOpenWorld = toolDef?.annotations?.openWorldHint == true
                            val result = if (isReadOnly || isExternalOpenWorld) {
                                mcpServer.callTool(call.name, call.args, source = "gemini_live")
                            } else {
                                canWriteMutex.withLock {
                                    if (call.id in cancelledToolCallIds) {
                                        return@withLock null
                                    }
                                    mcpServer.callTool(call.name, call.args, source = "gemini_live")
                                }
                            } ?: return@async null

                            if (!result.isError) {
                                when (call.name) {
                                    "waze_navigate" -> {
                                        val q = call.args.optString("query").trim()
                                        if (q.isNotBlank()) memoryRepo.recordAction("Waze", "Navegação para: $q")
                                    }
                                    br.com.songplus.companion.extras.ExternalAppNavigator.TOOL_YOUTUBE_SEARCH_MUSIC -> {
                                        val q = call.args.optString("query").trim()
                                        if (q.isNotBlank()) memoryRepo.recordAction("Música", "Busca: $q")
                                        shouldAutoCloseForMedia.set(true)
                                    }
                                    "climate_control" -> {
                                        memoryRepo.recordAction("Clima", "Comando A/C executado")
                                    }
                                }
                            }

                            GeminiLiveProtocol.FunctionResponseItem(
                                id = call.id,
                                name = call.name,
                                output = result.toGeminiResponsePayload()
                            )
                        }
                    }
                }
            }.awaitAll().filterNotNull().filter { it.id !in cancelledToolCallIds }

            calls.forEach { cancelledToolCallIds.remove(it.id) }
            if (responses.isEmpty()) return@launch

            if (shouldAutoCloseForMedia.get() || shouldAutoCloseForEnd.get()) {
                pendingAutoCloseAfterTurn = true
                val baseTimeoutMs = if (shouldAutoCloseForEnd.get()) 6_000L else 4_500L
                val safetyDelayMs = if (audioEngine.isMicGated()) {
                    val rem = audioEngine.remainingGateMs()
                    val safeRem = if (rem == Long.MAX_VALUE) 0L else rem
                    maxOf(baseTimeoutMs, safeRem + 2_000L)
                } else {
                    baseTimeoutMs
                }
                scheduleAutoClose(delayMs = safetyDelayMs)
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

    private fun handleUserMemoryToolCall(
        call: GeminiLiveProtocol.ParsedFunctionCall
    ): GeminiLiveProtocol.FunctionResponseItem {
        val args = call.args
        val action = args.optString("action", "save").trim().lowercase()
        val rawKey = args.optString("key", "").trim()
        val rawContent = args.optString("content", "").trim().ifBlank { args.optString("value", "").trim() }
        val rawName = args.optString("name", "").trim()
        val category = args.optString("category", "preference").trim().ifBlank { "preference" }

        val payload = org.json.JSONObject()
        when (action) {
            "save", "set" -> {
                if (rawKey.isBlank() && rawName.isNotBlank()) {
                    val updatedName = memoryRepo.updateDriverName(rawName)
                    payload.put("ok", true)
                    payload.put("action", "update_name")
                    payload.put("driverName", updatedName)
                    payload.put("message", "Nome do condutor atualizado para '$updatedName'.")
                } else if (rawKey.isBlank() && rawContent.isNotBlank()) {
                    val item = memoryRepo.saveMemory("preferencia_geral", rawContent, category)
                    payload.put("ok", true)
                    payload.put("action", "save")
                    payload.put("memory", item.toJson())
                    payload.put("message", "Preferência salva com sucesso: ${item.content}")
                } else {
                    val item = memoryRepo.saveMemory(rawKey.ifBlank { "preferencia" }, rawContent, category)
                    payload.put("ok", true)
                    payload.put("action", "save")
                    payload.put("memory", item.toJson())
                    payload.put("driverName", memoryRepo.getDriverName())
                    payload.put("message", "Memória salva com sucesso para '${item.key}': ${item.content}")
                }
            }
            "update_name" -> {
                val targetName = if (rawName.isNotBlank()) rawName else rawContent.ifBlank { rawKey }
                val updatedName = memoryRepo.updateDriverName(targetName)
                payload.put("ok", true)
                payload.put("action", "update_name")
                payload.put("driverName", updatedName)
                payload.put("message", "Nome do condutor atualizado para '$updatedName'.")
            }
            "list", "get" -> {
                val all = memoryRepo.loadAll()
                val arr = org.json.JSONArray()
                all.forEach { arr.put(it.toJson()) }
                payload.put("ok", true)
                payload.put("action", "list")
                payload.put("driverName", memoryRepo.getDriverName())
                payload.put("memories", arr)
                payload.put("count", all.size)
            }
            "delete", "remove" -> {
                val removed = memoryRepo.deleteMemory(rawKey)
                payload.put("ok", removed)
                payload.put("action", "delete")
                payload.put("message", if (removed) "Memória '$rawKey' removida com sucesso." else "Memória '$rawKey' não encontrada.")
            }
            "save_context" -> {
                val text = rawContent.ifBlank { rawKey }
                memoryRepo.saveRecentContext(text)
                payload.put("ok", true)
                payload.put("action", "save_context")
                payload.put("message", "Contexto recente da conversa anotado com sucesso.")
            }
            else -> {
                payload.put("ok", false)
                payload.put("error", "Ação desconhecida: $action")
            }
        }

        return GeminiLiveProtocol.FunctionResponseItem(
            id = call.id,
            name = call.name,
            output = payload
        )
    }

    private suspend fun handleProactiveToolCall(
        call: GeminiLiveProtocol.ParsedFunctionCall
    ): GeminiLiveProtocol.FunctionResponseItem {
        val action = call.args.optString("action", "enable").trim().lowercase()
        val intervalMinutes = if (call.args.has("intervalMinutes")) {
            call.args.optInt("intervalMinutes", 0).takeIf { it in 1..30 }
        } else {
            null
        }
        if (intervalMinutes != null) {
            proactiveIntervalSec = intervalMinutes * 60
            prefs.geminiLiveProactiveIntervalSec = proactiveIntervalSec
        }

        val payload = when (action) {
            "disable" -> {
                setProactiveMode(enabled = false, announceNow = false)
                org.json.JSONObject()
                    .put("ok", true)
                    .put("proactiveModeActive", false)
                    .put("summary", "Modo proativo desativado.")
            }
            "status" -> {
                val route = routeInfoProvider()
                val snap = vehicleStateFlow?.value ?: VehicleSnapshot()
                val briefing = ProactiveTripAdvisor.buildBriefing(snap, route)
                org.json.JSONObject()
                    .put("ok", true)
                    .put("proactiveModeActive", _proactiveModeActive.value)
                    .put("intervalMinutes", proactiveIntervalSec / 60)
                    .put("summary", briefing.spokenSummaryPt)
                    .put("briefing", briefing.toJson())
            }
            "briefing_now" -> {
                runCatching { onRefreshTelemetry?.invoke() }
                val nowMs = System.currentTimeMillis()
                val route = routeInfoProvider()
                val snap = vehicleStateFlow?.value ?: VehicleSnapshot()
                val briefing = ProactiveTripAdvisor.buildBriefing(snap, route, nowMs)
                lastProactiveEmission = ProactiveUpdateSnapshot.fromBriefing(briefing, route, nowMs)
                org.json.JSONObject()
                    .put("ok", true)
                    .put("proactiveModeActive", _proactiveModeActive.value)
                    .put("summary", briefing.spokenSummaryPt)
                    .put("briefing", briefing.toJson())
            }
            else -> {
                runCatching { onRefreshTelemetry?.invoke() }
                val nowMs = System.currentTimeMillis()
                val route = routeInfoProvider()
                val snap = vehicleStateFlow?.value ?: VehicleSnapshot()
                val briefing = ProactiveTripAdvisor.buildBriefing(snap, route, nowMs)
                lastProactiveEmission = ProactiveUpdateSnapshot.fromBriefing(briefing, route, nowMs)
                setProactiveMode(enabled = true, announceNow = false, intervalSec = proactiveIntervalSec)
                org.json.JSONObject()
                    .put("ok", true)
                    .put("proactiveModeActive", true)
                    .put("intervalMinutes", proactiveIntervalSec / 60)
                    .put("summary", briefing.spokenSummaryPt)
                    .put("briefing", briefing.toJson())
            }
        }
        return GeminiLiveProtocol.FunctionResponseItem(
            id = call.id,
            name = call.name,
            output = payload
        )
    }

    private fun startProactiveMonitor() {
        proactiveMonitorJob?.cancel()
        proactiveMonitorJob = scope.launch {
            while (isActive && _state.value.isActive && _proactiveModeActive.value) {
                delay(5_000L)
                if (!_state.value.isActive || !_proactiveModeActive.value) break
                if (_state.value !is GeminiLiveState.Listening || audioEngine.isMicGated()) continue

                val nowMs = System.currentTimeMillis()
                val route = routeInfoProvider()
                val snap = vehicleStateFlow?.value ?: VehicleSnapshot()
                val briefing = ProactiveTripAdvisor.buildBriefing(snap, route, nowMs)
                val reason = ProactiveTripAdvisor.shouldEmitProactiveUpdate(
                    previous = lastProactiveEmission,
                    current = briefing,
                    currentEtaEpochMs = route?.etaEpochMs,
                    intervalSec = proactiveIntervalSec,
                    nowMs = nowMs
                )
                if (reason != null) {
                    lastProactiveEmission = ProactiveUpdateSnapshot.fromBriefing(briefing, route, nowMs)
                    lastActivityMs = nowMs
                    appendTranscript("tool", "Proativo ($reason): ${briefing.destination ?: "rota"}")
                    _state.value = GeminiLiveState.Thinking
                    liveClient.sendTextTurn(ProactiveTripAdvisor.buildProactiveTurnPrompt(reason, briefing))
                }
            }
        }
    }

    private fun startIdleWatchdog(idleTimeoutSec: Int) {
        watchdogJob?.cancel()
        if (idleTimeoutSec <= 0) return
        val timeoutMs = idleTimeoutSec * 1_000L
        watchdogJob = scope.launch {
            while (isActive && _state.value.isActive) {
                delay(2_000L)
                if (_proactiveModeActive.value || _state.value is GeminiLiveState.Reconnecting) {
                    lastActivityMs = System.currentTimeMillis()
                    continue
                }
                val idleFor = System.currentTimeMillis() - lastActivityMs
                if (idleFor >= timeoutMs) {
                    stopSession(resetState = true)
                    break
                }
            }
        }
    }

    private fun appendTranscript(role: String, rawText: String, allowSmartMerge: Boolean = false) {
        if (rawText.isBlank()) return
        val nowMs = System.currentTimeMillis()
        val list = _transcript.value
        val last = list.lastOrNull()
        val updated = if (
            allowSmartMerge &&
            last != null &&
            last.role == role &&
            role != "tool" &&
            (nowMs - last.timestampMs) < ROLLING_CAPTION_MERGE_WINDOW_MS
        ) {
            val merged = mergeTranscriptDelta(last.text, rawText)
            list.dropLast(1) + last.copy(text = merged, timestampMs = nowMs)
        } else {
            (list + GeminiTranscriptItem(role = role, text = rawText.trim(), timestampMs = nowMs))
                .takeLast(MAX_TRANSCRIPT_ITEMS)
        }
        _transcript.value = updated
    }

    private fun mergeTranscriptDelta(existing: String, delta: String): String {
        if (existing.isEmpty()) return delta.trim()
        val prevEndsSpace = existing.last().isWhitespace()
        val nextStartsSpace = delta.first().isWhitespace()
        val cleanDelta = delta.trim()
        if (cleanDelta.isEmpty()) return existing
        val startsWithPunct = cleanDelta.first() in setOf('.', ',', '!', '?', ':', ';', ')', '”', ']')
        val prevEndsSentence = existing.last() in setOf('.', '!', '?', ':')
        val needsSpace = !startsWithPunct && (prevEndsSpace || nextStartsSpace || prevEndsSentence)
        return if (needsSpace) {
            "${existing.trimEnd()} $cleanDelta"
        } else {
            "${existing.trimEnd()}$cleanDelta"
        }
    }

    private fun emitFallbackOrError(reason: String) {
        _state.value = if (prefs.geminiLiveFallbackOffline) {
            GeminiLiveState.FallbackOffline(reason)
        } else {
            GeminiLiveState.Error(reason)
        }
    }
}
