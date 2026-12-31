package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.connected.CarCloudSyncManager
import br.com.songplus.companion.connected.WebDashboardServer
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.AutonomyHistoryRepository
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class MobileSyncServerTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs = AppPrefs(context)
        prefs.remoteApiToken = ""
        prefs.cloudSyncEnabled = false
        prefs.cloudSyncUrl = ""
        prefs.webAllowedOrigins = ""
    }

    @Test
    fun autonomyHistoryRepo_deduplicatesCapsAt500AndExportsCsvAndJson() {
        val dir = File(context.cacheDir, "auto_hist_${System.nanoTime()}").apply { mkdirs() }
        try {
            val repo = AutonomyHistoryRepository(dir)
            val base = VehicleSnapshot(socPercent = 80, socExactPercent = 80.5f, evRangeKm = 55, totalRangeKm = 870)

            assertTrue(repo.recordIfChanged(base, nowMs = 1_000L))
            // Unchanged within 60s -> skipped
            assertFalse(repo.recordIfChanged(base, nowMs = 10_000L))
            // Relevant SoC drop -> recorded immediately
            assertTrue(repo.recordIfChanged(base.copy(socPercent = 78, evRangeKm = 52), nowMs = 12_000L))

            val samples = repo.loadSamples()
            assertEquals(2, samples.size)

            val csv = repo.exportCsv()
            assertTrue(csv.startsWith("\uFEFF"))
            assertTrue(csv.contains("soc_pct"))
            assertTrue(csv.contains("80"))
            assertTrue(csv.contains("78"))

            val json = repo.exportJsonObject()
            assertEquals(2, json.getInt("sampleCount"))
            assertEquals(78, json.getJSONObject("summary").getInt("minSoc"))
            assertEquals(80, json.getJSONObject("summary").getInt("maxSoc"))

            // Cap at MAX_SAMPLES (raw tier)
            for (i in 1..(AutonomyHistoryRepository.MAX_SAMPLES + 20)) {
                repo.recordIfChanged(base.copy(socPercent = i % 100), nowMs = 100_000L + i * 70_000L)
            }
            assertEquals(AutonomyHistoryRepository.MAX_SAMPLES, repo.loadSamples().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun webDashboardServer_enforcesTokenAndServesNewMobileEndpoints() = runTest {
        val store = VehicleStateStore(VehicleSnapshot(socPercent = 72, evRangeKm = 48, totalRangeKm = 820))
        val clipsDir = File(context.cacheDir, "mob_clips_${System.nanoTime()}").apply { mkdirs() }
        val autoDir = File(context.cacheDir, "mob_auto_${System.nanoTime()}").apply { mkdirs() }
        val routeDir = File(context.cacheDir, "mob_route_${System.nanoTime()}").apply { mkdirs() }
        val dashcam = DashcamSentryManager(context, prefs, clipsDir)
        val autonomyRepo = AutonomyHistoryRepository(autoDir).apply {
            recordIfChanged(store.current, nowMs = System.currentTimeMillis())
        }
        val tripRepo = TripAndBatteryRepository(context, prefs)
        val routeRepo = RouteRepository(routeDir)
        val loopClip = dashcam.createClip(isSentry = false, label = "loop", payloadBytes = byteArrayOf(1, 2, 3, 4))

        var lastCamMode = ""
        var lastCamEnabled = false
        val server = WebDashboardServer(
            stateStore = store,
            dashcamManager = dashcam,
            tripRepo = tripRepo,
            routeRepo = routeRepo,
            autonomyRepo = autonomyRepo,
            apiTokenProvider = { "SECRET123" },
            vehicleNameProvider = { "Song Plus Test" },
            onCameraControl = { mode, enabled ->
                lastCamMode = mode
                lastCamEnabled = enabled
                "cam:$mode=$enabled"
            },
            onSaveCameraEvent = { "event-saved" },
            onAction = { cmd -> "act:$cmd" }
        )
        try {
            val port = server.start(0).getOrThrow()

            // Unauthorized without token
            assertEquals(401, httpRequest("GET", "http://127.0.0.1:$port/api/sync/bundle").first)

            // Authorized with X-SongPlus-Token
            val (bCode, bBody) = httpRequest(
                "GET",
                "http://127.0.0.1:$port/api/sync/bundle?includeSnapshot=false",
                mapOf("X-SongPlus-Token" to "SECRET123")
            )
            assertEquals(200, bCode)
            val bundle = JSONObject(bBody)
            assertEquals("Song Plus Test", bundle.getString("vehicleName"))
            assertEquals(72, bundle.getJSONObject("status").getInt("socPercent"))
            assertEquals(1, bundle.getJSONObject("autonomyHistory").getInt("sampleCount"))

            // Authorized with Bearer token on autonomy CSV export
            val (cCode, cBody) = httpRequest(
                "GET",
                "http://127.0.0.1:$port/api/autonomy/export?format=csv",
                mapOf("Authorization" to "Bearer SECRET123")
            )
            assertEquals(200, cCode)
            assertTrue(cBody.contains("autonomia_total_km"))

            // Deprecated Sentry mode is rejected (400) on Song Plus DM-i 2024 DiLink 3.0
            val (sentryCode, sentryBody) = httpRequest(
                "POST",
                "http://127.0.0.1:$port/api/cameras/control?mode=sentry&enabled=true",
                mapOf("X-SongPlus-Token" to "SECRET123")
            )
            assertEquals(400, sentryCode)
            assertFalse(JSONObject(sentryBody).getBoolean("ok"))

            // Dashcam control remains supported
            val (camCode, camBody) = httpRequest(
                "POST",
                "http://127.0.0.1:$port/api/cameras/control?mode=dashcam&enabled=true",
                mapOf("X-SongPlus-Token" to "SECRET123")
            )
            assertEquals(200, camCode)
            assertEquals("dashcam", lastCamMode)
            assertTrue(lastCamEnabled)
            assertTrue(camBody.contains("cam:dashcam=true"))

            val (evtCode, evtBody) = httpRequest(
                "POST",
                "http://127.0.0.1:$port/api/cameras/save-event",
                mapOf("X-SongPlus-Token" to "SECRET123")
            )
            assertEquals(200, evtCode)
            assertTrue(evtBody.contains("event-saved"))

            // Protect and delete clips
            val (protCode, protBody) = httpRequest(
                "POST",
                "http://127.0.0.1:$port/api/clips/protect?name=${loopClip.name}",
                mapOf("X-SongPlus-Token" to "SECRET123")
            )
            assertEquals(200, protCode)
            val protectedName = JSONObject(protBody).getString("name")
            assertNotNull(dashcam.findClipFileByName(protectedName))

            val (delCode, delBody) = httpRequest(
                "POST",
                "http://127.0.0.1:$port/api/clips/delete?name=$protectedName",
                mapOf("X-SongPlus-Token" to "SECRET123")
            )
            assertEquals(200, delCode)
            assertTrue(JSONObject(delBody).getBoolean("ok"))
        } finally {
            server.stop()
            clipsDir.deleteRecursively()
            autoDir.deleteRecursively()
            routeDir.deleteRecursively()
        }
    }

    @Test
    fun carCloudSyncManager_buildsFirebaseUrlsPushesTelemetryAndHandlesCommandAck() = runTest {
        val store = VehicleStateStore(VehicleSnapshot(socPercent = 64, evRangeKm = 42))
        val clipsDir = File(context.cacheDir, "cloud_clips_${System.nanoTime()}").apply { mkdirs() }
        val autoDir = File(context.cacheDir, "cloud_auto_${System.nanoTime()}").apply { mkdirs() }
        val dashcam = DashcamSentryManager(context, prefs, clipsDir)
        val autonomyRepo = AutonomyHistoryRepository(autoDir).apply {
            recordIfChanged(store.current, nowMs = System.currentTimeMillis())
        }
        val mock = ServerSocket(0)
        try {
            prefs.cloudSyncUrl = "http://127.0.0.1:${mock.localPort}/songplus"
            prefs.remoteApiToken = "TOK999"
            val manager = CarCloudSyncManager(prefs, store, dashcam, null, null, null, autonomyRepo)

            // Firebase RTDB URL formatting
            assertTrue(manager.isFirebaseRtdbUrl("https://my-car-default-rtdb.firebaseio.com/songplus"))
            val fbUrl = manager.buildEndpointUrl("https://my-car-default-rtdb.firebaseio.com/songplus", "telemetry", "TOK999")
            assertEquals("https://my-car-default-rtdb.firebaseio.com/songplus/telemetry.json?auth=TOK999", fbUrl)

            // Pairing URI generation
            val pair = manager.buildPairingUri("http://192.168.0.50:8787")
            assertTrue(pair.startsWith("songplus://pair?"))
            assertTrue(pair.contains("TOK999"))
            assertTrue(pair.contains("192.168.0.50"))

            // Push telemetry mock
            var capturedPut = ""
            val pushServer = async(Dispatchers.IO) {
                mock.accept().use { s ->
                    val raw = readHttpRaw(s)
                    capturedPut = raw
                    writeHttpJson(s, "{\"ok\":true}")
                }
            }
            val pushRes = manager.pushTelemetryNow()
            pushServer.await()
            assertTrue("push failed: ${pushRes.exceptionOrNull()}", pushRes.isSuccess)
            assertTrue(capturedPut.startsWith("PUT /songplus/telemetry"))
            assertTrue(capturedPut.contains("\"socPercent\":64"))
            assertTrue(capturedPut.contains("X-SongPlus-Token: TOK999"))

            // Poll + ACK + DELETE remote command
            val cmdSeen = mutableListOf<String>()
            val pollServer = async(Dispatchers.IO) {
                // 1) GET /command
                mock.accept().use { s ->
                    readHttpRaw(s)
                    writeHttpJson(s, "{\"id\":\"cmd-1\",\"cmd\":\"DOORS_LOCK\"}")
                }
                // 2) POST /command_ack
                mock.accept().use { s ->
                    val ackRaw = readHttpRaw(s)
                    cmdSeen.add(ackRaw)
                    writeHttpJson(s, "{\"ok\":true}")
                }
                // 3) DELETE /command
                mock.accept().use { s ->
                    val delRaw = readHttpRaw(s)
                    cmdSeen.add(delRaw)
                    writeHttpJson(s, "{\"ok\":true}")
                }
            }
            val cmdRes = manager.pollAndExecuteRemoteCommand { cmd -> "EXECUTED:$cmd" }
            pollServer.await()
            assertEquals("EXECUTED:DOORS_LOCK", cmdRes.getOrNull())
            assertTrue(cmdSeen[0].contains("EXECUTED:DOORS_LOCK"))
            assertTrue(cmdSeen[1].startsWith("DELETE /songplus/command"))
        } finally {
            mock.close()
            clipsDir.deleteRecursively()
            autoDir.deleteRecursively()
        }
    }

    @Test
    fun webDashboardServer_supportsRangeRequestsHeadAndFiltersIncompleteClips() = runTest {
        val store = VehicleStateStore(VehicleSnapshot(socPercent = 81, evRangeKm = 55, totalRangeKm = 900))
        val clipsDir = File(context.cacheDir, "range_clips_${System.nanoTime()}").apply { mkdirs() }
        val dashcam = DashcamSentryManager(context, prefs, clipsDir)
        val payload = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9)
        val validClip = dashcam.createClip(isSentry = false, label = "valid", payloadBytes = payload)
        // Create incomplete/temp/non-mp4/0-byte files inside loop directory
        val loopDir = validClip.parentFile!!
        File(loopDir, "LOOP_writing.mp4.tmp").writeBytes(payload)
        File(loopDir, "LOOP_partial.mp4.part").writeBytes(payload)
        File(loopDir, "LOOP_empty.mp4").writeBytes(ByteArray(0))
        File(loopDir, "notes.txt").writeText("ignore me")

        val server = WebDashboardServer(
            stateStore = store,
            dashcamManager = dashcam,
            onAction = { "ok" }
        )
        try {
            val port = server.start(0).getOrThrow()

            // /api/clips filters out .tmp, .part, .txt, and 0-byte .mp4
            val (listCode, listBody) = httpRequest("GET", "http://127.0.0.1:$port/api/clips")
            assertEquals(200, listCode)
            val arr = org.json.JSONArray(listBody)
            assertEquals(1, arr.length())
            assertEquals(validClip.name, arr.getJSONObject(0).getString("name"))

            // /api/status clipsCount matches served clips
            val (statusCode, statusBody) = httpRequest("GET", "http://127.0.0.1:$port/api/status")
            assertEquals(200, statusCode)
            assertEquals(1, JSONObject(statusBody).getInt("clipsCount"))

            // Full GET returns 200, video/mp4, Accept-Ranges: bytes
            val full = httpRequestBytes("GET", "http://127.0.0.1:$port/api/clips/download?name=${validClip.name}")
            assertEquals(200, full.code)
            assertEquals("video/mp4", full.headers["content-type"])
            assertEquals("bytes", full.headers["accept-ranges"])
            assertEquals("10", full.headers["content-length"])
            assertTrue(full.headers["content-disposition"].orEmpty().contains("attachment"))
            assertTrue(full.body.contentEquals(payload))

            // HEAD returns headers and empty body
            val head = httpRequestBytes("HEAD", "http://127.0.0.1:$port/api/clips/download?name=${validClip.name}")
            assertEquals(200, head.code)
            assertEquals("video/mp4", head.headers["content-type"])
            assertEquals("bytes", head.headers["accept-ranges"])
            assertEquals("10", head.headers["content-length"])
            assertEquals(0, head.body.size)

            // Explicit byte range returns 206 Partial Content with inline disposition
            val partial = httpRequestBytes(
                "GET",
                "http://127.0.0.1:$port/api/clips/download?name=${validClip.name}",
                mapOf("Range" to "bytes=2-5")
            )
            assertEquals(206, partial.code)
            assertEquals("bytes 2-5/10", partial.headers["content-range"])
            assertEquals("4", partial.headers["content-length"])
            assertTrue(partial.headers["content-disposition"].orEmpty().contains("inline"))
            assertTrue(partial.body.contentEquals(byteArrayOf(2, 3, 4, 5)))

            // Open-ended range
            val openEnd = httpRequestBytes(
                "GET",
                "http://127.0.0.1:$port/api/clips/download?name=${validClip.name}",
                mapOf("Range" to "bytes=7-")
            )
            assertEquals(206, openEnd.code)
            assertEquals("bytes 7-9/10", openEnd.headers["content-range"])
            assertTrue(openEnd.body.contentEquals(byteArrayOf(7, 8, 9)))

            // Suffix range
            val suffix = httpRequestBytes(
                "GET",
                "http://127.0.0.1:$port/api/clips/download?name=${validClip.name}",
                mapOf("Range" to "bytes=-3")
            )
            assertEquals(206, suffix.code)
            assertEquals("bytes 7-9/10", suffix.headers["content-range"])
            assertTrue(suffix.body.contentEquals(byteArrayOf(7, 8, 9)))

            // Out-of-bounds range returns 416
            val oob = httpRequestBytes(
                "GET",
                "http://127.0.0.1:$port/api/clips/download?name=${validClip.name}",
                mapOf("Range" to "bytes=50-60")
            )
            assertEquals(416, oob.code)
            assertEquals("bytes */10", oob.headers["content-range"])

            // Reject .tmp, 0-byte, and path traversal
            assertEquals(400, httpRequestBytes("GET", "http://127.0.0.1:$port/api/clips/download?name=LOOP_writing.mp4.tmp").code)
            assertEquals(400, httpRequestBytes("GET", "http://127.0.0.1:$port/api/clips/download?name=..%2Fsecret.mp4").code)
            assertEquals(404, httpRequestBytes("GET", "http://127.0.0.1:$port/api/clips/download?name=LOOP_empty.mp4").code)
        } finally {
            server.stop()
            clipsDir.deleteRecursively()
        }
    }

    @Test
    fun webDashboardServer_geminiKeyEndpointsRequireAuthMaskSecretsAndClear() = runTest {
        val store = VehicleStateStore(VehicleSnapshot(socPercent = 70))
        val clipsDir = File(context.cacheDir, "gemini_clips_${System.nanoTime()}").apply { mkdirs() }
        val dashcam = DashcamSentryManager(context, prefs, clipsDir)
        prefs.clearGeminiApiKey()
        var keyChangeCount = 0
        val rawSecret = "AIzaSyTestSecretKey_1234567890"
        val authHeaders = mapOf(
            "X-SongPlus-Token" to "LAN_TOK_99",
            "Content-Type" to "application/json; charset=utf-8"
        )
        val server = WebDashboardServer(
            stateStore = store,
            dashcamManager = dashcam,
            apiTokenProvider = { "LAN_TOK_99" },
            onAction = { "ok" },
            prefs = prefs,
            onGeminiKeyChanged = { keyChangeCount++ }
        )
        try {
            val port = server.start(0).getOrThrow()

            // Unauthenticated POST & GET must be rejected (401)
            val (unauthPostCode, _) = httpRequest(
                "POST",
                "http://127.0.0.1:$port/api/config/gemini-key",
                jsonBody = JSONObject().put("apiKey", rawSecret).toString()
            )
            assertEquals(401, unauthPostCode)
            assertEquals(0, keyChangeCount)
            assertFalse(prefs.hasSavedGeminiApiKey())

            val (unauthGetCode, _) = httpRequest(
                "GET",
                "http://127.0.0.1:$port/api/config/gemini-key"
            )
            assertEquals(401, unauthGetCode)

            // Too-short key rejected with 400
            val (shortCode, shortBody) = httpRequest(
                "POST",
                "http://127.0.0.1:$port/api/config/gemini-key",
                headers = authHeaders,
                jsonBody = JSONObject().put("apiKey", "short").toString()
            )
            assertEquals(400, shortCode)
            assertFalse(JSONObject(shortBody).getBoolean("ok"))
            assertEquals(0, keyChangeCount)

            // Valid authenticated POST saves key, fires callback, and returns ONLY masked status
            val (setCode, setBody) = httpRequest(
                "POST",
                "http://127.0.0.1:$port/api/config/gemini-key",
                headers = authHeaders,
                jsonBody = JSONObject().put("apiKey", rawSecret).toString()
            )
            assertEquals(200, setCode)
            val setJson = JSONObject(setBody)
            assertTrue(setJson.getBoolean("ok"))
            assertTrue(setJson.getBoolean("configured"))
            assertTrue(setJson.getBoolean("savedInDevice"))
            assertEquals("AIza••••7890", setJson.getString("masked"))
            assertFalse("Raw secret must never be returned in POST response", setBody.contains(rawSecret))
            assertEquals(rawSecret, prefs.geminiApiKey)
            assertEquals(1, keyChangeCount)

            // Authenticated GET returns masked status and never leaks raw key
            val (getCode, getBody) = httpRequest(
                "GET",
                "http://127.0.0.1:$port/api/config/gemini-key",
                headers = mapOf("Authorization" to "Bearer LAN_TOK_99")
            )
            assertEquals(200, getCode)
            val getJson = JSONObject(getBody)
            assertTrue(getJson.getBoolean("ok"))
            assertTrue(getJson.getBoolean("configured"))
            assertTrue(getJson.getBoolean("savedInDevice"))
            assertEquals("AIza••••7890", getJson.getString("masked"))
            assertFalse("Raw secret must never be returned in GET response", getBody.contains(rawSecret))

            // Embedded HTML dashboard includes Gemini key controls and never leaks raw key
            val (htmlCode, htmlBody) = httpRequest("GET", "http://127.0.0.1:$port/")
            assertEquals(200, htmlCode)
            assertTrue(htmlBody.contains("geminiKeyInput"))
            assertTrue(htmlBody.contains("/api/config/gemini-key"))
            assertFalse("Raw secret must never appear in HTML dashboard", htmlBody.contains(rawSecret))

            // Authenticated POST {"clear":true} removes saved key and triggers callback
            val (clearCode, clearBody) = httpRequest(
                "POST",
                "http://127.0.0.1:$port/api/config/gemini-key",
                headers = authHeaders,
                jsonBody = JSONObject().put("clear", true).toString()
            )
            assertEquals(200, clearCode)
            val clearJson = JSONObject(clearBody)
            assertTrue(clearJson.getBoolean("ok"))
            assertFalse(clearJson.getBoolean("savedInDevice"))
            assertFalse(prefs.hasSavedGeminiApiKey())
            assertEquals(2, keyChangeCount)
            assertFalse(clearBody.contains(rawSecret))
        } finally {
            server.stop()
            prefs.clearGeminiApiKey()
            clipsDir.deleteRecursively()
        }
    }

    @Test
    fun appPrefs_syncEmbeddedGeminiKeyIfRotated_rotatesOldEmbeddedAndPreservesUserKey() {
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val freshPrefs = AppPrefs(context)

        val embeddedV1 = "AIzaSyEmbeddedV1_AAAA1111"
        val embeddedV2 = "AIzaSyEmbeddedV2_BBBB2222"
        val manualUserKey = "AIzaSyManualUser_CCCC3333"
        val embeddedV3 = "AIzaSyEmbeddedV3_DDDD4444"

        // First install applies embedded key v1
        assertTrue(freshPrefs.syncEmbeddedGeminiKeyIfRotated(embeddedV1))
        assertEquals(embeddedV1, freshPrefs.geminiApiKey)
        assertEquals("AIza••••1111", freshPrefs.geminiApiKeyMasked())

        // Same embedded key does not rotate again
        assertFalse(freshPrefs.syncEmbeddedGeminiKeyIfRotated(embeddedV1))

        // New build rotates older embedded key v1 -> v2
        assertTrue(freshPrefs.syncEmbeddedGeminiKeyIfRotated(embeddedV2))
        assertEquals(embeddedV2, freshPrefs.geminiApiKey)
        assertEquals("AIza••••2222", freshPrefs.geminiApiKeyMasked())

        // Manually configured key is preserved when a later build ships embedded key v3
        freshPrefs.geminiApiKey = manualUserKey
        assertFalse(freshPrefs.syncEmbeddedGeminiKeyIfRotated(embeddedV3))
        assertEquals(manualUserKey, freshPrefs.geminiApiKey)
        assertEquals("AIza••••3333", freshPrefs.geminiApiKeyMasked())

        // Explicit clear removes saved key
        freshPrefs.clearGeminiApiKey()
        assertFalse(freshPrefs.hasSavedGeminiApiKey())
    }

    @Test
    fun appPrefs_parsedWebAllowedOrigins_parsesSeparatorsAndIgnoresInvalidEntries() {
        assertEquals(emptySet<String>(), prefs.parsedWebAllowedOrigins())

        prefs.webAllowedOrigins = """
            https://songplus.vercel.app/ , https://*.vercel.app
            http://localhost:3000 ; invalid.example.com, *, ftp://files.example.com, https://, http://
        """.trimIndent()

        assertEquals(
            setOf(
                "https://songplus.vercel.app",
                "https://*.vercel.app",
                "http://localhost:3000"
            ),
            prefs.parsedWebAllowedOrigins()
        )

        prefs.webAllowedOrigins = "   "
        assertEquals(emptySet<String>(), prefs.parsedWebAllowedOrigins())
    }

    @Test
    fun webDashboardServer_enforcesCorsAllowlistExactAndHttpsWildcardOrigins() = runTest {
        val store = VehicleStateStore(VehicleSnapshot(socPercent = 77, evRangeKm = 51, totalRangeKm = 860))
        val clipsDir = File(context.cacheDir, "cors_clips_${System.nanoTime()}").apply { mkdirs() }
        val routeDir = File(context.cacheDir, "cors_route_${System.nanoTime()}").apply { mkdirs() }
        val dashcam = DashcamSentryManager(context, prefs, clipsDir)
        val routeRepo = RouteRepository(routeDir)
        val routeSession = routeRepo.createSession(name = "Rota CORS")
        val clip = dashcam.createClip(isSentry = false, label = "cors", payloadBytes = byteArrayOf(1, 2, 3, 4))
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

        prefs.webAllowedOrigins = "https://songplus.vercel.app, https://*.vercel.app"
        val server = WebDashboardServer(
            stateStore = store,
            dashcamManager = dashcam,
            routeRepo = routeRepo,
            apiTokenProvider = { "CORS_SECRET" },
            onAction = { cmd -> "executed:$cmd" },
            latestJpegProvider = { 123456L to fakeJpeg },
            allowedOriginsProvider = { prefs.parsedWebAllowedOrigins() + "*" },
            prefs = prefs
        )
        try {
            val port = server.start(0).getOrThrow()
            val exactOrigin = "https://songplus.vercel.app"
            val wildcardOrigin = "https://byd-app-preview-123.vercel.app"
            val evilOrigin = "https://evil.example.com"
            val authTokenHeader = "X-SongPlus-Token" to "CORS_SECRET"

            // Exact allowlisted origin: OPTIONS preflight, GET endpoints, POST /api/action, and gemini-key
            val exactOpt = rawHttpRequest(
                port,
                "OPTIONS",
                "/api/sync/bundle",
                mapOf("Origin" to exactOrigin)
            )
            assertEquals(204, exactOpt.code)
            assertEquals(exactOrigin, exactOpt.headers["access-control-allow-origin"])
            assertEquals("Origin", exactOpt.headers["vary"])

            val exactBundle = rawHttpRequest(
                port,
                "GET",
                "/api/sync/bundle?includeSnapshot=false",
                mapOf("Origin" to exactOrigin, authTokenHeader)
            )
            assertEquals(200, exactBundle.code)
            assertEquals(exactOrigin, exactBundle.headers["access-control-allow-origin"])

            val exactAction = rawHttpRequest(
                port,
                "POST",
                "/api/action?cmd=DOORS_LOCK",
                mapOf("Origin" to exactOrigin, authTokenHeader)
            )
            assertEquals(200, exactAction.code)
            assertEquals(exactOrigin, exactAction.headers["access-control-allow-origin"])
            assertTrue(JSONObject(String(exactAction.body, Charsets.UTF_8)).getBoolean("ok"))

            val exactSnap = rawHttpRequest(
                port,
                "GET",
                "/api/cameras/snapshot",
                mapOf("Origin" to exactOrigin, authTokenHeader)
            )
            assertEquals(200, exactSnap.code)
            assertEquals(exactOrigin, exactSnap.headers["access-control-allow-origin"])

            val exactClip = rawHttpRequest(
                port,
                "GET",
                "/api/clips/download?name=${clip.name}",
                mapOf("Origin" to exactOrigin, authTokenHeader)
            )
            assertEquals(200, exactClip.code)
            assertEquals(exactOrigin, exactClip.headers["access-control-allow-origin"])

            val exactRoute = rawHttpRequest(
                port,
                "GET",
                "/api/routes/detail?id=${routeSession.id}",
                mapOf("Origin" to exactOrigin, authTokenHeader)
            )
            assertEquals(200, exactRoute.code)
            assertEquals(exactOrigin, exactRoute.headers["access-control-allow-origin"])

            val exactGeminiGet = rawHttpRequest(
                port,
                "GET",
                "/api/config/gemini-key",
                mapOf("Origin" to exactOrigin, authTokenHeader)
            )
            assertEquals(200, exactGeminiGet.code)
            assertEquals(exactOrigin, exactGeminiGet.headers["access-control-allow-origin"])

            // Explicit HTTPS wildcard subdomain pattern (https://*.vercel.app)
            val wildOpt = rawHttpRequest(
                port,
                "OPTIONS",
                "/api/action?cmd=DOORS_LOCK",
                mapOf("Origin" to wildcardOrigin)
            )
            assertEquals(204, wildOpt.code)
            assertEquals(wildcardOrigin, wildOpt.headers["access-control-allow-origin"])

            val wildBundle = rawHttpRequest(
                port,
                "GET",
                "/api/sync/bundle?includeSnapshot=false",
                mapOf("Origin" to wildcardOrigin, authTokenHeader)
            )
            assertEquals(200, wildBundle.code)
            assertEquals(wildcardOrigin, wildBundle.headers["access-control-allow-origin"])

            val wildAction = rawHttpRequest(
                port,
                "POST",
                "/api/action?cmd=DOORS_LOCK",
                mapOf("Origin" to wildcardOrigin, authTokenHeader)
            )
            assertEquals(200, wildAction.code)
            assertEquals(wildcardOrigin, wildAction.headers["access-control-allow-origin"])

            // Non-allowlisted origin (even with bare "*" present in allowlist) is rejected with 403
            val evilOpt = rawHttpRequest(
                port,
                "OPTIONS",
                "/api/action",
                mapOf("Origin" to evilOrigin)
            )
            assertEquals(403, evilOpt.code)
            assertFalse(evilOpt.headers.containsKey("access-control-allow-origin"))

            val evilPost = rawHttpRequest(
                port,
                "POST",
                "/api/action?cmd=DOORS_LOCK",
                mapOf("Origin" to evilOrigin, authTokenHeader)
            )
            assertEquals(403, evilPost.code)
            assertFalse(evilPost.headers.containsKey("access-control-allow-origin"))

            val evilGet = rawHttpRequest(
                port,
                "GET",
                "/api/sync/bundle?includeSnapshot=false",
                mapOf("Origin" to evilOrigin, authTokenHeader)
            )
            assertEquals(200, evilGet.code)
            assertFalse(evilGet.headers.containsKey("access-control-allow-origin"))

            // Wildcard safety checks: reject HTTP scheme, bare apex domain, and injection characters
            val rejectedOrigins = listOf(
                "http://byd-app.vercel.app",
                "https://vercel.app",
                "https://evil.com@good.vercel.app",
                "https://a..b.vercel.app",
                "https://good.vercel.app/path",
                "https://evil.vercel.app.attacker.com"
            )
            rejectedOrigins.forEach { badOrigin ->
                val res = rawHttpRequest(
                    port,
                    "POST",
                    "/api/action?cmd=DOORS_LOCK",
                    mapOf("Origin" to badOrigin, authTokenHeader)
                )
                assertEquals("Expected 403 for origin $badOrigin", 403, res.code)
                assertFalse(res.headers.containsKey("access-control-allow-origin"))
            }
        } finally {
            server.stop()
            clipsDir.deleteRecursively()
            routeDir.deleteRecursively()
        }
    }

    private data class HttpBinaryResponse(
        val code: Int,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private fun rawHttpRequest(
        port: Int,
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: String = ""
    ): HttpBinaryResponse {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        java.net.Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 4000
            val req = buildString {
                append("$method $path HTTP/1.1\r\n")
                if (headers.keys.none { it.equals("Host", ignoreCase = true) }) {
                    append("Host: 127.0.0.1:$port\r\n")
                }
                headers.forEach { (k, v) -> append("$k: $v\r\n") }
                if (bodyBytes.isNotEmpty() || method == "POST") {
                    append("Content-Length: ${bodyBytes.size}\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(req.toByteArray(Charsets.UTF_8))
            if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
            out.flush()

            val raw = socket.getInputStream().readBytes()
            val sep = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
            var headerEnd = -1
            for (i in 0..(raw.size - sep.size)) {
                if (raw[i] == sep[0] && raw[i + 1] == sep[1] && raw[i + 2] == sep[2] && raw[i + 3] == sep[3]) {
                    headerEnd = i
                    break
                }
            }
            val headerText = if (headerEnd >= 0) {
                String(raw, 0, headerEnd, Charsets.UTF_8)
            } else {
                String(raw, Charsets.UTF_8)
            }
            val respBody = if (headerEnd >= 0 && headerEnd + 4 <= raw.size) {
                raw.copyOfRange(headerEnd + 4, raw.size)
            } else {
                ByteArray(0)
            }
            val lines = headerText.split("\r\n")
            val statusCode = lines.firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: -1
            val respHeaders = LinkedHashMap<String, String>()
            lines.drop(1).forEach { line ->
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim().lowercase()
                    val v = line.substring(colon + 1).trim()
                    respHeaders[k] = v
                }
            }
            return HttpBinaryResponse(statusCode, respHeaders, respBody)
        }
    }

    private fun httpRequestBytes(
        method: String,
        urlStr: String,
        reqHeaders: Map<String, String> = emptyMap()
    ): HttpBinaryResponse {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 4000
            readTimeout = 4000
            reqHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            val code = conn.responseCode
            val hdrMap = conn.headerFields
                .filterKeys { it != null }
                .mapKeys { it.key.lowercase() }
                .mapValues { it.value.firstOrNull().orEmpty() }
            val stream = if (method == "HEAD") null else if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { it.readBytes() } ?: ByteArray(0)
            HttpBinaryResponse(code, hdrMap, body)
        } finally {
            conn.disconnect()
        }
    }

    private fun readHttpRaw(s: java.net.Socket): String {
        val input = s.getInputStream()
        val headerBuf = java.io.ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) break
            headerBuf.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                else -> 0
            }
            if (matched == 4) break
        }
        val headers = headerBuf.toString(Charsets.UTF_8.name())
        val contentLen = headers.lineSequence()
            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(":")
            ?.trim()
            ?.toIntOrNull() ?: 0
        val body = if (contentLen > 0) {
            val bodyBytes = ByteArray(contentLen)
            var total = 0
            while (total < contentLen) {
                val n = input.read(bodyBytes, total, contentLen - total)
                if (n <= 0) break
                total += n
            }
            String(bodyBytes, 0, total, Charsets.UTF_8)
        } else ""
        return headers + "\n" + body
    }

    private fun writeHttpJson(s: java.net.Socket, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        s.getOutputStream().write(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.UTF_8) + bytes
        )
        s.getOutputStream().flush()
    }

    private fun httpRequest(
        method: String,
        urlStr: String,
        headers: Map<String, String> = emptyMap(),
        jsonBody: String = "{}"
    ): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 4000
            readTimeout = 4000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (method == "POST") {
                doOutput = true
                outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }
}
