package br.com.songplus.companion.ai

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Pure protocol helpers for Gemini Live `BidiGenerateContent` WebSocket messages.
 * Separated from socket I/O so serialization & parsing can be unit-tested cleanly.
 */
object GeminiLiveProtocol {

    const val WS_BASE_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    const val END_CONVERSATION_TOOL_NAME = "end_conversation"
    const val PROACTIVE_TRIP_MODE_TOOL_NAME = "proactive_trip_mode"
    const val USER_MEMORY_TOOL_NAME = "user_memory_manage"

    fun buildEndConversationToolDeclaration(): JSONObject = JSONObject().apply {
        put("name", END_CONVERSATION_TOOL_NAME)
        put(
            "description",
            "Encerra a sessão de voz Gemini Live após uma despedida bem curta. " +
                "Chame somente quando o motorista pedir ou indicar claramente que deseja encerrar a conversa " +
                "(ex.: 'encerrar', 'fechar', 'pode desligar', 'tchau', 'até mais', 'obrigado, era só isso', 'não preciso de mais nada')."
        )
        put(
            "parameters",
            JSONObject().apply {
                put("type", "OBJECT")
                put(
                    "properties",
                    JSONObject().put(
                        "reason",
                        JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Motivo breve do encerramento (ex.: 'user_request', 'goodbye', 'done').")
                        }
                    )
                )
            }
        )
    }

    fun buildProactiveTripModeToolDeclaration(): JSONObject = JSONObject().apply {
        put("name", PROACTIVE_TRIP_MODE_TOOL_NAME)
        put(
            "description",
            "Ativa, desativa ou consulta o modo proativo de viagem no Gemini Live. " +
                "Quando ativado, o assistente acompanha continuamente o destino, distância e ETA do Waze " +
                "junto com a autonomia elétrica e combustível ativa do Song Plus, anunciando previsão de chegada " +
                "e atualizações automáticas sempre que a rota mudar ou no intervalo configurado. " +
                "Chame quando o motorista pedir algo como 'ativa o modo proativo', 'entra no modo proativo', " +
                "'acompanha minha rota e autonomia', 'qual minha previsão de chegada e autonomia' ou 'desativa o modo proativo'."
        )
        put(
            "parameters",
            JSONObject().apply {
                put("type", "OBJECT")
                put(
                    "properties",
                    JSONObject().apply {
                        put(
                            "action",
                            JSONObject().apply {
                                put("type", "STRING")
                                put("description", "Ação desejada para o modo proativo.")
                                put("enum", JSONArray().put("enable").put("disable").put("status").put("briefing_now"))
                            }
                        )
                        put(
                            "intervalMinutes",
                            JSONObject().apply {
                                put("type", "INTEGER")
                                put("description", "Intervalo opcional (1 a 30 min) para atualizações proativas periódicas.")
                                put("minimum", 1)
                                put("maximum", 30)
                            }
                        )
                    }
                )
                put("required", JSONArray().put("action"))
            }
        )
    }

    fun buildUserMemoryToolDeclaration(): JSONObject = JSONObject().apply {
        put("name", USER_MEMORY_TOOL_NAME)
        put(
            "description",
            "Gerencia memórias persistentes, preferências do usuário e nome do condutor no Song Plus Companion. " +
                "Chame para salvar preferências (ex: 'lembre-se que gosto de 21 graus', 'minha música favorita é rock', 'trabalho na Vila Olímpia'), " +
                "atualizar o nome do usuário (ex: 'meu nome é Luiz'), consultar memórias ou remover uma preferência antiga."
        )
        put(
            "parameters",
            JSONObject().apply {
                put("type", "OBJECT")
                put(
                    "properties",
                    JSONObject().apply {
                        put(
                            "action",
                            JSONObject().apply {
                                put("type", "STRING")
                                put("description", "Ação a executar: 'save' (salvar preferência ou fato), 'update_name' (atualizar nome do condutor), 'list' (listar memórias), 'delete' (remover uma memória), 'save_context' (anotar contexto recente da conversa).")
                                put("enum", JSONArray().put("save").put("update_name").put("list").put("delete").put("save_context"))
                            }
                        )
                        put(
                            "key",
                            JSONObject().apply {
                                put("type", "STRING")
                                put("description", "Chave ou tópico da preferência/memória (ex: 'nome', 'ar_condicionado', 'gosto_musical', 'trabalho', 'casa', 'esposa', 'cafe', 'modo_conducao').")
                            }
                        )
                        put(
                            "content",
                            JSONObject().apply {
                                put("type", "STRING")
                                put("description", "Descrição detalhada da preferência, fato ou memória a lembrar (ex: 'Prefere ar-condicionado em 21°C com recirculação', 'Gosta de ouvir Queen e rock clássico').")
                            }
                        )
                        put(
                            "name",
                            JSONObject().apply {
                                put("type", "STRING")
                                put("description", "Novo nome do condutor quando action for 'update_name' ou ao salvar a identidade.")
                            }
                        )
                        put(
                            "category",
                            JSONObject().apply {
                                put("type", "STRING")
                                put("description", "Categoria opcional da memória.")
                                put("enum", JSONArray().put("preference").put("identity").put("vehicle").put("routine").put("personal").put("general"))
                            }
                        )
                    }
                )
                put("required", JSONArray().put("action"))
            }
        )
    }

    /**
     * Returns a copy of [baseDeclarations] with Gemini Live session-only tools appended
     * (without exposing voice-session controls on the remote HTTP MCP server).
     */
    fun withSessionTools(baseDeclarations: JSONArray): JSONArray {
        val result = JSONArray()
        var hasEndConversation = false
        var hasProactiveMode = false
        var hasUserMemory = false
        for (i in 0 until baseDeclarations.length()) {
            val item = baseDeclarations.optJSONObject(i) ?: continue
            val name = item.optString("name", "")
            if (name == END_CONVERSATION_TOOL_NAME) {
                hasEndConversation = true
            } else if (name == PROACTIVE_TRIP_MODE_TOOL_NAME) {
                hasProactiveMode = true
            } else if (name == USER_MEMORY_TOOL_NAME) {
                hasUserMemory = true
            }
            result.put(item)
        }
        if (!hasEndConversation) {
            result.put(buildEndConversationToolDeclaration())
        }
        if (!hasProactiveMode) {
            result.put(buildProactiveTripModeToolDeclaration())
        }
        if (!hasUserMemory) {
            result.put(buildUserMemoryToolDeclaration())
        }
        return result
    }

    fun buildWebSocketUrl(apiKey: String = ""): String = WS_BASE_URL

    fun buildSetupMessage(
        config: GeminiLiveConfig,
        systemInstruction: String,
        functionDeclarations: JSONArray,
        resumeHandle: String? = null
    ): String {
        val root = JSONObject().apply {
            put(
                "setup",
                JSONObject().apply {
                    put("model", config.normalizedModel)
                    put(
                        "generationConfig",
                        JSONObject().apply {
                            put("responseModalities", JSONArray().put("AUDIO"))
                            put(
                                "speechConfig",
                                JSONObject().apply {
                                    put(
                                        "voiceConfig",
                                        JSONObject().apply {
                                            put(
                                                "prebuiltVoiceConfig",
                                                JSONObject().put("voiceName", config.normalizedVoice)
                                            )
                                        }
                                    )
                                    if (config.supportsLanguageCode) {
                                        put("languageCode", config.normalizedLanguageCode)
                                    }
                                }
                            )
                        }
                    )
                    put(
                        "systemInstruction",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", systemInstruction))
                        )
                    )
                    put("inputAudioTranscription", JSONObject())
                    put("outputAudioTranscription", JSONObject())
                    if (config.sessionResumptionEnabled) {
                        val resumption = JSONObject()
                        if (!resumeHandle.isNullOrBlank()) {
                            resumption.put("handle", resumeHandle.trim())
                        }
                        put("sessionResumption", resumption)
                    }
                    if (config.contextCompressionEnabled) {
                        put(
                            "contextWindowCompression",
                            JSONObject().apply {
                                put("triggerTokens", config.compressionTriggerTokens.coerceAtLeast(4_000))
                                put(
                                    "slidingWindow",
                                    JSONObject().put(
                                        "targetTokens",
                                        config.compressionTargetTokens.coerceIn(2_000, config.compressionTriggerTokens.coerceAtLeast(4_000))
                                    )
                                )
                            }
                        )
                    }
                    val toolsArray = JSONArray()
                    if (functionDeclarations.length() > 0) {
                        toolsArray.put(JSONObject().put("functionDeclarations", functionDeclarations))
                    }
                    if (config.googleSearchEnabled) {
                        toolsArray.put(JSONObject().put("googleSearch", JSONObject()))
                    }
                    if (toolsArray.length() > 0) {
                        put("tools", toolsArray)
                    }
                }
            )
        }
        return root.toString()
    }

    fun buildRealtimeAudioMessage(pcm16kBase64: String): String = JSONObject().apply {
        put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject().apply {
                    put("mimeType", "audio/pcm;rate=16000")
                    put("data", pcm16kBase64)
                }
            )
        )
    }.toString()

    fun buildAudioStreamEndMessage(): String = JSONObject().apply {
        put(
            "realtimeInput",
            JSONObject().put("audioStreamEnd", true)
        )
    }.toString()

    fun buildTextTurnMessage(text: String): String = JSONObject().apply {
        put(
            "clientContent",
            JSONObject().apply {
                put(
                    "turns",
                    JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", text)))
                        }
                    )
                )
                put("turnComplete", true)
            }
        )
    }.toString()

    data class ParsedFunctionCall(
        val id: String,
        val name: String,
        val args: JSONObject
    )

    data class FunctionResponseItem(
        val id: String,
        val name: String,
        val output: JSONObject
    )

    fun buildToolResponseMessage(responses: List<FunctionResponseItem>): String {
        val arr = JSONArray()
        responses.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("name", item.name)
                    put("response", JSONObject().put("output", item.output))
                }
            )
        }
        return JSONObject().put(
            "toolResponse",
            JSONObject().put("functionResponses", arr)
        ).toString()
    }

    data class GroundingSource(
        val title: String,
        val uri: String
    )

    sealed class ServerEvent {
        data object SetupComplete : ServerEvent()
        data class AudioChunk(val pcm24kBase64: String) : ServerEvent()
        data class ModelText(val text: String) : ServerEvent()
        data class InputTranscript(val text: String) : ServerEvent()
        data class OutputTranscript(val text: String) : ServerEvent()
        data class GroundingMetadata(
            val webSearchQueries: List<String>,
            val sources: List<GroundingSource>
        ) : ServerEvent()
        data object Interrupted : ServerEvent()
        data object TurnComplete : ServerEvent()
        data class ToolCalls(val calls: List<ParsedFunctionCall>) : ServerEvent()
        data class ToolCallCancellation(val ids: List<String>) : ServerEvent()
        data class SessionResumptionUpdate(val newHandle: String?, val resumable: Boolean) : ServerEvent()
        data class GoAway(val timeLeft: String) : ServerEvent()
        data class Unknown(val rawType: String) : ServerEvent()
    }

    fun parseServerMessage(rawJson: String): List<ServerEvent> {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        val events = mutableListOf<ServerEvent>()

        if (obj.has("setupComplete") || obj.has("setup_complete")) {
            events.add(ServerEvent.SetupComplete)
        }

        val resumptionObj = obj.optJSONObject("sessionResumptionUpdate")
            ?: obj.optJSONObject("session_resumption_update")
        if (resumptionObj != null) {
            val handle = resumptionObj.optString("newHandle", "")
                .ifBlank { resumptionObj.optString("new_handle", "") }
                .trim()
                .ifEmpty { null }
            val resumable = if (resumptionObj.has("resumable")) {
                resumptionObj.optBoolean("resumable", false)
            } else {
                handle != null
            }
            events.add(ServerEvent.SessionResumptionUpdate(newHandle = handle, resumable = resumable))
        }

        val cancelObj = obj.optJSONObject("toolCallCancellation")
            ?: obj.optJSONObject("tool_call_cancellation")
        if (cancelObj != null) {
            val rawIds = cancelObj.optJSONArray("ids")
            val ids = mutableListOf<String>()
            if (rawIds != null) {
                for (i in 0 until rawIds.length()) {
                    val id = rawIds.optString(i, "").trim()
                    if (id.isNotEmpty()) ids.add(id)
                }
            }
            if (ids.isNotEmpty()) {
                events.add(ServerEvent.ToolCallCancellation(ids))
            }
        }

        val toolCallObj = obj.optJSONObject("toolCall") ?: obj.optJSONObject("tool_call")
        if (toolCallObj != null) {
            val fnCalls = toolCallObj.optJSONArray("functionCalls")
                ?: toolCallObj.optJSONArray("function_calls")
            val parsed = mutableListOf<ParsedFunctionCall>()
            if (fnCalls != null) {
                for (i in 0 until fnCalls.length()) {
                    val fc = fnCalls.optJSONObject(i) ?: continue
                    val id = fc.optString("id", "").ifBlank { "call_$i" }
                    val name = fc.optString("name", "").trim()
                    if (name.isEmpty()) continue
                    val args = fc.optJSONObject("args") ?: JSONObject()
                    parsed.add(ParsedFunctionCall(id = id, name = name, args = args))
                }
            }
            if (parsed.isNotEmpty()) events.add(ServerEvent.ToolCalls(parsed))
        }

        val serverContent = obj.optJSONObject("serverContent") ?: obj.optJSONObject("server_content")
        if (serverContent != null) {
            if (serverContent.optBoolean("interrupted", false)) {
                events.add(ServerEvent.Interrupted)
            }
            val inTrans = serverContent.optJSONObject("inputTranscription")
                ?: serverContent.optJSONObject("input_transcription")
            inTrans?.optString("text", "")
                ?.takeIf { it.isNotEmpty() && it.any { ch -> !ch.isWhitespace() } }
                ?.let { events.add(ServerEvent.InputTranscript(it)) }
            val outTrans = serverContent.optJSONObject("outputTranscription")
                ?: serverContent.optJSONObject("output_transcription")
            outTrans?.optString("text", "")
                ?.takeIf { it.isNotEmpty() && it.any { ch -> !ch.isWhitespace() } }
                ?.let { events.add(ServerEvent.OutputTranscript(it)) }

            val gmObj = serverContent.optJSONObject("groundingMetadata")
                ?: serverContent.optJSONObject("grounding_metadata")
            gmObj?.let { gm ->
                val queries = mutableListOf<String>()
                val rawQueries = gm.optJSONArray("webSearchQueries")
                    ?: gm.optJSONArray("web_search_queries")
                if (rawQueries != null) {
                    for (i in 0 until rawQueries.length()) {
                        val q = rawQueries.optString(i, "").trim()
                        if (q.isNotEmpty() && q !in queries) queries.add(q)
                    }
                }
                val sources = mutableListOf<GroundingSource>()
                val chunks = gm.optJSONArray("groundingChunks")
                    ?: gm.optJSONArray("grounding_chunks")
                if (chunks != null) {
                    for (i in 0 until chunks.length()) {
                        val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: continue
                        val uri = web.optString("uri", "").trim()
                        val title = web.optString("title", "").trim().ifEmpty {
                            runCatching { java.net.URI(uri).host?.removePrefix("www.") }.getOrNull().orEmpty()
                        }
                        if (title.isNotEmpty() || uri.isNotEmpty()) {
                            sources.add(GroundingSource(title = title, uri = uri))
                        }
                    }
                }
                if (queries.isNotEmpty() || sources.isNotEmpty()) {
                    events.add(ServerEvent.GroundingMetadata(webSearchQueries = queries, sources = sources))
                }
            }

            val modelTurn = serverContent.optJSONObject("modelTurn")
                ?: serverContent.optJSONObject("model_turn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                    if (inline != null) {
                        val mime = inline.optString("mimeType", "").ifBlank { inline.optString("mime_type", "") }
                        val data = inline.optString("data", "")
                        if (mime.startsWith("audio/") && data.isNotEmpty()) {
                            events.add(ServerEvent.AudioChunk(data))
                        }
                    } else {
                        part.optString("text", "")
                            .takeIf { it.isNotBlank() }
                            ?.let { events.add(ServerEvent.ModelText(it)) }
                    }
                }
            }
            if (serverContent.optBoolean("turnComplete", false) || serverContent.optBoolean("turn_complete", false)) {
                events.add(ServerEvent.TurnComplete)
            }
        }

        val goAway = obj.optJSONObject("goAway") ?: obj.optJSONObject("go_away")
        if (goAway != null) {
            val timeLeft = goAway.optString("timeLeft", "").ifBlank { goAway.optString("time_left", "") }
            events.add(ServerEvent.GoAway(timeLeft))
        }

        if (events.isEmpty()) {
            val firstKey = obj.keys().let { if (it.hasNext()) it.next() else "empty" }
            events.add(ServerEvent.Unknown(firstKey))
        }
        return events
    }

    fun decodeBase64Audio(base64: String): ByteArray =
        Base64.decode(base64, Base64.DEFAULT)
}

