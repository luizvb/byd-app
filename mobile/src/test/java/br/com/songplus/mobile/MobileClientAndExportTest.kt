package br.com.songplus.mobile

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.mobile.alerts.AlertEvaluator
import br.com.songplus.mobile.data.ClipItem
import br.com.songplus.mobile.data.ConnectionMode
import br.com.songplus.mobile.data.DemoDataFactory
import br.com.songplus.mobile.data.MobileCacheRepository
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.data.PairingConfig
import br.com.songplus.mobile.data.RoutePointItem
import br.com.songplus.mobile.export.MobileExportManager
import br.com.songplus.mobile.net.CarRemoteClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MobileClientAndExportTest {

    private lateinit var context: Context
    private lateinit var prefs: MobilePrefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs = MobilePrefs(context)
        prefs.connectionMode = ConnectionMode.DEMO
        prefs.directCarUrl = ""
        prefs.cloudRelayUrl = ""
        prefs.apiToken = ""
    }

    @Test
    fun pairingConfig_parsesSongPlusUriAndDirectUrls() {
        val cfg = PairingConfig.parse(
            "songplus://pair?mode=CLOUD_RELAY&directUrl=http%3A%2F%2F192.168.0.10%3A8787&cloudUrl=https%3A%2F%2Fdemo.firebaseio.com%2Fsongplus&token=ABC123&name=Meu%20Song"
        )
        assertNotNull(cfg)
        assertEquals(ConnectionMode.CLOUD_RELAY, cfg!!.mode)
        assertEquals("http://192.168.0.10:8787", cfg.directUrl)
        assertEquals("https://demo.firebaseio.com/songplus", cfg.cloudUrl)
        assertEquals("ABC123", cfg.token)
        assertEquals("Meu Song", cfg.vehicleName)

        val direct = PairingConfig.parse("https://carro.trycloudflare.com")
        assertNotNull(direct)
        assertEquals(ConnectionMode.DIRECT_HTTP, direct!!.mode)
        assertEquals("https://carro.trycloudflare.com", direct.directUrl)
    }

    @Test
    fun demoClient_mutatesVehicleStateForCommands() = runTest {
        val client = CarRemoteClient(prefs)
        client.sendVehicleCommand("DOORS_UNLOCK").getOrThrow()
        client.sendVehicleCommand("AC_MAX_COOL").getOrThrow()
        client.sendVehicleCommand("SUNROOF_OPEN").getOrThrow()
        client.controlCamera("sentry", false).getOrThrow()
        val bundle = client.fetchSyncBundle(includeSnapshot = true).getOrThrow()
        assertEquals(false, bundle.status.doorsLocked)
        assertEquals(true, bundle.status.acOn)
        assertEquals(17, bundle.status.acTargetTempC)
        assertEquals("OPEN", bundle.status.sunroofState)
        assertEquals(false, bundle.cameras.sentryArmed)
        assertNotNull(bundle.latestSnapshotJpeg)
    }

    @Test
    fun directHttpClient_fetchesBundleSnapshotRouteAndClipWithToken() = runTest {
        val mock = ServerSocket(0)
        val demoBundle = DemoDataFactory.buildInitialBundle()
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val fakeMp4 = byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        val routeSession = demoBundle.routes.first()
        val routePts = DemoDataFactory.demoRoutePoints(routeSession.id)
        try {
            prefs.connectionMode = ConnectionMode.DIRECT_HTTP
            prefs.directCarUrl = "http://127.0.0.1:${mock.localPort}"
            prefs.apiToken = "MYTOK"
            val client = CarRemoteClient(prefs)

            val headersSeen = mutableListOf<String>()
            val serverJob = async(Dispatchers.IO) {
                // 1) /api/sync/bundle
                mock.accept().use { s ->
                    headersSeen.add(readHttpRaw(s))
                    writeHttp(s, "application/json", demoBundle.toJson(false).toString().toByteArray())
                }
                // 2) /api/cameras/snapshot
                mock.accept().use { s ->
                    headersSeen.add(readHttpRaw(s))
                    writeHttp(s, "image/jpeg", fakeJpeg)
                }
                // 3) /api/action
                mock.accept().use { s ->
                    headersSeen.add(readHttpRaw(s))
                    writeHttp(s, "application/json", "{\"ok\":true,\"message\":\"Travado!\"}".toByteArray())
                }
                // 4) /api/clips/download
                mock.accept().use { s ->
                    headersSeen.add(readHttpRaw(s))
                    writeHttp(s, "video/mp4", fakeMp4)
                }
                // 5) /api/routes/detail
                mock.accept().use { s ->
                    headersSeen.add(readHttpRaw(s))
                    writeHttp(s, "application/json", RoutePointItem.exportToJson(routeSession, routePts).toByteArray())
                }
            }

            val b = client.fetchSyncBundle(false).getOrThrow()
            assertEquals(demoBundle.status.socPercent, b.status.socPercent)
            val snap = client.fetchLiveCameraSnapshot().getOrThrow()
            assertArrayEquals(fakeJpeg, snap)
            assertEquals("Travado!", client.sendVehicleCommand("DOORS_LOCK").getOrThrow())
            val outMp4 = File(context.cacheDir, "dl_test.mp4")
            client.downloadClip("test.mp4", outMp4).getOrThrow()
            assertArrayEquals(fakeMp4, outMp4.readBytes())
            val (rs, rp) = client.fetchRouteDetail(routeSession.id).getOrThrow()
            assertEquals(routeSession.id, rs.id)
            assertEquals(routePts.size, rp.size)

            serverJob.await()
            assertTrue(headersSeen.all { it.contains("X-SongPlus-Token: MYTOK") })
            outMp4.delete()
        } finally {
            mock.close()
        }
    }

    @Test
    fun cloudRelayClient_decodesBase64SnapshotAndReceivesCommandAck() = runTest {
        val mock = ServerSocket(0)
        val demoBundle = DemoDataFactory.buildInitialBundle()
        val fakeJpeg = byteArrayOf(10, 20, 30, 40)
        val jsonBundle = demoBundle.toJson(false).apply {
            put("latestSnapshotBase64", Base64.getEncoder().encodeToString(fakeJpeg))
        }.toString()
        try {
            prefs.connectionMode = ConnectionMode.CLOUD_RELAY
            prefs.cloudRelayUrl = "http://127.0.0.1:${mock.localPort}/songplus"
            prefs.apiToken = "CTOK"
            val client = CarRemoteClient(prefs)

            val serverJob = async(Dispatchers.IO) {
                // 1) GET telemetry
                mock.accept().use { s ->
                    readHttpRaw(s)
                    writeHttp(s, "application/json", jsonBundle.toByteArray())
                }
                // 2) POST command -> capture id
                var cmdId = ""
                mock.accept().use { s ->
                    val raw = readHttpRaw(s)
                    val body = raw.substringAfter("\n\n").ifBlank { raw.substringAfter("\r\n\r\n") }
                    cmdId = JSONObject(body).getString("id")
                    writeHttp(s, "application/json", "{\"ok\":true}".toByteArray())
                }
                // 3) GET command_ack
                mock.accept().use { s ->
                    readHttpRaw(s)
                    val ack = JSONObject().put("id", cmdId).put("message", "A/C Ligado pelo carro!").toString()
                    writeHttp(s, "application/json", ack.toByteArray())
                }
            }

            val b = client.fetchSyncBundle(true).getOrThrow()
            assertArrayEquals(fakeJpeg, b.latestSnapshotJpeg)
            val msg = client.sendVehicleCommand("AC_ON").getOrThrow()
            assertEquals("A/C Ligado pelo carro!", msg)
            serverJob.await()
        } finally {
            mock.close()
        }
    }

    @Test
    fun cacheRepo_exportManager_andAlertEvaluator_workCorrectly() {
        val cacheDir = File(context.cacheDir, "mob_cache_${System.nanoTime()}").apply { mkdirs() }
        val exportDir = File(context.cacheDir, "mob_exp_${System.nanoTime()}").apply { mkdirs() }
        try {
            val cache = MobileCacheRepository(cacheDir)
            val bundle = DemoDataFactory.buildInitialBundle()
            cache.saveBundle(bundle)
            val loaded = cache.loadBundle()
            assertNotNull(loaded)
            assertEquals(bundle.status.socPercent, loaded!!.status.socPercent)
            assertTrue(cache.cacheSummary().contains("MB"))

            val exporter = MobileExportManager(exportDir)
            val fullJson = exporter.buildFullJson(bundle)
            assertTrue(JSONObject(fullJson).has("autonomyHistory"))

            val tripsCsv = exporter.buildTripsAndChargesCsv(bundle)
            assertTrue(tripsCsv.startsWith("\uFEFF"))
            assertTrue(tripsCsv.contains("VIAGEM"))
            assertTrue(tripsCsv.contains("RECARGA"))

            val autoCsv = exporter.buildAutonomyHistoryCsv(bundle)
            assertTrue(autoCsv.startsWith("\uFEFF"))
            assertTrue(autoCsv.contains("autonomia_total_km"))

            val txt = exporter.buildExecutiveSummaryTxt(bundle, showKmPerLiter = true, showTpmsBar = true)
            assertTrue(txt.contains("BATERIA & AUTONOMIA"))
            assertTrue(txt.contains("TPMS"))

            val route = bundle.routes.first()
            val gpx = RoutePointItem.exportToGpx(route, DemoDataFactory.demoRoutePoints(route.id))
            assertTrue(gpx.contains("<gpx"))
            assertTrue(gpx.contains("<byd:slopePercent>"))

            // Alert evaluator transitions
            val prev = bundle.copy(status = bundle.status.copy(socPercent = 25, isCharging = true), clips = emptyList())
            val curr = bundle.copy(
                status = bundle.status.copy(socPercent = 18, isCharging = true),
                clips = listOf(ClipItem("SENTRY_1.mp4", "", 1000, 1000, true))
            )
            val events = AlertEvaluator.evaluate(prev, curr, true, 20, true, true)
            assertTrue(events.any { it.title.contains("Bateria baixa") })
            assertTrue(events.any { it.title.contains("Sentinela") })
        } finally {
            cacheDir.deleteRecursively()
            exportDir.deleteRecursively()
        }
    }

    private fun readHttpRaw(s: Socket): String {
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
        val len = headers.lineSequence()
            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(":")
            ?.trim()
            ?.toIntOrNull() ?: 0
        val body = if (len > 0) {
            val buf = ByteArray(len)
            var total = 0
            while (total < len) {
                val n = input.read(buf, total, len - total)
                if (n <= 0) break
                total += n
            }
            String(buf, 0, total, Charsets.UTF_8)
        } else ""
        return headers + "\n" + body
    }

    private fun writeHttp(s: Socket, contentType: String, body: ByteArray) {
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.UTF_8)
        s.getOutputStream().write(hdr + body)
        s.getOutputStream().flush()
    }
}
