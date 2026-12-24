package br.com.songplus.companion.mcp

import br.com.songplus.companion.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight pure-Kotlin Model Context Protocol (MCP 2025-11-25) server over JSON-RPC 2.0.
 *
 * Dual mode:
 * - In-process: called directly by Gemini Live (`listGeminiFunctionDeclarations` / `callTool`)
 * - Remote: exposed as Streamable HTTP (`POST /mcp`) via `WebDashboardServer`
 *
 * Safety policies (Park-gear enforcement & two-step confirmation for sensitive actions)
 * are enforced server-side here rather than relying solely on the LLM prompt.
 */
class VehicleMcpServer(
    private val serverName: String = "songplus-companion-mcp",
    private val serverVersion: String = BuildConfig.VERSION_NAME,
    private val applyOnlyInParkProvider: () -> Boolean = { true },
    private val requireConfirmationProvider: () -> Boolean = { true },
    private val isVehicleInParkProvider: suspend () -> Boolean = { true },
    private val maxAuditEntries: Int = 30
) {
    companion object {
        const val PROTOCOL_VERSION = "2025-11-25"
        const val JSONRPC_PARSE_ERROR = -32700
        const val JSONRPC_INVALID_REQUEST = -32600
        const val JSONRPC_METHOD_NOT_FOUND = -32601
        const val JSONRPC_INVALID_PARAMS = -32602
        const val JSONRPC_INTERNAL_ERROR = -32603
    }

    private val tools = LinkedHashMap<String, McpToolDefinition>()
    private val resources = LinkedHashMap<String, McpResourceDefinition>()

    private val _auditLog = MutableStateFlow<List<McpAuditEntry>>(emptyList())
    val auditLog: StateFlow<List<McpAuditEntry>> = _auditLog.asStateFlow()

    fun registerTool(tool: McpToolDefinition) {
        tools[tool.name] = tool
    }

    fun registerTools(list: Iterable<McpToolDefinition>) {
        list.forEach { registerTool(it) }
    }

    fun registerResource(resource: McpResourceDefinition) {
        resources[resource.uri] = resource
    }

    fun registerResources(list: Iterable<McpResourceDefinition>) {
        list.forEach { registerResource(it) }
    }

    fun listTools(): List<McpToolDefinition> = tools.values.toList()

    fun listResources(): List<McpResourceDefinition> = resources.values.toList()

    fun listGeminiFunctionDeclarations(): JSONArray {
        val arr = JSONArray()
        tools.values.forEach { tool ->
            arr.put(McpToGeminiSchemaConverter.toFunctionDeclaration(tool))
        }
        return arr
    }

    /**
     * Executes a registered MCP tool with server-side Park & confirmation gates + audit logging.
     */
    suspend fun callTool(
        name: String,
        arguments: JSONObject,
        source: String = "in_process"
    ): McpToolResult {
        val startedAt = System.currentTimeMillis()
        val tool = tools[name]
        if (tool == null) {
            val err = McpToolResult.error("Tool desconhecida: '$name'.", code = "UNKNOWN_TOOL")
            recordAudit(source, name, arguments, err, startedAt)
            return err
        }

        // Gate 1: Vehicle must be in Park (P) for restricted physical actions
        val parkReason = tool.requiresParkForArgs?.invoke(arguments)
        if (parkReason != null && applyOnlyInParkProvider()) {
            val inPark = runCatching { isVehicleInParkProvider() }.getOrDefault(false)
            if (!inPark) {
                val blocked = McpToolResult.error(
                    reason = "Bloqueado por segurança: $parkReason exige o veículo em P (Park).",
                    code = "REQUIRES_PARK"
                )
                recordAudit(source, name, arguments, blocked, startedAt)
                return blocked
            }
        }

        // Gate 2: Two-step confirmation for sensitive physical actions
        val confirmPrompt = tool.confirmationPromptForArgs?.invoke(arguments)
        if (confirmPrompt != null && requireConfirmationProvider() && !arguments.optBoolean("confirmed", false)) {
            val gateResult = McpToolResult.confirmationRequired(
                prompt = confirmPrompt,
                actionKey = name
            )
            recordAudit(source, name, arguments, gateResult, startedAt)
            return gateResult
        }

        // Execute handler
        val result = try {
            tool.handler(arguments)
        } catch (t: Throwable) {
            McpToolResult.error(
                reason = "Falha ao executar '$name': ${t.message ?: t::class.simpleName}",
                code = "EXECUTION_ERROR"
            )
        }
        recordAudit(source, name, arguments, result, startedAt)
        return result
    }

    /**
     * Handles a raw JSON-RPC 2.0 request string for MCP Streamable HTTP (`POST /mcp`).
     * Returns `null` for notifications (requests without `id`), signaling HTTP 202 Accepted.
     */
    suspend fun handleJsonRpc(rawJson: String, source: String = "http_mcp"): String? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return jsonRpcError(JSONObject.NULL, JSONRPC_PARSE_ERROR, "Corpo JSON vazio.").toString()
        }

        val req = try {
            JSONObject(trimmed)
        } catch (_: Throwable) {
            return jsonRpcError(JSONObject.NULL, JSONRPC_PARSE_ERROR, "JSON inválido.").toString()
        }

        val hasId = req.has("id") && !req.isNull("id")
        val id: Any = if (hasId) req.get("id") else JSONObject.NULL
        val method = req.optString("method", "").trim()
        val params = req.optJSONObject("params") ?: JSONObject()

        if (req.optString("jsonrpc", "") != "2.0" || method.isEmpty()) {
            return jsonRpcError(id, JSONRPC_INVALID_REQUEST, "Requisição JSON-RPC 2.0 inválida.").toString()
        }

        // MCP notifications (no id) require no response payload
        if (!hasId && method.startsWith("notifications/")) {
            return null
        }

        val response = try {
            when (method) {
                "initialize" -> {
                    val result = JSONObject().apply {
                        put("protocolVersion", PROTOCOL_VERSION)
                        put(
                            "capabilities",
                            JSONObject().apply {
                                put("tools", JSONObject().put("listChanged", false))
                                put("resources", JSONObject().put("subscribe", false).put("listChanged", false))
                            }
                        )
                        put(
                            "serverInfo",
                            JSONObject().apply {
                                put("name", serverName)
                                put("version", serverVersion)
                            }
                        )
                    }
                    jsonRpcResult(id, result)
                }

                "ping" -> jsonRpcResult(id, JSONObject())

                "tools/list" -> {
                    val arr = JSONArray()
                    tools.values.forEach { arr.put(it.toMcpJson()) }
                    jsonRpcResult(id, JSONObject().put("tools", arr))
                }

                "tools/call" -> {
                    val toolName = params.optString("name", "").trim()
                    if (toolName.isEmpty()) {
                        jsonRpcError(id, JSONRPC_INVALID_PARAMS, "Parâmetro obrigatório 'name' ausente.")
                    } else if (!tools.containsKey(toolName)) {
                        jsonRpcError(id, JSONRPC_INVALID_PARAMS, "Tool desconhecida: '$toolName'.")
                    } else {
                        val args = params.optJSONObject("arguments") ?: JSONObject()
                        val toolResult = callTool(toolName, args, source = source)
                        jsonRpcResult(id, toolResult.toMcpJson())
                    }
                }

                "resources/list" -> {
                    val arr = JSONArray()
                    resources.values.forEach { arr.put(it.toMcpJson()) }
                    jsonRpcResult(id, JSONObject().put("resources", arr))
                }

                "resources/read" -> {
                    val uri = params.optString("uri", "").trim()
                    val resDef = resources[uri]
                    if (uri.isEmpty() || resDef == null) {
                        jsonRpcError(id, JSONRPC_INVALID_PARAMS, "Resource não encontrado: '$uri'.")
                    } else {
                        val text = resDef.reader()
                        val contents = JSONArray().put(
                            JSONObject().apply {
                                put("uri", resDef.uri)
                                put("mimeType", resDef.mimeType)
                                put("text", text)
                            }
                        )
                        jsonRpcResult(id, JSONObject().put("contents", contents))
                    }
                }

                else -> jsonRpcError(id, JSONRPC_METHOD_NOT_FOUND, "Método MCP não suportado: '$method'.")
            }
        } catch (t: Throwable) {
            jsonRpcError(id, JSONRPC_INTERNAL_ERROR, "Erro interno: ${t.message ?: t::class.simpleName}")
        }

        return response.toString()
    }

    private fun recordAudit(
        source: String,
        toolName: String,
        args: JSONObject,
        result: McpToolResult,
        startedAtMs: Long
    ) {
        val duration = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
        val entry = McpAuditEntry(
            timestampMs = startedAtMs,
            source = source,
            toolName = toolName,
            argumentsSummary = args.toString().take(120),
            success = !result.isError && !result.contentJson.optBoolean("requiresConfirmation", false),
            resultSummary = result.textSummary.take(160),
            durationMs = duration
        )
        val current = _auditLog.value
        _auditLog.value = (listOf(entry) + current).take(maxAuditEntries)
    }

    private fun jsonRpcResult(id: Any, result: JSONObject): JSONObject = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }

    private fun jsonRpcError(id: Any, code: Int, message: String): JSONObject = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", id)
        put(
            "error",
            JSONObject().apply {
                put("code", code)
                put("message", message)
            }
        )
    }
}
