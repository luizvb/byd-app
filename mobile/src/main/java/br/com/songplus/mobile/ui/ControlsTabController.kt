package br.com.songplus.mobile.ui

import br.com.songplus.mobile.data.CarSyncBundle
import br.com.songplus.mobile.databinding.TabMobileControlsBinding

class ControlsTabController(
    private val binding: TabMobileControlsBinding,
    private val onCommand: (String) -> Unit
) {
    private var drvTemp = 22
    private var passTemp = 22
    private var fanLevel = 2
    private var drvVent = 0
    private var drvHeat = 0
    private var passVent = 0
    private var passHeat = 0
    private var acEco = false
    private var frontDef = false
    private var rearDef = false
    private var purifier = false
    private var anion = false
    private var recircInternal = true

    init {
        binding.btnDrvTempMinus.setOnClickListener {
            drvTemp = (drvTemp - 1).coerceIn(17, 30)
            binding.tvDrvTempVal.text = "${drvTemp}°C"
            onCommand("AC_TEMP_DRIVER_$drvTemp")
        }
        binding.btnDrvTempPlus.setOnClickListener {
            drvTemp = (drvTemp + 1).coerceIn(17, 30)
            binding.tvDrvTempVal.text = "${drvTemp}°C"
            onCommand("AC_TEMP_DRIVER_$drvTemp")
        }
        binding.btnPassTempMinus.setOnClickListener {
            passTemp = (passTemp - 1).coerceIn(17, 30)
            binding.tvPassTempVal.text = "${passTemp}°C"
            onCommand("AC_TEMP_PASSENGER_$passTemp")
        }
        binding.btnPassTempPlus.setOnClickListener {
            passTemp = (passTemp + 1).coerceIn(17, 30)
            binding.tvPassTempVal.text = "${passTemp}°C"
            onCommand("AC_TEMP_PASSENGER_$passTemp")
        }
        binding.btnFanMinus.setOnClickListener {
            fanLevel = (fanLevel - 1).coerceIn(1, 7)
            binding.tvFanVal.text = "$fanLevel"
            onCommand("AC_FAN_$fanLevel")
        }
        binding.btnFanPlus.setOnClickListener {
            fanLevel = (fanLevel + 1).coerceIn(1, 7)
            binding.tvFanVal.text = "$fanLevel"
            onCommand("AC_FAN_$fanLevel")
        }

        binding.btnAcOn.setOnClickListener { onCommand("AC_ON") }
        binding.btnAcOff.setOnClickListener { onCommand("AC_OFF") }
        binding.btnAcMaxCool.setOnClickListener { onCommand("AC_MAX_COOL") }
        binding.btnAcAuto.setOnClickListener { onCommand("AC_AUTO_ON") }
        binding.btnAcEco.setOnClickListener { onCommand(if (acEco) "AC_ECO_OFF" else "AC_ECO_ON") }
        binding.btnAcSync.setOnClickListener { onCommand("AC_SYNC_ON") }
        binding.btnAcRecirc.setOnClickListener { onCommand(if (recircInternal) "AC_CYCLE_EXTERNAL" else "AC_CYCLE_INTERNAL") }
        binding.btnAcDefrostFront.setOnClickListener { onCommand(if (frontDef) "AC_DEFROST_OFF" else "AC_DEFROST_ON") }
        binding.btnAcDefrostRear.setOnClickListener { onCommand(if (rearDef) "AC_DEFROST_REAR_OFF" else "AC_DEFROST_REAR_ON") }
        binding.btnAcPurifier.setOnClickListener { onCommand(if (purifier) "AC_PURIFIER_OFF" else "AC_PURIFIER_ON") }
        binding.btnAcAnion.setOnClickListener { onCommand(if (anion) "AC_ANION_OFF" else "AC_ANION_ON") }

        binding.btnSeatDrvVent.setOnClickListener { onCommand("SEAT_VENT_DRIVER_${(drvVent + 1) % 3}") }
        binding.btnSeatDrvHeat.setOnClickListener { onCommand("SEAT_HEAT_DRIVER_${(drvHeat + 1) % 3}") }
        binding.btnSeatPassVent.setOnClickListener { onCommand("SEAT_VENT_PASSENGER_${(passVent + 1) % 3}") }
        binding.btnSeatPassHeat.setOnClickListener { onCommand("SEAT_HEAT_PASSENGER_${(passHeat + 1) % 3}") }
        binding.btnSeatsAllOff.setOnClickListener { onCommand("SEAT_ALL_OFF") }

        binding.btnModeEco.setOnClickListener { onCommand("DRIVE_MODE_ECO") }
        binding.btnModeNormal.setOnClickListener { onCommand("DRIVE_MODE_NORMAL") }
        binding.btnModeSport.setOnClickListener { onCommand("DRIVE_MODE_SPORT") }
        binding.btnModeSnow.setOnClickListener { onCommand("DRIVE_MODE_SNOW") }
        binding.btnEvMode.setOnClickListener { onCommand("EV_MODE") }
        binding.btnHevMode.setOnClickListener { onCommand("HEV_MODE") }
        binding.btnRegenHigh.setOnClickListener { onCommand("REGEN_HIGH") }
        binding.btnRegenStd.setOnClickListener { onCommand("REGEN_STANDARD") }
        binding.btnSocOff.setOnClickListener { onCommand("SOC_TARGET_OFF") }
        binding.btnSoc30.setOnClickListener { onCommand("SOC_TARGET_30") }
        binding.btnSoc50.setOnClickListener { onCommand("SOC_TARGET_50") }
        binding.btnSoc70.setOnClickListener { onCommand("SOC_TARGET_70") }
        binding.btnBrakeNormal.setOnClickListener { onCommand("BRAKE_COMFORT") }
        binding.btnBrakeSport.setOnClickListener { onCommand("BRAKE_SPORT") }
        binding.btnSteerComfort.setOnClickListener { onCommand("STEERING_COMFORT") }
        binding.btnSteerSport.setOnClickListener { onCommand("STEERING_SPORT") }
        binding.btnLaneOff.setOnClickListener { onCommand("LKA_OFF") }
        binding.btnLaneWarn.setOnClickListener { onCommand("LANE_ASSIST_WARNING") }
        binding.btnLaneKeep.setOnClickListener { onCommand("LANE_ASSIST_KEEP") }

        binding.btnDoorsLock.setOnClickListener { onCommand("DOORS_LOCK") }
        binding.btnDoorsUnlock.setOnClickListener { onCommand("DOORS_UNLOCK") }
        binding.btnTrunkToggle.setOnClickListener { onCommand("TRUNK_TOGGLE") }
        binding.btnWinClose.setOnClickListener { onCommand("WINDOWS_CLOSE_ALL") }
        binding.btnWinVent.setOnClickListener { onCommand("WINDOWS_VENT") }
        binding.btnWinOpen.setOnClickListener { onCommand("WINDOWS_OPEN_ALL") }
        binding.btnWinFl.setOnClickListener { onCommand("WINDOW_FL_TOGGLE") }
        binding.btnWinFr.setOnClickListener { onCommand("WINDOW_FR_TOGGLE") }
        binding.btnWinRl.setOnClickListener { onCommand("WINDOW_RL_TOGGLE") }
        binding.btnWinRr.setOnClickListener { onCommand("WINDOW_RR_TOGGLE") }
        binding.btnSunroofOpen.setOnClickListener { onCommand("SUNROOF_OPEN") }
        binding.btnSunroofTilt.setOnClickListener { onCommand("SUNROOF_TILT") }
        binding.btnSunroofClose.setOnClickListener { onCommand("SUNROOF_CLOSE") }
        binding.btnSunshadeOpen.setOnClickListener { onCommand("SUNSHADE_OPEN") }
        binding.btnSunshadeClose.setOnClickListener { onCommand("SUNSHADE_CLOSE") }
        binding.btnLightsHorn.setOnClickListener { onCommand("LIGHTS_FLASH_HORN") }
    }

    fun render(bundle: CarSyncBundle) {
        val s = bundle.status
        drvTemp = s.acTargetTempC.coerceIn(17, 30)
        passTemp = s.acPassengerTempC.coerceIn(17, 30)
        fanLevel = s.acFanLevel.coerceIn(1, 7)
        drvVent = s.seatVentLevel
        drvHeat = s.seatHeatLevel
        passVent = s.seatPassVentLevel
        passHeat = s.seatPassHeatLevel
        acEco = s.acEcoMode
        frontDef = s.acFrontDefrost
        rearDef = s.acRearDefrost
        purifier = s.acAirPurifier
        anion = s.acAnion
        recircInternal = s.acCycleMode.equals("INTERNAL", ignoreCase = true)

        binding.tvCtrlClimateSummary.text = "Clima · ${s.climateSummary()}"
        binding.tvDrvTempVal.text = "${drvTemp}°C"
        binding.tvPassTempVal.text = "${passTemp}°C"
        binding.tvFanVal.text = "$fanLevel"
        binding.btnAcEco.text = if (acEco) "Eco ✓" else "Eco"
        binding.btnAcRecirc.text = if (recircInternal) "Interno" else "Externo"
        binding.btnAcDefrostFront.text = if (frontDef) "Desemb. D ✓" else "Desemb. D"
        binding.btnAcDefrostRear.text = if (rearDef) "Desemb. T ✓" else "Desemb. T"
        binding.btnAcPurifier.text = if (purifier) "PM2.5 ✓" else "PM2.5"
        binding.btnAcAnion.text = if (anion) "Ioniz. ✓" else "Ioniz."

        binding.tvCtrlSeatsSummary.text =
            "Bancos · Mot V$drvVent/A$drvHeat · Pas V$passVent/A$passHeat"
        binding.btnSeatDrvVent.text = "Mot V$drvVent"
        binding.btnSeatDrvHeat.text = "Mot A$drvHeat"
        binding.btnSeatPassVent.text = "Pas V$passVent"
        binding.btnSeatPassHeat.text = "Pas A$passHeat"

        binding.btnModeEco.text = if (s.driveMode.equals("Eco", true)) "Eco ✓" else "Eco"
        binding.btnModeNormal.text = if (s.driveMode.equals("Normal", true)) "Normal ✓" else "Normal"
        binding.btnModeSport.text = if (s.driveMode.equals("Sport", true)) "Sport ✓" else "Sport"
        binding.btnModeSnow.text = if (s.driveMode.equals("Neve", true)) "Neve ✓" else "Neve"
        binding.btnEvMode.text = if (s.evHevMode.equals("EV", true)) "EV ✓" else "EV"
        binding.btnHevMode.text = if (s.evHevMode.equals("HEV", true)) "HEV ✓" else "HEV"
        binding.btnSocOff.text = if (s.socTargetPercent == 0) "Auto ✓" else "Auto"
        binding.btnSoc30.text = if (s.socTargetPercent == 30) "30% ✓" else "30%"
        binding.btnSoc50.text = if (s.socTargetPercent == 50) "50% ✓" else "50%"
        binding.btnSoc70.text = if (s.socTargetPercent == 70) "70% ✓" else "70%"
        binding.btnRegenHigh.text = if (s.highRegen) "Regen+ ✓" else "Regen+"
        binding.btnRegenStd.text = if (!s.highRegen) "Regen- ✓" else "Regen-"
        binding.btnBrakeNormal.text = if (!s.brakeFeel.equals("Sport", true)) "Freio N ✓" else "Freio N"
        binding.btnBrakeSport.text = if (s.brakeFeel.equals("Sport", true)) "Freio S ✓" else "Freio S"
        binding.btnSteerComfort.text = if (!s.steeringFeel.equals("Sport", true)) "Dir. C ✓" else "Dir. C"
        binding.btnSteerSport.text = if (s.steeringFeel.equals("Sport", true)) "Dir. S ✓" else "Dir. S"
        binding.btnLaneOff.text = if (s.laneAssistMode.equals("Off", true)) "Off ✓" else "Off"
        binding.btnLaneWarn.text = if (s.laneAssistMode.equals("Avisos", true)) "Avisos ✓" else "Avisos"
        binding.btnLaneKeep.text = if (s.laneAssistMode.equals("Manutencao", true)) "Manut. ✓" else "Manut."
    }

    fun showFeedback(message: String) {
        binding.tvControlFeedback.text = message
    }
}
