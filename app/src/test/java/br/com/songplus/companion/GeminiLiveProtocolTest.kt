package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.ai.AudioChannelGate
import br.com.songplus.companion.ai.BootContext
import br.com.songplus.companion.ai.GeminiBootRoutineEvaluator
import br.com.songplus.companion.ai.GeminiLiveConfig
import br.com.songplus.companion.ai.GeminiLivePromptBuilder
import br.com.songplus.companion.ai.GeminiLiveProtocol
import br.com.songplus.companion.ai.ThermalAdvice
import java.util.Calendar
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
        val speechCfg = genCfg.getJSONObject("speechConfig")
        assertEquals(
            "Aoede",
            speechCfg
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName")
        )
        assertEquals("pt-BR", speechCfg.getString("languageCode"))
        val tools = setup.getJSONArray("tools")
        assertEquals(2, tools.length())
        assertEquals(1, tools.getJSONObject(0).getJSONArray("functionDeclarations").length())
        assertTrue(tools.getJSONObject(1).has("googleSearch"))
        val sysText = setup.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(sysText.contains("assistente pessoal"))
        assertTrue(sysText.contains("Luiz"))
        assertTrue(sysText.contains("Google Search"))
        assertTrue(sysText.contains("BYD Song Plus DM-i 2024"))
        assertTrue(sysText.contains("maxCool: true"))
        assertTrue(sysText.contains("motorista e passageiro"))
        assertTrue(sysText.contains(GeminiLiveProtocol.END_CONVERSATION_TOOL_NAME))
    }

    @Test
    fun setupMessage_respectsGoogleSearchToggle_andGuardsLegacy25LanguageCode() {
        val disabledSearchCfg = GeminiLiveConfig(
            apiKey = "test-key",
            model = "gemini-4-live",
            voiceName = "Kore",
            googleSearchEnabled = false
        )
        val decls = JSONArray().put(
            JSONObject()
                .put("name", "vehicle_get_status")
                .put("description", "Status")
                .put("parameters", JSONObject().put("type", "OBJECT"))
        )
        val setupDisabled = JSONObject(
            GeminiLiveProtocol.buildSetupMessage(
                config = disabledSearchCfg,
                systemInstruction = GeminiLivePromptBuilder.buildSystemInstruction(googleSearchEnabled = false),
                functionDeclarations = decls
            )
        ).getJSONObject("setup")
        assertEquals("models/gemini-4-live", setupDisabled.getString("model"))
        assertEquals("pt-BR", setupDisabled.getJSONObject("generationConfig").getJSONObject("speechConfig").getString("languageCode"))
        assertEquals(1, setupDisabled.getJSONArray("tools").length())
        assertFalse(setupDisabled.getJSONArray("tools").getJSONObject(0).has("googleSearch"))
        val sysDisabled = setupDisabled.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertFalse(sysDisabled.contains("acesso nativo ao Google Search"))

        // Search-only setup (no custom functionDeclarations) still emits googleSearch tool
        val searchOnlySetup = JSONObject(
            GeminiLiveProtocol.buildSetupMessage(
                config = GeminiLiveConfig(apiKey = "test-key", googleSearchEnabled = true),
                systemInstruction = "test",
                functionDeclarations = JSONArray()
            )
        ).getJSONObject("setup")
        assertEquals(1, searchOnlySetup.getJSONArray("tools").length())
        assertTrue(searchOnlySetup.getJSONArray("tools").getJSONObject(0).has("googleSearch"))

        // Legacy Gemini 2.5 models must omit speechConfig.languageCode
        val legacySetup = JSONObject(
            GeminiLiveProtocol.buildSetupMessage(
                config = GeminiLiveConfig(apiKey = "test-key", model = "gemini-2.5-flash-native-audio-preview"),
                systemInstruction = "test",
                functionDeclarations = JSONArray()
            )
        ).getJSONObject("setup")
        assertFalse(legacySetup.getJSONObject("generationConfig").getJSONObject("speechConfig").has("languageCode"))
    }

    @Test
    fun parseServerMessage_extractsGroundingMetadataAlongsideTranscriptAndTurnComplete() {
        val json = """
            {
              "serverContent": {
                "outputTranscription": {"text": "Em São Paulo agora faz 26 graus."},
                "groundingMetadata": {
                  "webSearchQueries": ["tempo agora São Paulo", "tempo agora São Paulo"],
                  "groundingChunks": [
                    {"web": {"uri": "https://www.climatempo.com.br/previsao", "title": "Climatempo"}},
                    {"web": {"uri": "https://www.inmet.gov.br/portal", "title": ""}}
                  ]
                },
                "turnComplete": true
              }
            }
        """.trimIndent()

        val events = GeminiLiveProtocol.parseServerMessage(json)
        assertTrue(events.any { it is GeminiLiveProtocol.ServerEvent.OutputTranscript && it.text.contains("26 graus") })
        assertTrue(events.any { it is GeminiLiveProtocol.ServerEvent.TurnComplete })
        val gm = events.filterIsInstance<GeminiLiveProtocol.ServerEvent.GroundingMetadata>().single()
        assertEquals(listOf("tempo agora São Paulo"), gm.webSearchQueries)
        assertEquals(2, gm.sources.size)
        assertEquals("Climatempo", gm.sources[0].title)
        assertEquals("inmet.gov.br", gm.sources[1].title)
    }

    @Test
    fun withSessionTools_appendsEndConversationWithoutMutatingOrDuplicating() {
        val base = JSONArray().put(
            JSONObject()
                .put("name", "vehicle_get_status")
                .put("description", "Status do veículo")
                .put("parameters", JSONObject().put("type", "OBJECT"))
        )

        val enriched = GeminiLiveProtocol.withSessionTools(base)
        assertEquals(1, base.length()) // input array not mutated
        assertEquals(4, enriched.length())

        val endDecl = enriched.getJSONObject(1)
        assertEquals(GeminiLiveProtocol.END_CONVERSATION_TOOL_NAME, endDecl.getString("name"))
        val params = endDecl.getJSONObject("parameters")
        assertEquals("OBJECT", params.getString("type"))
        assertEquals("STRING", params.getJSONObject("properties").getJSONObject("reason").getString("type"))

        val proactiveDecl = enriched.getJSONObject(2)
        assertEquals(GeminiLiveProtocol.PROACTIVE_TRIP_MODE_TOOL_NAME, proactiveDecl.getString("name"))
        assertEquals("OBJECT", proactiveDecl.getJSONObject("parameters").getString("type"))
        assertEquals(
            "STRING",
            proactiveDecl.getJSONObject("parameters").getJSONObject("properties").getJSONObject("action").getString("type")
        )

        val memoryDecl = enriched.getJSONObject(3)
        assertEquals(GeminiLiveProtocol.USER_MEMORY_TOOL_NAME, memoryDecl.getString("name"))
        assertEquals("OBJECT", memoryDecl.getJSONObject("parameters").getString("type"))
        assertEquals(
            "STRING",
            memoryDecl.getJSONObject("parameters").getJSONObject("properties").getJSONObject("action").getString("type")
        )

        // Calling again does not duplicate session tools
        val deduped = GeminiLiveProtocol.withSessionTools(enriched)
        assertEquals(4, deduped.length())

        // Server toolCall with parallel action + end_conversation parses cleanly
        val json = """
            {
              "toolCall": {
                "functionCalls": [
                  {"id":"c1","name":"climate_control","args":{"driverTempC":21}},
                  {"id":"c2","name":"end_conversation","args":{"reason":"user_request"}}
                ]
              }
            }
        """.trimIndent()
        val events = GeminiLiveProtocol.parseServerMessage(json)
        val calls = (events.first() as GeminiLiveProtocol.ServerEvent.ToolCalls).calls
        assertEquals(2, calls.size)
        assertEquals("end_conversation", calls[1].name)
        assertEquals("user_request", calls[1].args.getString("reason"))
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

        val streamEnd = JSONObject(GeminiLiveProtocol.buildAudioStreamEndMessage())
        assertTrue(streamEnd.getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
    }

    @Test
    fun audioChannelGate_separatesTxAndRxThroughPlaybackAndEchoTail() {
        var nowMs = 1_000L
        val gate = AudioChannelGate(
            echoTailMs = 650L,
            interruptTailMs = 250L,
            turnSafetyTimeoutMs = 4_000L,
            clockMs = { nowMs }
        )

        // Initially open
        assertFalse(gate.isMicGated())
        assertEquals(0L, gate.remainingGateMs())

        // First 100 ms PCM24k chunk (4800 bytes) closes gate
        assertTrue(gate.onOutputPcmQueued(4_800))
        assertTrue(gate.isMicGated())

        // Second chunk during active turn does not report a new close transition
        nowMs = 1_040L
        assertFalse(gate.onOutputPcmQueued(4_800))
        assertTrue(gate.isMicGated())

        // Stays gated during network jitter gap mid-turn
        nowMs = 2_500L
        assertTrue(gate.isMicGated())

        // New chunk at 2500 (100 ms -> ends at 2600, echo tail ends at 3250)
        assertFalse(gate.onOutputPcmQueued(4_800))
        nowMs = 2_550L
        val remainingAfterTurn = gate.onTurnComplete()
        assertEquals(700L, remainingAfterTurn)
        assertTrue(gate.isMicGated())

        // Still gated just before echo tail ends
        nowMs = 3_249L
        assertTrue(gate.isMicGated())

        // Opens exactly once speaker buffer + echo tail finishes
        nowMs = 3_250L
        assertFalse(gate.isMicGated())
        assertEquals(0L, gate.remainingGateMs())

        // Interrupt flushes queued duration down to short click-guard tail
        assertTrue(gate.onOutputPcmQueued(48_000)) // 1000 ms queued
        assertEquals(250L, gate.onPlaybackInterrupted())
        nowMs += 249L
        assertTrue(gate.isMicGated())
        nowMs += 1L
        assertFalse(gate.isMicGated())

        // Safety valve prevents mic from getting stuck if turnComplete never arrives
        assertTrue(gate.onOutputPcmQueued(4_800))
        nowMs += 4_000L
        assertFalse(gate.isMicGated())
    }

    @Test
    fun bootRoutineEvaluator_handlesOfficeMorningAfternoonReturnAndThermalAdvice() {
        // 1. Wednesday 06:30 away from office + hot cabin -> auto navigate Google Office Vila Olímpia & suggest A/C
        val morning = GeminiBootRoutineEvaluator.evaluate(
            BootContext(
                driverName = "Luiz e Gabi",
                dayOfWeek = Calendar.WEDNESDAY,
                hourOfDay = 6,
                minuteOfHour = 30,
                outsideTempC = 28,
                cabinTempC = 29,
                acOn = false,
                acTargetTempC = 22,
                latitude = -23.5505,
                longitude = -46.6333
            )
        )
        assertTrue(morning.shouldAutoNavigateWork)
        assertFalse(morning.shouldAutoNavigateHome)
        assertEquals("Google Office Vila Olímpia, São Paulo", morning.suggestedNavigationQuery)
        assertEquals(ThermalAdvice.HOT_SUGGEST_COOL, morning.thermalAdvice)
        assertTrue(morning.bootTurnPrompt.contains("Bem-vindo, Luiz!"))
        assertTrue(morning.bootTurnPrompt.contains("waze_navigate"))

        // 2. Monday 06:30 -> does NOT auto-navigate to office
        val monday = GeminiBootRoutineEvaluator.evaluate(
            BootContext(
                driverName = "Luiz",
                dayOfWeek = Calendar.MONDAY,
                hourOfDay = 6,
                minuteOfHour = 30,
                outsideTempC = 22,
                cabinTempC = 22,
                acOn = false,
                acTargetTempC = 22
            )
        )
        assertFalse(monday.shouldAutoNavigateWork)
        assertEquals(ThermalAdvice.COMFORTABLE, monday.thermalAdvice)

        // 3. Afternoon 18:15 at Google Faria Lima / Vila Olímpia with home configured + very hot cabin
        val afternoonHome = GeminiBootRoutineEvaluator.evaluate(
            BootContext(
                driverName = "Luiz",
                dayOfWeek = Calendar.THURSDAY,
                hourOfDay = 18,
                minuteOfHour = 15,
                outsideTempC = 33,
                cabinTempC = 36,
                acOn = false,
                acTargetTempC = 22,
                latitude = -23.5869,
                longitude = -46.6817,
                homeDestination = "Rua Exemplo, 123, São Paulo"
            )
        )
        assertTrue(afternoonHome.isAtOfficeArea)
        assertTrue(afternoonHome.shouldAutoNavigateHome)
        assertFalse(afternoonHome.askForHomeAddress)
        assertEquals("Rua Exemplo, 123, São Paulo", afternoonHome.suggestedNavigationQuery)
        assertEquals(ThermalAdvice.VERY_HOT_SUGGEST_MAX, afternoonHome.thermalAdvice)
        assertEquals(17, afternoonHome.suggestedAcTempC)
        assertTrue(afternoonHome.bootTurnPrompt.contains("bancos dianteiros"))
        assertTrue(afternoonHome.systemContextAddendum.contains("maxCool: true"))
        assertTrue(afternoonHome.systemContextAddendum.contains("motorista e passageiro"))

        // 4. Afternoon at Vila Olímpia WITHOUT home saved -> asks instead of inventing address
        val afternoonNoHome = GeminiBootRoutineEvaluator.evaluate(
            BootContext(
                driverName = "Luiz",
                dayOfWeek = Calendar.TUESDAY,
                hourOfDay = 17,
                minuteOfHour = 30,
                outsideTempC = 25,
                cabinTempC = 25,
                acOn = true,
                acTargetTempC = 22,
                latitude = -23.5955,
                longitude = -46.6875,
                homeDestination = ""
            )
        )
        assertTrue(afternoonNoHome.isAtOfficeArea)
        assertFalse(afternoonNoHome.shouldAutoNavigateHome)
        assertTrue(afternoonNoHome.askForHomeAddress)
    }

    @Test
    fun appPrefsExport_excludesApiKeyAndSecrets_andImportPreservesThem() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = AppPrefs(context)
        assertTrue(prefs.geminiLiveGoogleSearchEnabled)
        prefs.geminiApiKey = "AIza-super-secret"
        prefs.remoteApiToken = "tok-123"
        prefs.geminiLiveEnabled = true
        prefs.geminiLiveIdleTimeoutSec = 0
        prefs.geminiLiveGoogleSearchEnabled = false

        val exported = prefs.exportRawMap()
        assertFalse(exported.has("gemini_api_key"))
        assertFalse(exported.has("remote_api_token"))
        assertTrue(exported.has("gemini_live_enabled"))
        assertEquals(0, exported.getJSONObject("gemini_live_idle_timeout_sec").getInt("v"))
        assertFalse(exported.getJSONObject("gemini_live_google_search_enabled").getBoolean("v"))

        prefs.importRawMap(exported)
        assertEquals("AIza-super-secret", prefs.geminiApiKey)
        assertEquals("tok-123", prefs.remoteApiToken)
        assertTrue(prefs.geminiLiveEnabled)
        assertFalse(prefs.geminiLiveGoogleSearchEnabled)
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
