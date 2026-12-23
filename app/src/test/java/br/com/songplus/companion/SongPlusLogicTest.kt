package br.com.songplus.companion

import android.content.ComponentName
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.launcher.WidgetInstance
import br.com.songplus.companion.launcher.WidgetRepository
import br.com.songplus.companion.launcher.WidgetType
import br.com.songplus.companion.split.FreeformSplitManager
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29]) // Android 10 = DiLink 3.0 (13.1.32.2608)
class SongPlusLogicTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    private class FakeAdbClient(
        context: Context,
        private val responder: (String) -> ShellResult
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
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("song_plus_launcher_widgets", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = AppPrefs(context)
    }

    @Test
    fun appPrefs_clampsRangesAndPersistsWidgetStates() {
        prefs.splitRatioPercent = 95
        assertEquals(80, prefs.splitRatioPercent)

        prefs.splitRatioPercent = 10
        assertEquals(30, prefs.splitRatioPercent)

        prefs.bassBoostStrength = 1500
        assertEquals(1000, prefs.bassBoostStrength)

        prefs.loudnessGainMb = -200
        assertEquals(0, prefs.loudnessGainMb)

        prefs.driveMode = "Sport"
        prefs.laneKeepEnabled = true
        prefs.speedLimitAlertOff = true
        prefs.fatigueAlertOff = true
        assertEquals("Sport", prefs.driveMode)
        assertTrue(prefs.laneKeepEnabled)
        assertTrue(prefs.speedLimitAlertOff)
        assertTrue(prefs.fatigueAlertOff)
    }

    @Test
    fun widgetRepository_roundTripsAddResizeRenameAndReset() {
        val repo = WidgetRepository(context)
        val initial = repo.load()
        assertEquals(7, initial.size)
        assertEquals(WidgetType.ECONOMY_ENERGY, initial[0].type)

        // Customize: resize, rename, add extra widget, save and reload
        initial[0].colSpan = 2
        initial[0].title = "Minha Economia"
        initial.add(WidgetInstance(type = WidgetType.AUDIO_BASS, title = "Grave Extra"))
        repo.save(initial)

        val reloaded = repo.load()
        assertEquals(8, reloaded.size)
        assertEquals(2, reloaded[0].colSpan)
        assertEquals("Minha Economia", reloaded[0].title)
        assertEquals("Grave Extra", reloaded.last().title)

        val reset = repo.resetToDefault()
        assertEquals(7, reset.size)
        assertEquals(WidgetType.ECONOMY_ENERGY.defaultTitle, reset[0].title)
    }

    @Test
    fun vehicleController_abortsWhenNotInPark() = runTest {
        prefs.applyOnlyInPark = true
        prefs.parkCheckCmd = "echo gear=D"
        prefs.ecoModeCmd = "echo eco_set"
        prefs.highRegenCmd = "echo regen_high"

        val fakeAdb = FakeAdbClient(context) { cmd ->
            if (cmd == "echo gear=D") ShellResult(0, "gear=D") else ShellResult(0, "ok")
        }
        val controller = BydVehicleController(fakeAdb, prefs)
        val report = controller.applyStartupAutomations()

        assertFalse(report.success)
        assertTrue(report.summary.contains("Abortado"))
        assertEquals(listOf("echo gear=D"), fakeAdb.commands)
    }

    @Test
    fun vehicleController_appliesEcoAndHighRegenWhenInPark() = runTest {
        prefs.applyOnlyInPark = true
        prefs.parkCheckCmd = "echo gear=P"
        prefs.ecoModeEnabled = true
        prefs.highRegenEnabled = true
        prefs.ecoModeCmd = "cmd byd_set eco"
        prefs.highRegenCmd = "cmd byd_set regen_high"

        val fakeAdb = FakeAdbClient(context) { cmd ->
            when (cmd) {
                "echo gear=P" -> ShellResult(0, "gear=P")
                else -> ShellResult(0, "applied")
            }
        }
        val controller = BydVehicleController(fakeAdb, prefs)
        val report = controller.applyStartupAutomations()

        assertTrue(report.success)
        assertTrue(report.summary.contains("Modo Eco: aplicado"))
        assertTrue(report.summary.contains("Freio Regenerativo Elevado: aplicado"))
        assertEquals(listOf("echo gear=P", "cmd byd_set eco", "cmd byd_set regen_high"), fakeAdb.commands)
    }

    @Test
    fun vehicleController_diagnosticsRunsAllSections() = runTest {
        val fakeAdb = FakeAdbClient(context) { cmd ->
            when {
                cmd.contains("wm size") -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("getprop") -> ShellResult(0, "13.1.32.2608\n10\nSong Plus DM-i")
                cmd.contains("service list") -> ShellResult(0, "42\tbydauto_service: [android.hardware.bydauto.IBYDAutoService]")
                else -> ShellResult(0, "ok")
            }
        }
        val controller = BydVehicleController(fakeAdb, prefs)
        val out = controller.runDiagnostics()

        assertTrue(out.contains("13.1.32.2608"))
        assertTrue(out.contains("1920x1080"))
        assertTrue(out.contains("bydauto_service"))
        assertTrue(out.contains("Telemetria Real (autoservice)"))
        assertTrue(out.contains("BYDAuto SDK Reflection"))
    }

    @Test
    fun freeformSplitManager_usesAdbWindowToolFreeformMode5AndRevancedFallback() = runTest {
        registerFakeApp("com.waze", "com.waze.FreeMapApp")
        // Register ONLY YouTube ReVanced (not stock YouTube) to verify automatic fallback!
        registerFakeApp("app.revanced.android.youtube", "com.google.android.youtube.HomeActivity")

        prefs.splitDividerGapPx = 8
        val fakeAdb = FakeAdbClient(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool") -> ShellResult(
                    0,
                    "OK_SPLIT\nAPP1: com.waze#101 rsz=OK mode5=OK stack#86=OK | stack#86 mode=freeform bounds=Rect(0, 80 - 1338, 990)\nAPP2: app.revanced.android.youtube#202 rsz=OK mode5=OK stack#87=OK | stack#87 mode=freeform bounds=Rect(1346, 80 - 1920, 990)"
                )
                else -> ShellResult(0, "ok")
            }
        }

        val manager = FreeformSplitManager(context, fakeAdb, prefs)
        val result = manager.launchCustomSplit("com.waze", "com.google.android.youtube", ratioPercent = 70)

        assertTrue(result.success)
        assertTrue(result.message.contains("Split Freeform 70% / 30%"))
        assertTrue(result.message.contains("80..990px"))
        // (1920 - 8) * 70 / 100 = 1338; safe viewport 80..990px; launches both apps + runs AdbWindowTool
        assertTrue(fakeAdb.commands.contains("settings put global enable_freeform_support 1"))
        assertTrue(fakeAdb.commands.any { it.contains("am start -f 0x10000000 -n com.waze/") })
        assertTrue(fakeAdb.commands.any { it.contains("am start -f 0x10000000 -n app.revanced.android.youtube/") })
        assertTrue(
            fakeAdb.commands.any {
                it.contains("AdbWindowTool split com.waze 0 80 1338 990 app.revanced.android.youtube 1346 80 1920 990")
            }
        )
    }

    @Test
    fun bydAutoserviceBridge_matchesRealFirmwareFeatureIdsAndComputesKmPerLiter() {
        val sampleTable = mapOf(
            "Ac.AC_MAX_COOLING_STATE_SET" to 1337983004,
            "Bodywork.BODYWORK_MOON_ROOF_OPEN_PERCENT_SET" to 111222,
            "Setting.SET_ENERGY_FEEDBACK_STRENGTH_SET" to 333444,
            "Adas.ADAS_SLW_FUNC_SWITCH_STATE_SET" to 555666,
            "Statistic.STATISTIC_FUEL_DRIVING_RANGE" to 777888
        )
        assertEquals(
            1337983004,
            br.com.songplus.companion.automation.BydAutoserviceBridge.matchFeatureId(
                sampleTable, listOf("AC_MAX_COOLING_STATE_SET")
            )?.second
        )
        assertEquals(
            111222,
            br.com.songplus.companion.automation.BydAutoserviceBridge.matchFeatureId(
                sampleTable, emptyList(), "BODYWORK_", listOf("ROOF", "PERCENT")
            )?.second
        )
        assertEquals(
            333444,
            br.com.songplus.companion.automation.BydAutoserviceBridge.matchFeatureId(
                sampleTable, emptyList(), "SET_", listOf("ENERGY", "FEEDBACK")
            )?.second
        )
        assertEquals(
            777888,
            br.com.songplus.companion.automation.BydAutoserviceBridge.matchFeatureId(
                sampleTable, emptyList(), "STATISTIC_", listOf("FUEL", "RANGE"), mustBeSet = false
            )?.second
        )

        val snap = br.com.songplus.companion.data.VehicleSnapshot(
            evRangeKm = 6,
            fuelRangeKm = 881,
            totalRangeKm = 887,
            fuelPercent = 50,
            instantFuelLPer100Km = 5.0f,
            tripDistanceKm = 100f,
            tripFuelLiters = 4.0f
        )
        assertEquals(20.0f, snap.instantKmPerL, 0.05f)
        assertEquals(25.0f, snap.tripKmPerL!!, 0.05f)
        assertEquals(30.0f, snap.remainingFuelLiters(60f), 0.05f)
    }

    @Test
    fun bydAutoserviceBridge_certifiesHardwareVerifiedButtonsEnumsAndReplyParsing() {
        val fakeAdb = FakeAdbClient(context) { ShellResult(0, "ok") }
        val bridge = br.com.songplus.companion.automation.BydAutoserviceBridge(fakeAdb, prefs)

        // Drive modes (1=ECO, 2=SPORT, 3=NORMAL, 4=SNOW on dev 1006, fid 734003229)
        assertEquals(1, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_ECO).single().value)
        assertEquals(2, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_SPORT).single().value)
        assertEquals(3, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_NORMAL).single().value)
        assertEquals(4, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_SNOW).single().value)

        // Energy modes (1=EV, 3=HEV on dev 1006, fid 734003254)
        assertEquals(1, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.EV_MODE).single().value)
        assertEquals(3, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.HEV_MODE).single().value)

        // SOC Target (dev 1023, fid 1311768632, values 0/30/50/70)
        val soc50 = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.SOC_TARGET_50).single()
        assertEquals(1023, soc50.deviceType)
        assertEquals(1311768632, soc50.featureId)
        assertEquals(50, soc50.value)

        // All 4 windows spaced 400ms + true individual toggle (closed->1 open, open->2 close)
        val ventWrites = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.WINDOWS_VENT)
        assertEquals(4, ventWrites.size)
        assertTrue(ventWrites.all { it.value == 5 && it.deviceType == 1001 })
        assertEquals(1, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.WINDOW_FL_TOGGLE, previousWindowLevels = mapOf("FL" to 0)).single().value)
        assertEquals(2, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.WINDOW_FL_TOGGLE, previousWindowLevels = mapOf("FL" to 100)).single().value)

        // Sunroof, Sunshade, Seats, A/C Max Cool
        assertEquals(1330642976, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.SUNROOF_OPEN).single().featureId)
        assertEquals(25, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.SUNROOF_TILT).single().value)
        assertEquals(1330642984, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.SUNSHADE_OPEN).single().featureId)
        assertEquals(1125122064, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.SEAT_VENT_DRIVER, currentSeatVentLevel = 1).single().featureId)
        assertEquals(2, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.SEAT_VENT_DRIVER, currentSeatVentLevel = 1).single().value)
        assertEquals(2, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.AC_MAX_COOL).size)

        // Honest tx-6 reply parser: 00000001 accepted, ffffd8e5 (-10011) rejected!
        val okReply = br.com.songplus.companion.automation.BydAutoserviceBridge.parseWriteReply("Result: Parcel(00000000 00000001   '........')")
        assertTrue(okReply.first)
        assertEquals(1, okReply.second)

        val errReply = br.com.songplus.companion.automation.BydAutoserviceBridge.parseWriteReply("Result: Parcel(00000000 ffffd8e5   '........')")
        assertFalse(errReply.first)
        assertEquals(-10011, errReply.second)
    }

    @Test
    fun audioManager_parsesActiveAudioFlingerSessionsAndPersistsPresetWithoutLegacyEq() {
        val sampleDump = """
            Output thread 0x7a123400, name AudioOut_D:
              Tracks of which 1 are active
                Name Active Client Session Port Id S Rate
                yes  10069  49     51      1 48000
              AudioTrack sessionId=88 state=ACTIVE
        """.trimIndent()

        val sessions = br.com.songplus.companion.audio.BassBoostEqualizerManager.parseActiveSessionIds(sampleDump)
        assertTrue(sessions.contains(49))
        assertTrue(sessions.contains(88))

        val manager = br.com.songplus.companion.audio.BassBoostEqualizerManager(prefs)
        manager.applyPreset("Bass")
        assertEquals("Bass", prefs.eqPreset)
        assertEquals(750, prefs.bassBoostStrength)
        assertTrue(manager.getBands().size == 5)
    }

    @Test
    fun accessibilityHelper_preservesExistingServicesWhenAppendingSongPlus() {
        val existing = "com.android.systemui/.custom.StatusBarAccessibilityService:app.yoldas.arac/app.yoldas.arac.servis.YoldasErisimServisi"
        val merged = br.com.songplus.companion.service.SongPlusAccessibilityService.appendServiceToEnabledList(existing)
        assertTrue(merged.contains("com.android.systemui/.custom.StatusBarAccessibilityService"))
        assertTrue(merged.contains("app.yoldas.arac/app.yoldas.arac.servis.YoldasErisimServisi"))
        assertTrue(merged.endsWith(br.com.songplus.companion.service.SongPlusAccessibilityService.SERVICE_COMPONENT))

        // Idempotent when called twice
        val mergedAgain = br.com.songplus.companion.service.SongPlusAccessibilityService.appendServiceToEnabledList(merged)
        assertEquals(merged, mergedAgain)
    }

    private fun registerFakeApp(pkg: String, activityName: String) {
        val spm = shadowOf(context.packageManager)
        val appInfo = ApplicationInfo().apply { packageName = pkg }
        val actInfo = ActivityInfo().apply {
            packageName = pkg
            name = activityName
            applicationInfo = appInfo
        }
        val resolveInfo = ResolveInfo().apply { activityInfo = actInfo }
        val component = ComponentName(pkg, activityName)
        spm.addActivityIfNotPresent(component)
        spm.addIntentFilterForActivity(component, IntentFilter("android.intent.action.MAIN").apply {
            addCategory("android.intent.category.LAUNCHER")
        })
        spm.addResolveInfoForIntent(
            android.content.Intent("android.intent.action.MAIN").apply {
                addCategory("android.intent.category.LAUNCHER")
                `package` = pkg
            },
            resolveInfo
        )
    }
}
