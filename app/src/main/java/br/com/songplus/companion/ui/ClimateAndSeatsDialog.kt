package br.com.songplus.companion.ui

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import br.com.songplus.companion.R
import br.com.songplus.companion.automation.AcCycleMode
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.SeatPosition
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.databinding.DialogClimateSeatsBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Reusable controller bound to [DialogClimateSeatsBinding] matching the Obsidian Graphite HMI
 * ClimateSeats screen. Used both inline inside LauncherActivity and inside [ClimateAndSeatsDialog].
 */
class ClimateAndSeatsController(
    private val context: Context,
    private val binding: DialogClimateSeatsBinding,
    private val scope: LifecycleCoroutineScope,
    private val stateStoreProvider: () -> VehicleStateStore,
    private val onClimateCommand: suspend (ClimateCommand) -> String,
    private val onHotDayStart: suspend () -> String,
    private val onStatusMessage: (String) -> Unit = {}
) {
    private var driverTempDebounceJob: Job? = null
    private var passengerTempDebounceJob: Job? = null
    private var passengerTempStartedFromSync = false
    private var fanDebounceJob: Job? = null

    private val fanButtons: List<TextView>
    private val driverVentButtons: List<TextView>
    private val driverHeatButtons: List<TextView>
    private val passVentButtons: List<TextView>
    private val passHeatButtons: List<TextView>

    companion object {
        private const val STEP_DEBOUNCE_MS = 160L
    }

    init {
        fanButtons = buildFanButtons()
        driverVentButtons = buildSeatLevelButtons(binding.rowDriverVent, SeatPosition.DRIVER, isVent = true)
        driverHeatButtons = buildSeatLevelButtons(binding.rowDriverHeat, SeatPosition.DRIVER, isVent = false)
        passVentButtons = buildSeatLevelButtons(binding.rowPassVent, SeatPosition.PASSENGER, isVent = true)
        passHeatButtons = buildSeatLevelButtons(binding.rowPassHeat, SeatPosition.PASSENGER, isVent = false)
        wireListeners()
    }

    private fun currentState(): VehicleSnapshot = stateStoreProvider().current

    private fun wireListeners() {
        // Primary A/C Mode Bar
        binding.btnAcPower.setOnClickListener {
            dispatch(ClimateCommand.SetAcPower(!currentState().acOn))
        }
        binding.btnAcAuto.setOnClickListener {
            dispatch(ClimateCommand.SetAutoMode(!currentState().acAutoMode))
        }
        binding.btnAcMaxCool.setOnClickListener {
            dispatch(ClimateCommand.SetMaxCool(!currentState().acMaxCool))
        }
        binding.btnAcHotDay.setOnClickListener {
            scope.launch { onStatusMessage(onHotDayStart()) }
        }

        // Dual-Zone Temps + SYNC
        binding.btnAcSyncDual.setOnClickListener {
            dispatch(ClimateCommand.SetDualZone(!currentState().acDualZone))
        }
        binding.btnDriverTempMinus.setOnClickListener { stepDriverTemp(-1) }
        binding.btnDriverTempPlus.setOnClickListener { stepDriverTemp(+1) }
        binding.btnPassTempMinus.setOnClickListener { stepPassengerTemp(-1) }
        binding.btnPassTempPlus.setOnClickListener { stepPassengerTemp(+1) }

        // Driver Quick Presets
        binding.btnTempPreset17.setOnClickListener { setDriverPreset(17) }
        binding.btnTempPreset20.setOnClickListener { setDriverPreset(20) }
        binding.btnTempPreset22.setOnClickListener { setDriverPreset(22) }
        binding.btnTempPreset24.setOnClickListener { setDriverPreset(24) }
        binding.btnTempPreset33.setOnClickListener { setDriverPreset(33) }

        // Passenger Quick Presets
        binding.btnPassPreset17.setOnClickListener { setPassengerPreset(17) }
        binding.btnPassPreset20.setOnClickListener { setPassengerPreset(20) }
        binding.btnPassPreset22.setOnClickListener { setPassengerPreset(22) }
        binding.btnPassPreset24.setOnClickListener { setPassengerPreset(24) }
        binding.btnPassPreset33.setOnClickListener { setPassengerPreset(33) }

        // Air Circulation, Defrosters & PM2.5 Purifier
        binding.btnCycleToggle.setOnClickListener {
            val next = if (currentState().acCycleMode == AcCycleMode.INTERNAL) {
                AcCycleMode.EXTERNAL
            } else {
                AcCycleMode.INTERNAL
            }
            dispatch(ClimateCommand.SetCycleMode(next))
        }
        binding.btnDefrostFront.setOnClickListener {
            dispatch(ClimateCommand.SetFrontDefrost(!currentState().acFrontDefrost))
        }
        binding.btnDefrostRear.setOnClickListener {
            dispatch(ClimateCommand.SetRearDefrost(!currentState().acRearDefrost))
        }
        binding.btnAirPurifier.setOnClickListener {
            dispatch(ClimateCommand.SetAirPurifier(!currentState().acAirPurifier))
        }

        // Turn off all front seats
        binding.btnSeatsAllOff.setOnClickListener {
            dispatch(ClimateCommand.TurnOffAllSeats)
        }
    }

    private fun setDriverPreset(tempC: Int) {
        driverTempDebounceJob?.cancel()
        dispatch(ClimateCommand.SetDriverTemp(tempC))
    }

    private fun setPassengerPreset(tempC: Int) {
        passengerTempDebounceJob?.cancel()
        dispatch(ClimateCommand.SetPassengerTemp(tempC))
    }

    fun render(s: VehicleSnapshot) {
        // Row 1: Primary A/C Mode Bar
        binding.tvAcPower.text = if (s.acOn) "A/C Ligado" else "A/C Desligado"
        binding.btnAcPower.setBackgroundResource(if (s.acOn) R.drawable.bg_seg_cool_active else R.drawable.bg_luxury_card)
        val powerFg = if (s.acOn) ObsidianTokens.ON_EV_CYAN else ObsidianTokens.ON_SURFACE_VARIANT
        binding.tvAcPower.setTextColor(powerFg)
        binding.ivAcPower.imageTintList = ColorStateList.valueOf(powerFg)

        val autoActive = s.acAutoMode && s.acOn
        binding.btnAcAuto.setBackgroundResource(if (autoActive) R.drawable.bg_seg_active else R.drawable.bg_luxury_card)
        val autoFg = if (autoActive) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE
        val autoIconFg = if (autoActive) ObsidianTokens.ON_PRIMARY else ObsidianTokens.PRIMARY
        binding.tvAcAuto.setTextColor(autoFg)
        binding.ivAcAuto.imageTintList = ColorStateList.valueOf(autoIconFg)

        binding.btnAcMaxCool.setBackgroundResource(if (s.acMaxCool) R.drawable.bg_seg_cool_active else R.drawable.bg_luxury_card)
        val maxCoolFg = if (s.acMaxCool) ObsidianTokens.ON_EV_CYAN else ObsidianTokens.ON_SURFACE
        val maxCoolIconFg = if (s.acMaxCool) ObsidianTokens.ON_EV_CYAN else ObsidianTokens.EV_CYAN
        binding.tvAcMaxCool.setTextColor(maxCoolFg)
        binding.ivAcMaxCool.imageTintList = ColorStateList.valueOf(maxCoolIconFg)

        // Row 2: Dual-Zone Temperatures + SYNC
        binding.tvDriverTempVal.text = formatTemp(s.acTargetTempC)
        binding.tvPassTempVal.text = formatTemp(s.acPassengerTempC)

        val synced = !s.acDualZone
        binding.btnAcSyncDual.setBackgroundResource(if (synced) R.drawable.bg_card_primary else R.drawable.bg_luxury_card)
        val syncFg = if (synced) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE
        binding.tvSyncLabel.text = if (synced) "SYNC Ativo" else "DUAL Ativo"
        binding.tvSyncLabel.setTextColor(syncFg)
        binding.ivSyncIcon.imageTintList = ColorStateList.valueOf(syncFg)

        binding.tvPassZoneModeBadge.text = if (s.acDualZone) "DUAL" else "SYNC"
        binding.tvPassZoneModeBadge.setTextColor(
            if (s.acDualZone) ObsidianTokens.SECONDARY else ObsidianTokens.EV_CYAN
        )

        styleTempPresets(
            s.acTargetTempC,
            listOf(
                17 to binding.btnTempPreset17,
                20 to binding.btnTempPreset20,
                22 to binding.btnTempPreset22,
                24 to binding.btnTempPreset24,
                33 to binding.btnTempPreset33
            )
        )
        styleTempPresets(
            s.acPassengerTempC,
            listOf(
                17 to binding.btnPassPreset17,
                20 to binding.btnPassPreset20,
                22 to binding.btnPassPreset22,
                24 to binding.btnPassPreset24,
                33 to binding.btnPassPreset33
            )
        )

        // Row 3: Fan Speed (0..7)
        val fanLevel = s.acFanLevel.coerceIn(0, ClimateCommand.MAX_FAN_LEVEL)
        binding.tvFanLevelLabel.text = "Nível $fanLevel · ${fanDescriptor(fanLevel)}"
        fanButtons.forEachIndexed { level, tv ->
            val active = fanLevel == level && (s.acOn || level == 0)
            tv.setBackgroundResource(if (active) R.drawable.bg_seg_cool_active else R.drawable.bg_seg_inactive)
            tv.setTextColor(if (active) ObsidianTokens.ON_EV_CYAN else ObsidianTokens.ON_SURFACE_VARIANT)
        }

        // Row 3: Circulation, Defrosters & PM2.5 Purifier
        val internal = s.acCycleMode == AcCycleMode.INTERNAL
        binding.btnCycleToggle.text = if (internal) "Recirc. Interna" else "Ar Externo"
        binding.btnCycleToggle.setBackgroundResource(if (internal) R.drawable.bg_seg_active else R.drawable.bg_stage_pill)
        binding.btnCycleToggle.setTextColor(if (internal) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)

        binding.btnDefrostFront.setBackgroundResource(if (s.acFrontDefrost) R.drawable.bg_seg_warm_active else R.drawable.bg_stage_pill)
        binding.btnDefrostFront.setTextColor(if (s.acFrontDefrost) ObsidianTokens.ON_SECONDARY else ObsidianTokens.ON_SURFACE)

        binding.btnDefrostRear.setBackgroundResource(if (s.acRearDefrost) R.drawable.bg_seg_warm_active else R.drawable.bg_stage_pill)
        binding.btnDefrostRear.setTextColor(if (s.acRearDefrost) ObsidianTokens.ON_SECONDARY else ObsidianTokens.ON_SURFACE)

        binding.btnAirPurifier.text = if (s.acAirPurifier) "PM2.5: Ativo" else "PM2.5: Purificar"
        binding.btnAirPurifier.setTextColor(
            if (s.acAirPurifier) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT
        )

        // Row 4: Front Seats
        styleSeatRow(driverVentButtons, s.seatVentLevel, isCool = true)
        styleSeatRow(driverHeatButtons, s.seatHeatLevel, isCool = false)
        styleSeatRow(passVentButtons, s.seatPassVentLevel, isCool = true)
        styleSeatRow(passHeatButtons, s.seatPassHeatLevel, isCool = false)
    }

    private fun styleTempPresets(currentTemp: Int, presets: List<Pair<Int, TextView>>) {
        presets.forEach { (temp, tv) ->
            val active = currentTemp == temp
            if (active) {
                tv.setBackgroundResource(R.drawable.bg_seg_active)
                tv.setTextColor(ObsidianTokens.ON_PRIMARY)
            } else {
                tv.setBackgroundResource(R.drawable.bg_stage_pill)
                tv.setTextColor(
                    when (temp) {
                        17 -> ObsidianTokens.EV_CYAN
                        33 -> ObsidianTokens.SECONDARY
                        else -> ObsidianTokens.ON_SURFACE
                    }
                )
            }
        }
    }

    private fun stepDriverTemp(delta: Int) {
        val store = stateStoreProvider()
        val next = (store.current.acTargetTempC + delta)
            .coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
        store.update { s ->
            s.copy(
                acTargetTempC = next,
                acPassengerTempC = if (!s.acDualZone) next else s.acPassengerTempC,
                acMaxCool = if (next > ClimateCommand.MIN_TEMP_C) false else s.acMaxCool
            )
        }
        driverTempDebounceJob?.cancel()
        driverTempDebounceJob = scope.launch {
            delay(STEP_DEBOUNCE_MS)
            onStatusMessage(onClimateCommand(ClimateCommand.SetDriverTemp(next)))
        }
    }

    private fun stepPassengerTemp(delta: Int) {
        val store = stateStoreProvider()
        if (passengerTempDebounceJob?.isActive != true) {
            passengerTempStartedFromSync = !store.current.acDualZone
        }
        val next = (store.current.acPassengerTempC + delta)
            .coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
        store.update { s ->
            s.copy(
                acPassengerTempC = next,
                acDualZone = true,
                acMaxCool = false
            )
        }
        passengerTempDebounceJob?.cancel()
        passengerTempDebounceJob = scope.launch {
            delay(STEP_DEBOUNCE_MS)
            val needsDualEnable = passengerTempStartedFromSync
            passengerTempStartedFromSync = false
            if (needsDualEnable) {
                store.update { it.copy(acDualZone = false) }
            }
            onStatusMessage(onClimateCommand(ClimateCommand.SetPassengerTemp(next)))
        }
    }

    private fun dispatch(cmd: ClimateCommand) {
        scope.launch {
            onStatusMessage(onClimateCommand(cmd))
        }
    }

    private fun buildFanButtons(): List<TextView> {
        binding.fanButtonsRow.removeAllViews()
        return (0..ClimateCommand.MAX_FAN_LEVEL).map { lvl ->
            TextView(context).apply {
                text = lvl.toString()
                gravity = Gravity.CENTER
                textSize = 13f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                fontFeatureSettings = "tnum"
                setOnClickListener {
                    fanDebounceJob?.cancel()
                    dispatch(ClimateCommand.SetFanLevel(lvl))
                }
            }.also { tv ->
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (lvl < ClimateCommand.MAX_FAN_LEVEL) marginEnd = dp(3)
                }
                binding.fanButtonsRow.addView(tv, lp)
            }
        }
    }

    private fun buildSeatLevelButtons(
        row: LinearLayout,
        seat: SeatPosition,
        isVent: Boolean
    ): List<TextView> {
        row.removeAllViews()
        val labels = listOf("Off", "1", "2")
        return labels.mapIndexed { lvl, label ->
            TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    val cmd = if (isVent) ClimateCommand.SetSeatVent(seat, lvl) else ClimateCommand.SetSeatHeat(seat, lvl)
                    dispatch(cmd)
                }
            }.also { tv ->
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (lvl < labels.lastIndex) marginEnd = dp(3)
                }
                row.addView(tv, lp)
            }
        }
    }

    private fun styleSeatRow(buttons: List<TextView>, activeLevel: Int, isCool: Boolean) {
        val activeBg = if (isCool) R.drawable.bg_seg_cool_active else R.drawable.bg_seg_warm_active
        val activeFg = if (isCool) ObsidianTokens.ON_EV_CYAN else ObsidianTokens.ON_SECONDARY
        buttons.forEachIndexed { lvl, tv ->
            val isSelected = activeLevel.coerceIn(0, ClimateCommand.MAX_SEAT_LEVEL) == lvl
            when {
                isSelected && lvl == 0 -> {
                    tv.setBackgroundResource(R.drawable.bg_seg_off_active)
                    tv.setTextColor(ObsidianTokens.ON_SURFACE)
                }
                isSelected -> {
                    tv.setBackgroundResource(activeBg)
                    tv.setTextColor(activeFg)
                }
                else -> {
                    tv.setBackgroundResource(R.drawable.bg_seg_inactive)
                    tv.setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
                }
            }
        }
    }

    private fun formatTemp(tempC: Int): String = when {
        tempC <= ClimateCommand.MIN_TEMP_C -> "LO"
        tempC >= ClimateCommand.MAX_TEMP_C -> "HI"
        else -> "${tempC}°C"
    }

    private fun fanDescriptor(level: Int): String = when (level) {
        0 -> "Desligado"
        1, 2 -> "Suave"
        3 -> "Conforto"
        4 -> "Moderado"
        5, 6 -> "Forte"
        else -> "Máximo"
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}

