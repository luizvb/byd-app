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
import java.net.URLEncoder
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

    /**
     * Returns a copy of [baseDeclarations] with Gemini Live session-only tools appended
     * (without exposing voice-session controls on the remote HTTP MCP server).
     */
    fun withSessionTools(baseDeclarations: JSONArray): JSONArray {
        val result = JSONArray()
        var hasEndConversation = false
        var hasProactiveMode = false
        for (i in 0 until baseDeclarations.length()) {
            val item = baseDeclarations.optJSONObject(i) ?: continue
            val name = item.optString("name", "")
            if (name == END_CONVERSATION_TOOL_NAME) {
                hasEndConversation = true
            } else if (name == PROACTIVE_TRIP_MODE_TOOL_NAME) {
                hasProactiveMode = true
            }
            result.put(item)
        }
        if (!hasEndConversation) {
            result.put(buildEndConversationToolDeclaration())
        }
        if (!hasProactiveMode) {
            result.put(buildProactiveTripModeToolDeclaration())
        }
        return result
    }

    fun buildWebSocketUrl(apiKey: String): String =
        "$WS_BASE_URL?key=${URLEncoder.encode(apiKey.trim(), "UTF-8")}"

    fun buildSetupMessage(
        config: GeminiLiveConfig,
        systemInstruction: String,
        functionDeclarations: JSONArray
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
                "mediaChunks",
                JSONArray().put(
                    JSONObject().apply {
                        put("mimeType", "audio/pcm;rate=16000")
                        put("data", pcm16kBase64)
                    }
                )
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
        data class GoAway(val timeLeft: String) : ServerEvent()
        data class Unknown(val rawType: String) : ServerEvent()
    }

    fun parseServerMessage(rawJson: String): List<ServerEvent> {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        val events = mutableListOf<ServerEvent>()

        if (obj.has("setupComplete")) {
            events.add(ServerEvent.SetupComplete)
        }

        val toolCallObj = obj.optJSONObject("toolCall")
        if (toolCallObj != null) {
            val fnCalls = toolCallObj.optJSONArray("functionCalls")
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

        val serverContent = obj.optJSONObject("serverContent")
        if (serverContent != null) {
            if (serverContent.optBoolean("interrupted", false)) {
                events.add(ServerEvent.Interrupted)
            }
            serverContent.optJSONObject("inputTranscription")?.optString("text", "")
                ?.takeIf { it.isNotBlank() }
                ?.let { events.add(ServerEvent.InputTranscript(it)) }
            serverContent.optJSONObject("outputTranscription")?.optString("text", "")
                ?.takeIf { it.isNotBlank() }
                ?.let { events.add(ServerEvent.OutputTranscript(it)) }

            serverContent.optJSONObject("groundingMetadata")?.let { gm ->
                val queries = mutableListOf<String>()
                val rawQueries = gm.optJSONArray("webSearchQueries")
                if (rawQueries != null) {
                    for (i in 0 until rawQueries.length()) {
                        val q = rawQueries.optString(i, "").trim()
                        if (q.isNotEmpty() && q !in queries) queries.add(q)
                    }
                }
                val sources = mutableListOf<GroundingSource>()
                val chunks = gm.optJSONArray("groundingChunks")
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

            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                    if (inline != null) {
                        val mime = inline.optString("mimeType", "")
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
            if (serverContent.optBoolean("turnComplete", false)) {
                events.add(ServerEvent.TurnComplete)
            }
        }

        val goAway = obj.optJSONObject("goAway")
        if (goAway != null) {
            events.add(ServerEvent.GoAway(goAway.optString("timeLeft", "")))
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

    private var webSocket: WebSocket? = null

    fun connect(
        config: GeminiLiveConfig,
        systemInstruction: String,
        functionDeclarations: JSONArray,
        listener: Listener
    ) {
        disconnect()
        val request = Request.Builder()
            .url(GeminiLiveProtocol.buildWebSocketUrl(config.apiKey))
            .build()

        webSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setupJson = GeminiLiveProtocol.buildSetupMessage(
                    config = config,
                    systemInstruction = systemInstruction,
                    functionDeclarations = functionDeclarations
                )
                webSocket.send(setupJson)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                GeminiLiveProtocol.parseServerMessage(text).forEach { listener.onEvent(it) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val text = bytes.utf8()
                GeminiLiveProtocol.parseServerMessage(text).forEach { listener.onEvent(it) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosed(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                listener.onFailure(t, response?.code)
            }
        })
    }

    fun sendAudioChunk(pcm16kBase64: String): Boolean =
        webSocket?.send(GeminiLiveProtocol.buildRealtimeAudioMessage(pcm16kBase64)) ?: false

    fun sendAudioStreamEnd(): Boolean =
        webSocket?.send(GeminiLiveProtocol.buildAudioStreamEndMessage()) ?: false

    fun sendTextTurn(text: String): Boolean =
        webSocket?.send(GeminiLiveProtocol.buildTextTurnMessage(text)) ?: false

    fun sendToolResponses(responses: List<GeminiLiveProtocol.FunctionResponseItem>): Boolean =
        webSocket?.send(GeminiLiveProtocol.buildToolResponseMessage(responses)) ?: false

    fun disconnect() {
        runCatching { webSocket?.close(1000, "session_ended") }
        webSocket = null
    }
}
