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

            // Cap at 500
            for (i in 1..520) {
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

            // Camera info & control
            val (camCode, camBody) = httpRequest(
                "POST",
                "http://127.0.0.1:$port/api/cameras/control?mode=sentry&enabled=true",
                mapOf("X-SongPlus-Token" to "SECRET123")
            )
            assertEquals(200, camCode)
            assertEquals("sentry", lastCamMode)
            assertTrue(lastCamEnabled)
            assertTrue(camBody.contains("cam:sentry=true"))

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
