package br.com.songplus.companion.mcp

import org.json.JSONArray
import org.json.JSONObject

data class McpToolAnnotations(
    val readOnlyHint: Boolean = false,
    val destructiveHint: Boolean = false,
    val idempotentHint: Boolean = false,
    val openWorldHint: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("readOnlyHint", readOnlyHint)
        put("destructiveHint", destructiveHint)
        put("idempotentHint", idempotentHint)
        put("openWorldHint", openWorldHint)
    }
}

data class McpToolResult(
    val contentJson: JSONObject,
    val textSummary: String,
    val isError: Boolean = false
) {
    fun toMcpJson(): JSONObject = JSONObject().apply {
        put("isError", isError)
        put(
            "content",
            JSONArray().put(
                JSONObject().apply {
                    put("type", "text")
                    put("text", contentJson.toString())
                }
            )
        )
        put("structuredContent", contentJson)
    }

    fun toGeminiResponsePayload(): JSONObject = JSONObject().apply {
        put("ok", !isError)
        put("summary", textSummary)
        put("data", contentJson)
    }

    companion object {
        fun ok(summary: String, data: JSONObject = JSONObject()): McpToolResult {
            val payload = JSONObject(data.toString()).apply {
                if (!has("ok")) put("ok", true)
                if (!has("summary")) put("summary", summary)
            }
            return McpToolResult(contentJson = payload, textSummary = summary, isError = false)
        }

        fun error(reason: String, code: String = "ERROR", extra: JSONObject = JSONObject()): McpToolResult {
            val payload = JSONObject(extra.toString()).apply {
                put("ok", false)
                put("error", reason)
                put("code", code)
            }
            return McpToolResult(contentJson = payload, textSummary = reason, isError = true)
        }

        fun confirmationRequired(prompt: String, actionKey: String): McpToolResult {
            val payload = JSONObject().apply {
                put("ok", false)
                put("requiresConfirmation", true)
                put("action", actionKey)
                put("prompt", prompt)
            }
            return McpToolResult(contentJson = payload, textSummary = prompt, isError = false)
        }
    }
}

data class McpToolDefinition(
    val name: String,
    val description: String,
    val inputSchema: JSONObject,
    val annotations: McpToolAnnotations = McpToolAnnotations(),
    val displayLabelPt: String? = null,
    val requiresParkForArgs: ((JSONObject) -> String?)? = null,
    val confirmationPromptForArgs: ((JSONObject) -> String?)? = null,
    val handler: suspend (JSONObject) -> McpToolResult
) {
    fun toMcpJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("description", description)
        put("inputSchema", inputSchema)
        put("annotations", annotations.toJson())
    }
}

data class McpResourceDefinition(
    val uri: String,
    val name: String,
    val description: String,
    val mimeType: String = "application/json",
    val reader: suspend () -> String
) {
    fun toMcpJson(): JSONObject = JSONObject().apply {
        put("uri", uri)
        put("name", name)
        put("description", description)
        put("mimeType", mimeType)
    }
}

data class McpAuditEntry(
    val timestampMs: Long,
    val source: String,
    val toolName: String,
    val argumentsSummary: String,
    val success: Boolean,
    val resultSummary: String,
    val durationMs: Long
)

/**
 * Converts standard JSON Schema (lowercase types used by MCP) into Gemini Live's
 * OpenAPI-style `functionDeclarations` schema (uppercase types: OBJECT, STRING, etc.).
 */
object McpToGeminiSchemaConverter {

    fun toFunctionDeclaration(tool: McpToolDefinition): JSONObject = JSONObject().apply {
        put("name", tool.name)
        put("description", tool.description)
        put("parameters", convertSchemaNode(tool.inputSchema))
    }

    fun convertSchemaNode(node: JSONObject): JSONObject {
        val out = JSONObject()
        val keys = node.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            when (k) {
                "type" -> {
                    val raw = node.optString(k, "").trim()
                    if (raw.isNotEmpty()) out.put("type", raw.uppercase())
                }
                "properties" -> {
                    val props = node.optJSONObject(k) ?: continue
                    val converted = JSONObject()
                    val pKeys = props.keys()
                    while (pKeys.hasNext()) {
                        val pk = pKeys.next()
                        val child = props.optJSONObject(pk)
                        if (child != null) converted.put(pk, convertSchemaNode(child))
                    }
                    out.put("properties", converted)
                }
                "items" -> {
                    val items = node.optJSONObject(k)
                    if (items != null) out.put("items", convertSchemaNode(items))
                }
                "additionalProperties" -> {
                    // Gemini functionDeclarations schema does not accept additionalProperties
                }
                else -> out.put(k, node.get(k))
            }
        }
        return out
    }
}