/**
 * Dialog wrapper preserved for standalone callers; renders the same Obsidian Graphite HMI
 * Climate & Seats layout via [ClimateAndSeatsController].
 */
class ClimateAndSeatsDialog(
    private val context: Context,
    private val scope: LifecycleCoroutineScope,
    private val stateStore: VehicleStateStore,
    private val onClimateCommand: suspend (ClimateCommand) -> String,
    private val onHotDayStart: suspend () -> String,
    private val onSyncLive: suspend () -> String,
    private val onDumpFids: () -> String
) {
    enum class Tab { AC, SEATS, ALL }

    fun show(@Suppress("UNUSED_PARAMETER") initialTab: Tab = Tab.AC, autoSyncOnOpen: Boolean = false) {
        val binding = DialogClimateSeatsBinding.inflate(LayoutInflater.from(context))
        val dialog = Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(binding.root)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val controller = ClimateAndSeatsController(
            context = context,
            binding = binding,
            scope = scope,
            stateStoreProvider = { stateStore },
            onClimateCommand = onClimateCommand,
            onHotDayStart = onHotDayStart
        )
        controller.render(stateStore.current)

        val collectorJob = scope.launch {
            stateStore.state.collectLatest { snap -> controller.render(snap) }
        }
        dialog.setOnDismissListener { collectorJob.cancel() }

        dialog.show()
        dialog.window?.let { win ->
            val dm = context.resources.displayMetrics
            val w = (dm.widthPixels * 0.94f).toInt()
            val h = (dm.heightPixels * 0.86f).toInt()
            win.setLayout(w, h)
        }
        if (autoSyncOnOpen) {
            scope.launch { onSyncLive() }
        }
    }
}
