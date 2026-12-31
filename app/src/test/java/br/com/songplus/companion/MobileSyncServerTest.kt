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

    private data class HttpBinaryResponse(
        val code: Int,
        val headers: Map<String, String>,
        val body: ByteArray
    )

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

    private fun httpRequest(method: String, urlStr: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 4000
            readTimeout = 4000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (method == "POST") {
                doOutput = true
                outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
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
