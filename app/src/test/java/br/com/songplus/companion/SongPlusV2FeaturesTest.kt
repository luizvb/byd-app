package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.adb.AdbConnectionState
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.camera.MotionDetector
import br.com.songplus.companion.connected.HomeAssistantDiscovery
import br.com.songplus.companion.connected.LanBackupManager
import br.com.songplus.companion.connected.MqttClientLite
import br.com.songplus.companion.connected.ProximityEvent
import br.com.songplus.companion.connected.ProximityManager
import br.com.songplus.companion.connected.TelegramNotifier
import br.com.songplus.companion.connected.WebDashboardServer
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.DockRepository
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.LayoutContext
import br.com.songplus.companion.data.SplitPreset
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.SunroofState
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.data.WindowState
import br.com.songplus.companion.extras.BackupManager
import br.com.songplus.companion.extras.OtaUpdateChecker
import br.com.songplus.companion.extras.VoiceCommandResult
import br.com.songplus.companion.extras.VoiceCommandRouter
import br.com.songplus.companion.launcher.WidgetRepository
import br.com.songplus.companion.launcher.WidgetType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.json.JSONArray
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SongPlusV2FeaturesTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    private class FakeAdbClient(
        context: Context,
        private val responder: (String) -> ShellResult = { ShellResult(0, "ok") }
    ) : LocalAdbClient(context) {
        val commands = mutableListOf<String>()
        override suspend fun shell(command: String, host: String, port: Int): ShellResult {
            commands.add(command)
            return responder(command)
        }
    }

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        listOf(
            "song_plus_companion_prefs",
            "song_plus_launcher_widgets",
            "song_plus_profiles",
            "song_plus_split_presets",
            "song_plus_dock",
            "song_plus_trips_battery"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        prefs = AppPrefs(context)
    }

    @Test
    fun driverProfiles_switchAndApplyToPrefs() {
        val repo = DriverProfileRepository(context)
        val all = repo.loadAll()
        assertEquals(2, all.size)

        val p2 = repo.setActive("driver_2", prefs)
        assertNotNull(p2)
        assertEquals("Normal", prefs.driveMode)
        assertFalse(prefs.highRegenEnabled)
        assertEquals("Sport", prefs.steeringFeel)
        assertEquals("HEV", prefs.evHevMode)
        assertTrue(prefs.speedLimitAlertOff)
    }

    @Test
    fun contextualWidgets_andDockAndSplitPresets_persistSeparately() {
        val widgetRepo = WidgetRepository(context)
        assertEquals(7, widgetRepo.load(LayoutContext.PARKED).size)
        assertEquals(WidgetType.QUICK_SPLIT, widgetRepo.load(LayoutContext.DRIVING).first().type)
        assertEquals(WidgetType.TELEMETRY_TRIPS, widgetRepo.load(LayoutContext.CHARGING).first().type)

        val splitRepo = SplitPresetRepository(context)
        assertEquals(3, splitRepo.loadAll().size)
        splitRepo.addOrUpdate(SplitPreset(id = "custom_1", name = "Viagem", app1Pkg = "com.waze", app2Pkg = "com.netflix.mediaclient", ratioPercent = 75))
        assertEquals(4, splitRepo.loadAll().size)

        val dockRepo = DockRepository(context)
        val dock = dockRepo.loadAll()
        assertEquals(6, dock.size)
        dock[0].label = "Waze Nav"
        dockRepo.saveAll(dock)
        assertEquals("Waze Nav", dockRepo.loadAll().first().label)
    }

    @Test
    fun bodyControls_hotDayStart_andWifiOn_workWithParkGuard() = runTest {
        val store = VehicleStateStore()
        prefs.applyOnlyInPark = true
        prefs.parkCheckCmd = "echo gear=P"
        prefs.hotDayTempThresholdC = 28
        prefs.setCommand("WINDOWS_VENT", "cmd win vent")
        prefs.setCommand("SUNROOF_OPEN", "cmd sunroof open")
        prefs.setCommand("DOORS_LOCK", "cmd lock")

        val fakeAdb = FakeAdbClient(context) { cmd ->
            val markers = Regex("""echo\s+@@(W\d+)""").findAll(cmd).map { it.groupValues[1] }.toList()
            when {
                cmd == "echo gear=P" -> ShellResult(0, "gear=P")
                markers.isNotEmpty() -> ShellResult(
                    0,
                    markers.joinToString("\n") { "@@$it\nResult: Parcel(00000000 00000001   '........')" }
                )
                cmd.contains("autoservice 6") -> ShellResult(0, "Result: Parcel(00000000 00000001   '........')")
                else -> ShellResult(0, "done")
            }
        }
        val controller = BydVehicleController(fakeAdb, prefs, store)

        assertTrue(controller.executeAction(VehicleAction.WINDOWS_VENT).success)
        assertEquals(WindowState.VENTED, store.current.windowsState)
        assertTrue(controller.executeAction(VehicleAction.SUNROOF_OPEN).success)
        assertEquals(SunroofState.OPEN, store.current.sunroofState)
        assertTrue(controller.executeAction(VehicleAction.DOORS_LOCK).success)
        assertTrue(store.current.doorsLocked)
        assertTrue(controller.executeAction(VehicleAction.TRUNK_TOGGLE).success)
        assertTrue(store.current.trunkOpen)

        var hotDaySpeech = ""
        controller.onCustomSpeech = { hotDaySpeech = it }
        val hotDay = controller.runHotDayStart(outsideTempC = 32)
        assertTrue(hotDay.success)
        assertTrue(hotDay.summary.contains("60s"))
        assertTrue(hotDay.summary.contains("bancos ventilados"))
        assertTrue(hotDaySpeech.contains("bancos dianteiros"))
        assertTrue(store.current.acMaxCool)
        assertEquals(2, store.current.seatVentLevel)
        assertEquals(0, store.current.seatHeatLevel)
        assertEquals(2, store.current.seatPassVentLevel)
        assertEquals(0, store.current.seatPassHeatLevel)
        assertTrue(
            fakeAdb.commands.any {
                it.contains("1125122064 i32 3") && it.contains("1125122072 i32 3")
            }
        )

        assertTrue(controller.ensureWifiEnabled().isSuccess)
        assertTrue(fakeAdb.commands.contains("svc wifi enable"))

        // Now simulate car in D -> Hot Day Start must abort
        val drivingAdb = FakeAdbClient(context) { cmd ->
            if (cmd == "echo gear=P") ShellResult(0, "gear=D") else ShellResult(0, "ok")
        }
        val drivingController = BydVehicleController(drivingAdb, prefs, store)
        val aborted = drivingController.runHotDayStart(outsideTempC = 35)
        assertFalse(aborted.success)
        assertTrue(aborted.summary.contains("abortado"))
    }

    @Test
    fun tripAndBattery_calculatesSavingsAndSohOn18_3Kwh() {
        val repo = TripAndBatteryRepository(context, prefs)
        val trip = repo.logTrip(distanceKm = 50f, durationMin = 55, electricKwh = 7.0f, fuelLiters = 0f)
        // Baseline gas: (50/11.5)*6.10 = 26.52; electric: 7.0*0.85 = 5.95; savings ~20.57
        assertTrue(trip.savingsVsGasBrl > 19f && trip.savingsVsGasBrl < 22f)

        val charge = repo.logCharge("AC", startSoc = 10, endSoc = 100, kwhAdded = 15.65f)
        assertTrue(charge.costBrl > 13f)
        val soh = repo.getLastSohPercent()
        assertNotNull(soh)
        // 15.65 / 0.90 = 17.388 kWh -> 17.388 / 18.3 = 95.0%
        assertEquals(95.0f, soh!!, 0.5f)
    }

    @Test
    fun motionDetector_andDashcamSentry_preserveSentryClipsAndRespectLowBattery() {
        val prev = ByteArray(100) { 10 }
        val curr = ByteArray(100) { if (it < 10) 100 else 10 } // 10% pixels changed
        val diff = MotionDetector.computeFrameDiffPercent(prev, curr)
        assertEquals(10f, diff, 0.01f)
        assertTrue(MotionDetector.isMotionTriggered(diff, 3.5f))

        val tempDir = File(context.cacheDir, "test_clips_${System.nanoTime()}").apply { mkdirs() }
        try {
            prefs.sentryEnabled = true
            prefs.sentryMinBatteryPercent = 20
            prefs.sentryMotionThresholdPercent = 3.5f
            val mgr = DashcamSentryManager(context, prefs, tempDir)

            // Should pause at 18% SoC
            assertTrue(mgr.shouldPauseForLowBattery(18))
            assertFalse(mgr.handleMotionFrame(prev, curr, socPercent = 18))

            // Should record at 65% SoC
            assertTrue(mgr.handleMotionFrame(prev, curr, socPercent = 65))
            assertEquals(1, mgr.listClips().count { it.isSentry })

            // Ring buffer pruning deletes loop clips first and preserves sentry clip
            mgr.createClip(isSentry = false, label = "loop1", payloadBytes = ByteArray(2000))
            mgr.createClip(isSentry = false, label = "loop2", payloadBytes = ByteArray(2000))
            val deleted = mgr.pruneOldClipsBytes(maxBytes = 2500)
            assertTrue(deleted >= 1)
            assertEquals(1, mgr.listClips().count { it.isSentry })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun webDashboardServer_servesHtmlStatusClipsAndActions() = runTest {
        val store = VehicleStateStore()
        val tempDir = File(context.cacheDir, "web_clips_${System.nanoTime()}").apply { mkdirs() }
        val dashcam = DashcamSentryManager(context, prefs, tempDir)
        dashcam.createClip(isSentry = true, label = "evt", payloadBytes = byteArrayOf(1, 2, 3))

        var lastCmd = ""
        val server = WebDashboardServer(
            store,
            dashcam,
            onAction = { cmd ->
                lastCmd = cmd
                "OK:$cmd"
            }
        )
        try {
            val port = server.start(0).getOrThrow()
            val html = httpGet("http://127.0.0.1:$port/")
            assertTrue(html.contains("BYD Song Plus DM-i"))

            val status = JSONObject(httpGet("http://127.0.0.1:$port/api/status"))
            assertEquals(store.current.socPercent, status.getInt("socPercent"))
            assertEquals(1, status.getInt("clipsCount"))

            val clips = JSONArray(httpGet("http://127.0.0.1:$port/api/clips"))
            assertEquals(1, clips.length())

            val actResp = JSONObject(httpPost("http://127.0.0.1:$port/api/action?cmd=SUNROOF_OPEN"))
            assertTrue(actResp.getBoolean("ok"))
            assertEquals("SUNROOF_OPEN", lastCmd)
            assertEquals("OK:SUNROOF_OPEN", actResp.getString("message"))
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun telegramNotifier_postsJsonToMockEndpoint() = runTest {
        val mock = ServerSocket(0)
        var captured = ""
        try {
            val serverJob = async(Dispatchers.IO) {
                mock.accept().use { s ->
                    val input = s.getInputStream().bufferedReader(Charsets.UTF_8)
                    val headers = StringBuilder()
                    var contentLen = 0
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        headers.appendLine(line)
                        if (line.startsWith("Content-Length:", true)) {
                            contentLen = line.substringAfter(":").trim().toIntOrNull() ?: 0
                        }
                    }
                    val bodyChars = CharArray(contentLen)
                    if (contentLen > 0) input.read(bodyChars)
                    captured = headers.toString() + "\n" + String(bodyChars)
                    val resp = "{\"ok\":true}"
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${resp.length}\r\n\r\n$resp".toByteArray())
                    s.getOutputStream().flush()
                }
            }
            prefs.telegramBotToken = "TEST_TOKEN"
            prefs.telegramChatId = "12345"
            val notifier = TelegramNotifier(prefs, baseUrl = "http://127.0.0.1:${mock.localPort}")
            val res = notifier.sendMessage("Sentinela disparado!")
            serverJob.await()
            assertTrue(res.isSuccess)
            assertTrue(captured.contains("/botTEST_TOKEN/sendMessage"))
            assertTrue(captured.contains("Sentinela disparado!"))
        } finally {
            mock.close()
        }
    }

    @Test
    fun mqttClientLite_andHomeAssistantDiscovery_exchangeValidPackets() = runTest {
        val payloads = HomeAssistantDiscovery.buildDiscoveryPayloads("songplus")
        assertTrue(payloads.containsKey("homeassistant/sensor/songplus_soc/config"))
        assertTrue(payloads.containsKey("homeassistant/sensor/songplus_sunroof/config"))
        assertEquals(8, payloads.size)

        val broker = ServerSocket(0)
        var connectPacketType = 0
        var publishBytes = ByteArray(0)
        try {
            val brokerJob = async(Dispatchers.IO) {
                broker.accept().use { s ->
                    val inp = s.getInputStream()
                    val out = s.getOutputStream()
                    val buf = ByteArray(512)
                    val n1 = inp.read(buf)
                    if (n1 > 0) connectPacketType = buf[0].toInt() and 0xFF
                    // Send MQTT CONNACK
                    out.write(byteArrayOf(0x20, 0x02, 0x00, 0x00))
                    out.flush()
                    val baos = ByteArrayOutputStream()
                    val n2 = inp.read(buf)
                    if (n2 > 0) baos.write(buf, 0, n2)
                    publishBytes = baos.toByteArray()
                }
            }
            val client = MqttClientLite("127.0.0.1", broker.localPort, "songplus_test")
            assertTrue(client.connect().isSuccess)
            assertTrue(client.publish("songplus/state", "{\"socPercent\":84}").isSuccess)
            client.disconnect()
            brokerJob.await()

            assertEquals(0x10, connectPacketType)
            assertTrue(String(publishBytes, Charsets.UTF_8).contains("songplus/state"))
            assertTrue(String(publishBytes, Charsets.UTF_8).contains("socPercent"))
        } finally {
            broker.close()
        }
    }

    @Test
    fun proximityManager_enforcesTrustedMacAndHysteresis() {
        prefs.proximityEnabled = true
        prefs.proximityTrustedMacs = "AA:BB:CC:DD:EE:FF"
        prefs.proximityUnlockRssi = -68
        prefs.proximityLockRssi = -85

        // Conservative default: allowUnlock = false, windowSize = 3, minDwellMs = 3_000L
        val safePm = ProximityManager(prefs)
        assertEquals(ProximityEvent.NONE, safePm.onReading("11:22:33:44:55:66", -50, nowMs = 1_000L))
        assertEquals(ProximityEvent.NONE, safePm.onReading("aa:bb:cc:dd:ee:ff", -62, nowMs = 2_000L))
        assertEquals(ProximityEvent.NONE, safePm.onReading("aa:bb:cc:dd:ee:ff", -61, nowMs = 3_000L))
        assertEquals(ProximityEvent.NONE, safePm.onReading("aa:bb:cc:dd:ee:ff", -60, nowMs = 4_000L))
        // Even after dwell, default conservative mode does not auto-unlock; offers safe alert instead
        assertEquals(ProximityEvent.NONE, safePm.onReading("aa:bb:cc:dd:ee:ff", -60, nowMs = 8_000L))
        assertTrue(safePm.shouldAlertApproach("aa:bb:cc:dd:ee:ff", -60, nowMs = 8_500L))

        // Departure lock triggers after smoothing window + dwell
        assertEquals(ProximityEvent.NONE, safePm.onReading("AA:BB:CC:DD:EE:FF", -90, nowMs = 10_000L))
        assertEquals(ProximityEvent.NONE, safePm.onReading("AA:BB:CC:DD:EE:FF", -91, nowMs = 11_000L))
        assertEquals(ProximityEvent.NONE, safePm.onReading("AA:BB:CC:DD:EE:FF", -92, nowMs = 12_000L))
        assertEquals(ProximityEvent.LOCK, safePm.onReading("AA:BB:CC:DD:EE:FF", -92, nowMs = 16_000L))

        // Explicit opt-in allowUnlock = true enforces smoothing, dwell, deadband hysteresis, and cooldown
        val optInPm = ProximityManager(prefs, windowSize = 3, minDwellMs = 3_000L, cooldownMs = 15_000L, allowUnlock = true)
        assertEquals(ProximityEvent.NONE, optInPm.onReading("aa:bb:cc:dd:ee:ff", -62, nowMs = 1_000L))
        assertEquals(ProximityEvent.NONE, optInPm.onReading("aa:bb:cc:dd:ee:ff", -62, nowMs = 2_000L))
        assertEquals(ProximityEvent.NONE, optInPm.onReading("aa:bb:cc:dd:ee:ff", -62, nowMs = 3_000L))
        assertEquals(ProximityEvent.UNLOCK, optInPm.onReading("aa:bb:cc:dd:ee:ff", -62, nowMs = 7_000L))
        // Deadband hysteresis: -75 should NOT lock or re-unlock
        assertEquals(ProximityEvent.NONE, optInPm.onReading("AA:BB:CC:DD:EE:FF", -75, nowMs = 30_000L))
        assertEquals(ProximityEvent.NONE, optInPm.onReading("AA:BB:CC:DD:EE:FF", -75, nowMs = 31_000L))
        assertEquals(ProximityEvent.NONE, optInPm.onReading("AA:BB:CC:DD:EE:FF", -75, nowMs = 35_000L))
        assertEquals(ProximityEvent.NONE, optInPm.onReading("AA:BB:CC:DD:EE:FF", -90, nowMs = 40_000L))
        assertEquals(ProximityEvent.NONE, optInPm.onReading("AA:BB:CC:DD:EE:FF", -90, nowMs = 41_000L))
        assertEquals(ProximityEvent.NONE, optInPm.onReading("AA:BB:CC:DD:EE:FF", -90, nowMs = 42_000L))
        assertEquals(ProximityEvent.LOCK, optInPm.onReading("AA:BB:CC:DD:EE:FF", -90, nowMs = 46_000L))
    }

    @Test
    fun lanBackup_voiceRouter_backupManager_andOtaChecker() = runTest {
        // LAN Backup
        prefs.homeWifiSsid = "MinhaCasa5G"
        val lan = LanBackupManager(prefs)
        assertTrue(lan.isOnHomeWifi("\"minhacasa5g\""))
        assertFalse(lan.isOnHomeWifi("OutroWiFi"))

        val lanServer = ServerSocket(0)
        try {
            val job = async(Dispatchers.IO) {
                lanServer.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    var len = 0
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", true)) len = line.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                    if (len > 0) r.read(CharArray(len))
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray())
                    s.getOutputStream().flush()
                }
            }
            val uploadRes = lan.uploadBackup("http://127.0.0.1:${lanServer.localPort}/backup", "{\"ok\":true}")
            job.await()
            assertEquals(200, uploadRes.getOrNull())
        } finally {
            lanServer.close()
        }

        // Voice Command Router (PT-BR)
        assertEquals(VehicleAction.SUNROOF_OPEN, (VoiceCommandRouter.route("Abrir teto solar") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.WINDOWS_VENT, (VoiceCommandRouter.route("Fresta nos vidros") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.DRIVE_MODE_ECO, (VoiceCommandRouter.route("Ativar modo eco") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.TRUNK_TOGGLE, (VoiceCommandRouter.route("Abrir porta-malas") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.AC_MAX_COOL, (VoiceCommandRouter.route("Tá calor") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.AC_MAX_COOL, (VoiceCommandRouter.route("Refrigerar no máximo") as VoiceCommandResult.Action).action)
        assertTrue(VoiceCommandRouter.route("Abrir Waze e YouTube") is VoiceCommandResult.Split)
        assertTrue((VoiceCommandRouter.route("Ativar bass") as VoiceCommandResult.BassToggle).enabled)
        assertTrue((VoiceCommandRouter.route("Ligar sentinela") as VoiceCommandResult.SentryToggle).enabled)

        // BackupManager strips shell commands on export and blocks untrusted command import by default
        prefs.ecoModeCmd = "cmd eco saved"
        val widgetRepo = WidgetRepository(context)
        val profileRepo = DriverProfileRepository(context)
        val splitRepo = SplitPresetRepository(context)
        val dockRepo = DockRepository(context)
        val tripRepo = TripAndBatteryRepository(context, prefs)
        val backup = BackupManager(context, prefs, widgetRepo, profileRepo, splitRepo, dockRepo, tripRepo)
        val exported = backup.exportAllJson()
        val exportedPrefs = JSONObject(exported).getJSONObject("prefs")
        assertFalse(exportedPrefs.has("eco_mode_cmd"))
        assertFalse(exportedPrefs.has("custom_commands_json"))

        // Import preserves existing local shell command and ignores injected *_cmd keys
        val crafted = JSONObject(exported).apply {
            getJSONObject("prefs").put("eco_mode_cmd", JSONObject().put("t", "String").put("v", "untrusted_cmd"))
        }.toString()
        assertTrue(backup.importAllJson(crafted).isSuccess)
        assertEquals("cmd eco saved", prefs.ecoModeCmd)

        // OTA Checker semver + HTTP mock
        assertTrue(OtaUpdateChecker.compareSemver("2.0.0", "v2.1.0") < 0)
        assertEquals(0, OtaUpdateChecker.compareSemver("2.0.0", "2.0.0"))
        assertTrue(OtaUpdateChecker.compareSemver("2.2.0", "2.1.9") > 0)

        val otaServer = ServerSocket(0)
        try {
            val otaJob = async(Dispatchers.IO) {
                otaServer.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val body = "{\"tag_name\":\"v2.3.0\",\"html_url\":\"https://example.com/r\",\"body\":\"Novidades\"}"
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                    s.getOutputStream().flush()
                }
            }
            val otaRes = OtaUpdateChecker.checkLatest("http://127.0.0.1:${otaServer.localPort}/latest", "2.0.0").getOrThrow()
            otaJob.await()
            assertTrue(otaRes.hasUpdate)
            assertEquals("2.3.0", otaRes.latestVersion)
        } finally {
            otaServer.close()
        }
    }

    @Test
    fun autoserviceBridge_parsesParcelsAndReadsLiveTelemetry() = runTest {
        // Test int parcel parsing & BYD sentinels
        assertEquals(1, br.com.songplus.companion.automation.BydAutoserviceBridge.parseParcelInt("Result: Parcel(00000000 00000001   '........')"))
        assertEquals(null, br.com.songplus.companion.automation.BydAutoserviceBridge.parseParcelInt("Result: Parcel(00000000 0000ffff   '........')")) // 65535 sentinel
        assertEquals(null, br.com.songplus.companion.automation.BydAutoserviceBridge.parseParcelInt("Result: Parcel(00000000 ffffd8e3   '........')")) // -10013 sentinel
        assertEquals("P", br.com.songplus.companion.automation.BydAutoserviceBridge.decodeGear(1))
        assertEquals("D", br.com.songplus.companion.automation.BydAutoserviceBridge.decodeGear(4))

        // Test IEEE-754 double parcel (76.5 = 0x4053200000000000 -> low=00000000, high=40532000)
        val doubleParcel = "Result: Parcel(00000000 00000000 40532000   '............')"
        assertEquals(76.5, br.com.songplus.companion.automation.BydAutoserviceBridge.parseParcelNumber(doubleParcel)!!, 0.01)

        // End-to-end live telemetry reading over fake ADB (with realistic @@key batch framing)
        val fakeAdb = FakeAdbClient(context) { cmd ->
            when {
                cmd.contains("@@gear") -> ShellResult(
                    0,
                    """
                    @@gear
                    Result: Parcel(00000000 00000001   '........')
                    @@soc
                    $doubleParcel
                    @@evRange
                    Result: Parcel(00000000 00000058   '........')
                    @@chg
                    Result: Parcel(00000000 00000000   '........')
                    """.trimIndent()
                )
                cmd.contains("@@proto") -> ShellResult(0, "@@proto\nCANFD")
                cmd.contains("key_eco_sport_state") -> ShellResult(0, "@@ecoSet\n1")
                cmd.contains("555745336") -> ShellResult(0, "Result: Parcel(00000000 00000001   '........')") // Gear P
                cmd.contains("1246777400") -> ShellResult(0, doubleParcel) // SoC 76.5%
                cmd.contains("1246765118") -> ShellResult(0, "Result: Parcel(00000000 00000058   '........')") // Range 88 km
                cmd.contains("876609560") -> ShellResult(0, "Result: Parcel(00000000 00000000   '........')") // Not charging
                else -> ShellResult(0, "Result: Parcel(00000000 0000ffff   '........')")
            }
        }
        val store = VehicleStateStore()
        val controller = BydVehicleController(fakeAdb, prefs, store)
        val live = controller.refreshLiveTelemetry()

        assertEquals(76, live.socPercent)
        assertEquals(88, live.evRangeKm)
        assertEquals("P", live.gear)
        assertEquals(false, live.isCharging)
        assertEquals(76, store.current.socPercent)
        assertEquals(88, store.current.evRangeKm)
        assertTrue(store.current.telemetryLive)

        // When telemetry subsequently returns nothing (e.g. ADB dropped), telemetryLive flips false
        val offlineAdb = FakeAdbClient(context) {
            ShellResult(-1, "", "ADB desativado")
        }
        val offlineController = BydVehicleController(offlineAdb, prefs, store)
        offlineController.refreshLiveTelemetry()
        assertFalse(store.current.telemetryLive)
    }

    @Test
    fun localAdbClient_tracksRealtimeConnectionStateAndFastFailsWhenPortClosed() = runTest {
        val client = LocalAdbClient(context)
        val unusedPort = ServerSocket(0).use { it.localPort }

        assertTrue(client.connectionState.value is AdbConnectionState.Disconnected)

        // Mark disconnected updates state immediately
        client.markDisconnected("127.0.0.1", unusedPort, "ADB desativado")
        val disc = client.connectionState.value as AdbConnectionState.Disconnected
        assertEquals("127.0.0.1", disc.host)
        assertEquals(unusedPort, disc.port)
        assertEquals("ADB desativado", disc.reason)

        // Shell fast-fails on closed port without staying stuck in Connecting
        val res = client.shell("echo ok", "127.0.0.1", unusedPort)
        assertFalse(res.isSuccess)
        assertTrue(client.connectionState.value is AdbConnectionState.Disconnected)
        assertFalse(client.isConnected())

        // checkHealth returns false when disconnected
        assertFalse(client.checkHealth("127.0.0.1", unusedPort))
        client.close()
        assertTrue(client.connectionState.value is AdbConnectionState.Disconnected)
    }

    private suspend fun httpGet(url: String): String = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
        }
        try {
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun httpPost(url: String): String = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 5000
        }
        try {
            conn.outputStream.use { it.write(ByteArray(0)) }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
