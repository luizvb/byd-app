package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.automation.AcCycleMode
import br.com.songplus.companion.automation.BydAutoserviceBridge
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.SeatPosition
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.extras.VoiceCommandResult
import br.com.songplus.companion.extras.VoiceCommandRouter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ClimateSeatsGranularTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    private class FakeAdbClient(
        context: Context,
        private val responder: (String) -> ShellResult = { cmd ->
            val markers = Regex("""echo\s+@@(W\d+)""").findAll(cmd).map { it.groupValues[1] }.toList()
            if (markers.isNotEmpty()) {
                ShellResult(
                    0,
                    markers.joinToString("\n") { "@@$it\nResult: Parcel(00000000 00000001   '........')" }
                )
            } else {
                ShellResult(0, "Result: Parcel(00000000 00000001   '........')")
            }
        }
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
        prefs = AppPrefs(context)
    }

    @Test
    fun resolveClimateCommand_mapsHardwareVerifiedAndReflectedFids() {
        val fakeAdb = FakeAdbClient(context)
        val bridge = BydAutoserviceBridge(fakeAdb, prefs)

        // Hardware-verified fallbacks work even with empty reflection table
        val acOn = bridge.resolveClimateCommand(ClimateCommand.SetAcPower(true), emptyMap()).single()
        assertEquals(BydAutoserviceBridge.DEV_AC, acOn.deviceType)
        assertEquals(BydAutoserviceBridge.FID_AC_POWER_STATE_SET, acOn.featureId)
        assertEquals(1, acOn.value)

        val autoOn = bridge.resolveClimateCommand(ClimateCommand.SetAutoMode(true), emptyMap()).single()
        assertEquals(BydAutoserviceBridge.FID_AC_CTRL_MODE_SET, autoOn.featureId)
        assertEquals(0, autoOn.value) // 0=AUTO, 1=Manual

        val tempClamped = bridge.resolveClimateCommand(ClimateCommand.SetDriverTemp(40), emptyMap()).single()
        assertEquals(BydAutoserviceBridge.FID_AC_TEMP_MAIN_SET, tempClamped.featureId)
        assertEquals(33, tempClamped.value) // Clamped to MAX_TEMP_C

        val fanClamped = bridge.resolveClimateCommand(ClimateCommand.SetFanLevel(99), emptyMap()).single()
        assertEquals(BydAutoserviceBridge.FID_AC_WIND_LEVEL_SET, fanClamped.featureId)
        assertEquals(7, fanClamped.value) // Clamped to MAX_FAN_LEVEL

        val maxCool = bridge.resolveClimateCommand(ClimateCommand.SetMaxCool(true), emptyMap())
        assertEquals(2, maxCool.size)
        assertEquals(BydAutoserviceBridge.FID_AC_POWER_STATE_SET, maxCool[0].featureId)
        assertEquals(BydAutoserviceBridge.FID_AC_MAX_COOLING_STATE_SET, maxCool[1].featureId)

        // Mutual exclusion on driver seat: enabling vent level 2 disables heating first (SDK 1=off, 3=lvl2)
        val driverVent2 = bridge.resolveClimateCommand(ClimateCommand.SetSeatVent(SeatPosition.DRIVER, 2), emptyMap())
        assertEquals(2, driverVent2.size)
        assertEquals(BydAutoserviceBridge.FID_SEAT_HEAT_DRIVER_SET, driverVent2[0].featureId)
        assertEquals(1, driverVent2[0].value) // off
        assertEquals(BydAutoserviceBridge.FID_SEAT_VENT_DRIVER_SET, driverVent2[1].featureId)
        assertEquals(3, driverVent2[1].value) // level 2

        // Reflection table resolves passenger, dual zone, cycle, compressor, rear defrost, purifier
        val reflected = mapOf(
            "Ac.AC_TEMP_DEPUTY_SET" to 1001,
            "Ac.AC_SEPARATE_STATE_SET" to 1002,
            "Ac.AC_CYCLE_MODE_SET" to 1004,
            "Ac.AC_COMPRESSOR_MODE_SET" to 1005,
            "Ac.AC_DEFROST_REAR_STATE_SET" to 1006,
            "Ac.AC_AIR_PURIFY_STATE_SET" to 1007,
            "Setting.SET_PASSENGER_SEAT_VENTILATING_STATE_SET" to 2001,
            "Setting.SET_PASSENGER_SEAT_HEATING_STATE_SET" to 2002
        )

        val syncDriverTemp = bridge.resolveClimateCommand(ClimateCommand.SetDriverTemp(21), reflected, syncMode = true)
        assertEquals(2, syncDriverTemp.size)
        assertEquals(21, syncDriverTemp[0].value)
        assertEquals(1001, syncDriverTemp[1].featureId)
        assertEquals(21, syncDriverTemp[1].value)
        assertTrue(syncDriverTemp[1].optional)

        val passTemp = bridge.resolveClimateCommand(ClimateCommand.SetPassengerTemp(24), reflected)
        assertEquals(2, passTemp.size)
        assertEquals(1002, passTemp[0].featureId) // enables DUAL
        assertEquals(1, passTemp[0].value)
        assertTrue(passTemp[0].optional)
        assertEquals(1001, passTemp[1].featureId)
        assertEquals(24, passTemp[1].value)

        // When already in DUAL zone, SetPassengerTemp skips redundant SEPARATE=1 write
        val passTempAlreadyDual = bridge.resolveClimateCommand(
            ClimateCommand.SetPassengerTemp(25),
            reflected,
            alreadyDualZone = true
        )
        assertEquals(1, passTempAlreadyDual.size)
        assertEquals(1001, passTempAlreadyDual[0].featureId)
        assertEquals(25, passTempAlreadyDual[0].value)

        assertEquals(1004, bridge.resolveClimateCommand(ClimateCommand.SetCycleMode(AcCycleMode.EXTERNAL), reflected).single().featureId)
        assertEquals(1005, bridge.resolveClimateCommand(ClimateCommand.SetCompressor(false), reflected).single().featureId)
        assertEquals(1006, bridge.resolveClimateCommand(ClimateCommand.SetRearDefrost(true), reflected).single().featureId)
        assertEquals(1007, bridge.resolveClimateCommand(ClimateCommand.SetAirPurifier(true), reflected).single().featureId)

        // Guaranteed hardware-verified fallbacks even when reflection table is empty
        assertEquals(BydAutoserviceBridge.FID_AC_COMPRESSOR_MODE_SET, bridge.resolveClimateCommand(ClimateCommand.SetCompressor(true), emptyMap()).single().featureId)
        assertEquals(BydAutoserviceBridge.FID_AC_TEMPCTRL_SEPARATE_STATE_SET, bridge.resolveClimateCommand(ClimateCommand.SetDualZone(true), emptyMap()).single().featureId)
        assertEquals(BydAutoserviceBridge.FID_AC_CYCLE_MODE_SET, bridge.resolveClimateCommand(ClimateCommand.SetCycleMode(AcCycleMode.INTERNAL), emptyMap()).single().featureId)
        assertEquals(BydAutoserviceBridge.FID_AC_DEFROST_REAR_STATE_SET, bridge.resolveClimateCommand(ClimateCommand.SetRearDefrost(true), emptyMap()).single().featureId)
        assertEquals(BydAutoserviceBridge.FID_AC_QUICK_CLEAN_AIR_SET, bridge.resolveClimateCommand(ClimateCommand.SetAirPurifier(true), emptyMap()).single().featureId)
        assertEquals(BydAutoserviceBridge.FID_SEAT_VENT_PASSENGER_SET, bridge.resolveClimateCommand(ClimateCommand.SetSeatVent(SeatPosition.PASSENGER, 1), emptyMap()).last().featureId)

        // Purifier must NEVER match BYD's UI prompt typo AC_PURIFICATION_FUNCTION_PEOMPT_SET
        val decoyTable = mapOf("Ac.AC_PURIFICATION_FUNCTION_PEOMPT_SET" to 1311768591)
        assertEquals(
            BydAutoserviceBridge.FID_AC_QUICK_CLEAN_AIR_SET,
            bridge.resolveClimateCommand(ClimateCommand.SetAirPurifier(true), decoyTable).single().featureId
        )

        val passHeat1 = bridge.resolveClimateCommand(ClimateCommand.SetSeatHeat(SeatPosition.PASSENGER, 1), reflected)
        assertEquals(2, passHeat1.size)
        assertEquals(2001, passHeat1[0].featureId) // vent off
        assertEquals(1, passHeat1[0].value)
        assertEquals(2002, passHeat1[1].featureId) // heat lvl 1
        assertEquals(2, passHeat1[1].value)
    }

    @Test
    fun controller_handlesSyncDualZoneMutualExclusionAndJsonSerialization() = runTest {
        val store = VehicleStateStore(VehicleSnapshot(acTargetTempC = 22, acPassengerTempC = 22, acDualZone = false))
        val fakeAdb = FakeAdbClient(context)
        val controller = BydVehicleController(fakeAdb, prefs, store)

        // In SYNC mode, changing driver temp updates passenger temp too
        controller.executeClimateCommand(ClimateCommand.SetDriverTemp(20))
        assertEquals(20, store.current.acTargetTempC)
        assertEquals(20, store.current.acPassengerTempC)
        assertFalse(store.current.acDualZone)

        // Changing passenger temp enables DUAL automatically
        controller.executeClimateCommand(ClimateCommand.SetPassengerTemp(25))
        assertEquals(20, store.current.acTargetTempC)
        assertEquals(25, store.current.acPassengerTempC)
        assertTrue(store.current.acDualZone)

        // Re-sync copies driver temp to passenger
        controller.executeClimateCommand(ClimateCommand.SetDualZone(false))
        assertFalse(store.current.acDualZone)
        assertEquals(20, store.current.acPassengerTempC)

        // Fan 0 turns AC off; Fan 4 turns AC on and disables AUTO
        controller.executeClimateCommand(ClimateCommand.SetFanLevel(0))
        assertFalse(store.current.acOn)
        assertEquals(0, store.current.acFanLevel)
        controller.executeClimateCommand(ClimateCommand.SetFanLevel(4))
        assertTrue(store.current.acOn)
        assertFalse(store.current.acAutoMode)
        assertEquals(4, store.current.acFanLevel)

        // Seat mutual exclusion + TurnOffAllSeats
        controller.executeClimateCommand(ClimateCommand.SetSeatHeat(SeatPosition.DRIVER, 2))
        assertEquals(2, store.current.seatHeatLevel)
        assertEquals(0, store.current.seatVentLevel)
        controller.executeClimateCommand(ClimateCommand.SetSeatVent(SeatPosition.DRIVER, 1))
        assertEquals(1, store.current.seatVentLevel)
        assertEquals(0, store.current.seatHeatLevel)
        controller.executeClimateCommand(ClimateCommand.SetSeatVent(SeatPosition.PASSENGER, 2))
        assertTrue(store.current.hasAnySeatActive())

        controller.executeClimateCommand(ClimateCommand.TurnOffAllSeats)
        assertFalse(store.current.hasAnySeatActive())

        // Verify JSON contains all granular fields
        val json = store.toJson()
        assertEquals(20, json.getInt("acTargetTempC"))
        assertEquals(20, json.getInt("acPassengerTempC"))
        assertEquals(4, json.getInt("acFanLevel"))
        assertEquals(0, json.getInt("seatVentLevel"))
        assertEquals(0, json.getInt("seatPassVentLevel"))
    }

    @Test
    fun commandKeyParser_andVoiceRouter_supportGranularClimateAndSeats() {
        assertEquals(ClimateCommand.SetDriverTemp(19), ClimateCommand.fromCommandKey("AC_TEMP_DRIVER_19"))
        assertEquals(ClimateCommand.SetPassengerTemp(23), ClimateCommand.fromCommandKey("AC_TEMP_PASS_23"))
        assertEquals(ClimateCommand.SetPassengerTemp(24), ClimateCommand.fromCommandKey("AC_TEMP_PASSENGER_24"))
        assertEquals(ClimateCommand.SetFanLevel(6), ClimateCommand.fromCommandKey("AC_FAN_6"))
        assertEquals(ClimateCommand.SetCycleMode(AcCycleMode.EXTERNAL), ClimateCommand.fromCommandKey("AC_CYCLE_EXTERNAL"))
        assertEquals(ClimateCommand.SetSeatVent(SeatPosition.PASSENGER, 2), ClimateCommand.fromCommandKey("SEAT_VENT_PASSENGER_2"))
        assertEquals(ClimateCommand.SetSeatHeat(SeatPosition.DRIVER, 1), ClimateCommand.fromCommandKey("SEAT_HEAT_DRIVER_1"))
        assertEquals(ClimateCommand.TurnOffAllSeats, ClimateCommand.fromCommandKey("SEAT_ALL_OFF"))
        assertNull(ClimateCommand.fromCommandKey("UNKNOWN_CMD"))

        // Unsupported on Song Plus DM-i 2024 Brasil must NOT parse
        assertNull(ClimateCommand.fromCommandKey("AC_WIND_FACE"))
        assertNull(ClimateCommand.fromCommandKey("AC_WIND_FOOT_DEFROST"))
        assertNull(ClimateCommand.fromCommandKey("AC_ANION_ON"))
        assertNull(ClimateCommand.fromCommandKey("AC_ECO_ON"))
        assertNull(ClimateCommand.fromCommandKey("SEAT_HEAT_REAR_LEFT_1"))
        assertNull(ClimateCommand.fromCommandKey("SEAT_HEAT_REAR_RIGHT_2"))

        val tempVoice = VoiceCommandRouter.route("Temperatura para 20 graus") as VoiceCommandResult.Climate
        assertEquals(ClimateCommand.SetDriverTemp(20), tempVoice.command)

        val passTempVoice = VoiceCommandRouter.route("Temperatura passageiro 24") as VoiceCommandResult.Climate
        assertEquals(ClimateCommand.SetPassengerTemp(24), passTempVoice.command)

        val fanVoice = VoiceCommandRouter.route("Ventilador nível 5") as VoiceCommandResult.Climate
        assertEquals(ClimateCommand.SetFanLevel(5), fanVoice.command)

        val recircVoice = VoiceCommandRouter.route("Ativar recirculação") as VoiceCommandResult.Climate
        assertEquals(ClimateCommand.SetCycleMode(AcCycleMode.INTERNAL), recircVoice.command)

        val seatVent = VoiceCommandRouter.route("Resfriar banco passageiro nível 2") as VoiceCommandResult.Climate
        assertEquals(ClimateCommand.SetSeatVent(SeatPosition.PASSENGER, 2), seatVent.command)

        val seatHeat = VoiceCommandRouter.route("Aquecer banco motorista nível 1") as VoiceCommandResult.Climate
        assertEquals(ClimateCommand.SetSeatHeat(SeatPosition.DRIVER, 1), seatHeat.command)

        val seatOff = VoiceCommandRouter.route("Desligar bancos") as VoiceCommandResult.Climate
        assertEquals(ClimateCommand.TurnOffAllSeats, seatOff.command)

        assertTrue(VoiceCommandRouter.route("Fluxo rosto e pés") is VoiceCommandResult.Unknown)
        assertTrue(VoiceCommandRouter.route("Ligar ionizador") is VoiceCommandResult.Unknown)
    }
}
