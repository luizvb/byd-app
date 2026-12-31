package br.com.songplus.companion.features

import br.com.songplus.companion.automation.AcCycleMode
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.SeatPosition
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SunroofState
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.WindowState

/**
 * Automated actions recommended/emitted by [WeatherSolarAutomation].
 * Strictly respects `CAPABILITIES_SONG_PLUS_2024.md`:
 * - Only FRONT seats (driver/passenger) are ever controlled.
 * - Never emits wind direction, ionizer, A/C Eco, or rear seat commands.
 * - Window/sunroof auto-close runs ONLY in Park (`P`) with safety notification.
 */
data class WeatherAutomationPlan(
    val vehicleActions: List<VehicleAction>,
    val climateCommands: List<ClimateCommand>,
    val reasonSummaryPt: String,
    val notifyTelegram: Boolean,
    val safetyWarningPt: String? = null
) {
    val isEmpty: Boolean get() = vehicleActions.isEmpty() && climateCommands.isEmpty() && safetyWarningPt == null
}

/**
 * Connects previously idle prefs (`AppPrefs.sunshadeAutoMode` and `AppPrefs.seatAutoTempEnabled`)
 * with live Open-Meteo weather/UV/rain data and vehicle state.
 */
class WeatherSolarAutomation(
    private val prefs: AppPrefs,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val COOLDOWN_RAIN_MS = 10L * 60_000L
        const val COOLDOWN_SUNSHADE_MS = 30L * 60_000L
        const val COOLDOWN_SEAT_MS = 20L * 60_000L
        const val COOLDOWN_DEFOG_MS = 15L * 60_000L
        const val HIGH_HUMIDITY_DEFOG_PERCENT = 85
        const val SEAT_VENT_LEVEL1_TEMP_C = 27
        const val SEAT_VENT_LEVEL2_TEMP_C = 32
        const val SEAT_HEAT_LEVEL1_TEMP_C = 14
    }

    @Volatile
    private var lastRainCloseMs: Long = 0L

    @Volatile
    private var lastSunshadeMs: Long = 0L

    @Volatile
    private var lastSeatAdjustMs: Long = 0L

    @Volatile
    private var lastDefogMs: Long = 0L

    fun evaluate(
        snapshot: VehicleSnapshot,
        forecast: OpenMeteoForecast?
    ): WeatherAutomationPlan {
        val now = clockMs()
        val actions = mutableListOf<VehicleAction>()
        val climateCmds = mutableListOf<ClimateCommand>()
        val reasons = mutableListOf<String>()
        var notifyTelegram = false
        var safetyWarning: String? = null

        val inPark = snapshot.gear.equals("P", ignoreCase = true)
        val outsideTempC = forecast?.currentTempC?.toInt() ?: snapshot.outsideTempC

        // 1. Rain imminent / active while PARKED -> close windows & sunroof with safety warning
        if (prefs.weatherAutomationEnabled && forecast?.rainImminent == true && inPark) {
            val needCloseWindows = snapshot.windowsState != WindowState.CLOSED
            val needCloseSunroof = snapshot.sunroofState != SunroofState.CLOSED
            if ((needCloseWindows || needCloseSunroof) && (now - lastRainCloseMs) >= COOLDOWN_RAIN_MS) {
                if (needCloseWindows) actions.add(VehicleAction.WINDOWS_CLOSE_ALL)
                if (needCloseSunroof) actions.add(VehicleAction.SUNROOF_CLOSE)
                lastRainCloseMs = now
                notifyTelegram = true
                val probTxt = "${forecast.nextHourRainProbabilityPercent}%"
                reasons.add("Chuva iminente ($probTxt) — fechando vidros/teto em P")
                safetyWarning = "Fechamento automático por chuva acionado em P. Confira se não há mãos ou objetos nos vidros."
            }
        }

        // 2. Sunshade automation (reuses AppPrefs.sunshadeAutoMode: "Off", "Always", "WhenCool")
        val shadeMode = prefs.sunshadeAutoMode.trim()
        if (prefs.weatherAutomationEnabled && !shadeMode.equals("Off", ignoreCase = true)) {
            val shouldCloseShade = when {
                shadeMode.equals("Always", ignoreCase = true) ->
                    snapshot.sunshadeOpen && (forecast?.highUv == true || outsideTempC >= prefs.hotDayTempThresholdC)
                shadeMode.equals("WhenCool", ignoreCase = true) ->
                    snapshot.sunshadeOpen && (forecast?.highUv == true || outsideTempC >= prefs.hotDayTempThresholdC + 2)
                else -> false
            }
            if (shouldCloseShade && (now - lastSunshadeMs) >= COOLDOWN_SUNSHADE_MS) {
                actions.add(VehicleAction.SUNSHADE_CLOSE)
                lastSunshadeMs = now
                val uvTxt = forecast?.let { "UV %.1f".format(it.currentUvIndex) } ?: "calor"
                reasons.add("Sol forte ($uvTxt, ${outsideTempC}°C) — fechando cortina do teto")
            }
        }

        // 3. Front driver seat auto ventilation/heating (reuses AppPrefs.seatAutoTempEnabled)
        // Strictly DRIVER front seat only (never touches rear seats — unsupported on Song Plus 2024 BR).
        if (prefs.seatAutoTempEnabled && (now - lastSeatAdjustMs) >= COOLDOWN_SEAT_MS) {
            when {
                outsideTempC >= SEAT_VENT_LEVEL2_TEMP_C && snapshot.seatVentLevel < 2 -> {
                    climateCmds.add(ClimateCommand.SetSeatVent(SeatPosition.DRIVER, 2))
                    lastSeatAdjustMs = now
                    reasons.add("${outsideTempC}°C externo — ventilação banco motorista nível 2")
                }
                outsideTempC >= SEAT_VENT_LEVEL1_TEMP_C && snapshot.seatVentLevel == 0 && snapshot.seatHeatLevel == 0 -> {
                    climateCmds.add(ClimateCommand.SetSeatVent(SeatPosition.DRIVER, 1))
                    lastSeatAdjustMs = now
                    reasons.add("${outsideTempC}°C externo — ventilação banco motorista nível 1")
                }
                outsideTempC <= SEAT_HEAT_LEVEL1_TEMP_C && snapshot.seatHeatLevel == 0 && snapshot.seatVentLevel == 0 -> {
                    climateCmds.add(ClimateCommand.SetSeatHeat(SeatPosition.DRIVER, 1))
                    lastSeatAdjustMs = now
                    reasons.add("${outsideTempC}°C externo — aquecimento banco motorista nível 1")
                }
            }
        }

        // 4. Driving in rain + high humidity -> defog suggestion/action (no wind-direction command!)
        if (prefs.weatherAutomationEnabled && !inPark && forecast != null &&
            forecast.isRainingNow && forecast.currentHumidityPercent >= HIGH_HUMIDITY_DEFOG_PERCENT &&
            (now - lastDefogMs) >= COOLDOWN_DEFOG_MS
        ) {
            var addedDefog = false
            if (!snapshot.acFrontDefrost) {
                climateCmds.add(ClimateCommand.SetFrontDefrost(true))
                addedDefog = true
            }
            if (snapshot.acCycleMode == AcCycleMode.INTERNAL) {
                climateCmds.add(ClimateCommand.SetCycleMode(AcCycleMode.EXTERNAL))
                addedDefog = true
            }
            if (addedDefog) {
                lastDefogMs = now
                reasons.add("Chuva e umidade ${forecast.currentHumidityPercent}% — desembaçador dianteiro e ar externo")
            }
        }

        return WeatherAutomationPlan(
            vehicleActions = actions,
            climateCommands = climateCmds,
            reasonSummaryPt = reasons.joinToString(" · "),
            notifyTelegram = notifyTelegram,
            safetyWarningPt = safetyWarning
        )
    }

    fun resetCooldowns() {
        lastRainCloseMs = 0L
        lastSunshadeMs = 0L
        lastSeatAdjustMs = 0L
        lastDefogMs = 0L
    }
}
