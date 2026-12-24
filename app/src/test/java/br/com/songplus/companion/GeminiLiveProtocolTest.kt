package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.ai.GeminiLiveConfig
import br.com.songplus.companion.ai.GeminiLivePromptBuilder
import br.com.songplus.companion.ai.GeminiLiveProtocol
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.connected.WebDashboardServer
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.mcp.McpToolResult
import br.com.songplus.companion.mcp.VehicleMcpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GeminiLiveProtocolTest {

    @Test
    fun setupMessage_containsModelVoiceAudioAndTools() {
        val cfg = GeminiLiveConfig(
            apiKey = "test-key",
            model = "gemini-live-1",
            voiceName = "Aoede"
        )
        val decls = JSONArray().put(
            JSONObject()
                .put("name", "vehicle_get_status")
                .put("description", "Status do veículo")
                .put("parameters", JSONObject().put("type", "OBJECT"))
        )
        val setup = JSONObject(
            GeminiLiveProtocol.buildSetupMessage(
                config = cfg,
                systemInstruction = GeminiLivePromptBuilder.buildSystemInstruction(),
                functionDeclarations = decls
            )
        ).getJSONObject("setup")

        assertEquals("models/gemini-live-1", setup.getString("model"))
        val genCfg = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", genCfg.getJSONArray("responseModalities").getString(0))
        assertEquals(
            "Aoede",
            genCfg.getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName")
        )
        assertEquals(1, setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").length())
        val sysText = setup.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(sysText.contains("BYD Song Plus DM-i 2024"))
    }

    @Test
    fun parseServerMessages_handlesMultipleToolCallsAndInterruptedBargeIn() {
        val multiToolJson = """
            {
              "toolCall": {
                "functionCalls": [
                  {"id":"c1","name":"climate_control","args":{"driverTempC":20}},
                  {"id":"c2","name":"seats_control","args":{"driverVent":2}}
                ]
              }
            }
        """.trimIndent()
        val toolEvents = GeminiLiveProtocol.parseServerMessage(multiToolJson)
        assertEquals(1, toolEvents.size)
        val calls = (toolEvents.first() as GeminiLiveProtocol.ServerEvent.ToolCalls).calls
        assertEquals(2, calls.size)
        assertEquals("climate_control", calls[0].name)
        assertEquals(20, calls[0].args.getInt("driverTempC"))
        assertEquals("seats_control", calls[1].name)

        val responseJson = JSONObject(
            GeminiLiveProtocol.buildToolResponseMessage(
                listOf(
                    GeminiLiveProtocol.FunctionResponseItem("c1", "climate_control", JSONObject().put("ok", true)),
                    GeminiLiveProtocol.FunctionResponseItem("c2", "seats_control", JSONObject().put("ok", true))
                )
            )
        )
        assertEquals(2, responseJson.getJSONObject("toolResponse").getJSONArray("functionResponses").length())

        val interruptedJson = """
            {
              "serverContent": {
                "interrupted": true,
                "outputTranscription": {"text": "Ajustando o"}
              }
            }
        """.trimIndent()
        val intEvents = GeminiLiveProtocol.parseServerMessage(interruptedJson)
        assertTrue(intEvents.any { it is GeminiLiveProtocol.ServerEvent.Interrupted })
        assertTrue(intEvents.any { it is GeminiLiveProtocol.ServerEvent.OutputTranscript && it.text == "Ajustando o" })
    }

    @Test
    fun appPrefsExport_excludesApiKeyAndSecrets_andImportPreservesThem() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = AppPrefs(context)
        prefs.geminiApiKey = "AIza-super-secret"
        prefs.remoteApiToken = "tok-123"
        prefs.geminiLiveEnabled = true
        prefs.geminiLiveIdleTimeoutSec = 0

        val exported = prefs.exportRawMap()
        assertFalse(exported.has("gemini_api_key"))
        assertFalse(exported.has("remote_api_token"))
        assertTrue(exported.has("gemini_live_enabled"))
        assertEquals(0, exported.getJSONObject("gemini_live_idle_timeout_sec").getInt("v"))

        prefs.importRawMap(exported)
        assertEquals("AIza-super-secret", prefs.geminiApiKey)
        assertEquals("tok-123", prefs.remoteApiToken)
        assertTrue(prefs.geminiLiveEnabled)
    }

    @Test
    fun webDashboardServer_mcpEndpoint_enforcesAuthFlagAndReadsLargeUtf8Body() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = AppPrefs(context)
        val store = VehicleStateStore(VehicleSnapshot(socPercent = 72))
        val dashcam = DashcamSentryManager(context, prefs)
        val mcpServer = VehicleMcpServer(serverVersion = "3.1.1")
        mcpServer.registerTool(
            br.com.songplus.companion.mcp.McpToolDefinition(
                name = "echo_note",
                description = "Eco para testar body grande UTF-8",
                inputSchema = JSONObject().put("type", "object"),
                handler = { args ->
                    McpToolResult.ok("len=${args.optString("note").length}", JSONObject().put("note", args.optString("note")))
                }
            )
        )

        var mcpEnabled = false
        val server = WebDashboardServer(
            stateStore = store,
            dashcamManager = dashcam,
            apiTokenProvider = { "secret-tok" },
            mcpEnabledProvider = { mcpEnabled },
            mcpHandler = { body -> mcpServer.handleJsonRpc(body) },
            onAction = { "ok" }
        )
        val port = server.start(0).getOrThrow()
        try {
            // Disabled -> 403
            val (codeDisabled, _) = postMcp(port, "secret-tok", """{"jsonrpc":"2.0","id":1,"method":"ping"}""")
            assertEquals(403, codeDisabled)

            // Enabled, missing/bad token -> 401
            mcpEnabled = true
            val (codeUnauth, _) = postMcp(port, "wrong", """{"jsonrpc":"2.0","id":1,"method":"ping"}""")
            assertEquals(401, codeUnauth)

            // Enabled, large UTF-8 body (> 4 KB) with accented chars -> 200
            val bigText = "Ar-condicionado em 21°C · Atenção! ".repeat(160)
            val payload = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 7)
                .put("method", "tools/call")
                .put("params", JSONObject().put("name", "echo_note").put("arguments", JSONObject().put("note", bigText)))
                .toString()
            assertTrue(payload.toByteArray(Charsets.UTF_8).size > 4096)

            val (codeOk, bodyOk) = postMcp(port, "secret-tok", payload)
            assertEquals(200, codeOk)
            val structured = JSONObject(bodyOk).getJSONObject("result").getJSONObject("structuredContent")
            assertEquals(bigText, structured.getString("note"))

            // Notification -> 202
            val (codeNotif, _) = postMcp(port, "secret-tok", """{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            assertEquals(202, codeNotif)
        } finally {
            server.stop()
        }
    }

    private fun postMcp(port: Int, token: String, jsonBody: String): Pair<Int, String> {
        val conn = (URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Authorization", "Bearer $token")
            connectTimeout = 4000
            readTimeout = 4000
        }
        return try {
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }
}
