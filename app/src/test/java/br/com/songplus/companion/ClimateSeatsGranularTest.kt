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
import br.com.songplus.companion.automation.VehicleAction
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

        // SetMaxCool(true) emits 6-step batch: A/C power + Max Cool + driver & passenger heat OFF + vent MAX
        val maxCool = bridge.resolveClimateCommand(ClimateCommand.SetMaxCool(true), emptyMap())
        assertEquals(6, maxCool.size)
        assertEquals(BydAutoserviceBridge.DEV_AC, maxCool[0].deviceType)
        assertEquals(BydAutoserviceBridge.FID_AC_POWER_STATE_SET, maxCool[0].featureId)
        assertEquals(1, maxCool[0].value)
        assertEquals(120L, maxCool[0].delayAfterMs)
        assertTrue(maxCool[0].optional)
        assertEquals(BydAutoserviceBridge.FID_AC_POWER_STATE, maxCool[0].verifyReadFid)

        assertEquals(BydAutoserviceBridge.DEV_AC, maxCool[1].deviceType)
        assertEquals(BydAutoserviceBridge.FID_AC_MAX_COOLING_STATE_SET, maxCool[1].featureId)
        assertEquals(1, maxCool[1].value)
        assertEquals(80L, maxCool[1].delayAfterMs)
        assertFalse(maxCool[1].optional)
        assertEquals(BydAutoserviceBridge.FID_AC_MAX_COOLING_STATE, maxCool[1].verifyReadFid)

        assertEquals(BydAutoserviceBridge.DEV_SETTING, maxCool[2].deviceType)
        assertEquals(BydAutoserviceBridge.FID_SEAT_HEAT_DRIVER_SET, maxCool[2].featureId)
        assertEquals(1, maxCool[2].value) // SDK OFF
        assertEquals(60L, maxCool[2].delayAfterMs)
        assertTrue(maxCool[2].optional)
        assertEquals(BydAutoserviceBridge.FID_SEAT_HEAT_DRIVER_READ, maxCool[2].verifyReadFid)

        assertEquals(BydAutoserviceBridge.DEV_SETTING, maxCool[3].deviceType)
        assertEquals(BydAutoserviceBridge.FID_SEAT_VENT_DRIVER_SET, maxCool[3].featureId)
        assertEquals(3, maxCool[3].value) // SDK level 2
        assertEquals(60L, maxCool[3].delayAfterMs)
        assertTrue(maxCool[3].optional)
        assertEquals(BydAutoserviceBridge.FID_SEAT_VENT_DRIVER_READ, maxCool[3].verifyReadFid)

        assertEquals(BydAutoserviceBridge.DEV_SETTING, maxCool[4].deviceType)
        assertEquals(BydAutoserviceBridge.FID_SEAT_HEAT_PASSENGER_SET, maxCool[4].featureId)
        assertEquals(1, maxCool[4].value) // SDK OFF
        assertEquals(60L, maxCool[4].delayAfterMs)
        assertTrue(maxCool[4].optional)
        assertEquals(BydAutoserviceBridge.FID_SEAT_HEAT_PASSENGER_READ, maxCool[4].verifyReadFid)

        assertEquals(BydAutoserviceBridge.DEV_SETTING, maxCool[5].deviceType)
        assertEquals(BydAutoserviceBridge.FID_SEAT_VENT_PASSENGER_SET, maxCool[5].featureId)
        assertEquals(3, maxCool[5].value) // SDK level 2
        assertEquals(0L, maxCool[5].delayAfterMs)
        assertTrue(maxCool[5].optional)
        assertEquals(BydAutoserviceBridge.FID_SEAT_VENT_PASSENGER_READ, maxCool[5].verifyReadFid)

        // SetMaxCool(false) keeps a single write turning Max Cool OFF without touching seats
        val maxCoolOff = bridge.resolveClimateCommand(ClimateCommand.SetMaxCool(false), emptyMap())
        assertEquals(1, maxCoolOff.size)
        assertEquals(BydAutoserviceBridge.DEV_AC, maxCoolOff[0].deviceType)
        assertEquals(BydAutoserviceBridge.FID_AC_MAX_COOLING_STATE_SET, maxCoolOff[0].featureId)
        assertEquals(0, maxCoolOff[0].value)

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
    fun controller_maxCoolUpdatesAndRevertsBothFrontSeatsOptimistically() = runTest {
        val initial = VehicleSnapshot(
            acOn = false,
            acMaxCool = false,
            acAutoMode = true,
            acTargetTempC = 23,
            acPassengerTempC = 24,
            acFanLevel = 2,
            acCycleMode = AcCycleMode.EXTERNAL,
            seatVentLevel = 0,
            seatHeatLevel = 2,
            seatPassVentLevel = 0,
            seatPassHeatLevel = 1
        )

        // 1. SetMaxCool(true) succeeds -> enables Max Cool + both front seats vent level 2 (heat off)
        val okStore = VehicleStateStore(initial)
        val okController = BydVehicleController(FakeAdbClient(context), prefs, okStore)
        val maxOn = okController.executeClimateCommand(ClimateCommand.SetMaxCool(true))
        assertTrue(maxOn.success)
        assertTrue(okStore.current.acOn)
        assertTrue(okStore.current.acMaxCool)
        assertEquals(ClimateCommand.MIN_TEMP_C, okStore.current.acTargetTempC)
        assertEquals(ClimateCommand.MIN_TEMP_C, okStore.current.acPassengerTempC)
        assertEquals(ClimateCommand.MAX_FAN_LEVEL, okStore.current.acFanLevel)
        assertEquals(2, okStore.current.seatVentLevel)
        assertEquals(0, okStore.current.seatHeatLevel)
        assertEquals(2, okStore.current.seatPassVentLevel)
        assertEquals(0, okStore.current.seatPassHeatLevel)

        // 2. SetMaxCool(true) hard rejection -> reverts A/C AND all 4 front seat levels
        val failAdb = FakeAdbClient(context) { cmd ->
            val markers = Regex("""echo\s+@@(W\d+)""").findAll(cmd).map { it.groupValues[1] }.toList()
            if (markers.isNotEmpty()) {
                ShellResult(
                    0,
                    markers.joinToString("\n") { "@@$it\nResult: Parcel(00000000 ffffd8e5   '........')" }
                )
            } else {
                ShellResult(0, "Result: Parcel(00000000 ffffd8e5   '........')")
            }
        }
        val failStore = VehicleStateStore(initial)
        val failController = BydVehicleController(failAdb, prefs, failStore)
        val failedClimate = failController.executeClimateCommand(ClimateCommand.SetMaxCool(true))
        assertFalse(failedClimate.success)
        assertFalse(failStore.current.acMaxCool)
        assertEquals(0, failStore.current.seatVentLevel)
        assertEquals(2, failStore.current.seatHeatLevel)
        assertEquals(0, failStore.current.seatPassVentLevel)
        assertEquals(1, failStore.current.seatPassHeatLevel)

        // 3. VehicleAction.AC_MAX_COOL succeeds & also reverts both front seats on failure
        val actionOkStore = VehicleStateStore(initial)
        val actionOkController = BydVehicleController(FakeAdbClient(context), prefs, actionOkStore)
        assertTrue(actionOkController.executeAction(VehicleAction.AC_MAX_COOL).success)
        assertTrue(actionOkStore.current.acMaxCool)
        assertEquals(2, actionOkStore.current.seatVentLevel)
        assertEquals(0, actionOkStore.current.seatHeatLevel)
        assertEquals(2, actionOkStore.current.seatPassVentLevel)
        assertEquals(0, actionOkStore.current.seatPassHeatLevel)

        val actionFailStore = VehicleStateStore(initial)
        val actionFailController = BydVehicleController(failAdb, prefs, actionFailStore)
        assertFalse(actionFailController.executeAction(VehicleAction.AC_MAX_COOL).success)
        assertFalse(actionFailStore.current.acMaxCool)
        assertEquals(0, actionFailStore.current.seatVentLevel)
        assertEquals(2, actionFailStore.current.seatHeatLevel)
        assertEquals(0, actionFailStore.current.seatPassVentLevel)
        assertEquals(1, actionFailStore.current.seatPassHeatLevel)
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

        val seatVentOffBoth = VoiceCommandRouter.route("Desligar ventilação dos bancos") as VoiceCommandResult.Climate
        assertEquals(ClimateCommand.TurnOffAllSeats, seatVentOffBoth.command)

        // Hot / Max Cool PT-BR phrases route to AC_MAX_COOL (A/C Max + both front seats cooling)
        val hotPhrases = listOf(
            "Tá calor",
            "Está calor",
            "Estou com calor",
            "Muito calor aqui",
            "Tá muito quente",
            "Que calorão",
            "Resfriar cabine",
            "Resfria a cabine",
            "Refrigerar no máximo",
            "Refrigera no máximo que está calor",
            "Gela tudo",
            "Max Cool",
            "Hot Day",
            "Modo calor",
            "Refrigerar bancos",
            "Ventilar bancos",
            "Ventilar banco motorista e passageiro"
        )
        for (phrase in hotPhrases) {
            val res = VoiceCommandRouter.route(phrase)
            assertTrue("Expected Action(AC_MAX_COOL) for '$phrase' but got $res", res is VoiceCommandResult.Action)
            assertEquals("Wrong action for '$phrase'", VehicleAction.AC_MAX_COOL, (res as VoiceCommandResult.Action).action)
        }

        val maxCoolOff = VoiceCommandRouter.route("Desligar max cool") as VoiceCommandResult.Climate
        assertEquals(ClimateCommand.SetMaxCool(false), maxCoolOff.command)

        assertTrue(VoiceCommandRouter.route("Fluxo rosto e pés") is VoiceCommandResult.Unknown)
        assertTrue(VoiceCommandRouter.route("Ligar ionizador") is VoiceCommandResult.Unknown)
    }
}
