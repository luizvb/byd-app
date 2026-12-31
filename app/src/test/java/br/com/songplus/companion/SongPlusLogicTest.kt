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
        assertEquals(85, prefs.splitRatioPercent)

        prefs.splitRatioPercent = 5
        assertEquals(15, prefs.splitRatioPercent)

        prefs.bassBoostStrength = 1500
        assertEquals(1000, prefs.bassBoostStrength)

        prefs.loudnessGainMb = -200
        assertEquals(0, prefs.loudnessGainMb)

        prefs.driveMode = "Sport"
        prefs.laneKeepEnabled = true
        prefs.speedLimitAlertOff = true
        assertEquals("Sport", prefs.driveMode)
        assertTrue(prefs.laneKeepEnabled)
        assertTrue(prefs.speedLimitAlertOff)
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

        prefs.splitMode = FreeformSplitManager.MODE_FREEFORM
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
        assertTrue(
            fakeAdb.commands.any {
                it.contains("settings put global enable_freeform_support 1") &&
                    it.contains("settings put global force_resizable_activities 1")
            }
        )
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

        // Drive modes WRITE axis (1=NORMAL, 2=ECO, 3=SPORT, 4=SNOW on dev 1006, fid 734003229)
        val normalWrite = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_NORMAL).single()
        assertEquals(1, normalWrite.value)
        assertEquals(setOf(3, 1), normalWrite.verifyExpectedValues)
        assertEquals(2, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_ECO).single().value)
        assertEquals(3, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_SPORT).single().value)

        // Snow mode sends BOTH ENERGY_OPERATION_MODE_SET=4 and ENERGY_ROAD_SURFACE_MODE_SET=2 (optional pair)
        val snowWrites = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_SNOW)
        assertEquals(2, snowWrites.size)
        assertEquals(4, snowWrites[0].value)
        assertEquals(br.com.songplus.companion.automation.BydAutoserviceBridge.FID_ROAD_SURFACE_MODE_SET, snowWrites[1].featureId)
        assertEquals(2, snowWrites[1].value)
        assertEquals(br.com.songplus.companion.automation.BydAutoserviceBridge.FID_ROAD_SURFACE_MODE_READ, snowWrites[1].verifyReadFid)
        assertEquals(setOf(2), snowWrites[1].verifyExpectedValues)

        // Leaving Snow clears road-surface mode (1=Common) BEFORE writing Eco/Normal/Sport
        val exitSnowWrites = bridge.resolveActionWrites(
            br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_ECO,
            previousDriveMode = "Neve"
        )
        assertEquals(2, exitSnowWrites.size)
        assertEquals(br.com.songplus.companion.automation.BydAutoserviceBridge.FID_ROAD_SURFACE_MODE_SET, exitSnowWrites[0].featureId)
        assertEquals(1, exitSnowWrites[0].value)
        assertEquals(2, exitSnowWrites[1].value)

        // Drive modes READ axis (1=Eco, 2=Sport, 3=Normal, 4=Neve on fid 555745294)
        assertEquals("Eco", br.com.songplus.companion.automation.BydAutoserviceBridge.decodeDriveMode(1))
        assertEquals("Normal", br.com.songplus.companion.automation.BydAutoserviceBridge.decodeDriveMode(1, targetDrivingMode = 3))
        assertEquals("Sport", br.com.songplus.companion.automation.BydAutoserviceBridge.decodeDriveMode(2))
        assertEquals("Normal", br.com.songplus.companion.automation.BydAutoserviceBridge.decodeDriveMode(3))
        assertEquals("Neve", br.com.songplus.companion.automation.BydAutoserviceBridge.decodeDriveMode(4))
        assertEquals("Neve", br.com.songplus.companion.automation.BydAutoserviceBridge.decodeDriveMode(2, roadSurface = 2))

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
        val maxCoolWrites = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.AC_MAX_COOL)
        assertEquals(6, maxCoolWrites.size)
        assertEquals(1000, maxCoolWrites[0].deviceType)
        assertEquals(1000, maxCoolWrites[1].deviceType)
        assertEquals(1023, maxCoolWrites[2].deviceType)
        assertEquals(1, maxCoolWrites[2].value) // driver heat off
        assertEquals(1125122064, maxCoolWrites[3].featureId)
        assertEquals(3, maxCoolWrites[3].value) // driver vent lvl 2
        assertEquals(1023, maxCoolWrites[4].deviceType)
        assertEquals(1, maxCoolWrites[4].value) // passenger heat off
        assertEquals(1125122072, maxCoolWrites[5].featureId)
        assertEquals(3, maxCoolWrites[5].value) // passenger vent lvl 2

        // Honest tx-6 reply parser: 1-word native Parcel(00000001) & 2-word AIDL accepted, negative/rejected codes rejected!
        val singleWordOk = br.com.songplus.companion.automation.BydAutoserviceBridge.parseWriteReply("Result: Parcel(00000001    '....')")
        assertTrue(singleWordOk.first)
        assertEquals(1, singleWordOk.second)

        val singleWordZero = br.com.songplus.companion.automation.BydAutoserviceBridge.parseWriteReply("Result: Parcel(00000000    '....')")
        assertTrue(singleWordZero.first)
        assertEquals(0, singleWordZero.second)

        val singleWordAmbig = br.com.songplus.companion.automation.BydAutoserviceBridge.parseWriteReply("Result: Parcel(ffffffff    '....')")
        assertFalse(singleWordAmbig.first)
        assertEquals(-1, singleWordAmbig.second)

        val singleWordHardReject = br.com.songplus.companion.automation.BydAutoserviceBridge.parseWriteReply("Result: Parcel(ffffd8e5    '....')")
        assertFalse(singleWordHardReject.first)
        assertEquals(-10011, singleWordHardReject.second)

        val noServiceErr = br.com.songplus.companion.automation.BydAutoserviceBridge.parseWriteReply("service: Service autoservice does not exist")
        assertFalse(noServiceErr.first)

        val okReply = br.com.songplus.companion.automation.BydAutoserviceBridge.parseWriteReply("Result: Parcel(00000000 00000001   '........')")
        assertTrue(okReply.first)
        assertEquals(1, okReply.second)

        val errReply = br.com.songplus.companion.automation.BydAutoserviceBridge.parseWriteReply("Result: Parcel(00000000 ffffd8e5   '........')")
        assertFalse(errReply.first)
        assertEquals(-10011, errReply.second)
    }

    @Test
    fun bydAutoserviceBridge_resolvesExactSongPlus2024LogFidsWithZeroPending() {
        val fakeAdb = FakeAdbClient(context) { ShellResult(0, "ok") }
        // Exact FIDs captured from user's BYD Song Plus DM-i 2024 (DiLink 3.0 13.1.32.2608),
        // including decoy fields that previously caused false matches!
        val carLogFids = mapOf(
            "Energy.ENERGY_OPERATION_MODE_SET" to 734003229,
            "Energy.ENERGY_MODE_SET" to 734003254,
            "Setting.SET_DR_SOC_TARGET_SET" to 1311768632,
            "Setting.SET_DR_ENERGY_FB_SET" to 1311768613,
            "Setting.SET_STEERING_WHEEL_HEAT_STATE_SET" to 944767029, // Decoy: must NEVER match steering feel!
            "Setting.SET_CAR_DOOR_LOCK_SET" to 515647,
            "Setting.SET_VOICE_CTRL_BACK_DOOR_SET" to 1125122080,
            "Setting.SET_DRIVER_SEAT_VENTILATING_STATE_SET" to 1125122064,
            "Setting.SET_DRIVER_SEAT_HEATING_STATE_SET" to 1125122068,
            "Adas.ADAS_CMD_BRAKE_FOOT_SENSE_SET" to 944766988,
            "Adas.ADAS_LKS_MODE_SET" to 944767016,
            "Adas.ADAS_LKS_SENSITIVITY_SET" to 944767012,
            "Adas.ADAS_SLW_FUNC_SWITCH_STATE_SET" to 850452531,
            "Light.LIGHT_CMD_DOUBLE_FLASH_STATE" to 960495667,
            "Ac.AC_PURIFICATION_FUNCTION_PEOMPT_SET" to 1311768591, // Decoy: must NEVER match purifier!
            "Ac.AC_QUICK_CLEAN_AIR_SET" to 1330642960,
            "Ac.AC_COMPRESSOR_MODE_SET" to 501219344,
            "Ac.AC_CYCLE_MODE_SET" to 501219355,
            "Ac.AC_DEFROST_REAR_STATE_SET" to 501219357,
            "Ac.AC_POWER_STATE_SET" to 501219364,
            "Ac.AC_MAX_COOLING_STATE_SET" to 1337983004
        )
        val bridge = br.com.songplus.companion.automation.BydAutoserviceBridge(fakeAdb, prefs, carLogFids)

        // Steering must resolve SET_DR_ST_ASSIS_SET (1311768610), never steering wheel heater (944767029)
        val steerComfort = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.STEERING_COMFORT).single()
        assertEquals(1023, steerComfort.deviceType)
        assertEquals(1311768610, steerComfort.featureId)
        assertEquals(1, steerComfort.value)

        // Regen must resolve SET_DR_ENERGY_FB_SET (1311768613)
        val regenHigh = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.REGEN_HIGH).single()
        assertEquals(1023, regenHigh.deviceType)
        assertEquals(1311768613, regenHigh.featureId)
        assertEquals(2, regenHigh.value)
        assertEquals(1, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.REGEN_STANDARD).single().value)

        // Brake IPB must use DEV_ADAS (1038) + ADAS_CMD_BRAKE_FOOT_SENSE_SET (944766988) with 2=Normal, 1=Sport
        val brakeComfort = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.BRAKE_COMFORT).single()
        assertEquals(1038, brakeComfort.deviceType)
        assertEquals(944766988, brakeComfort.featureId)
        assertEquals(2, brakeComfort.value)
        val brakeSport = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.BRAKE_SPORT).single()
        assertEquals(1038, brakeSport.deviceType)
        assertEquals(944766988, brakeSport.featureId)
        assertEquals(1, brakeSport.value)

        // Door locks must use DEV_SETTING (1023) + 1=lock, 0=unlock
        val lock = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DOORS_LOCK).single()
        assertEquals(1023, lock.deviceType)
        assertEquals(515647, lock.featureId)
        assertEquals(1, lock.value)
        val unlock = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DOORS_UNLOCK).single()
        assertEquals(1023, unlock.deviceType)
        assertEquals(515647, unlock.featureId)
        assertEquals(0, unlock.value)

        // SLW OFF must send 1 (not 0), LKS sensitivity must send 0=Normal / 1=Sport
        val slwOff = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.SPEED_LIMIT_OFF).single()
        assertEquals(1038, slwOff.deviceType)
        assertEquals(850452531, slwOff.featureId)
        assertEquals(1, slwOff.value)
        assertEquals(0, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.LANE_ASSIST_NORMAL).single().value)
        assertEquals(1, bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.LANE_ASSIST_SPORT).single().value)

        // Purifier must resolve AC_QUICK_CLEAN_AIR_SET (1330642960), never PEOMPT (1311768591)
        val purifier = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.AC_PURIFIER_TOGGLE, targetAcPurifierOn = true).single()
        assertEquals(1000, purifier.deviceType)
        assertEquals(1330642960, purifier.featureId)
        assertEquals(1, purifier.value)

        // Lights must prefer LIGHT_CMD_DOUBLE_FLASH_STATE (960495667)
        val flash = bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.LIGHTS_FLASH_HORN, previousLightsFlashing = false).single()
        assertEquals(1004, flash.deviceType)
        assertEquals(960495667, flash.featureId)
        assertEquals(1, flash.value)

        // Self-audit must report 0 pending buttons!
        val audit = bridge.auditButtonMappings()
        assertFalse("Audit should have 0 pending buttons:\n$audit", audit.contains("Pendentes"))
    }

    @Test
    fun bydAutoserviceBridge_verifiesAmbiguousAcRepliesViaReadbackAndRejectsHardErrors() = runTest {
        // Case 1: A/C temp write returns -1 (0xffffffff), but read-back confirms 21°C (0x15) -> ACCEPTED!
        val confirmAdb = FakeAdbClient(context) { cmd ->
            when {
                cmd.contains("autoservice 6") -> ShellResult(0, "Result: Parcel(00000000 ffffffff   '........')")
                cmd.contains("autoservice 5 i32 1000 i32 1077936168") -> ShellResult(0, "Result: Parcel(00000000 00000015   '........')")
                else -> ShellResult(0, "Result: Parcel(00000000 00000000   '........')")
            }
        }
        val confirmBridge = br.com.songplus.companion.automation.BydAutoserviceBridge(confirmAdb, prefs)
        val tempWrites = confirmBridge.resolveClimateCommand(
            br.com.songplus.companion.automation.ClimateCommand.SetDriverTemp(21),
            emptyMap()
        )
        val confirmed = confirmBridge.executeWriteBatch(tempWrites)
        assertTrue(confirmed.accepted)
        assertTrue(confirmed.summary.contains("confirmado"))

        // Case 2: A/C temp write returns AC_COMMAND_TIMEOUT (0x800003ea), read-back still shows 24°C -> NOT accepted
        val mismatchAdb = FakeAdbClient(context) { cmd ->
            when {
                cmd.contains("autoservice 6") -> ShellResult(0, "Result: Parcel(00000000 800003ea   '........')")
                cmd.contains("autoservice 5 i32 1000 i32 1077936168") -> ShellResult(0, "Result: Parcel(00000000 00000018   '........')")
                else -> ShellResult(0, "Result: Parcel(00000000 00000000   '........')")
            }
        }
        val mismatchBridge = br.com.songplus.companion.automation.BydAutoserviceBridge(mismatchAdb, prefs)
        assertFalse(mismatchBridge.executeWriteBatch(tempWrites).accepted)

        // Case 3: Hard rejection (-10011 = ffffd8e5) never triggers read-back and returns rejected
        val hardRejectAdb = FakeAdbClient(context) { ShellResult(0, "Result: Parcel(00000000 ffffd8e5   '........')") }
        val hardRejectBridge = br.com.songplus.companion.automation.BydAutoserviceBridge(hardRejectAdb, prefs)
        assertFalse(hardRejectBridge.executeWriteBatch(tempWrites).accepted)
        assertEquals(1, hardRejectAdb.commands.size)

        // Case 4: Batched 6-step Max Cool + seats write where optional steps fail (-10011) but primary succeeds -> ACCEPTED!
        val optFailAdb = FakeAdbClient(context) {
            ShellResult(
                0,
                """
                @@W0
                Result: Parcel(00000000 ffffd8e5   '........')
                @@W1
                Result: Parcel(00000000 00000001   '........')
                @@W2
                Result: Parcel(00000000 00000001   '........')
                @@W3
                Result: Parcel(00000000 00000001   '........')
                @@W4
                Result: Parcel(00000000 ffffd8e5   '........')
                @@W5
                Result: Parcel(00000000 00000001   '........')
                """.trimIndent()
            )
        }
        val optFailBridge = br.com.songplus.companion.automation.BydAutoserviceBridge(optFailAdb, prefs)
        val maxCoolWrites = optFailBridge.resolveClimateCommand(
            br.com.songplus.companion.automation.ClimateCommand.SetMaxCool(true),
            emptyMap()
        )
        assertEquals(6, maxCoolWrites.size)
        val batchRes = optFailBridge.executeWriteBatch(maxCoolWrites)
        assertTrue(batchRes.accepted)
        assertEquals(1, optFailAdb.commands.size) // All 6 writes sent in 1 shell call!
    }

    @Test
    fun bydAutoserviceBridge_parsesBatchedTelemetryAndRejectsFloatSentinels() = runTest {
        // 65535 (0x0000ffff) must NOT decode as subnormal float 9.18e-41!
        assertEquals(
            null,
            br.com.songplus.companion.automation.BydAutoserviceBridge.parseParcelNumber(
                "Result: Parcel(00000000 0000ffff   '........')"
            )
        )
        assertEquals(
            null,
            br.com.songplus.companion.automation.BydAutoserviceBridge.parseParcelNumber(
                "Result: Parcel(00000000 ffffd8e5   '........')"
            )
        )

        val batchAdb = FakeAdbClient(context) { cmd ->
            when {
                cmd.contains("@@gear") -> ShellResult(
                    0,
                    """
                    @@gear
                    Result: Parcel(00000000 00000001   '........')
                    @@soc
                    Result: Parcel(00000000 00000000 40532000   '............')
                    @@evRange
                    Result: Parcel(00000000 00000034   '........')
                    @@fuelRange
                    Result: Parcel(00000000 00000371   '........')
                    @@fuelPct
                    Result: Parcel(00000000 00000050   '........')
                    @@tpmsFl
                    Result: Parcel(00000000 000000ff   '........')
                    @@tpmsFr
                    Result: Parcel(00000000 000000f5   '........')
                    @@tpmsRl
                    Result: Parcel(00000000 000000f0   '........')
                    @@tpmsRr
                    Result: Parcel(00000000 000000f2   '........')
                    """.trimIndent()
                )
                cmd.contains("@@acPower") -> ShellResult(
                    0,
                    """
                    @@acPower
                    Result: Parcel(00000000 00000001   '........')
                    @@acTempMain
                    Result: Parcel(00000000 00000016   '........')
                    @@acFan
                    Result: Parcel(00000000 00000004   '........')
                    """.trimIndent()
                )
                cmd.contains("@@driveMode") -> ShellResult(
                    0,
                    """
                    @@driveMode
                    Result: Parcel(00000000 00000001   '........')
                    @@evHev
                    Result: Parcel(00000000 00000003   '........')
                    @@regen
                    Result: Parcel(00000000 00000002   '........')
                    @@steer
                    Result: Parcel(00000000 00000002   '........')
                    @@brake
                    Result: Parcel(00000000 00000000   '........')
                    @@lksMode
                    Result: Parcel(00000000 00000002   '........')
                    @@lksSens
                    Result: Parcel(00000000 00000000   '........')
                    """.trimIndent()
                )
                else -> ShellResult(
                    0,
                    """
                    @@ecoSet
                    1
                    @@proto
                    CANFD
                    """.trimIndent()
                )
            }
        }
        val bridge = br.com.songplus.companion.automation.BydAutoserviceBridge(batchAdb, prefs)
        val live = bridge.readLiveTelemetry()

        assertEquals(4, batchAdb.commands.size) // 4 batched calls instead of 55+!
        assertEquals("P", live.gear)
        assertEquals(76, live.socPercent)
        assertEquals(52, live.evRangeKm)
        assertEquals(881, live.fuelRangeKm)
        assertEquals(80, live.fuelPercent)
        assertEquals(4, live.tpmsBar?.size) // 255 kPa (2.55 bar) is preserved!
        assertEquals(2.55f, live.tpmsBar!![0], 0.01f)
        assertEquals(true, live.acOn)
        assertEquals(22, live.acTargetTempC)
        assertEquals(4, live.acFanLevel)
        assertEquals("Eco", live.driveMode)
        assertEquals("HEV", live.evHevMode)
        assertEquals(true, live.highRegen)
        assertEquals("Sport", live.steeringFeel)
        assertEquals("Normal", live.brakeFeel)
        assertEquals("Manutencao", live.laneAssistMode)
        assertEquals("Normal", live.laneAssistFeel)
        assertEquals("CANFD", live.protocol)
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
        assertEquals(10, manager.getBands().size)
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

    @Test
    fun bydAutoserviceBridge_streamsProgressiveBatchesAndSkipsEcoSettingByDefault() = runTest {
        val batchAdb = FakeAdbClient(context) { cmd ->
            when {
                cmd.contains("@@gear") -> ShellResult(
                    0,
                    """
                    @@gear
                    Result: Parcel(00000000 00000004   '........')
                    @@soc
                    Result: Parcel(00000000 00000000 40500000   '............')
                    @@evRange
                    Result: Parcel(00000000 0000002d   '........')
                    @@fuelRange
                    Result: Parcel(00000000 000002bc   '........')
                    @@fuelPct
                    Result: Parcel(00000000 0000004b   '........')
                    """.trimIndent()
                )
                cmd.contains("@@acPower") -> ShellResult(
                    0,
                    """
                    @@acPower
                    Result: Parcel(00000000 00000001   '........')
                    @@acTempMain
                    Result: Parcel(00000000 00000015   '........')
                    """.trimIndent()
                )
                cmd.contains("@@driveMode") -> ShellResult(
                    0,
                    """
                    @@driveMode
                    Result: Parcel(00000000 00000002   '........')
                    @@regen
                    Result: Parcel(00000000 00000002   '........')
                    """.trimIndent()
                )
                else -> ShellResult(
                    0,
                    """
                    @@proto
                    CANFD
                    """.trimIndent()
                )
            }
        }
        val bridge = br.com.songplus.companion.automation.BydAutoserviceBridge(batchAdb, prefs)
        val partials = mutableListOf<br.com.songplus.companion.automation.LiveTelemetryReading>()
        bridge.readLiveTelemetry(onPartial = { partials.add(it) })

        // Progressive callbacks emit Batch 1 (autonomy), Batch 2 (climate), Batch 3 (controls)
        assertEquals(3, partials.size)
        assertEquals("D", partials[0].gear)
        assertEquals(64, partials[0].socPercent)
        assertEquals(45, partials[0].evRangeKm)
        assertEquals(700, partials[0].fuelRangeKm)
        assertEquals(true, partials[1].acOn)
        assertEquals(21, partials[1].acTargetTempC)
        assertEquals("Sport", partials[2].driveMode)
        assertEquals(true, partials[2].highRegen)
        // Routine polling skips expensive `settings get global key_eco_sport_state`
        assertFalse(batchAdb.commands.any { it.contains("key_eco_sport_state") })

        // Fast single-batch autonomy and climate queries use exactly 1 shell roundtrip each
        batchAdb.commands.clear()
        val quickAuto = bridge.readAutonomyQuick(priority = true)
        assertEquals(1, batchAdb.commands.size)
        assertEquals(45, quickAuto.evRangeKm)
        assertEquals(700, quickAuto.fuelRangeKm)

        batchAdb.commands.clear()
        val quickAc = bridge.readClimateAndSeatsQuick(priority = true)
        assertEquals(1, batchAdb.commands.size)
        assertEquals(true, quickAc.acOn)
        assertEquals(21, quickAc.acTargetTempC)
    }

    @Test
    fun vehicleController_rollsBackOptimisticStateAndPrefsOnFailedWrite() = runTest {
        prefs.applyOnlyInPark = false
        prefs.driveMode = "Eco"
        prefs.ecoModeEnabled = true

        val store = br.com.songplus.companion.data.VehicleStateStore(
            br.com.songplus.companion.data.VehicleSnapshot(
                driveMode = "Eco",
                acOn = true,
                acTargetTempC = 22
            )
        )
        val failAdb = FakeAdbClient(context) { cmd ->
            if (cmd.contains("settings put")) {
                ShellResult(-1, "", "rejected")
            } else {
                ShellResult(0, "Result: Parcel(00000000 ffffd8e5   '........')") // -10011 hard reject
            }
        }
        val controller = BydVehicleController(failAdb, prefs, store)

        val driveRes = controller.executeAction(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_SPORT)
        assertFalse(driveRes.success)
        assertEquals("Eco", store.current.driveMode)
        assertEquals("Eco", prefs.driveMode)
        assertTrue(prefs.ecoModeEnabled)

        val climateRes = controller.executeClimateCommand(
            br.com.songplus.companion.automation.ClimateCommand.SetDriverTemp(18)
        )
        assertFalse(climateRes.success)
        assertEquals(22, store.current.acTargetTempC)
    }

    @Test
    fun bydAutoserviceBridge_backsOffBackgroundPollingWhenAutoserviceUnavailable() = runTest {
        var denied = true
        val adb = FakeAdbClient(context) {
            if (denied) {
                ShellResult(1, "", "Error: Service autoservice does not exist")
            } else {
                ShellResult(
                    0,
                    "@@gear\nResult: Parcel(00000000 00000001   '........')"
                )
            }
        }
        val bridge = br.com.songplus.companion.automation.BydAutoserviceBridge(adb, prefs)

        // First background call hits ADB and activates cooldown
        bridge.readAutonomyQuick(priority = false)
        assertEquals(1, adb.commands.size)

        // Immediate subsequent background calls are skipped while on cooldown
        bridge.readAutonomyQuick(priority = false)
        bridge.readGearQuick()
        assertEquals(1, adb.commands.size)

        // Explicit priority sync still runs and clears the cooldown once autoservice responds
        denied = false
        val manual = bridge.readAutonomyQuick(priority = true)
        assertEquals(2, adb.commands.size)
        assertEquals("P", manual.gear)

        bridge.readAutonomyQuick(priority = false)
        assertEquals(3, adb.commands.size)
    }

    @Test
    fun vehicleController_handlesRealDiLinkSingleWordWriteRepliesAndDriveModeQuirks() = runTest {
        prefs.applyOnlyInPark = false
        prefs.ecoModeEnabled = true
        prefs.driveMode = "Eco"
        prefs.brakeFeel = "Sport"
        prefs.laneAssistFeel = "Sport"
        prefs.highRegenEnabled = true

        val store = br.com.songplus.companion.data.VehicleStateStore()
        val adb = FakeAdbClient(context) { cmd ->
            when {
                cmd.contains("@@W0") && cmd.contains("autoservice 6") -> ShellResult(
                    0,
                    "@@W0\nResult: Parcel(00000001    '....')\n@@W1\nResult: Parcel(00000001    '....')"
                )
                cmd.contains("autoservice 6") -> ShellResult(0, "Result: Parcel(00000001    '....')")
                cmd.contains("@@driveMode") -> ShellResult(
                    0,
                    """
                    @@driveMode
                    Result: Parcel(00000000 00000001   '........')
                    @@roadSurf
                    Result: Parcel(00000000 00000001   '........')
                    """.trimIndent()
                )
                cmd.contains("@@gear") -> ShellResult(0, "@@gear\nResult: Parcel(00000000 00000001   '........')")
                cmd.contains("@@acPower") -> ShellResult(0, "@@acPower\nResult: Parcel(00000000 00000001   '........')")
                else -> ShellResult(0, "@@proto\nCANFD")
            }
        }
        val controller = BydVehicleController(adb, prefs, store)

        // 1. Startup automations (Eco + Brake Sport + LKS Sport + Regen High) must ALL succeed on 1-word Parcel(00000001)
        //    without falling back to settings put global key_eco_sport_state!
        val startup = controller.applyStartupAutomations()
        assertTrue("Startup automations should succeed:\n${startup.summary}", startup.success)
        assertFalse(adb.commands.any { it.contains("key_eco_sport_state") })

        // 2. Switching to Normal succeeds directly on 1-word Parcel(00000001) and survives ambiguous raw=1 telemetry poll
        val normalRes = controller.executeAction(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_NORMAL)
        assertTrue(normalRes.success)
        assertEquals("Normal", store.current.driveMode)
        controller.refreshLiveTelemetry(priority = true)
        assertEquals("Normal", store.current.driveMode)

        // 3. Switching to Snow dispatches BOTH ENERGY_OPERATION_MODE_SET=4 and ENERGY_ROAD_SURFACE_MODE_SET=2
        val snowRes = controller.executeAction(br.com.songplus.companion.automation.VehicleAction.DRIVE_MODE_SNOW)
        assertTrue(snowRes.success)
        assertEquals("Neve", store.current.driveMode)
        assertTrue(adb.commands.any { it.contains("734003229 i32 4") && it.contains("977545 i32 2") })

        // 4. SLW OFF readback accepts 0 (observed on DiLink 3.0 13.1.32.2608) even after an ambiguous -1 reply
        val slwAdb = FakeAdbClient(context) { cmd ->
            when {
                cmd.contains("autoservice 6") -> ShellResult(0, "Result: Parcel(ffffffff    '....')")
                cmd.contains("autoservice 5 i32 1038 i32 535834664") -> ShellResult(0, "Result: Parcel(00000000 00000000   '........')")
                else -> ShellResult(0, "Result: Parcel(00000001    '....')")
            }
        }
        val slwBridge = br.com.songplus.companion.automation.BydAutoserviceBridge(slwAdb, prefs)
        val slwRes = slwBridge.executeWriteBatch(
            slwBridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.SPEED_LIMIT_OFF),
            actionLabel = "SPEED_LIMIT_OFF"
        )
        assertTrue(slwRes.accepted)
        assertTrue(slwRes.summary.contains("confirmado"))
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
