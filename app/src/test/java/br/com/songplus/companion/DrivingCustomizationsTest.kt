package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.automation.BydAutoserviceBridge
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.DriverProfile
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.extras.VoiceCommandResult
import br.com.songplus.companion.extras.VoiceCommandRouter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DrivingCustomizationsTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    private class FakeAdbClient(
        context: Context,
        private val responder: (String) -> ShellResult = { ShellResult(0, "Result: Parcel(00000000 00000001)") }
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
        listOf("song_plus_companion_prefs", "song_plus_profiles").forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        prefs = AppPrefs(context)
    }

    @Test
    fun appPrefs_syncsLaneAssistModeAndLegacyFlag() {
        assertEquals("Off", prefs.laneAssistMode)
        assertFalse(prefs.laneKeepEnabled)

        prefs.laneAssistMode = "Avisos"
        assertEquals("Avisos", prefs.laneAssistMode)
        assertTrue(prefs.laneKeepEnabled)

        prefs.laneAssistMode = "Manutenção"
        assertEquals("Manutencao", prefs.laneAssistMode)
        assertTrue(prefs.laneKeepEnabled)

        prefs.laneKeepEnabled = false
        assertEquals("Off", prefs.laneAssistMode)

        prefs.laneKeepEnabled = true
        assertEquals("Manutencao", prefs.laneAssistMode)

        prefs.laneAssistFeel = "sport"
        assertEquals("Sport", prefs.laneAssistFeel)
        prefs.laneAssistFeel = "qualquer"
        assertEquals("Normal", prefs.laneAssistFeel)
    }

    @Test
    fun vehicleActionAliases_andDecoders_workProperly() {
        assertEquals(VehicleAction.BRAKE_COMFORT, VehicleAction.fromKey("BRAKE_NORMAL"))
        assertEquals(VehicleAction.LKA_OFF, VehicleAction.fromKey("LANE_ASSIST_OFF"))
        assertEquals(VehicleAction.LANE_ASSIST_WARNING, VehicleAction.fromKey("LANE_ASSIST_WARNING"))
        assertEquals(VehicleAction.LANE_ASSIST_KEEP, VehicleAction.fromKey("LANE_ASSIST_KEEP"))
        assertEquals(VehicleAction.LANE_ASSIST_NORMAL, VehicleAction.fromKey("LANE_ASSIST_NORMAL"))
        assertEquals(VehicleAction.LANE_ASSIST_SPORT, VehicleAction.fromKey("LANE_ASSIST_SPORT"))

        assertEquals("Normal", BydAutoserviceBridge.decodeBrakeFeel(0))
        assertEquals("Normal", BydAutoserviceBridge.decodeBrakeFeel(2))
        assertEquals("Sport", BydAutoserviceBridge.decodeBrakeFeel(1))
        assertEquals("Off", BydAutoserviceBridge.decodeLaneAssistMode(0))
        assertEquals("Avisos", BydAutoserviceBridge.decodeLaneAssistMode(1))
        assertEquals("Manutencao", BydAutoserviceBridge.decodeLaneAssistMode(2))
        assertEquals("Normal", BydAutoserviceBridge.decodeLaneAssistFeel(0))
        assertEquals("Sport", BydAutoserviceBridge.decodeLaneAssistFeel(1))
        assertEquals(false, BydAutoserviceBridge.decodeRegenHigh(1))
        assertEquals(true, BydAutoserviceBridge.decodeRegenHigh(2))
    }

    @Test
    fun vehicleController_updatesStateAndAppliesStartupCustomizations() = runTest {
        val store = VehicleStateStore()
        prefs.applyOnlyInPark = false
        prefs.setCommand("LANE_ASSIST_WARNING", "cmd lane warn")
        prefs.setCommand("LANE_ASSIST_KEEP", "cmd lane keep")
        prefs.setCommand("LANE_ASSIST_NORMAL", "cmd lane normal")
        prefs.setCommand("LANE_ASSIST_SPORT", "cmd lane sport")
        prefs.setCommand("BRAKE_COMFORT", "cmd brake normal")
        prefs.setCommand("BRAKE_SPORT", "cmd brake sport")
        prefs.setCommand("DRIVE_MODE_NORMAL", "cmd mode normal")
        prefs.setCommand("DRIVE_MODE_SPORT", "cmd mode sport")

        val fakeAdb = FakeAdbClient(context)
        val controller = BydVehicleController(fakeAdb, prefs, store)

        assertTrue(controller.executeAction(VehicleAction.LANE_ASSIST_WARNING).success)
        assertEquals("Avisos", store.current.laneAssistMode)
        assertEquals("Avisos", prefs.laneAssistMode)

        assertTrue(controller.executeAction(VehicleAction.LANE_ASSIST_SPORT).success)
        assertEquals("Sport", store.current.laneAssistFeel)
        assertEquals("Sport", prefs.laneAssistFeel)

        assertTrue(controller.executeAction(VehicleAction.BRAKE_SPORT).success)
        assertEquals("Sport", store.current.brakeFeel)
        assertEquals("Sport", prefs.brakeFeel)

        assertTrue(controller.executeAction(VehicleAction.DRIVE_MODE_SPORT).success)
        assertEquals("Sport", store.current.driveMode)
        assertEquals("Sport", prefs.driveMode)

        // Startup automations should now honor Sport drive mode, Sport brake, Avisos lane, Sport lane feel
        fakeAdb.commands.clear()
        prefs.highRegenEnabled = false
        val report = controller.applyStartupAutomations()
        assertTrue(report.success)
        assertTrue(fakeAdb.commands.contains("cmd mode sport"))
        assertTrue(fakeAdb.commands.contains("cmd brake sport"))
        assertTrue(fakeAdb.commands.contains("cmd lane warn"))
        assertTrue(fakeAdb.commands.contains("cmd lane sport"))
    }

    @Test
    fun driverProfiles_persistAndRestoreLaneAssistSettings() {
        val repo = DriverProfileRepository(context)
        val custom = DriverProfile(
            id = "driver_custom",
            name = "Estrada",
            driveMode = "Sport",
            brakeFeel = "Sport",
            laneAssistMode = "Avisos",
            laneAssistFeel = "Sport"
        )
        repo.addProfile(custom)
        repo.setActive("driver_custom", prefs)

        assertEquals("Sport", prefs.driveMode)
        assertEquals("Sport", prefs.brakeFeel)
        assertEquals("Avisos", prefs.laneAssistMode)
        assertEquals("Sport", prefs.laneAssistFeel)

        val json = repo.exportJson()
        repo.deleteProfile("driver_custom")
        repo.importJson(json)
        val restored = repo.loadAll().first { it.id == "driver_custom" }
        assertEquals("Avisos", restored.laneAssistMode)
        assertEquals("Sport", restored.laneAssistFeel)
    }

    @Test
    fun voiceRouter_handlesLaneBrakeAndDriveModeCommands() {
        assertEquals(VehicleAction.BRAKE_COMFORT, (VoiceCommandRouter.route("Freio normal") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.BRAKE_SPORT, (VoiceCommandRouter.route("Freio esportivo") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.LANE_ASSIST_WARNING, (VoiceCommandRouter.route("Assistente de faixa avisos") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.LANE_ASSIST_KEEP, (VoiceCommandRouter.route("Sistema de faixa manutenção") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.LANE_ASSIST_NORMAL, (VoiceCommandRouter.route("Faixa normal") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.LANE_ASSIST_SPORT, (VoiceCommandRouter.route("Faixa esportiva") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.LKA_OFF, (VoiceCommandRouter.route("Desligar assistente de faixa") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.DRIVE_MODE_ECO, (VoiceCommandRouter.route("Modo eco") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.DRIVE_MODE_NORMAL, (VoiceCommandRouter.route("Modo normal") as VoiceCommandResult.Action).action)
        assertEquals(VehicleAction.DRIVE_MODE_SPORT, (VoiceCommandRouter.route("Modo sport") as VoiceCommandResult.Action).action)
    }
}