/**
 * Thin OkHttp WebSocket wrapper for Gemini Live `BidiGenerateContent`.
 * Authenticates via the `x-goog-api-key` handshake header so keys never appear in URLs.
 */
class GeminiLiveClient(
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // streaming socket
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
) {
    interface Listener {
        fun onEvent(event: GeminiLiveProtocol.ServerEvent)
        fun onClosed(code: Int, reason: String)
        fun onFailure(error: Throwable, httpCode: Int?)
    }

    @Volatile
    private var webSocket: WebSocket? = null

    fun connect(
        config: GeminiLiveConfig,
        systemInstruction: String,
        functionDeclarations: JSONArray,
        listener: Listener,
        resumeHandle: String? = null
    ) {
        disconnect()
        val request = Request.Builder()
            .url(GeminiLiveProtocol.WS_BASE_URL)
            .addHeader("x-goog-api-key", config.apiKey.trim())
            .build()

        val ws = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (webSocket !== ws) return
                val setupJson = GeminiLiveProtocol.buildSetupMessage(
                    config = config,
                    systemInstruction = systemInstruction,
                    functionDeclarations = functionDeclarations,
                    resumeHandle = resumeHandle
                )
                ws.send(setupJson)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (webSocket !== ws) return
                GeminiLiveProtocol.parseServerMessage(text).forEach { listener.onEvent(it) }
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (webSocket !== ws) return
                val text = bytes.utf8()
                GeminiLiveProtocol.parseServerMessage(text).forEach { listener.onEvent(it) }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(code, reason)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                webSocket = null
                listener.onClosed(code, reason)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                webSocket = null
                listener.onFailure(t, response?.code)
            }
        })
        webSocket = ws
    }

    fun sendAudioChunk(pcm16kBase64: String): Boolean =
        webSocket?.send(GeminiLiveProtocol.buildRealtimeAudioMessage(pcm16kBase64)) ?: false

    fun sendAudioStreamEnd(): Boolean =
        webSocket?.send(GeminiLiveProtocol.buildAudioStreamEndMessage()) ?: false

    fun sendTextTurn(text: String): Boolean =
        webSocket?.send(GeminiLiveProtocol.buildTextTurnMessage(text)) ?: false

    fun sendToolResponses(responses: List<GeminiLiveProtocol.FunctionResponseItem>): Boolean =
        webSocket?.send(GeminiLiveProtocol.buildToolResponseMessage(responses)) ?: false

    fun disconnect(code: Int = 1000, reason: String = "session_ended") {
        val current = webSocket
        webSocket = null
        runCatching { current?.close(code, reason) }
    }
}
