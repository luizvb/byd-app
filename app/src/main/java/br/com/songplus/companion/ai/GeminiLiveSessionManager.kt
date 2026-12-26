package br.com.songplus.companion.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.mcp.McpAuditEntry
import br.com.songplus.companion.mcp.VehicleMcpServer
import br.com.songplus.companion.service.WazeRouteInfo
import br.com.songplus.companion.service.WazeRouteMonitor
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
    private val liveClient: GeminiLiveClient = GeminiLiveClient(),
    private val vehicleStateFlow: StateFlow<VehicleSnapshot>? = null,
    private val routeInfoProvider: () -> WazeRouteInfo? = { WazeRouteMonitor.getEffectiveRoute() },
    private val onRefreshTelemetry: (suspend () -> Unit)? = null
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

    private val _proactiveModeActive = MutableStateFlow(false)
    val proactiveModeActive: StateFlow<Boolean> = _proactiveModeActive.asStateFlow()

    private val _webSearchChips = MutableStateFlow<List<GeminiWebSearchChip>>(emptyList())
    val webSearchChips: StateFlow<List<GeminiWebSearchChip>> = _webSearchChips.asStateFlow()

    val mcpAuditLog: StateFlow<List<McpAuditEntry>>
        get() = mcpServer.auditLog

    val mcpToolCount: Int
        get() = mcpServer.listTools().size

    val isGoogleSearchEnabled: Boolean
        get() = currentConfig?.googleSearchEnabled ?: prefs.geminiLiveGoogleSearchEnabled

    val driverDisplayName: String
        get() = prefs.driverDisplayName

    private var watchdogJob: Job? = null
    private var toolExecutionJob: Job? = null
    private var autoCloseJob: Job? = null
    private var reopenListeningJob: Job? = null
    private var bootCountdownJob: Job? = null
    private var bootGreetingTimeoutJob: Job? = null
    private var proactiveMonitorJob: Job? = null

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

        val config = GeminiLiveConfig(
            apiKey = apiKey,
            model = prefs.geminiLiveModel,
            voiceName = prefs.geminiLiveVoice,
            idleTimeoutSec = prefs.geminiLiveIdleTimeoutSec,
            autoFallbackOffline = prefs.geminiLiveFallbackOffline,
            googleSearchEnabled = prefs.geminiLiveGoogleSearchEnabled
        )
        currentConfig = config
        _state.value = GeminiLiveState.Connecting

        audioEngine.startOutput()
        val systemInstruction = GeminiLivePromptBuilder.buildSystemInstruction(
            bootAddendum = bootSystemAddendum,
            googleSearchEnabled = config.googleSearchEnabled
        )
        val toolDeclarations = GeminiLiveProtocol.withSessionTools(mcpServer.listGeminiFunctionDeclarations())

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
        setupCompleted = false
        pendingAutoCloseAfterTurn = false
        isBootModeSession = false
        awaitingUserAfterBootGreeting = false
        pendingBootPrompt = null
        pendingStartProactive = false
        lastProactiveEmission = null
        _proactiveModeActive.value = false
        _webSearchChips.value = emptyList()
        _bootCountdownSec.value = null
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
                setupCompleted = true
                val captureRes = audioEngine.startCapture(scope)
                if (captureRes.isSuccess) {
                    val bootPrompt = pendingBootPrompt
                    pendingBootPrompt = null
                    val shouldStartProactive = pendingStartProactive
                    pendingStartProactive = false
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
                        if (shouldStartProactive) {
                            setProactiveMode(enabled = true, announceNow = false, intervalSec = proactiveIntervalSec)
                        }
                    } else if (shouldStartProactive) {
                        _state.value = GeminiLiveState.Listening
                        setProactiveMode(enabled = true, announceNow = true, intervalSec = proactiveIntervalSec)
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
                    if (pendingAutoCloseAfterTurn) {
                        val rem = audioEngine.remainingGateMs()
                        if (rem in 0L until Long.MAX_VALUE) {
                            scheduleAutoClose(delayMs = maxOf(2_500L, rem + 2_000L))
                        }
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
                appendTranscript("tool", "Sessão atingiu limite do servidor (${event.timeLeft}). Reabra para continuar.")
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
            var shouldAutoCloseForMedia = false
            var shouldAutoCloseForEnd = false
            val responses = calls.map { call ->
                if (call.name == GeminiLiveProtocol.END_CONVERSATION_TOOL_NAME) {
                    shouldAutoCloseForEnd = true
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
                } else if (call.name == GeminiLiveProtocol.PROACTIVE_TRIP_MODE_TOOL_NAME) {
                    handleProactiveToolCall(call)
                } else {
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
            }
            if (shouldAutoCloseForMedia || shouldAutoCloseForEnd) {
                pendingAutoCloseAfterTurn = true
                // Safety fallback in case the model doesn't send TurnComplete promptly
                val baseTimeoutMs = if (shouldAutoCloseForEnd) 6_000L else 4_500L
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
                // "enable" (default)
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
        if (idleTimeoutSec <= 0) return // 0 = no automatic timeout until user taps Close
        val timeoutMs = idleTimeoutSec * 1_000L
        watchdogJob = scope.launch {
            while (isActive && _state.value.isActive) {
                delay(2_000L)
                if (_proactiveModeActive.value) {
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
