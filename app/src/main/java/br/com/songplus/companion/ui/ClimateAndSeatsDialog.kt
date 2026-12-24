package br.com.songplus.companion.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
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
 * Full-featured Dark Obsidian granular Climate (A/C) & Seat Heating/Ventilation control panel
 * tailored for the BYD Song Plus DM-i 2024 (DiLink 3.0 · 1920x1080 landscape touchscreen).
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

    private var activeTab: Tab = Tab.AC
    private var updatingSeek = false
    private var driverTempDebounceJob: Job? = null
    private var passengerTempDebounceJob: Job? = null
    private var passengerTempStartedFromSync = false
    private var fanDebounceJob: Job? = null

    companion object {
        private const val STEP_DEBOUNCE_MS = 160L
    }

    fun show(initialTab: Tab = Tab.AC, autoSyncOnOpen: Boolean = false) {
        activeTab = initialTab
        val binding = DialogClimateSeatsBinding.inflate(LayoutInflater.from(context))
        val dialog = Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(binding.root)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val fanButtons = buildFanButtons(binding)
        val driverVentButtons = buildSeatLevelButtons(binding, binding.rowDriverVent, SeatPosition.DRIVER, isVent = true)
        val driverHeatButtons = buildSeatLevelButtons(binding, binding.rowDriverHeat, SeatPosition.DRIVER, isVent = false)
        val passVentButtons = buildSeatLevelButtons(binding, binding.rowPassVent, SeatPosition.PASSENGER, isVent = true)
        val passHeatButtons = buildSeatLevelButtons(binding, binding.rowPassHeat, SeatPosition.PASSENGER, isVent = false)

        fun applyTab() {
            binding.sectionAcControls.visibility =
                if (activeTab == Tab.AC || activeTab == Tab.ALL) View.VISIBLE else View.GONE
            binding.sectionSeatsControls.visibility =
                if (activeTab == Tab.SEATS || activeTab == Tab.ALL) View.VISIBLE else View.GONE
            stylePill(binding.tabClimateAc, activeTab == Tab.AC, R.drawable.bg_seg_active, R.drawable.bg_seg_inactive)
            stylePill(binding.tabClimateSeats, activeTab == Tab.SEATS, R.drawable.bg_seg_active, R.drawable.bg_seg_inactive)
            stylePill(binding.tabClimateAll, activeTab == Tab.ALL, R.drawable.bg_seg_active, R.drawable.bg_seg_inactive)
        }

        fun render(s: VehicleSnapshot) {
            binding.tvClimateHeaderSub.text =
                "Song Plus DM-i 2024 · Externa ${s.outsideTempC}°C · Cabine ${s.cabinTempC}°C"

            // Primary AC bar
            binding.btnAcPower.text = if (s.acOn) "A/C ON" else "A/C OFF"
            stylePill(binding.btnAcPower, s.acOn, R.drawable.bg_seg_cool_active, R.drawable.bg_luxury_card)
            stylePill(binding.btnAcAuto, s.acAutoMode && s.acOn, R.drawable.bg_seg_active, R.drawable.bg_luxury_card)
            stylePill(binding.btnAcMaxCool, s.acMaxCool, R.drawable.bg_seg_cool_active, R.drawable.bg_luxury_card)

            // Temps
            binding.tvDriverTempVal.text = formatTemp(s.acTargetTempC)
            binding.tvPassTempVal.text = formatTemp(s.acPassengerTempC)
            binding.btnAcSyncDual.text = if (s.acDualZone) "DUAL\n⇄" else "SYNC\n⇄"
            stylePill(binding.btnAcSyncDual, !s.acDualZone, R.drawable.bg_seg_active, R.drawable.bg_seg_container)
            binding.tvPassZoneModeBadge.text = if (s.acDualZone) "DUAL" else "SYNC"
            binding.tvPassZoneModeBadge.setTextColor(
                if (s.acDualZone) ObsidianTokens.SECONDARY else ObsidianTokens.EV_CYAN
            )

            updatingSeek = true
            binding.seekDriverTemp.progress = (s.acTargetTempC - ClimateCommand.MIN_TEMP_C).coerceIn(0, 16)
            binding.seekPassTemp.progress = (s.acPassengerTempC - ClimateCommand.MIN_TEMP_C).coerceIn(0, 16)
            updatingSeek = false

            // Fan
            binding.tvFanLevelLabel.text = "Nível ${s.acFanLevel} · ${fanDescriptor(s.acFanLevel)} · HW ✓"
            fanButtons.forEachIndexed { level, tv ->
                stylePill(tv, s.acFanLevel == level && (s.acOn || level == 0), R.drawable.bg_seg_cool_active, R.drawable.bg_seg_inactive)
            }

            // Circulation / Compressor / Defrosters / Air Quality
            stylePill(binding.btnCycleInternal, s.acCycleMode == AcCycleMode.INTERNAL, R.drawable.bg_seg_active, R.drawable.bg_seg_container)
            stylePill(binding.btnCycleExternal, s.acCycleMode == AcCycleMode.EXTERNAL, R.drawable.bg_seg_active, R.drawable.bg_seg_container)
            stylePill(binding.btnCompressorToggle, s.acCompressorOn && s.acOn, R.drawable.bg_seg_cool_active, R.drawable.bg_seg_container)
            stylePill(binding.btnDefrostFront, s.acFrontDefrost, R.drawable.bg_seg_warm_active, R.drawable.bg_seg_container)
            stylePill(binding.btnDefrostRear, s.acRearDefrost, R.drawable.bg_seg_warm_active, R.drawable.bg_seg_container)
            stylePill(binding.btnAirPurifier, s.acAirPurifier, R.drawable.bg_seg_cool_active, R.drawable.bg_seg_container)

            // Front Seats
            styleSeatRow(driverVentButtons, s.seatVentLevel, isCool = true)
            styleSeatRow(driverHeatButtons, s.seatHeatLevel, isCool = false)
            styleSeatRow(passVentButtons, s.seatPassVentLevel, isCool = true)
            styleSeatRow(passHeatButtons, s.seatPassHeatLevel, isCool = false)

            binding.tvClimateStatusFooter.text = s.lastActionStatus
        }

        // Wire tabs & header
        binding.tabClimateAc.setOnClickListener { activeTab = Tab.AC; applyTab() }
        binding.tabClimateSeats.setOnClickListener { activeTab = Tab.SEATS; applyTab() }
        binding.tabClimateAll.setOnClickListener { activeTab = Tab.ALL; applyTab() }
        binding.btnClimateClose.setOnClickListener { dialog.dismiss() }
        binding.btnClimateSyncAdb.setOnClickListener {
            scope.launch { binding.tvClimateStatusFooter.text = onSyncLive() }
        }
        binding.btnClimateDumpFids.setOnClickListener { showFidDialog(onDumpFids()) }

        // Wire AC primary bar
        binding.btnAcPower.setOnClickListener { dispatch(binding, ClimateCommand.SetAcPower(!stateStore.current.acOn)) }
        binding.btnAcAuto.setOnClickListener { dispatch(binding, ClimateCommand.SetAutoMode(!stateStore.current.acAutoMode)) }
        binding.btnAcMaxCool.setOnClickListener { dispatch(binding, ClimateCommand.SetMaxCool(!stateStore.current.acMaxCool)) }
        binding.btnAcHotDay.setOnClickListener {
            scope.launch { binding.tvClimateStatusFooter.text = onHotDayStart() }
        }

        // Wire Dual-Zone temps (rapid +/- taps update UI instantly and coalesce into 1 ADB write)
        binding.btnAcSyncDual.setOnClickListener {
            dispatch(binding, ClimateCommand.SetDualZone(!stateStore.current.acDualZone))
        }
        binding.btnDriverTempMinus.setOnClickListener { stepDriverTemp(binding, -1) }
        binding.btnDriverTempPlus.setOnClickListener { stepDriverTemp(binding, +1) }
        binding.btnPassTempMinus.setOnClickListener { stepPassengerTemp(binding, -1) }
        binding.btnPassTempPlus.setOnClickListener { stepPassengerTemp(binding, +1) }

        binding.seekDriverTemp.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && !updatingSeek) {
                    binding.tvDriverTempVal.text = formatTemp(ClimateCommand.MIN_TEMP_C + progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                driverTempDebounceJob?.cancel()
                val target = ClimateCommand.MIN_TEMP_C + (seekBar?.progress ?: 5)
                dispatch(binding, ClimateCommand.SetDriverTemp(target))
            }
        })

        binding.seekPassTemp.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && !updatingSeek) {
                    binding.tvPassTempVal.text = formatTemp(ClimateCommand.MIN_TEMP_C + progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                passengerTempDebounceJob?.cancel()
                val target = ClimateCommand.MIN_TEMP_C + (seekBar?.progress ?: 5)
                dispatch(binding, ClimateCommand.SetPassengerTemp(target))
            }
        })

        // Temp quick presets
        binding.btnTempPreset17.setOnClickListener { driverTempDebounceJob?.cancel(); dispatch(binding, ClimateCommand.SetDriverTemp(17)) }
        binding.btnTempPreset20.setOnClickListener { driverTempDebounceJob?.cancel(); dispatch(binding, ClimateCommand.SetDriverTemp(20)) }
        binding.btnTempPreset22.setOnClickListener { driverTempDebounceJob?.cancel(); dispatch(binding, ClimateCommand.SetDriverTemp(22)) }
        binding.btnTempPreset24.setOnClickListener { driverTempDebounceJob?.cancel(); dispatch(binding, ClimateCommand.SetDriverTemp(24)) }
        binding.btnTempPreset33.setOnClickListener { driverTempDebounceJob?.cancel(); dispatch(binding, ClimateCommand.SetDriverTemp(33)) }

        // Fan +/- (debounced for rapid tapping)
        binding.btnFanMinus.setOnClickListener { stepFanLevel(binding, -1) }
        binding.btnFanPlus.setOnClickListener { stepFanLevel(binding, +1) }

        // Circulation / Compressor / Defrosters / Air Quality
        binding.btnCycleInternal.setOnClickListener { dispatch(binding, ClimateCommand.SetCycleMode(AcCycleMode.INTERNAL)) }
        binding.btnCycleExternal.setOnClickListener { dispatch(binding, ClimateCommand.SetCycleMode(AcCycleMode.EXTERNAL)) }
        binding.btnCompressorToggle.setOnClickListener { dispatch(binding, ClimateCommand.SetCompressor(!stateStore.current.acCompressorOn)) }
        binding.btnDefrostFront.setOnClickListener { dispatch(binding, ClimateCommand.SetFrontDefrost(!stateStore.current.acFrontDefrost)) }
        binding.btnDefrostRear.setOnClickListener { dispatch(binding, ClimateCommand.SetRearDefrost(!stateStore.current.acRearDefrost)) }
        binding.btnAirPurifier.setOnClickListener { dispatch(binding, ClimateCommand.SetAirPurifier(!stateStore.current.acAirPurifier)) }

        // Turn off all front seats
        binding.btnSeatsAllOff.setOnClickListener { dispatch(binding, ClimateCommand.TurnOffAllSeats) }

        applyTab()
        render(stateStore.current)

        val collectorJob = scope.launch {
            stateStore.state.collectLatest { snap -> render(snap) }
        }
        dialog.setOnDismissListener { collectorJob.cancel() }

        dialog.show()
        dialog.window?.let { win ->
            val dm = context.resources.displayMetrics
            val w = (dm.widthPixels * 0.90f).toInt().coerceAtMost(dp(1060))
            val h = (dm.heightPixels * 0.90f).toInt().coerceAtMost(dp(640))
            win.setLayout(w, h)
        }
        if (autoSyncOnOpen) {
            scope.launch {
                val msg = onSyncLive()
                if (dialog.isShowing) {
                    binding.tvClimateStatusFooter.text = msg
                }
            }
        }
    }

    private fun stepDriverTemp(binding: DialogClimateSeatsBinding, delta: Int) {
        val next = (stateStore.current.acTargetTempC + delta)
            .coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
        stateStore.update { s ->
            s.copy(
                acTargetTempC = next,
                acPassengerTempC = if (!s.acDualZone) next else s.acPassengerTempC,
                acMaxCool = if (next > ClimateCommand.MIN_TEMP_C) false else s.acMaxCool
            )
        }
        driverTempDebounceJob?.cancel()
        driverTempDebounceJob = scope.launch {
            delay(STEP_DEBOUNCE_MS)
            binding.tvClimateStatusFooter.text = onClimateCommand(ClimateCommand.SetDriverTemp(next))
        }
    }

    private fun stepPassengerTemp(binding: DialogClimateSeatsBinding, delta: Int) {
        if (passengerTempDebounceJob?.isActive != true) {
            passengerTempStartedFromSync = !stateStore.current.acDualZone
        }
        val next = (stateStore.current.acPassengerTempC + delta)
            .coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
        stateStore.update { s ->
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
                stateStore.update { it.copy(acDualZone = false) }
            }
            binding.tvClimateStatusFooter.text = onClimateCommand(ClimateCommand.SetPassengerTemp(next))
        }
    }

    private fun stepFanLevel(binding: DialogClimateSeatsBinding, delta: Int) {
        val next = (stateStore.current.acFanLevel + delta).coerceIn(0, ClimateCommand.MAX_FAN_LEVEL)
        stateStore.update { s ->
            s.copy(
                acFanLevel = next,
                acAutoMode = false,
                acOn = next > 0,
                acMaxCool = if (next < ClimateCommand.MAX_FAN_LEVEL) false else s.acMaxCool
            )
        }
        fanDebounceJob?.cancel()
        fanDebounceJob = scope.launch {
            delay(STEP_DEBOUNCE_MS)
            binding.tvClimateStatusFooter.text = onClimateCommand(ClimateCommand.SetFanLevel(next))
        }
    }

    private fun dispatch(binding: DialogClimateSeatsBinding, cmd: ClimateCommand) {
        scope.launch {
            binding.tvClimateStatusFooter.text = onClimateCommand(cmd)
        }
    }

    private fun buildFanButtons(binding: DialogClimateSeatsBinding): List<TextView> {
        binding.fanButtonsRow.removeAllViews()
        return (0..ClimateCommand.MAX_FAN_LEVEL).map { lvl ->
            TextView(context).apply {
                text = lvl.toString()
                gravity = Gravity.CENTER
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    fanDebounceJob?.cancel()
                    dispatch(binding, ClimateCommand.SetFanLevel(lvl))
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
        binding: DialogClimateSeatsBinding,
        row: LinearLayout,
        seat: SeatPosition,
        isVent: Boolean
    ): List<TextView> {
        row.removeAllViews()
        val labels = listOf("OFF", "Nível 1", "Nível 2")
        return labels.mapIndexed { lvl, label ->
            TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 11.5f
                setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    val cmd = if (isVent) ClimateCommand.SetSeatVent(seat, lvl) else ClimateCommand.SetSeatHeat(seat, lvl)
                    dispatch(binding, cmd)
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
            val isSelected = activeLevel.coerceIn(0, 2) == lvl
            when {
                isSelected && lvl == 0 -> {
                    tv.setBackgroundResource(R.drawable.bg_seg_active)
                    tv.setTextColor(ObsidianTokens.ON_PRIMARY)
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

    private fun stylePill(view: TextView, active: Boolean, activeBg: Int, inactiveBg: Int) {
        view.setBackgroundResource(if (active) activeBg else inactiveBg)
        val activeFg = when (activeBg) {
            R.drawable.bg_seg_cool_active -> ObsidianTokens.ON_EV_CYAN
            R.drawable.bg_seg_warm_active -> ObsidianTokens.ON_SECONDARY
            else -> ObsidianTokens.ON_PRIMARY
        }
        view.setTextColor(if (active) activeFg else ObsidianTokens.ON_SURFACE_VARIANT)
    }

    private fun formatTemp(tempC: Int): String = when {
        tempC <= ClimateCommand.MIN_TEMP_C -> "LO"
        tempC >= ClimateCommand.MAX_TEMP_C -> "HI"
        else -> "${tempC}°C"
    }

    private fun fanDescriptor(level: Int): String = when (level) {
        0 -> "Desligado"
        1, 2 -> "Suave"
        3, 4 -> "Moderado"
        5, 6 -> "Forte"
        else -> "Máximo"
    }

    private fun showFidDialog(catalog: String) {
        val tv = TextView(context).apply {
            text = catalog
            textSize = 11.5f
            setTextColor(Color.parseColor("#E1E2E9"))
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(context)
            .setTitle("Mapa de FIDs · Clima & Bancos")
            .setView(ScrollView(context).apply { addView(tv) })
            .setPositiveButton("Fechar", null)
            .show()
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
