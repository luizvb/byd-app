package br.com.songplus.mobile.ui

import android.view.HapticFeedbackConstants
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
    private var frontDef = false
    private var rearDef = false
    private var purifier = false
    private var recircInternal = true
    private var busy = false

    private val allActionButtons by lazy {
        listOf(
            binding.btnDrvTempMinus, binding.btnDrvTempPlus,
            binding.btnPassTempMinus, binding.btnPassTempPlus,
            binding.btnFanMinus, binding.btnFanPlus,
            binding.btnAcOn, binding.btnAcOff, binding.btnAcMaxCool,
            binding.btnAcAuto, binding.btnAcSync, binding.btnAcRecirc,
            binding.btnAcDefrostFront, binding.btnAcDefrostRear, binding.btnAcPurifier,
            binding.btnSeatDrvVent, binding.btnSeatDrvHeat,
            binding.btnSeatPassVent, binding.btnSeatPassHeat, binding.btnSeatsAllOff,
            binding.btnModeEco, binding.btnModeNormal, binding.btnModeSport, binding.btnModeSnow,
            binding.btnEvMode, binding.btnHevMode, binding.btnRegenHigh, binding.btnRegenStd,
            binding.btnSocOff, binding.btnSoc30, binding.btnSoc50, binding.btnSoc70,
            binding.btnBrakeNormal, binding.btnBrakeSport, binding.btnSteerComfort, binding.btnSteerSport,
            binding.btnLaneOff, binding.btnLaneWarn, binding.btnLaneKeep,
            binding.btnDoorsLock, binding.btnDoorsUnlock, binding.btnTrunkToggle,
            binding.btnWinClose, binding.btnWinVent, binding.btnWinOpen,
            binding.btnWinFl, binding.btnWinFr, binding.btnWinRl, binding.btnWinRr,
            binding.btnSunroofOpen, binding.btnSunroofTilt, binding.btnSunroofClose,
            binding.btnSunshadeOpen, binding.btnSunshadeClose, binding.btnLightsHorn
        )
    }

    private fun send(cmd: String) {
        if (busy) return
        binding.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        onCommand(cmd)
    }

    init {
        binding.btnDrvTempMinus.setOnClickListener {
            if (busy) return@setOnClickListener
            drvTemp = (drvTemp - 1).coerceIn(MIN_TEMP_C, MAX_TEMP_C)
            binding.tvDrvTempVal.text = formatTemp(drvTemp)
            send("AC_TEMP_DRIVER_$drvTemp")
        }
        binding.btnDrvTempPlus.setOnClickListener {
            if (busy) return@setOnClickListener
            drvTemp = (drvTemp + 1).coerceIn(MIN_TEMP_C, MAX_TEMP_C)
            binding.tvDrvTempVal.text = formatTemp(drvTemp)
            send("AC_TEMP_DRIVER_$drvTemp")
        }
        binding.btnPassTempMinus.setOnClickListener {
            if (busy) return@setOnClickListener
            passTemp = (passTemp - 1).coerceIn(MIN_TEMP_C, MAX_TEMP_C)
            binding.tvPassTempVal.text = formatTemp(passTemp)
            send("AC_TEMP_PASSENGER_$passTemp")
        }
        binding.btnPassTempPlus.setOnClickListener {
            if (busy) return@setOnClickListener
            passTemp = (passTemp + 1).coerceIn(MIN_TEMP_C, MAX_TEMP_C)
            binding.tvPassTempVal.text = formatTemp(passTemp)
            send("AC_TEMP_PASSENGER_$passTemp")
        }
        binding.btnFanMinus.setOnClickListener {
            if (busy) return@setOnClickListener
            fanLevel = (fanLevel - 1).coerceIn(0, MAX_FAN_LEVEL)
            binding.tvFanVal.text = formatFan(fanLevel)
            send("AC_FAN_$fanLevel")
        }
        binding.btnFanPlus.setOnClickListener {
            if (busy) return@setOnClickListener
            fanLevel = (fanLevel + 1).coerceIn(0, MAX_FAN_LEVEL)
            binding.tvFanVal.text = formatFan(fanLevel)
            send("AC_FAN_$fanLevel")
        }

        binding.btnAcOn.setOnClickListener { send("AC_ON") }
        binding.btnAcOff.setOnClickListener { send("AC_OFF") }
        binding.btnAcMaxCool.setOnClickListener { send("AC_MAX_COOL") }
        binding.btnAcAuto.setOnClickListener { send("AC_AUTO_ON") }
        binding.btnAcSync.setOnClickListener { send("AC_SYNC_ON") }
        binding.btnAcRecirc.setOnClickListener { send(if (recircInternal) "AC_CYCLE_EXTERNAL" else "AC_CYCLE_INTERNAL") }
        binding.btnAcDefrostFront.setOnClickListener { send(if (frontDef) "AC_DEFROST_OFF" else "AC_DEFROST_ON") }
        binding.btnAcDefrostRear.setOnClickListener { send(if (rearDef) "AC_DEFROST_REAR_OFF" else "AC_DEFROST_REAR_ON") }
        binding.btnAcPurifier.setOnClickListener { send(if (purifier) "AC_PURIFIER_OFF" else "AC_PURIFIER_ON") }

        binding.btnSeatDrvVent.setOnClickListener { send("SEAT_VENT_DRIVER_${(drvVent + 1) % 3}") }
        binding.btnSeatDrvHeat.setOnClickListener { send("SEAT_HEAT_DRIVER_${(drvHeat + 1) % 3}") }
        binding.btnSeatPassVent.setOnClickListener { send("SEAT_VENT_PASSENGER_${(passVent + 1) % 3}") }
        binding.btnSeatPassHeat.setOnClickListener { send("SEAT_HEAT_PASSENGER_${(passHeat + 1) % 3}") }
        binding.btnSeatsAllOff.setOnClickListener { send("SEAT_ALL_OFF") }

        binding.btnModeEco.setOnClickListener { send("DRIVE_MODE_ECO") }
        binding.btnModeNormal.setOnClickListener { send("DRIVE_MODE_NORMAL") }
        binding.btnModeSport.setOnClickListener { send("DRIVE_MODE_SPORT") }
        binding.btnModeSnow.setOnClickListener { send("DRIVE_MODE_SNOW") }
        binding.btnEvMode.setOnClickListener { send("EV_MODE") }
        binding.btnHevMode.setOnClickListener { send("HEV_MODE") }
        binding.btnRegenHigh.setOnClickListener { send("REGEN_HIGH") }
        binding.btnRegenStd.setOnClickListener { send("REGEN_STANDARD") }
        binding.btnSocOff.setOnClickListener { send("SOC_TARGET_OFF") }
        binding.btnSoc30.setOnClickListener { send("SOC_TARGET_30") }
        binding.btnSoc50.setOnClickListener { send("SOC_TARGET_50") }
        binding.btnSoc70.setOnClickListener { send("SOC_TARGET_70") }
        binding.btnBrakeNormal.setOnClickListener { send("BRAKE_COMFORT") }
        binding.btnBrakeSport.setOnClickListener { send("BRAKE_SPORT") }
        binding.btnSteerComfort.setOnClickListener { send("STEERING_COMFORT") }
        binding.btnSteerSport.setOnClickListener { send("STEERING_SPORT") }
        binding.btnLaneOff.setOnClickListener { send("LKA_OFF") }
        binding.btnLaneWarn.setOnClickListener { send("LANE_ASSIST_WARNING") }
        binding.btnLaneKeep.setOnClickListener { send("LANE_ASSIST_KEEP") }

        binding.btnDoorsLock.setOnClickListener { send("DOORS_LOCK") }
        binding.btnDoorsUnlock.setOnClickListener { send("DOORS_UNLOCK") }
        binding.btnTrunkToggle.setOnClickListener { send("TRUNK_TOGGLE") }
        binding.btnWinClose.setOnClickListener { send("WINDOWS_CLOSE_ALL") }
        binding.btnWinVent.setOnClickListener { send("WINDOWS_VENT") }
        binding.btnWinOpen.setOnClickListener { send("WINDOWS_OPEN_ALL") }
        binding.btnWinFl.setOnClickListener { send("WINDOW_FL_TOGGLE") }
        binding.btnWinFr.setOnClickListener { send("WINDOW_FR_TOGGLE") }
        binding.btnWinRl.setOnClickListener { send("WINDOW_RL_TOGGLE") }
        binding.btnWinRr.setOnClickListener { send("WINDOW_RR_TOGGLE") }
        binding.btnSunroofOpen.setOnClickListener { send("SUNROOF_OPEN") }
        binding.btnSunroofTilt.setOnClickListener { send("SUNROOF_TILT") }
        binding.btnSunroofClose.setOnClickListener { send("SUNROOF_CLOSE") }
        binding.btnSunshadeOpen.setOnClickListener { send("SUNSHADE_OPEN") }
        binding.btnSunshadeClose.setOnClickListener { send("SUNSHADE_CLOSE") }
        binding.btnLightsHorn.setOnClickListener { send("LIGHTS_FLASH_HORN") }
    }

    fun setBusy(isBusy: Boolean) {
        busy = isBusy
        val alpha = if (isBusy) 0.65f else 1f
        allActionButtons.forEach {
            it.isEnabled = !isBusy
            it.alpha = alpha
        }
    }

    fun render(bundle: CarSyncBundle) {
        val s = bundle.status
        drvTemp = s.acTargetTempC.coerceIn(MIN_TEMP_C, MAX_TEMP_C)
        passTemp = s.acPassengerTempC.coerceIn(MIN_TEMP_C, MAX_TEMP_C)
        fanLevel = s.acFanLevel.coerceIn(0, MAX_FAN_LEVEL)
        drvVent = s.seatVentLevel
        drvHeat = s.seatHeatLevel
        passVent = s.seatPassVentLevel
        passHeat = s.seatPassHeatLevel
        frontDef = s.acFrontDefrost
        rearDef = s.acRearDefrost
        purifier = s.acAirPurifier
        recircInternal = s.acCycleMode.equals("INTERNAL", ignoreCase = true)

        binding.tvCtrlClimateSummary.text = "Clima · ${s.climateSummary()}"
        binding.tvDrvTempVal.text = formatTemp(drvTemp)
        binding.tvPassTempVal.text = formatTemp(passTemp)
        binding.tvFanVal.text = formatFan(fanLevel)

        MobileUiUtils.styleControlButton(binding.btnAcOn, s.acOn, cyan = true)
        MobileUiUtils.styleControlButton(binding.btnAcOff, !s.acOn)
        MobileUiUtils.styleControlButton(binding.btnAcMaxCool, s.acMaxCool, cyan = true)
        MobileUiUtils.styleControlButton(binding.btnAcAuto, s.acAutoMode && s.acOn)
        MobileUiUtils.styleControlButton(binding.btnAcSync, !s.acDualZone)
        binding.btnAcRecirc.text = if (recircInternal) "Interno" else "Externo"
        MobileUiUtils.styleControlButton(binding.btnAcRecirc, recircInternal)
        MobileUiUtils.styleControlButton(binding.btnAcDefrostFront, frontDef, cyan = true)
        MobileUiUtils.styleControlButton(binding.btnAcDefrostRear, rearDef, cyan = true)
        MobileUiUtils.styleControlButton(binding.btnAcPurifier, purifier)

        binding.tvCtrlSeatsSummary.text =
            "Bancos · Mot V$drvVent/A$drvHeat · Pas V$passVent/A$passHeat"
        binding.btnSeatDrvVent.text = "Mot V$drvVent"
        binding.btnSeatDrvHeat.text = "Mot A$drvHeat"
        binding.btnSeatPassVent.text = "Pas V$passVent"
        binding.btnSeatPassHeat.text = "Pas A$passHeat"
        MobileUiUtils.styleControlButton(binding.btnSeatDrvVent, drvVent > 0, cyan = true)
        MobileUiUtils.styleControlButton(binding.btnSeatDrvHeat, drvHeat > 0)
        MobileUiUtils.styleControlButton(binding.btnSeatPassVent, passVent > 0, cyan = true)
        MobileUiUtils.styleControlButton(binding.btnSeatPassHeat, passHeat > 0)

        MobileUiUtils.styleControlButton(binding.btnModeEco, s.driveMode.equals("Eco", true), cyan = true)
        MobileUiUtils.styleControlButton(binding.btnModeNormal, s.driveMode.equals("Normal", true), cyan = true)
        MobileUiUtils.styleControlButton(binding.btnModeSport, s.driveMode.equals("Sport", true), cyan = true)
        MobileUiUtils.styleControlButton(binding.btnModeSnow, s.driveMode.equals("Neve", true), cyan = true)
        MobileUiUtils.styleControlButton(binding.btnEvMode, s.evHevMode.equals("EV", true))
        MobileUiUtils.styleControlButton(binding.btnHevMode, s.evHevMode.equals("HEV", true))
        MobileUiUtils.styleControlButton(binding.btnSocOff, s.socTargetPercent == 0, cyan = true)
        MobileUiUtils.styleControlButton(binding.btnSoc30, s.socTargetPercent == 30, cyan = true)
        MobileUiUtils.styleControlButton(binding.btnSoc50, s.socTargetPercent == 50, cyan = true)
        MobileUiUtils.styleControlButton(binding.btnSoc70, s.socTargetPercent == 70, cyan = true)
        MobileUiUtils.styleControlButton(binding.btnRegenHigh, s.highRegen)
        MobileUiUtils.styleControlButton(binding.btnRegenStd, !s.highRegen)
        MobileUiUtils.styleControlButton(binding.btnBrakeNormal, !s.brakeFeel.equals("Sport", true))
        MobileUiUtils.styleControlButton(binding.btnBrakeSport, s.brakeFeel.equals("Sport", true))
        MobileUiUtils.styleControlButton(binding.btnSteerComfort, !s.steeringFeel.equals("Sport", true))
        MobileUiUtils.styleControlButton(binding.btnSteerSport, s.steeringFeel.equals("Sport", true))
        MobileUiUtils.styleControlButton(binding.btnLaneOff, s.laneAssistMode.equals("Off", true))
        MobileUiUtils.styleControlButton(binding.btnLaneWarn, s.laneAssistMode.equals("Avisos", true))
        MobileUiUtils.styleControlButton(
            binding.btnLaneKeep,
            s.laneAssistMode.equals("Manutencao", true) || s.laneAssistMode.equals("Manutenção", true)
        )

        MobileUiUtils.styleControlButton(binding.btnDoorsLock, s.doorsLocked)
        MobileUiUtils.styleControlButton(binding.btnDoorsUnlock, !s.doorsLocked)
        MobileUiUtils.styleControlButton(binding.btnTrunkToggle, s.trunkOpen)
    }

    fun showFeedback(message: String, isError: Boolean = false, isPending: Boolean = false) {
        binding.tvControlFeedback.text = message
        binding.tvControlFeedback.setTextColor(
            when {
                isError -> ObsidianTokens.ERROR
                isPending -> ObsidianTokens.EV_CYAN
                else -> ObsidianTokens.PRIMARY
            }
        )
    }

    private fun formatTemp(tempC: Int): String = when {
        tempC <= MIN_TEMP_C -> "LO"
        tempC >= MAX_TEMP_C -> "HI"
        else -> "${tempC}°C"
    }

    private fun formatFan(level: Int): String = if (level <= 0) "Off" else "$level"

    companion object {
        const val MIN_TEMP_C = 17
        const val MAX_TEMP_C = 33
        const val MAX_FAN_LEVEL = 7
    }
}
