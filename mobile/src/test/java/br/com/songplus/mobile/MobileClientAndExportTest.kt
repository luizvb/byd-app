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
import org.junit.Assert.assertFalse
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

    @Test
    fun clipValidation_streamUrl_andAtomicDownloadRejectBadPayloads() = runTest {
        val tempDir = File(context.cacheDir, "mp4_val_${System.nanoTime()}").apply { mkdirs() }
        val mock = ServerSocket(0)
        try {
            // Filename filtering
            assertTrue(CarRemoteClient.isTempOrIncompleteClipName("LOOP_1.mp4.tmp"))
            assertTrue(CarRemoteClient.isTempOrIncompleteClipName("LOOP_1.mp4.part"))
            assertTrue(CarRemoteClient.isTempOrIncompleteClipName("notes.txt"))
            assertTrue(!CarRemoteClient.isTempOrIncompleteClipName("SENTRY_1.mp4"))

            // Extra metadata registry
            val metaArr = org.json.JSONArray().put(
                JSONObject()
                    .put("name", "SENTRY_AUDIO.mp4")
                    .put("isValidMp4", true)
                    .put("hasAudio", true)
                    .put("durationMs", 15_000L)
            )
            CarRemoteClient.captureClipExtraMeta(metaArr)
            val meta = CarRemoteClient.getClipExtraMeta("SENTRY_AUDIO.mp4")
            assertNotNull(meta)
            assertEquals(true, meta!!.hasAudio)
            assertEquals(true, meta.isValidMp4)
            assertEquals(15_000L, meta.durationMs)
            assertEquals("00:15", CarRemoteClient.formatDurationMs(meta.durationMs))

            // Valid synthetic MP4 with ftyp + moov(mvhd + vide + soun) + mdat
            val validFile = File(tempDir, "valid.mp4")
            validFile.writeBytes(buildSyntheticMp4(durationMs = 12_000, includeMoov = true, includeAudio = true))
            val validCheck = CarRemoteClient.validateMp4File(validFile)
            assertTrue(validCheck.isValidHeader)
            assertTrue(validCheck.isPlayable)
            assertTrue(validCheck.hasVideo)
            assertTrue(validCheck.hasAudio)
            assertEquals(12_000L, validCheck.durationMs)

            // Truncated MP4 with ftyp + mdat but no moov
            val noMoovFile = File(tempDir, "no_moov.mp4")
            noMoovFile.writeBytes(buildSyntheticMp4(durationMs = 0, includeMoov = false, includeAudio = false))
            val noMoovCheck = CarRemoteClient.validateMp4File(noMoovFile)
            assertTrue(!noMoovCheck.isValidHeader)
            assertTrue(!noMoovCheck.isPlayable)

            // MP4 with ftyp + moov but missing mdat
            val noMdatFile = File(tempDir, "no_mdat.mp4")
            noMdatFile.writeBytes(buildSyntheticMp4(durationMs = 5_000, includeMoov = true, includeAudio = false, includeMdat = false))
            val noMdatCheck = CarRemoteClient.validateMp4File(noMdatFile)
            assertTrue(!noMdatCheck.isPlayable)
            assertTrue(!noMdatCheck.hasMdat)

            // Stream URL includes inline=1 and token
            prefs.connectionMode = ConnectionMode.DIRECT_HTTP
            prefs.directCarUrl = "http://127.0.0.1:${mock.localPort}"
            prefs.apiToken = "TKN 1"
            val client = CarRemoteClient(prefs)
            val streamUrl = client.buildClipStreamUrl("LOOP 1.mp4")
            assertNotNull(streamUrl)
            assertTrue(streamUrl!!.contains("inline=1"))
            assertTrue(streamUrl.contains("token=TKN+1"))

            // Reject HTML error page and truncated Content-Length without leaving cached file behind
            val serverJob = async(Dispatchers.IO) {
                mock.accept().use { s ->
                    readHttpRaw(s)
                    writeHttp(s, "text/html; charset=utf-8", "<html>error</html>".toByteArray())
                }
                mock.accept().use { s ->
                    readHttpRaw(s)
                    val hdr = "HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nContent-Length: 100\r\n\r\n".toByteArray()
                    s.getOutputStream().write(hdr + byteArrayOf(0, 0, 0, 16, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()))
                    s.getOutputStream().flush()
                }
            }
            val htmlDest = File(tempDir, "html_err.mp4")
            assertTrue(client.downloadClip("html_err.mp4", htmlDest).isFailure)
            assertTrue(!htmlDest.exists())
            assertTrue(!File(tempDir, "html_err.mp4.part").exists())

            val truncDest = File(tempDir, "trunc.mp4")
            assertTrue(client.downloadClip("trunc.mp4", truncDest).isFailure)
            assertTrue(!truncDest.exists())
            assertTrue(!File(tempDir, "trunc.mp4.part").exists())
            serverJob.await()
        } finally {
            mock.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun demoClient_maxCoolActivatesBothSeatsCoolingAndClearsHeat() = runTest {
        val client = CarRemoteClient(prefs)
        client.sendVehicleCommand("SEAT_HEAT_DRIVER_2").getOrThrow()
        client.sendVehicleCommand("SEAT_HEAT_PASSENGER_2").getOrThrow()
        val msg = client.sendVehicleCommand("AC_MAX_COOL").getOrThrow()
        assertTrue(msg.contains("MAX COOL"))

        val status = client.fetchSyncBundle(includeSnapshot = false).getOrThrow().status
        assertTrue(status.acOn)
        assertTrue(status.acMaxCool)
        assertEquals(17, status.acTargetTempC)
        assertEquals(7, status.acFanLevel)
        assertEquals(2, status.seatVentLevel)
        assertEquals(2, status.seatPassVentLevel)
        assertEquals(0, status.seatHeatLevel)
        assertEquals(0, status.seatPassHeatLevel)
    }

    @Test
    fun geminiKeyManagement_worksInDemoAndDirectHttpModes() = runTest {
        // 1) Demo mode
        prefs.connectionMode = ConnectionMode.DEMO
        val demoClient = CarRemoteClient(prefs)
        val initial = demoClient.fetchGeminiKeyStatus().getOrThrow()
        assertTrue(initial.configured)
        assertEquals("AIza••••DEMO", initial.masked)

        assertTrue(demoClient.updateGeminiApiKey("short").isFailure)

        val demoSecret = "AIzaSyMobileDemoKey_44556677"
        val updateMsg = demoClient.updateGeminiApiKey(demoSecret).getOrThrow()
        assertFalse(updateMsg.contains(demoSecret))
        val afterUpdate = demoClient.fetchGeminiKeyStatus().getOrThrow()
        assertTrue(afterUpdate.configured)
        assertEquals("AIza••••6677", afterUpdate.masked)

        val clearMsg = demoClient.clearGeminiApiKey().getOrThrow()
        assertTrue(clearMsg.isNotBlank())
        val afterClear = demoClient.fetchGeminiKeyStatus().getOrThrow()
        assertFalse(afterClear.configured)
        assertEquals("Não configurada", afterClear.masked)

        // 2) Direct HTTP mode against mock LAN server
        val mock = ServerSocket(0)
        val lanSecret = "AIzaSyDirectLanKey_99887766"
        val rawRequests = mutableListOf<String>()
        try {
            prefs.connectionMode = ConnectionMode.DIRECT_HTTP
            prefs.directCarUrl = "http://127.0.0.1:${mock.localPort}"
            prefs.apiToken = "LANKEY"
            val directClient = CarRemoteClient(prefs)

            val serverJob = async(Dispatchers.IO) {
                // 1) GET /api/config/gemini-key
                mock.accept().use { s ->
                    rawRequests.add(readHttpRaw(s))
                    val resp = JSONObject()
                        .put("ok", true)
                        .put("configured", true)
                        .put("savedInDevice", true)
                        .put("masked", "AIza••••1111")
                        .toString()
                    writeHttp(s, "application/json", resp.toByteArray(Charsets.UTF_8))
                }
                // 2) POST /api/config/gemini-key (update)
                mock.accept().use { s ->
                    rawRequests.add(readHttpRaw(s))
                    val resp = JSONObject()
                        .put("ok", true)
                        .put("configured", true)
                        .put("masked", "AIza••••7766")
                        .put("message", "Chave Gemini atualizada no carro com sucesso.")
                        .toString()
                    writeHttp(s, "application/json", resp.toByteArray(Charsets.UTF_8))
                }
                // 3) POST /api/config/gemini-key (clear)
                mock.accept().use { s ->
                    rawRequests.add(readHttpRaw(s))
                    val resp = JSONObject()
                        .put("ok", true)
                        .put("configured", false)
                        .put("masked", "Não configurada")
                        .put("message", "Chave Gemini removida do carro.")
                        .toString()
                    writeHttp(s, "application/json", resp.toByteArray(Charsets.UTF_8))
                }
            }

            val st = directClient.fetchGeminiKeyStatus().getOrThrow()
            assertTrue(st.configured)
            assertEquals("AIza••••1111", st.masked)

            val directUpdateMsg = directClient.updateGeminiApiKey(lanSecret).getOrThrow()
            assertTrue(directUpdateMsg.contains("atualizada"))
            assertFalse(directUpdateMsg.contains(lanSecret))

            val directClearMsg = directClient.clearGeminiApiKey().getOrThrow()
            assertTrue(directClearMsg.contains("removida"))

            serverJob.await()
            assertEquals(3, rawRequests.size)
            assertTrue(rawRequests[0].startsWith("GET /api/config/gemini-key"))
            assertTrue(rawRequests[1].startsWith("POST /api/config/gemini-key"))
            assertTrue(rawRequests[1].contains(lanSecret))
            assertTrue(rawRequests[2].startsWith("POST /api/config/gemini-key"))
            assertTrue(rawRequests[2].contains("\"clear\":true"))
            assertTrue(rawRequests.all { it.contains("X-SongPlus-Token: LANKEY") })
        } finally {
            mock.close()
        }
    }

    private fun buildBox(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        val out = ByteArray(total)
        out[0] = ((total shr 24) and 0xFF).toByte()
        out[1] = ((total shr 16) and 0xFF).toByte()
        out[2] = ((total shr 8) and 0xFF).toByte()
        out[3] = (total and 0xFF).toByte()
        val tb = type.toByteArray(Charsets.US_ASCII)
        System.arraycopy(tb, 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun buildSyntheticMp4(
        durationMs: Int,
        includeMoov: Boolean,
        includeAudio: Boolean,
        includeMdat: Boolean = true
    ): ByteArray {
        val ftyp = buildBox("ftyp", "isom\u0000\u0000\u0002\u0000isom".toByteArray(Charsets.US_ASCII))
        val mdat = if (includeMdat) buildBox("mdat", byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)) else ByteArray(0)
        if (!includeMoov) return ftyp + mdat

        val mvhdPayload = ByteArray(24)
        // version=0, timescale=1000 at offset 12, duration=durationMs at offset 16
        mvhdPayload[14] = 0x03.toByte()
        mvhdPayload[15] = 0xE8.toByte()
        mvhdPayload[16] = ((durationMs shr 24) and 0xFF).toByte()
        mvhdPayload[17] = ((durationMs shr 16) and 0xFF).toByte()
        mvhdPayload[18] = ((durationMs shr 8) and 0xFF).toByte()
        mvhdPayload[19] = (durationMs and 0xFF).toByte()
        val mvhd = buildBox("mvhd", mvhdPayload)

        fun trakFor(handler: String): ByteArray {
            val hdlrPayload = ByteArray(16)
            val hb = handler.toByteArray(Charsets.US_ASCII)
            System.arraycopy(hb, 0, hdlrPayload, 8, 4)
            val hdlr = buildBox("hdlr", hdlrPayload)
            val mdia = buildBox("mdia", hdlr)
            return buildBox("trak", mdia)
        }

        val moovPayload = mvhd + trakFor("vide") + (if (includeAudio) trakFor("soun") else ByteArray(0))
        val moov = buildBox("moov", moovPayload)
        return ftyp + moov + mdat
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
