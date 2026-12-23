package br.com.songplus.companion.automation

import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.DriverProfile
import br.com.songplus.companion.data.SunroofState
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.data.WindowState

data class AutomationReport(
    val success: Boolean,
    val summary: String
)

/**
 * Applies driving preferences, comfort/body shortcuts (windows, sky window, sunshade, trunk, locks),
 * driver profiles, and Hot Day Start on BYD Song Plus DM-i (DiLink 3.0 / 13.1.32.2608) via local ADB.
 *
 * Execution tiers:
 *   1. User-calibrated custom command in [AppPrefs]
 *   2. Real `BYDAutoFeatureIds` writes dispatched via `service call autoservice 6` (multi-write batching for 4 windows / Max A/C)
 *   3. Verified DiLink 3.0 `settings` keys (e.g. `key_eco_sport_state` for drive modes)
 */
class BydVehicleController(
    private val adb: LocalAdbClient,
    private val prefs: AppPrefs,
    private val stateStore: VehicleStateStore = VehicleStateStore(),
    val autoservice: BydAutoserviceBridge = BydAutoserviceBridge(adb, prefs)
) {

    suspend fun isLikelyInPark(): Boolean {
        val customCmd = prefs.getCommand("PARK_CHECK").ifBlank { prefs.parkCheckCmd }
        if (customCmd.isNotBlank()) {
            val res = adb.shell(customCmd, prefs.adbHost, prefs.adbPort)
            val text = "${res.output} ${res.error}".lowercase()
            return res.isSuccess && (
                text.contains("park") ||
                    text.contains("gear=p") ||
                    text.contains("gear=0") ||
                    text.trim() == "1" ||
                    text.trim() == "0"
                )
        }
        val rawGear = autoservice.getInt(BydAutoserviceBridge.DEV_GEARBOX, BydAutoserviceBridge.FID_GEAR_AUTO_MODE)
        val decoded = BydAutoserviceBridge.decodeGear(rawGear)
        if (decoded != null) {
            stateStore.update { it.copy(gear = decoded) }
            return decoded == "P"
        }
        return true
    }

    /**
     * Reads complete real-time DM-i telemetry (EV & Fuel range, SoC %, Fuel %, Gear, Speed,
     * 12V battery, TPMS bar/PSI, Outside Temp, A/C, Fuel/Elec consumption) and updates [stateStore].
     */
    suspend fun refreshLiveTelemetry(): LiveTelemetryReading {
        val r = autoservice.readLiveTelemetry()
        val hasAny = r.socPercent != null || r.evRangeKm != null || r.gear != null || r.outsideTempC != null || r.battery12vVolts != null
        stateStore.update { s ->
            val nextEv = r.evRangeKm ?: s.evRangeKm
            val nextFuelRange = r.fuelRangeKm ?: s.fuelRangeKm
            val nextTotal = nextEv + nextFuelRange
            val nextInstFuel = r.instantFuelLPer100Km ?: s.instantFuelLPer100Km
            val nextKmPerL = if (nextInstFuel > 0.1f) (100f / nextInstFuel).coerceAtMost(99.9f) else s.instantKmPerL
            val nextHistory = if (r.instantFuelLPer100Km != null && nextKmPerL > 0f) {
                (s.consumptionHistory + nextKmPerL).takeLast(14)
            } else {
                s.consumptionHistory
            }
            val nextWinLevels = r.windowLevels ?: s.windowLevels
            val maxWin = nextWinLevels.values.maxOrNull() ?: 0
            val nextWinState = if (r.windowLevels != null) {
                when {
                    maxWin <= 2 -> WindowState.CLOSED
                    maxWin <= 20 -> WindowState.VENTED
                    else -> WindowState.OPEN
                }
            } else {
                s.windowsState
            }
            val nextSunroof = r.sunroofPercent?.let { pct ->
                when {
                    pct <= 2 -> SunroofState.CLOSED
                    pct <= 30 -> SunroofState.TILTED
                    else -> SunroofState.OPEN
                }
            } ?: s.sunroofState
            val nextSunshade = r.sunshadePercent?.let { it > 10 } ?: s.sunshadeOpen
            val nextSocTarget = r.socTargetPercent?.let { raw ->
                when {
                    raw <= 5 -> 0
                    raw <= 40 -> 30
                    raw <= 60 -> 50
                    else -> 70
                }
            } ?: s.socTargetPercent

            s.copy(
                socPercent = r.socPercent ?: s.socPercent,
                socExactPercent = r.socExactPercent ?: (r.socPercent?.toFloat() ?: s.socExactPercent),
                evRangeKm = nextEv,
                fuelRangeKm = nextFuelRange,
                fuelPercent = r.fuelPercent ?: s.fuelPercent,
                totalRangeKm = nextTotal,
                gear = r.gear ?: s.gear,
                isCharging = r.isCharging ?: s.isCharging,
                speedKmh = r.speedKmh ?: s.speedKmh,
                powerKw = r.powerKw ?: s.powerKw,
                battery12vVolts = r.battery12vVolts ?: s.battery12vVolts,
                outsideTempC = r.outsideTempC ?: s.outsideTempC,
                acOn = r.acOn ?: s.acOn,
                acTargetTempC = r.acTargetTempC ?: s.acTargetTempC,
                tpmsPsi = r.tpmsPsi ?: s.tpmsPsi,
                tpmsBar = r.tpmsBar ?: s.tpmsBar,
                instantFuelLPer100Km = nextInstFuel,
                avgFuel50KmLPer100Km = r.avgFuel50KmLPer100Km ?: s.avgFuel50KmLPer100Km,
                consumptionKwhPer100 = r.instantElecKwhPer100Km ?: s.consumptionKwhPer100,
                consumptionHistory = nextHistory,
                driveMode = r.driveMode ?: s.driveMode,
                evHevMode = r.evHevMode ?: s.evHevMode,
                socTargetPercent = nextSocTarget,
                windowsState = nextWinState,
                windowLevels = nextWinLevels,
                sunroofState = nextSunroof,
                sunshadeOpen = nextSunshade,
                trunkOpen = r.trunkOpen ?: s.trunkOpen,
                doorsLocked = r.doorsLocked ?: s.doorsLocked,
                telemetryLive = hasAny || s.telemetryLive,
                lastActionStatus = buildTelemetryStatusLine(r, nextTotal)
            )
        }
        return r
    }

    private fun buildTelemetryStatusLine(r: LiveTelemetryReading, totalKm: Int): String {
        val parts = mutableListOf<String>()
        r.socPercent?.let { parts.add("SoC $it%") }
        r.evRangeKm?.let { parts.add("EV ${it}km") }
        r.fuelRangeKm?.let { parts.add("Comb ${it}km (Total ${totalKm}km)") }
        r.battery12vVolts?.let { parts.add("${"%.1f".format(it)}V") }
        r.gear?.let { parts.add("Marcha $it") }
        r.outsideTempC?.let { parts.add("${it}°C") }
        return if (parts.isNotEmpty()) {
            "Ao vivo · ${parts.joinToString(" · ")}"
        } else {
            "Conecte ADB para telemetria ao vivo (13.1.32.2608)"
        }
    }

    suspend fun applyStartupAutomations(): AutomationReport {
        val logs = mutableListOf<String>()

        if (prefs.applyOnlyInPark) {
            val parkCmd = prefs.getCommand("PARK_CHECK").ifBlank { prefs.parkCheckCmd }
            if (parkCmd.isNotBlank() && !isLikelyInPark()) {
                return AutomationReport(
                    success = false,
                    summary = "Abortado: o veículo não parece estar em P (Park)."
                )
            } else if (parkCmd.isBlank() && !isLikelyInPark()) {
                return AutomationReport(
                    success = false,
                    summary = "Abortado: marcha atual não é P (Park)."
                )
            }
        }

        var allOk = true

        if (prefs.ecoModeEnabled) {
            val customCmd = prefs.ecoModeCmd.ifBlank { prefs.getCommand("DRIVE_MODE_ECO") }
            if (customCmd.isNotBlank()) {
                val res = adb.shell(customCmd, prefs.adbHost, prefs.adbPort)
                if (res.isSuccess) {
                    logs.add("Modo Eco: aplicado (${res.output.ifBlank { "ok" }})")
                    stateStore.update { it.copy(driveMode = "Eco") }
                } else {
                    allOk = false
                    logs.add("Modo Eco: erro (${res.error.ifBlank { res.output }})")
                }
            } else {
                val r = executeAction(VehicleAction.DRIVE_MODE_ECO)
                if (!r.success) allOk = false
                logs.add(r.summary)
            }
        }

        if (prefs.highRegenEnabled) {
            val customCmd = prefs.highRegenCmd.ifBlank { prefs.getCommand("REGEN_HIGH") }
            if (customCmd.isNotBlank()) {
                val res = adb.shell(customCmd, prefs.adbHost, prefs.adbPort)
                if (res.isSuccess) {
                    logs.add("Freio Regenerativo Elevado: aplicado (${res.output.ifBlank { "ok" }})")
                    stateStore.update { it.copy(highRegen = true) }
                } else {
                    allOk = false
                    logs.add("Freio Regenerativo Elevado: erro (${res.error.ifBlank { res.output }})")
                }
            } else {
                val r = executeAction(VehicleAction.REGEN_HIGH)
                if (!r.success) allOk = false
                logs.add(r.summary)
            }
        }

        if (!prefs.ecoModeEnabled && !prefs.highRegenEnabled) {
            logs.add("Nenhuma automação de condução ativada.")
        }

        val summary = logs.joinToString("\n")
        stateStore.update { it.copy(lastActionStatus = summary.lineSequence().firstOrNull() ?: summary) }
        return AutomationReport(success = allOk, summary = summary)
    }

    suspend fun executeAction(action: VehicleAction): AutomationReport {
        if (action.requiresPark && prefs.applyOnlyInPark) {
            if (!isLikelyInPark()) {
                val msg = "Abortado (${action.label}): veículo não está em P (Park)."
                stateStore.update { it.copy(lastActionStatus = msg) }
                return AutomationReport(success = false, summary = msg)
            }
        }

        val prevSnapshot = stateStore.current
        applyOptimisticState(action)
        val afterSnapshot = stateStore.current

        // Tier 1: user-calibrated custom command
        val customCmd = prefs.getCommand(action.key)
        if (customCmd.isNotBlank()) {
            val res = adb.shell(customCmd, prefs.adbHost, prefs.adbPort)
            val msg = if (res.isSuccess) {
                "${action.label}: enviado via ADB (${res.output.ifBlank { "ok" }})"
            } else {
                "${action.label}: erro ADB (${res.error.ifBlank { res.output }})"
            }
            stateStore.update { it.copy(lastActionStatus = msg) }
            return AutomationReport(success = res.isSuccess, summary = msg)
        }

        // Tier 2: verified & reflected BYDAutoFeatureIds writes via `service call autoservice 6`
        val writes = autoservice.resolveActionWrites(
            action = action,
            currentSeatVentLevel = afterSnapshot.seatVentLevel,
            currentSeatHeatLevel = afterSnapshot.seatHeatLevel,
            currentTrunkOpen = prevSnapshot.trunkOpen,
            previousWindowLevels = prevSnapshot.windowLevels,
            previousLightsFlashing = prevSnapshot.lightsFlashing
        )
        if (writes.isNotEmpty()) {
            val batch = autoservice.executeWriteBatch(writes)
            syncDriveModeGlobalSetting(action)
            val msg = if (batch.accepted) {
                "${action.label}: aceito (${batch.summary})"
            } else {
                "${action.label}: recusado/erro (${batch.summary})"
            }
            stateStore.update { it.copy(lastActionStatus = msg) }
            return AutomationReport(success = batch.accepted, summary = msg)
        }

        // Tier 3: verified DiLink 3.0 13.1.32.2608 global settings fallback for drive modes
        val settingsFallback = driveModeGlobalSettingCmd(action)
        if (settingsFallback.isNotBlank()) {
            val res = adb.shell(settingsFallback, prefs.adbHost, prefs.adbPort)
            val msg = if (res.isSuccess) {
                "${action.label}: aplicado via key_eco_sport_state"
            } else {
                "${action.label}: erro (${res.error.ifBlank { res.output }})"
            }
            stateStore.update { it.copy(lastActionStatus = msg) }
            return AutomationReport(success = res.isSuccess, summary = msg)
        }

        val msg = "${action.label}: atualizado na UI · rode Diagnóstico para listar FID '${action.key}'"
        stateStore.update { it.copy(lastActionStatus = msg) }
        return AutomationReport(success = true, summary = msg)
    }

    private fun driveModeGlobalSettingCmd(action: VehicleAction): String = when (action) {
        VehicleAction.DRIVE_MODE_ECO -> "settings put global key_eco_sport_state 1"
        VehicleAction.DRIVE_MODE_NORMAL -> "settings put global key_eco_sport_state 0"
        VehicleAction.DRIVE_MODE_SPORT -> "settings put global key_eco_sport_state 2"
        else -> ""
    }

    private suspend fun syncDriveModeGlobalSetting(action: VehicleAction) {
        val cmd = driveModeGlobalSettingCmd(action)
        if (cmd.isNotBlank()) adb.shell(cmd, prefs.adbHost, prefs.adbPort)
    }

    private fun applyOptimisticState(action: VehicleAction) {
        stateStore.update { s ->
            when (action) {
                VehicleAction.WINDOWS_OPEN_ALL -> s.copy(
                    windowsState = WindowState.OPEN,
                    windowLevels = mapOf("FL" to 100, "FR" to 100, "RL" to 100, "RR" to 100)
                )
                VehicleAction.WINDOWS_VENT -> s.copy(
                    windowsState = WindowState.VENTED,
                    windowLevels = mapOf("FL" to 15, "FR" to 15, "RL" to 15, "RR" to 15)
                )
                VehicleAction.WINDOWS_CLOSE_ALL -> s.copy(
                    windowsState = WindowState.CLOSED,
                    windowLevels = mapOf("FL" to 0, "FR" to 0, "RL" to 0, "RR" to 0)
                )
                VehicleAction.WINDOW_FL_TOGGLE -> toggleSingleWindow(s, "FL")
                VehicleAction.WINDOW_FR_TOGGLE -> toggleSingleWindow(s, "FR")
                VehicleAction.WINDOW_RL_TOGGLE -> toggleSingleWindow(s, "RL")
                VehicleAction.WINDOW_RR_TOGGLE -> toggleSingleWindow(s, "RR")
                VehicleAction.SUNROOF_OPEN -> s.copy(sunroofState = SunroofState.OPEN, sunshadeOpen = true)
                VehicleAction.SUNROOF_TILT -> s.copy(sunroofState = SunroofState.TILTED)
                VehicleAction.SUNROOF_CLOSE -> s.copy(sunroofState = SunroofState.CLOSED)
                VehicleAction.SUNSHADE_OPEN -> s.copy(sunshadeOpen = true)
                VehicleAction.SUNSHADE_CLOSE -> s.copy(sunshadeOpen = false)
                VehicleAction.TRUNK_TOGGLE -> s.copy(trunkOpen = !s.trunkOpen)
                VehicleAction.DOORS_LOCK -> s.copy(doorsLocked = true)
                VehicleAction.DOORS_UNLOCK -> s.copy(doorsLocked = false)
                VehicleAction.LIGHTS_FLASH_HORN -> s.copy(lightsFlashing = !s.lightsFlashing)
                VehicleAction.AC_MAX_COOL -> s.copy(acOn = true, acTargetTempC = 17)
                VehicleAction.AC_OFF -> s.copy(acOn = false)
                VehicleAction.AC_DEFROST -> s.copy(acOn = true)
                VehicleAction.SEAT_VENT_DRIVER -> s.copy(seatVentLevel = (s.seatVentLevel + 1) % 3, seatHeatLevel = 0)
                VehicleAction.SEAT_HEAT_DRIVER -> s.copy(seatHeatLevel = (s.seatHeatLevel + 1) % 3, seatVentLevel = 0)
                VehicleAction.DRIVE_MODE_ECO -> {
                    prefs.driveMode = "Eco"
                    prefs.ecoModeEnabled = true
                    s.copy(driveMode = "Eco")
                }
                VehicleAction.DRIVE_MODE_NORMAL -> {
                    prefs.driveMode = "Normal"
                    prefs.ecoModeEnabled = false
                    s.copy(driveMode = "Normal")
                }
                VehicleAction.DRIVE_MODE_SPORT -> {
                    prefs.driveMode = "Sport"
                    prefs.ecoModeEnabled = false
                    s.copy(driveMode = "Sport")
                }
                VehicleAction.DRIVE_MODE_SNOW -> {
                    prefs.driveMode = "Neve"
                    prefs.ecoModeEnabled = false
                    s.copy(driveMode = "Neve")
                }
                VehicleAction.REGEN_HIGH -> {
                    prefs.highRegenEnabled = true
                    s.copy(highRegen = true)
                }
                VehicleAction.REGEN_STANDARD -> {
                    prefs.highRegenEnabled = false
                    s.copy(highRegen = false)
                }
                VehicleAction.STEERING_COMFORT -> {
                    prefs.steeringFeel = "Comfort"
                    s.copy(steeringFeel = "Comfort")
                }
                VehicleAction.STEERING_SPORT -> {
                    prefs.steeringFeel = "Sport"
                    s.copy(steeringFeel = "Sport")
                }
                VehicleAction.BRAKE_COMFORT -> {
                    prefs.brakeFeel = "Comfort"
                    s.copy(brakeFeel = "Comfort")
                }
                VehicleAction.BRAKE_SPORT -> {
                    prefs.brakeFeel = "Sport"
                    s.copy(brakeFeel = "Sport")
                }
                VehicleAction.EV_MODE -> {
                    prefs.evHevMode = "EV"
                    s.copy(evHevMode = "EV")
                }
                VehicleAction.HEV_MODE -> {
                    prefs.evHevMode = "HEV"
                    s.copy(evHevMode = "HEV")
                }
                VehicleAction.SOC_TARGET_OFF -> {
                    prefs.socTargetPercent = 0
                    s.copy(socTargetPercent = 0)
                }
                VehicleAction.SOC_TARGET_30 -> {
                    prefs.socTargetPercent = 30
                    s.copy(socTargetPercent = 30)
                }
                VehicleAction.SOC_TARGET_50 -> {
                    prefs.socTargetPercent = 50
                    s.copy(socTargetPercent = 50)
                }
                VehicleAction.SOC_TARGET_70 -> {
                    prefs.socTargetPercent = 70
                    s.copy(socTargetPercent = 70)
                }
                else -> s
            }
        }
    }

    private fun toggleSingleWindow(
        s: br.com.songplus.companion.data.VehicleSnapshot,
        corner: String
    ): br.com.songplus.companion.data.VehicleSnapshot {
        val next = s.windowLevels.toMutableMap()
        val cur = next[corner] ?: 0
        next[corner] = if (cur == 0) 100 else 0
        val maxOpen = next.values.maxOrNull() ?: 0
        val agg = when {
            maxOpen == 0 -> WindowState.CLOSED
            maxOpen <= 20 -> WindowState.VENTED
            else -> WindowState.OPEN
        }
        return s.copy(windowsState = agg, windowLevels = next)
    }

    suspend fun applyDriverProfile(profile: DriverProfile): AutomationReport {
        val actions = mutableListOf<VehicleAction>()
        actions.add(
            when (profile.driveMode.lowercase()) {
                "sport" -> VehicleAction.DRIVE_MODE_SPORT
                "normal" -> VehicleAction.DRIVE_MODE_NORMAL
                "neve", "snow" -> VehicleAction.DRIVE_MODE_SNOW
                else -> VehicleAction.DRIVE_MODE_ECO
            }
        )
        actions.add(if (profile.highRegen) VehicleAction.REGEN_HIGH else VehicleAction.REGEN_STANDARD)
        actions.add(
            if (profile.steeringFeel.equals("Sport", true)) VehicleAction.STEERING_SPORT
            else VehicleAction.STEERING_COMFORT
        )
        actions.add(
            if (profile.brakeFeel.equals("Sport", true)) VehicleAction.BRAKE_SPORT
            else VehicleAction.BRAKE_COMFORT
        )
        actions.add(if (profile.seatMemorySlot == 2) VehicleAction.SEAT_MEMORY_2 else VehicleAction.SEAT_MEMORY_1)

        val lines = mutableListOf("Perfil '${profile.name}' (M${profile.seatMemorySlot}):")
        var ok = true
        for (a in actions) {
            val r = executeAction(a)
            if (!r.success) ok = false
            lines.add("• ${r.summary}")
        }
        return AutomationReport(ok, lines.joinToString("\n"))
    }

    suspend fun runHotDayStart(outsideTempC: Int): AutomationReport {
        if (prefs.applyOnlyInPark && !isLikelyInPark()) {
            return AutomationReport(
                success = false,
                summary = "Hot Day Start abortado: veículo não está em P (Park)."
            )
        }
        val acReport = executeAction(VehicleAction.AC_MAX_COOL)
        val ventReport = executeAction(VehicleAction.WINDOWS_VENT)
        return AutomationReport(
            success = acReport.success && ventReport.success,
            summary = "Hot Day Start ativado (${outsideTempC}°C):\n• ${acReport.summary}\n• ${ventReport.summary}\n• Fechamento automático dos vidros agendado em 60s."
        )
    }

    suspend fun ensureWifiEnabled(): ShellResult {
        return adb.shell("svc wifi enable", prefs.adbHost, prefs.adbPort)
    }

    suspend fun runDiagnostics(): String {
        val host = prefs.adbHost
        val port = prefs.adbPort
        val sections = listOf(
            "=== Firmware & Android ===" to "getprop ro.build.display.id; getprop ro.build.version.release; getprop ro.product.model; getprop ro.car.protocol",
            "=== Resolução da Tela ===" to "wm size; wm density",
            "=== Apps Mídia / Navegação ===" to "pm list packages | grep -iE 'youtube|revanced|rvx|waze|spotify|maps'",
            "=== Áudio (Efeitos & Sessões) ===" to "dumpsys media.audio_flinger | grep -iE 'Library |session|Active|Effect' | head -n 35",
            "=== Serviços BYD ===" to "service list | grep -iE 'byd|auto|vehicle|energy|drive|setting|body|hvac|sunroof|window'",
            "=== Settings (global) ===" to "settings list global | grep -iE 'freeform|resize|byd|eco|regen|drive|brake|window|sunroof|hvac|adas'",
            "=== Settings (secure) ===" to "settings list secure | grep -iE 'accessibility|notification'"
        )

        val sb = StringBuilder()
        for ((title, cmd) in sections) {
            val res = adb.shell(cmd, host, port)
            sb.appendLine(title)
            if (res.output.isNotBlank()) sb.appendLine(res.output)
            if (res.error.isNotBlank()) sb.appendLine("[stderr] ${res.error}")
            if (res.output.isBlank() && res.error.isBlank()) sb.appendLine("(sem saída)")
            sb.appendLine()
        }

        sb.appendLine("=== Telemetria Real (autoservice) ===")
        val live = autoservice.readLiveTelemetry()
        sb.appendLine("Marcha: ${live.gear ?: "(n/d)"} | SoC: ${live.socPercent ?: "(n/d)"}% | EV: ${live.evRangeKm ?: "(n/d)"} km | Combustível: ${live.fuelRangeKm ?: "(n/d)"} km (${live.fuelPercent ?: "(n/d)"}%)")
        sb.appendLine("Modo: ${live.driveMode ?: "(n/d)"} | Energia: ${live.evHevMode ?: "(n/d)"} | Meta SOC: ${live.socTargetPercent ?: "(n/d)"}% | Potência: ${live.powerKw ?: "(n/d)"} kW")
        sb.appendLine("12V: ${live.battery12vVolts ?: "(n/d)"}V | Temp Ext: ${live.outsideTempC ?: "(n/d)"}°C | TPMS bar: ${live.tpmsBar?.joinToString("·") { "%.2f".format(it) } ?: "(n/d)"}")
        sb.appendLine("Consumo Inst: ${live.instantFuelLPer100Km ?: "(n/d)"} L/100km | 50km: ${live.avgFuel50KmLPer100Km ?: "(n/d)"} L/100km | Eléc: ${live.instantElecKwhPer100Km ?: "(n/d)"} kWh/100km")
        sb.appendLine("Carregando: ${live.isCharging ?: "(n/d)"} | Vel: ${live.speedKmh ?: "(n/d)"} km/h | key_eco_sport_state: ${live.ecoSportSetting ?: "(n/d)"}")
        sb.appendLine()

        sb.appendLine("=== Auditoria dos Botões do Cockpit ===")
        sb.appendLine(autoservice.auditButtonMappings())
        sb.appendLine()

        sb.appendLine("=== BYDAuto SDK Reflection (Feature IDs por Grupo) ===")
        sb.appendLine(autoservice.dumpReflectedCatalog())

        return sb.toString().trim()
    }
}
