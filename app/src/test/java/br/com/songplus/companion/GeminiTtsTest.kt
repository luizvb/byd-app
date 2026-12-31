package br.com.songplus.companion

import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.automation.AcCycleMode
import br.com.songplus.companion.automation.AutomationReport
import br.com.songplus.companion.automation.BydAutoserviceBridge
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.SeatPosition
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.tts.GeminiTtsClient
import br.com.songplus.companion.tts.TtsHttpResponse
import br.com.songplus.companion.tts.VehicleActionSpeechMapper
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GeminiTtsTest {

    private lateinit var tempCacheDir: File
    private lateinit var prefs: AppPrefs

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        prefs = AppPrefs(ctx)
        tempCacheDir = File(ctx.cacheDir, "gemini_tts_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempCacheDir.deleteRecursively()
    }

    @Test
    fun windowsOpenAll_mapsToAbrindoVidros() {
        assertEquals(
            "Abrindo vidros",
            VehicleActionSpeechMapper.phraseForAction(VehicleAction.WINDOWS_OPEN_ALL)
        )
        assertEquals(
            "Fechando vidros",
            VehicleActionSpeechMapper.phraseForAction(VehicleAction.WINDOWS_CLOSE_ALL)
        )
    }

    @Test
    fun everyVehicleAction_hasNonBlankPortuguesePhrase() {
        for (action in VehicleAction.entries) {
            val phrase = VehicleActionSpeechMapper.phraseForAction(action)
            assertTrue("Missing phrase for $action", phrase.isNotBlank())
        }
    }

    @Test
    fun contextAwareActionPhrases_reflectSnapshotState() {
        val openTrunk = VehicleSnapshot(trunkOpen = true)
        val closedTrunk = VehicleSnapshot(trunkOpen = false)
        assertEquals(
            "Abrindo porta-malas",
            VehicleActionSpeechMapper.phraseForAction(VehicleAction.TRUNK_TOGGLE, openTrunk)
        )
        assertEquals(
            "Fechando porta-malas",
            VehicleActionSpeechMapper.phraseForAction(VehicleAction.TRUNK_TOGGLE, closedTrunk)
        )

        val flOpen = VehicleSnapshot(windowLevels = mapOf("FL" to 100, "FR" to 0, "RL" to 0, "RR" to 0))
        val flClosed = VehicleSnapshot(windowLevels = mapOf("FL" to 0, "FR" to 0, "RL" to 0, "RR" to 0))
        assertEquals(
            "Abrindo vidro dianteiro esquerdo",
            VehicleActionSpeechMapper.phraseForAction(VehicleAction.WINDOW_FL_TOGGLE, flOpen)
        )
        assertEquals(
            "Fechando vidro dianteiro esquerdo",
            VehicleActionSpeechMapper.phraseForAction(VehicleAction.WINDOW_FL_TOGGLE, flClosed)
        )

        val ventLvl2 = VehicleSnapshot(seatVentLevel = 2)
        assertEquals(
            "Ventilação banco do motorista no nível 2",
            VehicleActionSpeechMapper.phraseForAction(VehicleAction.SEAT_VENT_DRIVER, ventLvl2)
        )
        assertEquals(
            "Ativando recirculação interna",
            VehicleActionSpeechMapper.phraseForAction(
                VehicleAction.AC_RECIRC_TOGGLE,
                VehicleSnapshot(acCycleMode = AcCycleMode.INTERNAL)
            )
        )
    }

    @Test
    fun climateCommands_mapToClearPortuguesePhrases() {
        assertEquals("Temperatura ajustada para 22 graus", VehicleActionSpeechMapper.phraseForClimate(ClimateCommand.SetDriverTemp(22)))
        assertEquals("Temperatura do passageiro em 20 graus", VehicleActionSpeechMapper.phraseForClimate(ClimateCommand.SetPassengerTemp(20)))
        assertEquals("Ventilador desligado", VehicleActionSpeechMapper.phraseForClimate(ClimateCommand.SetFanLevel(0)))
        assertEquals("Ventilador no nível 5", VehicleActionSpeechMapper.phraseForClimate(ClimateCommand.SetFanLevel(5)))
        assertEquals(
            "Aquecimento banco do passageiro no nível 1",
            VehicleActionSpeechMapper.phraseForClimate(ClimateCommand.SetSeatHeat(SeatPosition.PASSENGER, 1))
        )
        assertEquals(
            "Ligando ar no máximo e ventilação dos bancos dianteiros",
            VehicleActionSpeechMapper.phraseForAction(VehicleAction.AC_MAX_COOL)
        )
        assertEquals(
            "Ligando ar no máximo e ventilação dos bancos dianteiros",
            VehicleActionSpeechMapper.phraseForClimate(ClimateCommand.SetMaxCool(true))
        )
        assertEquals(
            "Desativando modo máximo do ar-condicionado",
            VehicleActionSpeechMapper.phraseForClimate(ClimateCommand.SetMaxCool(false))
        )
        assertTrue(
            VehicleActionSpeechMapper.COMMON_PREWARM_PHRASES.contains(
                "Ligando ar no máximo e ventilação dos bancos dianteiros"
            )
        )
    }

    @Test
    fun failureAndOnlyOnSuccessBehavior() {
        val failPark = AutomationReport(false, "Abortado (Abrir todos os vidros): veículo não está em P (Park).")
        assertEquals(
            "Coloque o carro em P para executar essa ação",
            VehicleActionSpeechMapper.phraseForActionResult(VehicleAction.WINDOWS_OPEN_ALL, failPark, onlyOnSuccess = false)
        )
        assertNull(
            VehicleActionSpeechMapper.phraseForActionResult(VehicleAction.WINDOWS_OPEN_ALL, failPark, onlyOnSuccess = true)
        )
    }

    @Test
    fun buildRequestJson_includesAudioModalityVoiceAndStyleFor38() {
        val json = GeminiTtsClient.buildRequestJson(
            text = "Abrindo vidros",
            voiceName = "Aoede",
            style = "Assistente claro",
            model = "gemini-3.8-flash-lite-tts"
        )
        val genCfg = json.getJSONObject("generationConfig")
        assertEquals("AUDIO", genCfg.getJSONArray("responseModalities").getString(0))
        assertEquals(
            "Aoede",
            genCfg.getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName")
        )
        val part = json.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
        assertEquals("Abrindo vidros", part.getString("text"))
        assertEquals("Assistente claro", part.getJSONObject("speechMetadata").getString("style"))

        val legacyJson = GeminiTtsClient.buildRequestJson(
            text = "Abrindo vidros",
            voiceName = "Kore",
            style = "Assistente claro",
            model = "gemini-2.5-flash-preview-tts"
        )
        val legacyPart = legacyJson.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
        assertFalse(legacyPart.has("speechMetadata"))
    }

    @Test
    fun parseInlineAudio_wrapsRawPcmInValidWavHeader() {
        val rawPcm = ByteArray(100) { (it % 127).toByte() }
        val encoded = Base64.getEncoder().encodeToString(rawPcm)
        val responseJson = buildGeminiAudioResponse(encoded, "audio/L16;codec=pcm;rate=24000")

        val parsed = GeminiTtsClient.parseInlineAudio(responseJson).getOrThrow()
        val wav = parsed.first
        assertEquals(144, wav.size) // 44-byte header + 100 PCM bytes
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, bb.getShort(22).toInt()) // mono
        assertEquals(24_000, bb.getInt(24)) // sample rate
        assertEquals(16, bb.getShort(34).toInt()) // bits per sample
        assertEquals(100, bb.getInt(40)) // data chunk size
    }

    @Test
    fun parseInlineAudio_preservesExistingRiffWavWithoutDoubleWrapping() {
        val originalWav = GeminiTtsClient.wrapPcm16MonoInWav(ByteArray(64), sampleRateHz = 24_000)
        val encoded = Base64.getEncoder().encodeToString(originalWav)
        val responseJson = buildGeminiAudioResponse(encoded, "audio/wav")

        val parsed = GeminiTtsClient.parseInlineAudio(responseJson).getOrThrow()
        assertEquals(originalWav.size, parsed.first.size)
        assertTrue(originalWav.contentEquals(parsed.first))
    }

    @Test
    fun clientCachesSynthesizedWavAndAvoidsSecondHttpCall() {
        var calls = 0
        val wav = GeminiTtsClient.wrapPcm16MonoInWav(ByteArray(128))
        val responseBody = buildGeminiAudioResponse(Base64.getEncoder().encodeToString(wav), "audio/wav")
        val client = GeminiTtsClient(
            cacheDir = tempCacheDir,
            transport = { url, apiKey, _ ->
                calls++
                assertTrue(url.endsWith("/models/gemini-3.8-flash-lite-tts:generateContent"))
                assertEquals("AIzaTESTKEY", apiKey)
                TtsHttpResponse(200, responseBody)
            }
        )

        val first = client.getOrSynthesizeWav("AIzaTESTKEY", "Abrindo vidros").getOrThrow()
        assertFalse(first.fromCache)
        assertEquals(1, calls)
        assertTrue(first.file.exists())

        val second = client.getOrSynthesizeWav("AIzaTESTKEY", "Abrindo vidros").getOrThrow()
        assertTrue(second.fromCache)
        assertEquals(1, calls)

        assertEquals(1, client.getCacheStats().fileCount)
        assertEquals(1, client.clearCache())
        assertEquals(0, client.getCacheStats().fileCount)
    }

    @Test
    fun clientCacheKeyChangesWithVoiceOrModel() {
        val k1 = GeminiTtsClient.computeCacheKey("gemini-3.8-flash-lite-tts", "Kore", "", "Abrindo vidros")
        val k2 = GeminiTtsClient.computeCacheKey("gemini-3.8-flash-lite-tts", "Puck", "", "Abrindo vidros")
        val k3 = GeminiTtsClient.computeCacheKey("gemini-3.8-flash-tts", "Kore", "", "Abrindo vidros")
        assertNotEquals(k1, k2)
        assertNotEquals(k1, k3)
    }

    @Test
    fun clientSanitizesApiKeyFromHttpErrorMessages() {
        val secretKey = "AIzaSECRET_DO_NOT_LEAK_12345"
        val client = GeminiTtsClient(
            cacheDir = tempCacheDir,
            transport = { _, _, _ ->
                TtsHttpResponse(500, """{"error":{"message":"Bad key $secretKey"}}""")
            }
        )

        val result = client.getOrSynthesizeWav(secretKey, "Abrindo vidros")
        assertTrue(result.isFailure)
        val msg = result.exceptionOrNull()?.message.orEmpty()
        assertFalse("API key must not leak in error message: $msg", msg.contains(secretKey))
        assertTrue(msg.contains("***"))
    }

    @Test
    fun controllerEmitsActionAndClimateFeedbackCallbacks() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val fakeAdb = object : LocalAdbClient(ctx) {
            override suspend fun shell(command: String, host: String, port: Int): ShellResult =
                ShellResult(0, "ok", "")

            override suspend fun shellPriority(command: String, host: String, port: Int): ShellResult =
                ShellResult(0, "ok", "")
        }
        val stateStore = VehicleStateStore()
        val bridge = BydAutoserviceBridge(fakeAdb, prefs)
        val controller = BydVehicleController(fakeAdb, prefs, stateStore, bridge)

        prefs.applyOnlyInPark = false
        prefs.setCommand(VehicleAction.WINDOWS_OPEN_ALL.key, "echo ok")
        prefs.setCommand(ClimateCommand.SetDriverTemp(22).prefKey, "echo ok")

        var capturedAction: VehicleAction? = null
        var capturedActionReport: AutomationReport? = null
        var capturedClimate: ClimateCommand? = null

        controller.onActionFeedback = { action, report, _ ->
            capturedAction = action
            capturedActionReport = report
        }
        controller.onClimateFeedback = { cmd, _ ->
            capturedClimate = cmd
        }

        controller.executeAction(VehicleAction.WINDOWS_OPEN_ALL)
        assertEquals(VehicleAction.WINDOWS_OPEN_ALL, capturedAction)
        assertTrue(capturedActionReport?.success == true)

        capturedAction = null
        controller.executeAction(VehicleAction.WINDOWS_OPEN_ALL, emitFeedback = false)
        assertNull(capturedAction)

        controller.executeClimateCommand(ClimateCommand.SetDriverTemp(22))
        assertEquals(ClimateCommand.SetDriverTemp(22), capturedClimate)
    }

    @Test
    fun appPrefsTtsDefaultsAndExportImportRoundTrip() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val p = AppPrefs(ctx)
        assertFalse(p.ttsEnabled)
        assertEquals("gemini-3.8-flash-lite-tts", p.geminiTtsModel)
        assertEquals("Kore", p.geminiTtsVoice)
        assertTrue(p.ttsCacheEnabled)
        assertTrue(p.ttsFallbackAndroid)

        p.ttsEnabled = true
        p.geminiApiKey = "AIzaROUNDTRIP"
        p.geminiTtsVoice = "Aoede"
        val exported = p.exportRawMap()
        assertFalse("API key must not be exported in plain JSON backups", exported.has("gemini_api_key"))

        // Existing local secret is preserved when importing a backup that omits it
        p.ttsEnabled = false
        p.importRawMap(exported)

        assertTrue(p.ttsEnabled)
        assertEquals("AIzaROUNDTRIP", p.geminiApiKey)
        assertEquals("Aoede", p.geminiTtsVoice)
    }

    private fun buildGeminiAudioResponse(base64Audio: String, mimeType: String): String {
        val inline = JSONObject()
            .put("mimeType", mimeType)
            .put("data", base64Audio)
        val part = JSONObject().put("inlineData", inline)
        val content = JSONObject().put("parts", JSONArray().put(part))
        val candidate = JSONObject().put("content", content)
        return JSONObject().put("candidates", JSONArray().put(candidate)).toString()
    }
}
