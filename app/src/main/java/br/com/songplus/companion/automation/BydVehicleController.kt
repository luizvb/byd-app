package br.com.songplus.companion.automation

import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.DriverProfile
import br.com.songplus.companion.data.SunroofState
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.data.WindowState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class ParkState {
    PARK,
    NOT_PARK,
    UNKNOWN
}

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
    val autoservice: BydAutoserviceBridge = BydAutoserviceBridge(adb, prefs, writeLogger = BydWriteLogger(prefs)),
    val writeLogger: BydWriteLogger = autoservice.writeLogger ?: BydWriteLogger(prefs)
) {

    private val commandMutex = Mutex()

    @Volatile
    var lastExtendedTelemetry: LiveTelemetryReading? = null
        private set

    var onActionFeedback: ((VehicleAction, AutomationReport, br.com.songplus.companion.data.VehicleSnapshot) -> Unit)? = null
    var onClimateFeedback: ((ClimateCommand, AutomationReport) -> Unit)? = null
    var onCustomSpeech: ((String) -> Unit)? = null

    /**
     * Reads current park state using fail-closed semantics:
     * - [ParkState.PARK] only when gear is confirmed `P` AND speed is confirmed `<= 0.5 km/h` (or unavailable offline in custom parkCheck mock).
     * - [ParkState.NOT_PARK] when gear != `P` or live speed > `0.5 km/h`.
     * - [ParkState.UNKNOWN] when ADB / `autoservice` cannot confirm gear (blocks `requiresPark` actions).
     */
    suspend fun getParkState(): ParkState {
        val customCmd = prefs.getCommand("PARK_CHECK").ifBlank { prefs.parkCheckCmd }
        if (customCmd.isNotBlank()) {
            val res = adb.shellPriority(customCmd, prefs.adbHost, prefs.adbPort)
            if (!res.isSuccess) return ParkState.UNKNOWN
            val text = "${res.output} ${res.error}".lowercase()
            val parked = text.contains("park") ||
                text.contains("gear=p") ||
                text.contains("gear=0") ||
                text.trim() == "1" ||
                text.trim() == "0"
            if (!parked) return ParkState.NOT_PARK
            val speedOk = !stateStore.current.telemetryLive || stateStore.current.speedKmh <= 0.5f
            return if (speedOk) ParkState.PARK else ParkState.NOT_PARK
        }
        val (decodedGear, speedKmh) = autoservice.readGearAndSpeedQuick()
        if (decodedGear == null) return ParkState.UNKNOWN
        stateStore.update { s ->
            s.copy(
                gear = decodedGear,
                speedKmh = speedKmh ?: s.speedKmh
            )
        }
        val effectiveSpeed = speedKmh ?: if (stateStore.current.telemetryLive) stateStore.current.speedKmh else 0f
        return if (decodedGear == "P" && effectiveSpeed <= 0.5f) {
            ParkState.PARK
        } else {
            ParkState.NOT_PARK
        }
    }

    suspend fun isLikelyInPark(): Boolean = getParkState() == ParkState.PARK

    /**
     * Reads complete real-time DM-i telemetry (EV & Fuel range, SoC %, Fuel %, Gear, Speed,
     * 12V battery, TPMS bar/PSI, Outside Temp, A/C, Fuel/Elec consumption) and updates [stateStore]
     * progressively as each batch completes so autonomy and button states appear immediately.
     */
    suspend fun refreshLiveTelemetry(priority: Boolean = false): LiveTelemetryReading {
        val r = autoservice.readLiveTelemetry(
            priority = priority,
            onPartial = { partial ->
                if (hasAnyTelemetryField(partial)) {
                    applyTelemetryReading(partial, isFinal = false)
                }
            }
        )
        lastExtendedTelemetry = r
        applyTelemetryReading(r, isFinal = true)
        return r
    }

    /** Fast single-batch autonomy, gear, charging, speed, 12V, and outside temp refresh. */
    suspend fun refreshAutonomyQuick(priority: Boolean = false): LiveTelemetryReading {
        val r = autoservice.readAutonomyQuick(priority = priority)
        if (hasAnyTelemetryField(r)) {
            applyTelemetryReading(r, isFinal = false)
        }
        return r
    }

    /** Fast single-batch climate (A/C) & front seats refresh for instant dialog sync. */
    suspend fun refreshClimateQuick(priority: Boolean = false): LiveTelemetryReading {
        val r = autoservice.readClimateAndSeatsQuick(priority = priority)
        if (hasAnyTelemetryField(r)) {
            applyTelemetryReading(r, isFinal = false)
        }
        return r
    }

    private fun hasAnyTelemetryField(r: LiveTelemetryReading): Boolean =
        r.socPercent != null || r.evRangeKm != null || r.fuelRangeKm != null ||
            r.fuelPercent != null || r.gear != null || r.outsideTempC != null ||
            r.battery12vVolts != null || r.acOn != null || r.acTargetTempC != null ||
            r.acFanLevel != null || r.seatDriverVentLevel != null || r.seatDriverHeatLevel != null ||
            r.seatPassVentLevel != null || r.seatPassHeatLevel != null || r.driveMode != null ||
            r.evHevMode != null || r.highRegen != null || r.steeringFeel != null ||
            r.brakeFeel != null || r.laneAssistMode != null || r.laneAssistFeel != null ||
            r.socTargetPercent != null || r.doorsLocked != null || r.trunkOpen != null ||
            r.windowLevels != null || r.sunroofPercent != null || r.sunshadePercent != null ||
            r.tpmsBar != null

    private fun applyTelemetryReading(r: LiveTelemetryReading, isFinal: Boolean) {
        val hasAny = r.socPercent != null || r.evRangeKm != null || r.gear != null ||
            r.outsideTempC != null || r.battery12vVolts != null ||
            (!isFinal && hasAnyTelemetryField(r))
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

            val statusLine = buildTelemetryStatusLine(r, nextTotal)
            val hasStatusMetrics = r.socPercent != null || r.evRangeKm != null || r.fuelRangeKm != null ||
                r.battery12vVolts != null || r.gear != null || r.outsideTempC != null
            val resolvedDriveMode = when {
                r.driveMode == null -> s.driveMode
                r.driveModeAmbiguousEcoNormal && r.driveMode == "Eco" && s.driveMode.equals("Normal", ignoreCase = true) -> s.driveMode
                else -> r.driveMode
            }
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
                acAutoMode = r.acAutoMode ?: s.acAutoMode,
                acCompressorOn = r.acCompressorOn ?: s.acCompressorOn,
                acMaxCool = r.acMaxCool ?: s.acMaxCool,
                acDualZone = r.acDualZone ?: s.acDualZone,
                acTargetTempC = r.acTargetTempC ?: s.acTargetTempC,
                acPassengerTempC = r.acPassengerTempC ?: s.acPassengerTempC,
                acFanLevel = r.acFanLevel ?: s.acFanLevel,
                acCycleMode = r.acCycleMode ?: s.acCycleMode,
                acFrontDefrost = r.acFrontDefrost ?: s.acFrontDefrost,
                acRearDefrost = r.acRearDefrost ?: s.acRearDefrost,
                acAirPurifier = r.acAirPurifier ?: s.acAirPurifier,
                seatVentLevel = r.seatDriverVentLevel ?: s.seatVentLevel,
                seatHeatLevel = r.seatDriverHeatLevel ?: s.seatHeatLevel,
                seatPassVentLevel = r.seatPassVentLevel ?: s.seatPassVentLevel,
                seatPassHeatLevel = r.seatPassHeatLevel ?: s.seatPassHeatLevel,
                tpmsPsi = r.tpmsPsi ?: s.tpmsPsi,
                tpmsBar = r.tpmsBar ?: s.tpmsBar,
                instantFuelLPer100Km = nextInstFuel,
                avgFuel50KmLPer100Km = r.avgFuel50KmLPer100Km ?: s.avgFuel50KmLPer100Km,
                consumptionKwhPer100 = r.instantElecKwhPer100Km ?: s.consumptionKwhPer100,
                consumptionHistory = nextHistory,
                driveMode = resolvedDriveMode,
                evHevMode = r.evHevMode ?: s.evHevMode,
                highRegen = r.highRegen ?: s.highRegen,
                steeringFeel = r.steeringFeel ?: s.steeringFeel,
                brakeFeel = r.brakeFeel ?: s.brakeFeel,
                laneAssistMode = r.laneAssistMode ?: s.laneAssistMode,
                laneAssistFeel = r.laneAssistFeel ?: s.laneAssistFeel,
                socTargetPercent = nextSocTarget,
                windowsState = nextWinState,
                windowLevels = nextWinLevels,
                sunroofState = nextSunroof,
                sunshadeOpen = nextSunshade,
                trunkOpen = r.trunkOpen ?: s.trunkOpen,
                doorsLocked = r.doorsLocked ?: s.doorsLocked,
                telemetryLive = if (isFinal) hasAny else (s.telemetryLive || hasAny),
                lastActionStatus = if (isFinal || hasStatusMetrics) statusLine else s.lastActionStatus
            )
        }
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
            val parkState = getParkState()
            if (parkState != ParkState.PARK) {
                val msg = if (parkState == ParkState.UNKNOWN) {
                    "Abortado: estado de marcha desconhecido (fail-closed)."
                } else {
                    "Abortado: marcha atual não é P (Park) ou veículo em movimento."
                }
                writeLogger.recordError("STARTUP_AUTOMATIONS", "park_abort", msg, notes = "parkState=$parkState gear=${stateStore.current.gear}")
                return AutomationReport(success = false, summary = msg)
            }
        }

        var allOk = true

        val shouldApplyDriveMode = prefs.ecoModeEnabled || !prefs.driveMode.equals("Eco", ignoreCase = true)
        if (shouldApplyDriveMode) {
            val modeAction = when (prefs.driveMode.lowercase()) {
                "sport" -> VehicleAction.DRIVE_MODE_SPORT
                "normal" -> VehicleAction.DRIVE_MODE_NORMAL
                "neve", "snow" -> VehicleAction.DRIVE_MODE_SNOW
                else -> VehicleAction.DRIVE_MODE_ECO
            }
            val customCmd = if (modeAction == VehicleAction.DRIVE_MODE_ECO) {
                prefs.ecoModeCmd.ifBlank { prefs.getCommand(modeAction.key) }
            } else {
                prefs.getCommand(modeAction.key)
            }
            if (customCmd.isNotBlank()) {
                val res = adb.shellPriority(customCmd, prefs.adbHost, prefs.adbPort)
                if (res.isSuccess) {
                    logs.add("${modeAction.label}: aplicado (${res.output.ifBlank { "ok" }})")
                    stateStore.update { it.copy(driveMode = prefs.driveMode) }
                } else {
                    allOk = false
                    val errTxt = res.error.ifBlank { res.output }
                    writeLogger.recordError(modeAction.key, "custom_cmd_error", errTxt, res.output, res.error, res.exitCode)
                    logs.add("${modeAction.label}: erro ($errTxt)")
                }
            } else {
                val r = executeAction(modeAction)
                if (!r.success) allOk = false
                logs.add(r.summary)
            }
        }

        if (prefs.brakeFeel.equals("Sport", ignoreCase = true)) {
            val r = executeAction(VehicleAction.BRAKE_SPORT)
            if (!r.success) allOk = false
            logs.add(r.summary)
        }

        when (prefs.laneAssistMode.lowercase()) {
            "avisos" -> {
                val r = executeAction(VehicleAction.LANE_ASSIST_WARNING)
                if (!r.success) allOk = false
                logs.add(r.summary)
            }
            "manutencao", "manutenção" -> {
                val r = executeAction(VehicleAction.LANE_ASSIST_KEEP)
                if (!r.success) allOk = false
                logs.add(r.summary)
            }
            "ambos" -> {
                val r = executeAction(VehicleAction.LANE_ASSIST_BOTH)
                if (!r.success) allOk = false
                logs.add(r.summary)
            }
        }

        if (prefs.laneAssistFeel.equals("Sport", ignoreCase = true)) {
            val r = executeAction(VehicleAction.LANE_ASSIST_SPORT)
            if (!r.success) allOk = false
            logs.add(r.summary)
        }

        if (prefs.highRegenEnabled) {
            val customCmd = prefs.highRegenCmd.ifBlank { prefs.getCommand("REGEN_HIGH") }
            if (customCmd.isNotBlank()) {
                val res = adb.shellPriority(customCmd, prefs.adbHost, prefs.adbPort)
                if (res.isSuccess) {
                    logs.add("Freio Regenerativo Elevado: aplicado (${res.output.ifBlank { "ok" }})")
                    stateStore.update { it.copy(highRegen = true) }
                } else {
                    allOk = false
                    val errTxt = res.error.ifBlank { res.output }
                    writeLogger.recordError("REGEN_HIGH", "custom_cmd_error", errTxt, res.output, res.error, res.exitCode)
                    logs.add("Freio Regenerativo Elevado: erro ($errTxt)")
                }
            } else {
                val r = executeAction(VehicleAction.REGEN_HIGH)
                if (!r.success) allOk = false
                logs.add(r.summary)
            }
        }

        if (!shouldApplyDriveMode && !prefs.highRegenEnabled &&
            !prefs.brakeFeel.equals("Sport", ignoreCase = true) &&
            prefs.laneAssistMode.equals("Off", ignoreCase = true) &&
            !prefs.laneAssistFeel.equals("Sport", ignoreCase = true)
        ) {
            logs.add("Nenhuma automação de condução ativada.")
        }

        val summary = logs.joinToString("\n")
        if (!allOk) {
            writeLogger.recordError("STARTUP_AUTOMATIONS", "startup_error", summary.take(400))
        }
        stateStore.update { it.copy(lastActionStatus = summary.lineSequence().firstOrNull() ?: summary) }
        return AutomationReport(success = allOk, summary = summary)
    }

    suspend fun executeAction(
        action: VehicleAction,
        emitFeedback: Boolean = true,
        ignoreParkCheck: Boolean = false,
        isRemote: Boolean = false
    ): AutomationReport = commandMutex.withLock {
        val mustCheckPark = !ignoreParkCheck &&
            ((action.requiresPark && prefs.applyOnlyInPark) || (isRemote && action.requiresParkRemotely))
        if (mustCheckPark) {
            val parkState = getParkState()
            if (parkState != ParkState.PARK) {
                val reason = if (parkState == ParkState.UNKNOWN) {
                    "estado de marcha desconhecido (fail-closed)"
                } else {
                    "veículo não está em P (Park) ou está em movimento"
                }
                val msg = "Abortado (${action.label}): $reason."
                writeLogger.recordError(
                    action.key,
                    "park_abort",
                    msg,
                    notes = "parkState=$parkState remote=$isRemote gear=${stateStore.current.gear}"
                )
                stateStore.update { it.copy(lastActionStatus = msg) }
                val report = AutomationReport(success = false, summary = msg)
                if (emitFeedback) onActionFeedback?.invoke(action, report, stateStore.current)
                return@withLock report
            }
        }

        val prevSnapshot = stateStore.current
        applyOptimisticState(action)
        val afterSnapshot = stateStore.current

        // Tier 1: user-calibrated custom command
        val customCmd = prefs.getCommand(action.key)
        if (customCmd.isNotBlank()) {
            val res = adb.shellPriority(customCmd, prefs.adbHost, prefs.adbPort)
            val msg = if (res.isSuccess) {
                persistActionPref(action)
                "${action.label}: aplicado (${res.output.ifBlank { "ok" }})"
            } else {
                revertActionState(action, prevSnapshot)
                val errTxt = res.error.ifBlank { res.output }
                writeLogger.recordError(action.key, "custom_cmd_error", errTxt, res.output, res.error, res.exitCode)
                "${action.label}: erro ADB ($errTxt)"
            }
            stateStore.update { it.copy(lastActionStatus = msg) }
            val report = AutomationReport(success = res.isSuccess, summary = msg)
            if (emitFeedback) onActionFeedback?.invoke(action, report, stateStore.current)
            return@withLock report
        }

        // Tier 2: verified & reflected BYDAutoFeatureIds writes via `service call autoservice 6`
        val writes = autoservice.resolveActionWrites(
            action = action,
            currentSeatVentLevel = afterSnapshot.seatVentLevel,
            currentSeatHeatLevel = afterSnapshot.seatHeatLevel,
            currentPassSeatVentLevel = afterSnapshot.seatPassVentLevel,
            currentPassSeatHeatLevel = afterSnapshot.seatPassHeatLevel,
            currentTrunkOpen = prevSnapshot.trunkOpen,
            previousWindowLevels = prevSnapshot.windowLevels,
            previousLightsFlashing = prevSnapshot.lightsFlashing,
            targetAcCycleInternal = afterSnapshot.acCycleMode == AcCycleMode.INTERNAL,
            targetAcDualZone = afterSnapshot.acDualZone,
            targetAcPurifierOn = afterSnapshot.acAirPurifier,
            previousDriveMode = prevSnapshot.driveMode
        )
        if (writes.isNotEmpty()) {
            val batch = autoservice.executeWriteBatch(writes, actionLabel = action.key)
            if (!batch.accepted) {
                // Only fall back to key_eco_sport_state when autoservice did not confirm the drive mode write
                val settingsFallback = driveModeGlobalSettingCmd(action)
                if (settingsFallback.isNotBlank()) {
                    val res = adb.shellPriority(settingsFallback, prefs.adbHost, prefs.adbPort)
                    if (res.isSuccess) {
                        persistActionPref(action)
                        val msg = "${action.label}: aplicado via key_eco_sport_state"
                        writeLogger.recordError(
                            action.key,
                            "settings_fallback_ok",
                            msg,
                            rawStdout = res.output,
                            rawStderr = res.error,
                            exitCode = 0,
                            notes = "autoservice_failed_then_settings_ok: ${batch.summary}"
                        )
                        stateStore.update { it.copy(lastActionStatus = msg) }
                        val report = AutomationReport(success = true, summary = msg)
                        if (emitFeedback) onActionFeedback?.invoke(action, report, stateStore.current)
                        return@withLock report
                    } else {
                        writeLogger.recordError(
                            action.key,
                            "settings_fallback_error",
                            res.error.ifBlank { res.output },
                            rawStdout = res.output,
                            rawStderr = res.error,
                            exitCode = res.exitCode,
                            notes = "autoservice_failed_and_settings_failed: ${batch.summary}"
                        )
                    }
                }
                revertActionState(action, prevSnapshot)
            } else {
                persistActionPref(action)
            }
            val msg = if (batch.accepted) {
                "${action.label}: aplicado (${batch.summary})"
            } else {
                "${action.label}: sem confirmação (${batch.summary})"
            }
            stateStore.update { it.copy(lastActionStatus = msg) }
            val report = AutomationReport(success = batch.accepted, summary = msg)
            if (emitFeedback) onActionFeedback?.invoke(action, report, stateStore.current)
            return@withLock report
        }

        // Tier 3: verified DiLink 3.0 13.1.32.2608 global settings fallback for drive modes
        val settingsFallback = driveModeGlobalSettingCmd(action)
        if (settingsFallback.isNotBlank()) {
            val res = adb.shellPriority(settingsFallback, prefs.adbHost, prefs.adbPort)
            val msg = if (res.isSuccess) {
                persistActionPref(action)
                "${action.label}: aplicado via key_eco_sport_state"
            } else {
                revertActionState(action, prevSnapshot)
                val errTxt = res.error.ifBlank { res.output }
                writeLogger.recordError(action.key, "settings_error", errTxt, res.output, res.error, res.exitCode)
                "${action.label}: erro ($errTxt)"
            }
            stateStore.update { it.copy(lastActionStatus = msg) }
            val report = AutomationReport(success = res.isSuccess, summary = msg)
            if (emitFeedback) onActionFeedback?.invoke(action, report, stateStore.current)
            return@withLock report
        }

        persistActionPref(action)
        val msg = "${action.label}: atualizado na UI · rode Diagnóstico para listar FID '${action.key}'"
        writeLogger.recordError(action.key, "unmapped_fid", msg, exitCode = 0, notes = "ui_only_no_fid")
        stateStore.update { it.copy(lastActionStatus = msg) }
        val report = AutomationReport(success = true, summary = msg)
        if (emitFeedback) onActionFeedback?.invoke(action, report, stateStore.current)
        report
    }

    /**
     * Executes any granular climate or seat command ([ClimateCommand]) with optimistic UI state,
     * automatic SYNC/DUAL zone coupling, mutual exclusion between heating/ventilation, custom
     * command override support, read-back-verified `autoservice` binder reply reporting, and
     * targeted state rollback of ONLY the fields affected by [cmd] when the car rejects/fails.
     */
    suspend fun executeClimateCommand(
        cmd: ClimateCommand,
        emitFeedback: Boolean = true
    ): AutomationReport = commandMutex.withLock {
        val prevSnapshot = stateStore.current
        val wasDualZone = prevSnapshot.acDualZone
        val syncMode = !wasDualZone
        applyOptimisticClimateState(cmd)

        val customCmd = prefs.getCommand(cmd.prefKey)
        if (customCmd.isNotBlank()) {
            val res = adb.shellPriority(customCmd, prefs.adbHost, prefs.adbPort)
            val msg = if (res.isSuccess) {
                "${cmd.label}: aplicado (${res.output.ifBlank { "ok" }})"
            } else {
                revertClimateState(cmd, prevSnapshot)
                val errTxt = res.error.ifBlank { res.output }
                writeLogger.recordError(cmd.prefKey, "custom_cmd_error", errTxt, res.output, res.error, res.exitCode)
                "${cmd.label}: erro ADB ($errTxt)"
            }
            stateStore.update { it.copy(lastActionStatus = msg) }
            val report = AutomationReport(success = res.isSuccess, summary = msg)
            if (emitFeedback) onClimateFeedback?.invoke(cmd, report)
            return@withLock report
        }

        val writes = autoservice.resolveClimateCommand(
            cmd = cmd,
            syncMode = syncMode,
            alreadyDualZone = wasDualZone
        )
        if (writes.isNotEmpty()) {
            val batch = autoservice.executeWriteBatch(writes, actionLabel = cmd.prefKey)
            if (!batch.accepted) {
                revertClimateState(cmd, prevSnapshot)
            }
            val msg = if (batch.accepted) {
                "${cmd.label}: aplicado"
            } else {
                "${cmd.label}: sem confirmação (${batch.summary})"
            }
            stateStore.update { it.copy(lastActionStatus = msg) }
            val report = AutomationReport(success = batch.accepted, summary = msg)
            if (emitFeedback) onClimateFeedback?.invoke(cmd, report)
            return@withLock report
        }

        revertClimateState(cmd, prevSnapshot)
        val msg = "${cmd.label}: UI atualizada · FID não encontrado nesta ROM (${cmd.prefKey})"
        writeLogger.recordError(cmd.prefKey, "unmapped_fid", msg, notes = "fid_not_found_on_rom")
        stateStore.update { it.copy(lastActionStatus = msg) }
        val report = AutomationReport(success = false, summary = msg)
        if (emitFeedback) onClimateFeedback?.invoke(cmd, report)
        report
    }

    private fun revertClimateState(
        cmd: ClimateCommand,
        prev: br.com.songplus.companion.data.VehicleSnapshot
    ) {
        stateStore.update { s ->
            when (cmd) {
                is ClimateCommand.SetAcPower -> s.copy(
                    acOn = prev.acOn,
                    acMaxCool = prev.acMaxCool
                )
                is ClimateCommand.SetAutoMode -> s.copy(
                    acAutoMode = prev.acAutoMode,
                    acOn = prev.acOn
                )
                is ClimateCommand.SetCompressor -> s.copy(
                    acCompressorOn = prev.acCompressorOn,
                    acOn = prev.acOn
                )
                is ClimateCommand.SetMaxCool -> if (cmd.on) {
                    s.copy(
                        acOn = prev.acOn,
                        acMaxCool = prev.acMaxCool,
                        acAutoMode = prev.acAutoMode,
                        acCompressorOn = prev.acCompressorOn,
                        acTargetTempC = prev.acTargetTempC,
                        acPassengerTempC = prev.acPassengerTempC,
                        acFanLevel = prev.acFanLevel,
                        acCycleMode = prev.acCycleMode,
                        seatVentLevel = prev.seatVentLevel,
                        seatHeatLevel = prev.seatHeatLevel,
                        seatPassVentLevel = prev.seatPassVentLevel,
                        seatPassHeatLevel = prev.seatPassHeatLevel
                    )
                } else {
                    s.copy(acMaxCool = prev.acMaxCool)
                }
                is ClimateCommand.SetDualZone -> s.copy(
                    acDualZone = prev.acDualZone,
                    acPassengerTempC = prev.acPassengerTempC
                )
                is ClimateCommand.SetDriverTemp -> s.copy(
                    acTargetTempC = prev.acTargetTempC,
                    acPassengerTempC = if (!prev.acDualZone) prev.acPassengerTempC else s.acPassengerTempC,
                    acMaxCool = prev.acMaxCool
                )
                is ClimateCommand.SetPassengerTemp -> s.copy(
                    acPassengerTempC = prev.acPassengerTempC,
                    acDualZone = prev.acDualZone,
                    acMaxCool = prev.acMaxCool
                )
                is ClimateCommand.SetFanLevel -> s.copy(
                    acFanLevel = prev.acFanLevel,
                    acAutoMode = prev.acAutoMode,
                    acOn = prev.acOn,
                    acMaxCool = prev.acMaxCool
                )
                is ClimateCommand.SetCycleMode -> s.copy(acCycleMode = prev.acCycleMode)
                is ClimateCommand.SetFrontDefrost -> s.copy(
                    acFrontDefrost = prev.acFrontDefrost,
                    acOn = prev.acOn
                )
                is ClimateCommand.SetRearDefrost -> s.copy(acRearDefrost = prev.acRearDefrost)
                is ClimateCommand.SetAirPurifier -> s.copy(acAirPurifier = prev.acAirPurifier)
                is ClimateCommand.SetSeatVent -> when (cmd.seat) {
                    SeatPosition.DRIVER -> s.copy(
                        seatVentLevel = prev.seatVentLevel,
                        seatHeatLevel = prev.seatHeatLevel
                    )
                    SeatPosition.PASSENGER -> s.copy(
                        seatPassVentLevel = prev.seatPassVentLevel,
                        seatPassHeatLevel = prev.seatPassHeatLevel
                    )
                }
                is ClimateCommand.SetSeatHeat -> when (cmd.seat) {
                    SeatPosition.DRIVER -> s.copy(
                        seatHeatLevel = prev.seatHeatLevel,
                        seatVentLevel = prev.seatVentLevel
                    )
                    SeatPosition.PASSENGER -> s.copy(
                        seatPassHeatLevel = prev.seatPassHeatLevel,
                        seatPassVentLevel = prev.seatPassVentLevel
                    )
                }
                ClimateCommand.TurnOffAllSeats -> s.copy(
                    seatVentLevel = prev.seatVentLevel,
                    seatHeatLevel = prev.seatHeatLevel,
                    seatPassVentLevel = prev.seatPassVentLevel,
                    seatPassHeatLevel = prev.seatPassHeatLevel
                )
            }
        }
    }

    private fun persistActionPref(action: VehicleAction) {
        when (action) {
            VehicleAction.DRIVE_MODE_ECO -> {
                prefs.driveMode = "Eco"
                prefs.ecoModeEnabled = true
            }
            VehicleAction.DRIVE_MODE_NORMAL -> {
                prefs.driveMode = "Normal"
                prefs.ecoModeEnabled = false
            }
            VehicleAction.DRIVE_MODE_SPORT -> {
                prefs.driveMode = "Sport"
                prefs.ecoModeEnabled = false
            }
            VehicleAction.DRIVE_MODE_SNOW -> {
                prefs.driveMode = "Neve"
                prefs.ecoModeEnabled = false
            }
            VehicleAction.REGEN_HIGH -> prefs.highRegenEnabled = true
            VehicleAction.REGEN_STANDARD -> prefs.highRegenEnabled = false
            VehicleAction.STEERING_COMFORT -> prefs.steeringFeel = "Comfort"
            VehicleAction.STEERING_SPORT -> prefs.steeringFeel = "Sport"
            VehicleAction.BRAKE_COMFORT -> prefs.brakeFeel = "Normal"
            VehicleAction.BRAKE_SPORT -> prefs.brakeFeel = "Sport"
            VehicleAction.LKA_OFF -> prefs.laneAssistMode = "Off"
            VehicleAction.LANE_ASSIST_WARNING -> prefs.laneAssistMode = "Avisos"
            VehicleAction.LANE_ASSIST_KEEP -> prefs.laneAssistMode = "Manutencao"
            VehicleAction.LANE_ASSIST_BOTH -> prefs.laneAssistMode = "Ambos"
            VehicleAction.LANE_ASSIST_NORMAL -> prefs.laneAssistFeel = "Normal"
            VehicleAction.LANE_ASSIST_SPORT -> prefs.laneAssistFeel = "Sport"
            VehicleAction.EV_MODE -> prefs.evHevMode = "EV"
            VehicleAction.HEV_MODE -> prefs.evHevMode = "HEV"
            VehicleAction.SOC_TARGET_OFF -> prefs.socTargetPercent = 0
            VehicleAction.SOC_TARGET_30 -> prefs.socTargetPercent = 30
            VehicleAction.SOC_TARGET_50 -> prefs.socTargetPercent = 50
            VehicleAction.SOC_TARGET_70 -> prefs.socTargetPercent = 70
            else -> Unit
        }
    }

    private fun revertActionState(
        action: VehicleAction,
        prev: br.com.songplus.companion.data.VehicleSnapshot
    ) {
        stateStore.update { s ->
            when (action) {
                VehicleAction.WINDOWS_OPEN_ALL,
                VehicleAction.WINDOWS_VENT,
                VehicleAction.WINDOWS_CLOSE_ALL,
                VehicleAction.WINDOW_FL_TOGGLE,
                VehicleAction.WINDOW_FR_TOGGLE,
                VehicleAction.WINDOW_RL_TOGGLE,
                VehicleAction.WINDOW_RR_TOGGLE -> s.copy(
                    windowsState = prev.windowsState,
                    windowLevels = prev.windowLevels
                )
                VehicleAction.SUNROOF_OPEN,
                VehicleAction.SUNROOF_TILT,
                VehicleAction.SUNROOF_CLOSE -> s.copy(
                    sunroofState = prev.sunroofState,
                    sunshadeOpen = prev.sunshadeOpen
                )
                VehicleAction.SUNSHADE_OPEN,
                VehicleAction.SUNSHADE_CLOSE -> s.copy(sunshadeOpen = prev.sunshadeOpen)
                VehicleAction.TRUNK_TOGGLE -> s.copy(trunkOpen = prev.trunkOpen)
                VehicleAction.DOORS_LOCK,
                VehicleAction.DOORS_UNLOCK -> s.copy(doorsLocked = prev.doorsLocked)
                VehicleAction.LIGHTS_FLASH_HORN -> s.copy(lightsFlashing = prev.lightsFlashing)
                VehicleAction.AC_MAX_COOL -> s.copy(
                    acOn = prev.acOn,
                    acAutoMode = prev.acAutoMode,
                    acCompressorOn = prev.acCompressorOn,
                    acMaxCool = prev.acMaxCool,
                    acTargetTempC = prev.acTargetTempC,
                    acPassengerTempC = prev.acPassengerTempC,
                    acFanLevel = prev.acFanLevel,
                    acCycleMode = prev.acCycleMode,
                    seatVentLevel = prev.seatVentLevel,
                    seatHeatLevel = prev.seatHeatLevel,
                    seatPassVentLevel = prev.seatPassVentLevel,
                    seatPassHeatLevel = prev.seatPassHeatLevel
                )
                VehicleAction.AC_ON,
                VehicleAction.AC_OFF,
                VehicleAction.AC_AUTO_ON,
                VehicleAction.AC_DEFROST,
                VehicleAction.AC_DEFROST_REAR,
                VehicleAction.AC_RECIRC_TOGGLE,
                VehicleAction.AC_DUAL_TOGGLE,
                VehicleAction.AC_PURIFIER_TOGGLE -> s.copy(
                    acOn = prev.acOn,
                    acAutoMode = prev.acAutoMode,
                    acCompressorOn = prev.acCompressorOn,
                    acMaxCool = prev.acMaxCool,
                    acDualZone = prev.acDualZone,
                    acTargetTempC = prev.acTargetTempC,
                    acPassengerTempC = prev.acPassengerTempC,
                    acFanLevel = prev.acFanLevel,
                    acCycleMode = prev.acCycleMode,
                    acFrontDefrost = prev.acFrontDefrost,
                    acRearDefrost = prev.acRearDefrost,
                    acAirPurifier = prev.acAirPurifier
                )
                VehicleAction.SEAT_VENT_DRIVER,
                VehicleAction.SEAT_HEAT_DRIVER,
                VehicleAction.SEAT_VENT_PASSENGER,
                VehicleAction.SEAT_HEAT_PASSENGER,
                VehicleAction.SEAT_ALL_OFF -> s.copy(
                    seatVentLevel = prev.seatVentLevel,
                    seatHeatLevel = prev.seatHeatLevel,
                    seatPassVentLevel = prev.seatPassVentLevel,
                    seatPassHeatLevel = prev.seatPassHeatLevel
                )
                VehicleAction.DRIVE_MODE_ECO,
                VehicleAction.DRIVE_MODE_NORMAL,
                VehicleAction.DRIVE_MODE_SPORT,
                VehicleAction.DRIVE_MODE_SNOW -> s.copy(driveMode = prev.driveMode)
                VehicleAction.REGEN_HIGH,
                VehicleAction.REGEN_STANDARD -> s.copy(highRegen = prev.highRegen)
                VehicleAction.STEERING_COMFORT,
                VehicleAction.STEERING_SPORT -> s.copy(steeringFeel = prev.steeringFeel)
                VehicleAction.BRAKE_COMFORT,
                VehicleAction.BRAKE_SPORT -> s.copy(brakeFeel = prev.brakeFeel)
                VehicleAction.LKA_OFF,
                VehicleAction.LANE_ASSIST_WARNING,
                VehicleAction.LANE_ASSIST_KEEP,
                VehicleAction.LANE_ASSIST_BOTH -> s.copy(laneAssistMode = prev.laneAssistMode)
                VehicleAction.LANE_ASSIST_NORMAL,
                VehicleAction.LANE_ASSIST_SPORT -> s.copy(laneAssistFeel = prev.laneAssistFeel)
                VehicleAction.EV_MODE,
                VehicleAction.HEV_MODE -> s.copy(evHevMode = prev.evHevMode)
                VehicleAction.SOC_TARGET_OFF,
                VehicleAction.SOC_TARGET_30,
                VehicleAction.SOC_TARGET_50,
                VehicleAction.SOC_TARGET_70 -> s.copy(socTargetPercent = prev.socTargetPercent)
                else -> s
            }
        }
    }

    private fun applyOptimisticClimateState(cmd: ClimateCommand) {
        stateStore.update { s ->
            when (cmd) {
                is ClimateCommand.SetAcPower -> s.copy(
                    acOn = cmd.on,
                    acMaxCool = if (!cmd.on) false else s.acMaxCool
                )
                is ClimateCommand.SetAutoMode -> s.copy(
                    acAutoMode = cmd.auto,
                    acOn = if (cmd.auto) true else s.acOn
                )
                is ClimateCommand.SetCompressor -> s.copy(
                    acCompressorOn = cmd.on,
                    acOn = if (cmd.on) true else s.acOn
                )
                is ClimateCommand.SetMaxCool -> if (cmd.on) {
                    s.copy(
                        acOn = true,
                        acMaxCool = true,
                        acAutoMode = false,
                        acCompressorOn = true,
                        acTargetTempC = ClimateCommand.MIN_TEMP_C,
                        acPassengerTempC = ClimateCommand.MIN_TEMP_C,
                        acFanLevel = ClimateCommand.MAX_FAN_LEVEL,
                        acCycleMode = AcCycleMode.INTERNAL,
                        seatVentLevel = ClimateCommand.MAX_SEAT_LEVEL,
                        seatHeatLevel = 0,
                        seatPassVentLevel = ClimateCommand.MAX_SEAT_LEVEL,
                        seatPassHeatLevel = 0
                    )
                } else {
                    s.copy(acMaxCool = false)
                }
                is ClimateCommand.SetDualZone -> if (cmd.dual) {
                    s.copy(acDualZone = true)
                } else {
                    s.copy(acDualZone = false, acPassengerTempC = s.acTargetTempC)
                }
                is ClimateCommand.SetDriverTemp -> {
                    val t = cmd.tempC.coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
                    s.copy(
                        acTargetTempC = t,
                        acPassengerTempC = if (!s.acDualZone) t else s.acPassengerTempC,
                        acMaxCool = if (t > ClimateCommand.MIN_TEMP_C) false else s.acMaxCool
                    )
                }
                is ClimateCommand.SetPassengerTemp -> {
                    val t = cmd.tempC.coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
                    s.copy(
                        acPassengerTempC = t,
                        acDualZone = true,
                        acMaxCool = false
                    )
                }
                is ClimateCommand.SetFanLevel -> {
                    val lvl = cmd.level.coerceIn(0, ClimateCommand.MAX_FAN_LEVEL)
                    s.copy(
                        acFanLevel = lvl,
                        acAutoMode = false,
                        acOn = lvl > 0,
                        acMaxCool = if (lvl < ClimateCommand.MAX_FAN_LEVEL) false else s.acMaxCool
                    )
                }
                is ClimateCommand.SetCycleMode -> s.copy(acCycleMode = cmd.mode)
                is ClimateCommand.SetFrontDefrost -> s.copy(
                    acFrontDefrost = cmd.on,
                    acOn = if (cmd.on) true else s.acOn
                )
                is ClimateCommand.SetRearDefrost -> s.copy(acRearDefrost = cmd.on)
                is ClimateCommand.SetAirPurifier -> s.copy(acAirPurifier = cmd.on)
                is ClimateCommand.SetSeatVent -> {
                    val lvl = cmd.level.coerceIn(0, 2)
                    when (cmd.seat) {
                        SeatPosition.DRIVER -> s.copy(seatVentLevel = lvl, seatHeatLevel = if (lvl > 0) 0 else s.seatHeatLevel)
                        SeatPosition.PASSENGER -> s.copy(seatPassVentLevel = lvl, seatPassHeatLevel = if (lvl > 0) 0 else s.seatPassHeatLevel)
                    }
                }
                is ClimateCommand.SetSeatHeat -> {
                    val lvl = cmd.level.coerceIn(0, 2)
                    when (cmd.seat) {
                        SeatPosition.DRIVER -> s.copy(seatHeatLevel = lvl, seatVentLevel = if (lvl > 0) 0 else s.seatVentLevel)
                        SeatPosition.PASSENGER -> s.copy(seatPassHeatLevel = lvl, seatPassVentLevel = if (lvl > 0) 0 else s.seatPassVentLevel)
                    }
                }
                ClimateCommand.TurnOffAllSeats -> s.copy(
                    seatVentLevel = 0,
                    seatHeatLevel = 0,
                    seatPassVentLevel = 0,
                    seatPassHeatLevel = 0
                )
            }
        }
    }

    private fun driveModeGlobalSettingCmd(action: VehicleAction): String = when (action) {
        VehicleAction.DRIVE_MODE_ECO -> "settings put global key_eco_sport_state 1"
        VehicleAction.DRIVE_MODE_NORMAL -> "settings put global key_eco_sport_state 0"
        VehicleAction.DRIVE_MODE_SPORT -> "settings put global key_eco_sport_state 2"
        else -> ""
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
                VehicleAction.AC_ON -> s.copy(acOn = true)
                VehicleAction.AC_MAX_COOL -> s.copy(
                    acOn = true,
                    acMaxCool = true,
                    acAutoMode = false,
                    acCompressorOn = true,
                    acTargetTempC = ClimateCommand.MIN_TEMP_C,
                    acPassengerTempC = ClimateCommand.MIN_TEMP_C,
                    acFanLevel = ClimateCommand.MAX_FAN_LEVEL,
                    acCycleMode = AcCycleMode.INTERNAL,
                    seatVentLevel = ClimateCommand.MAX_SEAT_LEVEL,
                    seatHeatLevel = 0,
                    seatPassVentLevel = ClimateCommand.MAX_SEAT_LEVEL,
                    seatPassHeatLevel = 0
                )
                VehicleAction.AC_OFF -> s.copy(acOn = false, acMaxCool = false)
                VehicleAction.AC_AUTO_ON -> s.copy(acOn = true, acAutoMode = true)
                VehicleAction.AC_DEFROST -> s.copy(acOn = true, acFrontDefrost = true)
                VehicleAction.AC_DEFROST_REAR -> s.copy(acRearDefrost = true)
                VehicleAction.AC_RECIRC_TOGGLE -> s.copy(
                    acCycleMode = if (s.acCycleMode == AcCycleMode.INTERNAL) AcCycleMode.EXTERNAL else AcCycleMode.INTERNAL
                )
                VehicleAction.AC_DUAL_TOGGLE -> if (s.acDualZone) {
                    s.copy(acDualZone = false, acPassengerTempC = s.acTargetTempC)
                } else {
                    s.copy(acDualZone = true)
                }
                VehicleAction.AC_PURIFIER_TOGGLE -> s.copy(acAirPurifier = !s.acAirPurifier)
                VehicleAction.SEAT_VENT_DRIVER -> s.copy(seatVentLevel = (s.seatVentLevel + 1) % 3, seatHeatLevel = 0)
                VehicleAction.SEAT_HEAT_DRIVER -> s.copy(seatHeatLevel = (s.seatHeatLevel + 1) % 3, seatVentLevel = 0)
                VehicleAction.SEAT_VENT_PASSENGER -> s.copy(seatPassVentLevel = (s.seatPassVentLevel + 1) % 3, seatPassHeatLevel = 0)
                VehicleAction.SEAT_HEAT_PASSENGER -> s.copy(seatPassHeatLevel = (s.seatPassHeatLevel + 1) % 3, seatPassVentLevel = 0)
                VehicleAction.SEAT_ALL_OFF -> s.copy(
                    seatVentLevel = 0,
                    seatHeatLevel = 0,
                    seatPassVentLevel = 0,
                    seatPassHeatLevel = 0
                )
                VehicleAction.DRIVE_MODE_ECO -> s.copy(driveMode = "Eco")
                VehicleAction.DRIVE_MODE_NORMAL -> s.copy(driveMode = "Normal")
                VehicleAction.DRIVE_MODE_SPORT -> s.copy(driveMode = "Sport")
                VehicleAction.DRIVE_MODE_SNOW -> s.copy(driveMode = "Neve")
                VehicleAction.REGEN_HIGH -> s.copy(highRegen = true)
                VehicleAction.REGEN_STANDARD -> s.copy(highRegen = false)
                VehicleAction.STEERING_COMFORT -> s.copy(steeringFeel = "Comfort")
                VehicleAction.STEERING_SPORT -> s.copy(steeringFeel = "Sport")
                VehicleAction.BRAKE_COMFORT -> s.copy(brakeFeel = "Normal")
                VehicleAction.BRAKE_SPORT -> s.copy(brakeFeel = "Sport")
                VehicleAction.LKA_OFF -> s.copy(laneAssistMode = "Off")
                VehicleAction.LANE_ASSIST_WARNING -> s.copy(laneAssistMode = "Avisos")
                VehicleAction.LANE_ASSIST_KEEP -> s.copy(laneAssistMode = "Manutencao")
                VehicleAction.LANE_ASSIST_BOTH -> s.copy(laneAssistMode = "Ambos")
                VehicleAction.LANE_ASSIST_NORMAL -> s.copy(laneAssistFeel = "Normal")
                VehicleAction.LANE_ASSIST_SPORT -> s.copy(laneAssistFeel = "Sport")
                VehicleAction.EV_MODE -> s.copy(evHevMode = "EV")
                VehicleAction.HEV_MODE -> s.copy(evHevMode = "HEV")
                VehicleAction.SOC_TARGET_OFF -> s.copy(socTargetPercent = 0)
                VehicleAction.SOC_TARGET_30 -> s.copy(socTargetPercent = 30)
                VehicleAction.SOC_TARGET_50 -> s.copy(socTargetPercent = 50)
                VehicleAction.SOC_TARGET_70 -> s.copy(socTargetPercent = 70)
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
        actions.add(
            when {
                profile.laneKeepOff -> VehicleAction.LKA_OFF
                profile.laneAssistMode.equals("Avisos", true) -> VehicleAction.LANE_ASSIST_WARNING
                profile.laneAssistMode.equals("Manutencao", true) -> VehicleAction.LANE_ASSIST_KEEP
                profile.laneAssistMode.equals("Ambos", true) -> VehicleAction.LANE_ASSIST_BOTH
                else -> VehicleAction.LKA_OFF
            }
        )
        actions.add(
            if (profile.laneAssistFeel.equals("Sport", true)) VehicleAction.LANE_ASSIST_SPORT
            else VehicleAction.LANE_ASSIST_NORMAL
        )

        val lines = mutableListOf("Perfil '${profile.name}':")
        var ok = true
        for (a in actions) {
            val r = executeAction(a, emitFeedback = false)
            if (!r.success) ok = false
            lines.add("• ${r.summary}")
        }
        if (!ok) {
            writeLogger.recordError("PROFILE_${profile.name}", "profile_error", lines.joinToString(" | ").take(400))
        }
        onCustomSpeech?.invoke("Aplicando perfil ${profile.name}")
        return AutomationReport(ok, lines.joinToString("\n"))
    }

    suspend fun runHotDayStart(outsideTempC: Int): AutomationReport {
        if (prefs.applyOnlyInPark && !isLikelyInPark()) {
            val msg = "Hot Day Start abortado: veículo não está em P (Park)."
            writeLogger.recordError("HOT_DAY_START", "park_abort", msg, notes = "gear=${stateStore.current.gear}")
            onCustomSpeech?.invoke("Coloque o carro em P para iniciar modo dia quente")
            return AutomationReport(
                success = false,
                summary = msg
            )
        }
        val acReport = executeAction(VehicleAction.AC_MAX_COOL, emitFeedback = false)
        val ventReport = executeAction(VehicleAction.WINDOWS_VENT, emitFeedback = false)
        if (acReport.success || ventReport.success) {
            onCustomSpeech?.invoke("Preparando cabine: ligando ar no máximo, ventilação dos bancos dianteiros e abrindo fresta nos vidros")
        }
        return AutomationReport(
            success = acReport.success && ventReport.success,
            summary = "Hot Day Start ativado (${outsideTempC}°C — A/C Máx + bancos ventilados (motorista e passageiro) + fresta nos vidros):\n• ${acReport.summary}\n• ${ventReport.summary}\n• Fechamento automático dos vidros agendado em 60s."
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
        val live = autoservice.readLiveTelemetry(includeEcoSetting = true)
        sb.appendLine("Marcha: ${live.gear ?: "(n/d)"} | SoC: ${live.socPercent ?: "(n/d)"}% | EV: ${live.evRangeKm ?: "(n/d)"} km | Combustível: ${live.fuelRangeKm ?: "(n/d)"} km (${live.fuelPercent ?: "(n/d)"}%)")
        sb.appendLine("Modo: ${live.driveMode ?: "(n/d)"} | Energia: ${live.evHevMode ?: "(n/d)"} | Meta SOC: ${live.socTargetPercent ?: "(n/d)"}% | Potência: ${live.powerKw ?: "(n/d)"} kW")
        sb.appendLine("Regen Alta: ${live.highRegen ?: "(n/d)"} | Direção: ${live.steeringFeel ?: "(n/d)"} | Freio: ${live.brakeFeel ?: "(n/d)"} | Faixa: ${live.laneAssistMode ?: "(n/d)"} (${live.laneAssistFeel ?: "(n/d)"})")
        sb.appendLine("A/C: ${live.acOn ?: "(n/d)"} | Temp Mot: ${live.acTargetTempC ?: "(n/d)"}°C | Pass: ${live.acPassengerTempC ?: "(n/d)"}°C | Vent: ${live.acFanLevel ?: "(n/d)"} | Dual: ${live.acDualZone ?: "(n/d)"}")
        sb.appendLine("12V: ${live.battery12vVolts ?: "(n/d)"}V | Temp Ext: ${live.outsideTempC ?: "(n/d)"}°C | TPMS bar: ${live.tpmsBar?.joinToString("·") { "%.2f".format(it) } ?: "(n/d)"}")
        sb.appendLine("Consumo Inst: ${live.instantFuelLPer100Km ?: "(n/d)"} L/100km | 50km: ${live.avgFuel50KmLPer100Km ?: "(n/d)"} L/100km | Eléc: ${live.instantElecKwhPer100Km ?: "(n/d)"} kWh/100km")
        sb.appendLine("Carregando: ${live.isCharging ?: "(n/d)"} | Vel: ${live.speedKmh ?: "(n/d)"} km/h | Odo: ${live.odometerKm ?: "(n/d)"} km | key_eco_sport_state: ${live.ecoSportSetting ?: "(n/d)"}")
        sb.appendLine()

        sb.appendLine("=== Auditoria dos Botões do Cockpit ===")
        sb.appendLine(autoservice.auditButtonMappings())
        sb.appendLine()

        sb.appendLine("=== Matriz de Capacidades (Song Plus DM-i 2024) ===")
        sb.appendLine(SongPlus2024Capabilities.formatReport())
        sb.appendLine()

        sb.appendLine("=== Últimos Retornos de Escrita (autoservice 6) ===")
        sb.appendLine(writeLogger.statusSummary())
        sb.appendLine(writeLogger.formatRecentReport(15))
        sb.appendLine()

        sb.appendLine("=== BYDAuto SDK Reflection (Feature IDs por Grupo) ===")
        sb.appendLine(autoservice.dumpReflectedCatalog())

        return sb.toString().trim()
    }
}
