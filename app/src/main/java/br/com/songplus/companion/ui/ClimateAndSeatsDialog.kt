package br.com.songplus.companion.ui

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import br.com.songplus.companion.R
import br.com.songplus.companion.automation.AcCycleMode
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.SeatPosition
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.databinding.DialogClimateSeatsBinding
import br.com.songplus.companion.databinding.LayoutOceanClimateSeatsBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * View-reference adapter binding either [DialogClimateSeatsBinding] (Obsidian Graphite)
 * or [LayoutOceanClimateSeatsBinding] (Oceano Translúcido) to a single shared climate engine.
 */
internal data class ClimateSeatsRefs(
    val isOcean: Boolean,
    val btnAcPower: View,
    val ivAcPower: ImageView,
    val tvAcPower: TextView,
    val btnAcAuto: View,
    val ivAcAuto: ImageView,
    val tvAcAuto: TextView,
    val btnAcMaxCool: View,
    val ivAcMaxCool: ImageView,
    val tvAcMaxCool: TextView,
    val btnAcHotDay: View,
    val btnSyncDual: View,
    val ivSyncIcon: ImageView,
    val tvSyncLabel: TextView,
    val tvPassZoneBadge: TextView,
    val btnDriverTempMinus: View,
    val btnDriverTempPlus: View,
    val tvDriverTempVal: TextView,
    val btnPassTempMinus: View,
    val btnPassTempPlus: View,
    val tvPassTempVal: TextView,
    val driverPresets: List<Pair<Int, TextView>>,
    val passPresets: List<Pair<Int, TextView>>,
    val fanButtonsRow: LinearLayout,
    val tvFanLevelLabel: TextView,
    val rowDriverVent: LinearLayout,
    val rowDriverHeat: LinearLayout,
    val rowPassVent: LinearLayout,
    val rowPassHeat: LinearLayout,
    val tvDriverSeatBadge: TextView?,
    val tvPassSeatBadge: TextView?,
    val tvDriverLiveBadge: TextView? = null,
    val btnSeatsAllOff: TextView,
    val btnCycleToggle: TextView,
    val btnDefrostFront: TextView,
    val btnDefrostRear: TextView,
    val btnAirPurifier: TextView
)

/**
 * Single shared engine powering both Obsidian and Ocean Climate & Seats boards without duplicating
 * debouncing, temperature stepping, SYNC/DUAL coordination, fan/seat button builders, or formatting.
 */
internal class SharedClimateSeatsEngine(
    private val context: Context,
    private val refs: ClimateSeatsRefs,
    private val scope: LifecycleCoroutineScope,
    private val stateStoreProvider: () -> VehicleStateStore,
    private val onClimateCommand: suspend (ClimateCommand) -> String,
    private val onHotDayStart: suspend () -> String,
    private val onStatusMessage: (String) -> Unit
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
        driverVentButtons = buildSeatLevelButtons(refs.rowDriverVent, SeatPosition.DRIVER, isVent = true)
        driverHeatButtons = buildSeatLevelButtons(refs.rowDriverHeat, SeatPosition.DRIVER, isVent = false)
        passVentButtons = buildSeatLevelButtons(refs.rowPassVent, SeatPosition.PASSENGER, isVent = true)
        passHeatButtons = buildSeatLevelButtons(refs.rowPassHeat, SeatPosition.PASSENGER, isVent = false)
        wireListeners()
    }

    private fun currentState(): VehicleSnapshot = stateStoreProvider().current

    private fun wireListeners() {
        fun click(v: View, action: () -> Unit) {
            v.setOnClickListener {
                HmiShellController.haptic(it)
                action()
            }
        }
        click(refs.btnAcPower) { dispatch(ClimateCommand.SetAcPower(!currentState().acOn)) }
        click(refs.btnAcAuto) { dispatch(ClimateCommand.SetAutoMode(!currentState().acAutoMode)) }
        click(refs.btnAcMaxCool) { dispatch(ClimateCommand.SetMaxCool(!currentState().acMaxCool)) }
        click(refs.btnAcHotDay) { scope.launch { onStatusMessage(onHotDayStart()) } }

        click(refs.btnSyncDual) { dispatch(ClimateCommand.SetDualZone(!currentState().acDualZone)) }
        click(refs.btnDriverTempMinus) { stepDriverTemp(-1) }
        click(refs.btnDriverTempPlus) { stepDriverTemp(+1) }
        click(refs.btnPassTempMinus) { stepPassengerTemp(-1) }
        click(refs.btnPassTempPlus) { stepPassengerTemp(+1) }

        refs.driverPresets.forEach { (temp, tv) ->
            click(tv) {
                driverTempDebounceJob?.cancel()
                dispatch(ClimateCommand.SetDriverTemp(temp))
            }
        }
        refs.passPresets.forEach { (temp, tv) ->
            click(tv) {
                passengerTempDebounceJob?.cancel()
                dispatch(ClimateCommand.SetPassengerTemp(temp))
            }
        }

        click(refs.btnCycleToggle) {
            val next = if (currentState().acCycleMode == AcCycleMode.INTERNAL) {
                AcCycleMode.EXTERNAL
            } else {
                AcCycleMode.INTERNAL
            }
            dispatch(ClimateCommand.SetCycleMode(next))
        }
        click(refs.btnDefrostFront) {
            dispatch(ClimateCommand.SetFrontDefrost(!currentState().acFrontDefrost))
        }
        click(refs.btnDefrostRear) {
            dispatch(ClimateCommand.SetRearDefrost(!currentState().acRearDefrost))
        }
        click(refs.btnAirPurifier) {
            dispatch(ClimateCommand.SetAirPurifier(!currentState().acAirPurifier))
        }
        click(refs.btnSeatsAllOff) {
            dispatch(ClimateCommand.TurnOffAllSeats)
        }
    }

    fun render(s: VehicleSnapshot) {
        refs.tvDriverTempVal.text = formatTemp(s.acTargetTempC)
        refs.tvPassTempVal.text = formatTemp(s.acPassengerTempC)

        val fanLevel = s.acFanLevel.coerceIn(0, ClimateCommand.MAX_FAN_LEVEL)
        refs.tvFanLevelLabel.text = "Nível $fanLevel · ${fanDescriptor(fanLevel)}"
        refs.btnAirPurifier.text = if (s.acAirPurifier) "PM2.5: Ativo" else "PM2.5: Purificar"

        val synced = !s.acDualZone
        refs.tvSyncLabel.text = if (synced) "SYNC Ativo" else "DUAL Ativo"
        refs.tvPassZoneBadge.text = if (s.acDualZone) "DUAL" else "SYNC"

        val internal = s.acCycleMode == AcCycleMode.INTERNAL
        refs.btnCycleToggle.text = if (internal) "Recirc. Interna" else "Ar Externo"
        refs.tvAcPower.text = if (s.acOn) "A/C Ligado" else "A/C Desligado"
        refs.btnAcMaxCool.contentDescription = if (s.acMaxCool) {
            "Max Cool e ventilação dos bancos dianteiros ativo"
        } else {
            "Max Cool: ativar A/C no máximo e ventilação dos bancos dianteiros"
        }
        refs.btnAcHotDay.contentDescription =
            "Hot Day Start: A/C máximo, ventilação dos bancos dianteiros e fresta nos vidros"

        refs.tvDriverLiveBadge?.let { badge ->
            val (freshness, ageMs) = HmiShellController.resolveTelemetryFreshness(s)
            val p = ObsidianTokens.palette(context)
            when (freshness) {
                TelemetryFreshness.LIVE -> {
                    badge.text = "● Ao vivo"
                    badge.setTextColor(p.mint)
                }
                TelemetryFreshness.STALE -> {
                    badge.text = "◐ ${HmiShellController.formatAgeLabel(ageMs)}"
                    badge.setTextColor(p.warning)
                }
                TelemetryFreshness.OFFLINE -> {
                    badge.text = "Offline"
                    badge.setTextColor(p.onSurfaceVariant)
                }
            }
        }

        if (refs.isOcean) {
            renderOceanVisuals(s, fanLevel, synced, internal)
        } else {
            renderObsidianVisuals(s, fanLevel, synced, internal)
        }
    }

    private fun renderObsidianVisuals(s: VehicleSnapshot, fanLevel: Int, synced: Boolean, internal: Boolean) {
        refs.btnAcPower.setBackgroundResource(if (s.acOn) R.drawable.bg_seg_cool_active else R.drawable.bg_luxury_card)
        val powerFg = if (s.acOn) ObsidianTokens.ON_EV_CYAN else ObsidianTokens.ON_SURFACE_VARIANT
        refs.tvAcPower.setTextColor(powerFg)
        refs.ivAcPower.imageTintList = ColorStateList.valueOf(powerFg)

        val autoActive = s.acAutoMode && s.acOn
        refs.btnAcAuto.setBackgroundResource(if (autoActive) R.drawable.bg_seg_active else R.drawable.bg_luxury_card)
        refs.tvAcAuto.setTextColor(if (autoActive) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)
        refs.ivAcAuto.imageTintList = ColorStateList.valueOf(
            if (autoActive) ObsidianTokens.ON_PRIMARY else ObsidianTokens.PRIMARY
        )

        refs.btnAcMaxCool.setBackgroundResource(if (s.acMaxCool) R.drawable.bg_seg_cool_active else R.drawable.bg_luxury_card)
        refs.tvAcMaxCool.setTextColor(if (s.acMaxCool) ObsidianTokens.ON_EV_CYAN else ObsidianTokens.ON_SURFACE)
        refs.ivAcMaxCool.imageTintList = ColorStateList.valueOf(
            if (s.acMaxCool) ObsidianTokens.ON_EV_CYAN else ObsidianTokens.EV_CYAN
        )

        refs.btnSyncDual.setBackgroundResource(if (synced) R.drawable.bg_card_primary else R.drawable.bg_luxury_card)
        val syncFg = if (synced) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE
        refs.tvSyncLabel.setTextColor(syncFg)
        refs.ivSyncIcon.imageTintList = ColorStateList.valueOf(syncFg)
        refs.tvPassZoneBadge.setTextColor(
            if (s.acDualZone) ObsidianTokens.SECONDARY else ObsidianTokens.EV_CYAN
        )

        styleObsidianTempPresets(s.acTargetTempC, refs.driverPresets)
        styleObsidianTempPresets(s.acPassengerTempC, refs.passPresets)

        fanButtons.forEachIndexed { level, tv ->
            val active = fanLevel == level && (s.acOn || level == 0)
            tv.setBackgroundResource(if (active) R.drawable.bg_seg_cool_active else R.drawable.bg_seg_inactive)
            tv.setTextColor(if (active) ObsidianTokens.ON_EV_CYAN else ObsidianTokens.ON_SURFACE_VARIANT)
            tv.typeface = HmiFonts.MONO_BOLD
        }

        refs.btnCycleToggle.setBackgroundResource(if (internal) R.drawable.bg_seg_active else R.drawable.bg_stage_pill)
        refs.btnCycleToggle.setTextColor(if (internal) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)

        refs.btnDefrostFront.setBackgroundResource(if (s.acFrontDefrost) R.drawable.bg_seg_warm_active else R.drawable.bg_stage_pill)
        refs.btnDefrostFront.setTextColor(if (s.acFrontDefrost) ObsidianTokens.ON_SECONDARY else ObsidianTokens.ON_SURFACE)

        refs.btnDefrostRear.setBackgroundResource(if (s.acRearDefrost) R.drawable.bg_seg_warm_active else R.drawable.bg_stage_pill)
        refs.btnDefrostRear.setTextColor(if (s.acRearDefrost) ObsidianTokens.ON_SECONDARY else ObsidianTokens.ON_SURFACE)

        refs.btnAirPurifier.setBackgroundResource(
            if (s.acAirPurifier) R.drawable.bg_seg_active else R.drawable.bg_stage_pill
        )
        refs.btnAirPurifier.setTextColor(
            if (s.acAirPurifier) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE
        )

        styleObsidianSeatRow(driverVentButtons, s.seatVentLevel, isCool = true)
        styleObsidianSeatRow(driverHeatButtons, s.seatHeatLevel, isCool = false)
        styleObsidianSeatRow(passVentButtons, s.seatPassVentLevel, isCool = true)
        styleObsidianSeatRow(passHeatButtons, s.seatPassHeatLevel, isCool = false)
    }

    private fun renderOceanVisuals(s: VehicleSnapshot, fanLevel: Int, synced: Boolean, internal: Boolean) {
        refs.btnAcPower.setBackgroundResource(
            if (s.acOn) R.drawable.bg_ocean_pill_cyan else R.drawable.bg_ocean_glass_pill
        )
        refs.tvAcPower.setTextColor(if (s.acOn) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_MUTED)
        refs.ivAcPower.imageTintList = ColorStateList.valueOf(
            if (s.acOn) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_CYAN
        )

        val autoActive = s.acAutoMode && s.acOn
        refs.btnAcAuto.setBackgroundResource(
            if (autoActive) R.drawable.bg_ocean_pill_mint else R.drawable.bg_ocean_glass_pill
        )
        refs.tvAcAuto.setTextColor(if (autoActive) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK)
        refs.ivAcAuto.imageTintList = ColorStateList.valueOf(
            if (autoActive) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_MINT
        )

        refs.btnAcMaxCool.setBackgroundResource(
            if (s.acMaxCool) R.drawable.bg_ocean_pill_cyan else R.drawable.bg_ocean_glass_pill
        )
        refs.tvAcMaxCool.setTextColor(if (s.acMaxCool) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK)
        refs.ivAcMaxCool.imageTintList = ColorStateList.valueOf(
            if (s.acMaxCool) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_CYAN
        )

        refs.btnSyncDual.setBackgroundResource(
            if (synced) R.drawable.bg_ocean_card_mint else R.drawable.bg_ocean_glass_card
        )
        refs.tvSyncLabel.setTextColor(if (synced) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK)
        refs.ivSyncIcon.imageTintList = ColorStateList.valueOf(
            if (synced) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_CYAN
        )
        refs.tvPassZoneBadge.setTextColor(
            if (s.acDualZone) ObsidianTokens.SECONDARY else ObsidianTokens.OCEAN_CYAN
        )

        styleOceanTempPresets(s.acTargetTempC, refs.driverPresets)
        styleOceanTempPresets(s.acPassengerTempC, refs.passPresets)

        styleOceanSeatRow(driverVentButtons, s.seatVentLevel, isCool = true)
        styleOceanSeatRow(driverHeatButtons, s.seatHeatLevel, isCool = false)
        refs.tvDriverSeatBadge?.let { styleOceanSeatBadge(it, s.seatVentLevel, s.seatHeatLevel) }

        styleOceanSeatRow(passVentButtons, s.seatPassVentLevel, isCool = true)
        styleOceanSeatRow(passHeatButtons, s.seatPassHeatLevel, isCool = false)
        refs.tvPassSeatBadge?.let { styleOceanSeatBadge(it, s.seatPassVentLevel, s.seatPassHeatLevel) }

        val anySeatActive = s.hasAnySeatActive()
        refs.btnSeatsAllOff.setBackgroundResource(
            if (anySeatActive) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_glass_pill
        )
        refs.btnSeatsAllOff.setTextColor(
            if (anySeatActive) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.OCEAN_MUTED
        )

        fanButtons.forEachIndexed { level, tv ->
            val active = fanLevel == level && (s.acOn || level == 0)
            if (active) {
                tv.setBackgroundResource(R.drawable.bg_ocean_btn_cyan_sm)
                tv.setTextColor(ObsidianTokens.OCEAN_DEEP)
                tv.typeface = HmiFonts.MONO_BOLD
            } else {
                tv.background = null
                tv.setTextColor(ObsidianTokens.OCEAN_MUTED)
                tv.typeface = HmiFonts.MONO_REGULAR
            }
        }

        refs.btnCycleToggle.setBackgroundResource(
            if (internal) R.drawable.bg_ocean_btn_mint else R.drawable.bg_ocean_btn_ghost_sm
        )
        refs.btnCycleToggle.setTextColor(
            if (internal) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK
        )
        refs.btnCycleToggle.typeface = HmiFonts.sans(internal)

        // Thermal semantic parity: heat & defrosters use warm amber (#FFB95F) in both themes
        styleOceanWarmToggleBtn(refs.btnDefrostFront, s.acFrontDefrost)
        styleOceanWarmToggleBtn(refs.btnDefrostRear, s.acRearDefrost)

        refs.btnAirPurifier.setBackgroundResource(
            if (s.acAirPurifier) R.drawable.bg_ocean_pill_mint else R.drawable.bg_ocean_pill_ghost
        )
        refs.btnAirPurifier.setTextColor(
            if (s.acAirPurifier) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK
        )
    }

    private fun styleObsidianTempPresets(currentTemp: Int, presets: List<Pair<Int, TextView>>) {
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
            tv.typeface = HmiFonts.SANS_BOLD
        }
    }

    private fun styleOceanTempPresets(currentTemp: Int, presets: List<Pair<Int, TextView>>) {
        presets.forEach { (temp, tv) ->
            val active = currentTemp == temp
            if (active) {
                val activeBg = if (temp == 33) R.drawable.bg_ocean_btn_amber_sm else R.drawable.bg_ocean_btn_cyan_sm
                val activeFg = if (temp == 33) ObsidianTokens.ON_SECONDARY else ObsidianTokens.OCEAN_DEEP
                tv.setBackgroundResource(activeBg)
                tv.setTextColor(activeFg)
                tv.typeface = HmiFonts.SANS_BOLD
            } else {
                tv.setBackgroundResource(R.drawable.bg_ocean_btn_ghost_sm)
                tv.setTextColor(
                    when (temp) {
                        17 -> ObsidianTokens.OCEAN_CYAN
                        33 -> ObsidianTokens.SECONDARY
                        else -> ObsidianTokens.OCEAN_INK
                    }
                )
                tv.typeface = HmiFonts.sans(temp == 17 || temp == 33)
            }
        }
    }

    private fun styleOceanWarmToggleBtn(tv: TextView, active: Boolean) {
        tv.setBackgroundResource(
            if (active) R.drawable.bg_ocean_btn_amber_sm else R.drawable.bg_ocean_btn_ghost_sm
        )
        tv.setTextColor(if (active) ObsidianTokens.ON_SECONDARY else ObsidianTokens.OCEAN_INK)
        tv.typeface = HmiFonts.sans(active)
    }

    private fun styleOceanSeatBadge(badge: TextView, ventLevel: Int, heatLevel: Int) {
        val v = ventLevel.coerceIn(0, ClimateCommand.MAX_SEAT_LEVEL)
        val h = heatLevel.coerceIn(0, ClimateCommand.MAX_SEAT_LEVEL)
        when {
            v > 0 -> {
                badge.text = "Vent. V$v"
                badge.setTextColor(ObsidianTokens.OCEAN_CYAN)
            }
            h > 0 -> {
                badge.text = "Aquec. A$h"
                badge.setTextColor(ObsidianTokens.SECONDARY)
            }
            else -> {
                badge.text = "Desligado"
                badge.setTextColor(ObsidianTokens.OCEAN_MUTED)
            }
        }
    }

    private fun styleObsidianSeatRow(buttons: List<TextView>, activeLevel: Int, isCool: Boolean) {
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

    private fun styleOceanSeatRow(buttons: List<TextView>, activeLevel: Int, isCool: Boolean) {
        val activeBg = if (isCool) R.drawable.bg_ocean_btn_cyan_sm else R.drawable.bg_ocean_btn_amber_sm
        val activeFg = if (isCool) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.ON_SECONDARY
        buttons.forEachIndexed { lvl, tv ->
            val isSelected = activeLevel.coerceIn(0, ClimateCommand.MAX_SEAT_LEVEL) == lvl
            when {
                isSelected && lvl == 0 -> {
                    tv.setBackgroundResource(R.drawable.bg_ocean_btn_ghost_sm)
                    tv.setTextColor(ObsidianTokens.OCEAN_INK)
                    tv.typeface = HmiFonts.SANS_BOLD
                }
                isSelected -> {
                    tv.setBackgroundResource(activeBg)
                    tv.setTextColor(activeFg)
                    tv.typeface = HmiFonts.SANS_BOLD
                }
                else -> {
                    tv.background = null
                    tv.setTextColor(ObsidianTokens.OCEAN_MUTED)
                    tv.typeface = HmiFonts.SANS_REGULAR
                }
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
        render(store.current)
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
        render(store.current)
        passengerTempDebounceJob?.cancel()
        passengerTempDebounceJob = scope.launch {
            delay(STEP_DEBOUNCE_MS)
            passengerTempStartedFromSync = false
            onStatusMessage(onClimateCommand(ClimateCommand.SetPassengerTemp(next)))
        }
    }

    private fun dispatch(cmd: ClimateCommand) {
        scope.launch { onStatusMessage(onClimateCommand(cmd)) }
    }

    private fun buildFanButtons(): List<TextView> {
        refs.fanButtonsRow.removeAllViews()
        val gap = HmiUiUtils.dp(context, 3)
        return (0..ClimateCommand.MAX_FAN_LEVEL).map { lvl ->
            TextView(context).apply {
                text = lvl.toString()
                gravity = Gravity.CENTER
                textSize = 13f
                typeface = if (refs.isOcean) HmiFonts.MONO_REGULAR else HmiFonts.MONO_BOLD
                fontFeatureSettings = "tnum"
                setOnClickListener {
                    fanDebounceJob?.cancel()
                    dispatch(ClimateCommand.SetFanLevel(lvl))
                }
            }.also { tv ->
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (lvl < ClimateCommand.MAX_FAN_LEVEL) marginEnd = gap
                }
                refs.fanButtonsRow.addView(tv, lp)
            }
        }
    }

    private fun buildSeatLevelButtons(
        row: LinearLayout,
        seat: SeatPosition,
        isVent: Boolean
    ): List<TextView> {
        row.removeAllViews()
        val gap = HmiUiUtils.dp(context, 3)
        val labels = if (refs.isOcean) {
            val prefix = if (isVent) "V" else "A"
            listOf("Off", "${prefix}1", "${prefix}2")
        } else {
            listOf("Off", "1", "2")
        }
        return labels.mapIndexed { lvl, label ->
            TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 12f
                typeface = if (refs.isOcean) HmiFonts.SANS_REGULAR else HmiFonts.SANS_BOLD
                fontFeatureSettings = "tnum"
                setOnClickListener {
                    val cmd = if (isVent) {
                        ClimateCommand.SetSeatVent(seat, lvl)
                    } else {
                        ClimateCommand.SetSeatHeat(seat, lvl)
                    }
                    dispatch(cmd)
                }
            }.also { tv ->
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (lvl < labels.lastIndex) marginEnd = gap
                }
                row.addView(tv, lp)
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
}

/**
 * Reusable controller bound to [DialogClimateSeatsBinding] (Obsidian Graphite template),
 * backed by [SharedClimateSeatsEngine].
 */
class ClimateAndSeatsController(
    context: Context,
    binding: DialogClimateSeatsBinding,
    scope: LifecycleCoroutineScope,
    stateStoreProvider: () -> VehicleStateStore,
    onClimateCommand: suspend (ClimateCommand) -> String,
    onHotDayStart: suspend () -> String,
    onStatusMessage: (String) -> Unit = {}
) {
    private val engine = SharedClimateSeatsEngine(
        context = context,
        refs = ClimateSeatsRefs(
            isOcean = false,
            btnAcPower = binding.btnAcPower,
            ivAcPower = binding.ivAcPower,
            tvAcPower = binding.tvAcPower,
            btnAcAuto = binding.btnAcAuto,
            ivAcAuto = binding.ivAcAuto,
            tvAcAuto = binding.tvAcAuto,
            btnAcMaxCool = binding.btnAcMaxCool,
            ivAcMaxCool = binding.ivAcMaxCool,
            tvAcMaxCool = binding.tvAcMaxCool,
            btnAcHotDay = binding.btnAcHotDay,
            btnSyncDual = binding.btnAcSyncDual,
            ivSyncIcon = binding.ivSyncIcon,
            tvSyncLabel = binding.tvSyncLabel,
            tvPassZoneBadge = binding.tvPassZoneModeBadge,
            btnDriverTempMinus = binding.btnDriverTempMinus,
            btnDriverTempPlus = binding.btnDriverTempPlus,
            tvDriverTempVal = binding.tvDriverTempVal,
            btnPassTempMinus = binding.btnPassTempMinus,
            btnPassTempPlus = binding.btnPassTempPlus,
            tvPassTempVal = binding.tvPassTempVal,
            driverPresets = listOf(
                17 to binding.btnTempPreset17,
                20 to binding.btnTempPreset20,
                22 to binding.btnTempPreset22,
                24 to binding.btnTempPreset24,
                33 to binding.btnTempPreset33
            ),
            passPresets = listOf(
                17 to binding.btnPassPreset17,
                20 to binding.btnPassPreset20,
                22 to binding.btnPassPreset22,
                24 to binding.btnPassPreset24,
                33 to binding.btnPassPreset33
            ),
            fanButtonsRow = binding.fanButtonsRow,
            tvFanLevelLabel = binding.tvFanLevelLabel,
            rowDriverVent = binding.rowDriverVent,
            rowDriverHeat = binding.rowDriverHeat,
            rowPassVent = binding.rowPassVent,
            rowPassHeat = binding.rowPassHeat,
            tvDriverSeatBadge = null,
            tvPassSeatBadge = null,
            tvDriverLiveBadge = binding.tvDriverLiveBadge,
            btnSeatsAllOff = binding.btnSeatsAllOff,
            btnCycleToggle = binding.btnCycleToggle,
            btnDefrostFront = binding.btnDefrostFront,
            btnDefrostRear = binding.btnDefrostRear,
            btnAirPurifier = binding.btnAirPurifier
        ),
        scope = scope,
        stateStoreProvider = stateStoreProvider,
        onClimateCommand = onClimateCommand,
        onHotDayStart = onHotDayStart,
        onStatusMessage = onStatusMessage
    )

    fun render(s: VehicleSnapshot) = engine.render(s)
}

/**
 * Reusable controller bound to [LayoutOceanClimateSeatsBinding] (Oceano Translúcido template),
 * backed by the exact same [SharedClimateSeatsEngine].
 */
class OceanClimateAndSeatsController(
    context: Context,
    binding: LayoutOceanClimateSeatsBinding,
    scope: LifecycleCoroutineScope,
    stateStoreProvider: () -> VehicleStateStore,
    onClimateCommand: suspend (ClimateCommand) -> String,
    onHotDayStart: suspend () -> String,
    onStatusMessage: (String) -> Unit = {}
) {
    private val engine = SharedClimateSeatsEngine(
        context = context,
        refs = ClimateSeatsRefs(
            isOcean = true,
            btnAcPower = binding.btnOcAcPower,
            ivAcPower = binding.ivOcAcPower,
            tvAcPower = binding.tvOcAcPower,
            btnAcAuto = binding.btnOcAcAuto,
            ivAcAuto = binding.ivOcAcAuto,
            tvAcAuto = binding.tvOcAcAuto,
            btnAcMaxCool = binding.btnOcAcMaxCool,
            ivAcMaxCool = binding.ivOcAcMaxCool,
            tvAcMaxCool = binding.tvOcAcMaxCool,
            btnAcHotDay = binding.btnOcAcHotDay,
            btnSyncDual = binding.btnOcSyncDual,
            ivSyncIcon = binding.ivOcSyncIcon,
            tvSyncLabel = binding.tvOcSyncLabel,
            tvPassZoneBadge = binding.tvOcPassZoneBadge,
            btnDriverTempMinus = binding.btnOcDriverTempMinus,
            btnDriverTempPlus = binding.btnOcDriverTempPlus,
            tvDriverTempVal = binding.tvOcDriverTempVal,
            btnPassTempMinus = binding.btnOcPassTempMinus,
            btnPassTempPlus = binding.btnOcPassTempPlus,
            tvPassTempVal = binding.tvOcPassTempVal,
            driverPresets = listOf(
                17 to binding.btnOcDriverPreset17,
                20 to binding.btnOcDriverPreset20,
                22 to binding.btnOcDriverPreset22,
                24 to binding.btnOcDriverPreset24,
                33 to binding.btnOcDriverPreset33
            ),
            passPresets = listOf(
                17 to binding.btnOcPassPreset17,
                20 to binding.btnOcPassPreset20,
                22 to binding.btnOcPassPreset22,
                24 to binding.btnOcPassPreset24,
                33 to binding.btnOcPassPreset33
            ),
            fanButtonsRow = binding.rowOcFanButtons,
            tvFanLevelLabel = binding.tvOcFanLevelLabel,
            rowDriverVent = binding.rowOcDriverVent,
            rowDriverHeat = binding.rowOcDriverHeat,
            rowPassVent = binding.rowOcPassVent,
            rowPassHeat = binding.rowOcPassHeat,
            tvDriverSeatBadge = binding.tvOcDriverSeatBadge,
            tvPassSeatBadge = binding.tvOcPassSeatBadge,
            tvDriverLiveBadge = binding.tvOcDriverLiveBadge,
            btnSeatsAllOff = binding.btnOcSeatsAllOff,
            btnCycleToggle = binding.btnOcCycleToggle,
            btnDefrostFront = binding.btnOcDefrostFront,
            btnDefrostRear = binding.btnOcDefrostRear,
            btnAirPurifier = binding.btnOcAirPurifier
        ),
        scope = scope,
        stateStoreProvider = stateStoreProvider,
        onClimateCommand = onClimateCommand,
        onHotDayStart = onHotDayStart,
        onStatusMessage = onStatusMessage
    )

    fun render(s: VehicleSnapshot) = engine.render(s)
}

/**
 * Standalone modal wrapper supporting both Oceano Translúcido and Obsidian Graphite templates.
 */
class ClimateAndSeatsDialog(
    private val context: Context,
    private val scope: LifecycleCoroutineScope,
    private val stateStore: VehicleStateStore,
    private val onClimateCommand: suspend (ClimateCommand) -> String,
    private val onHotDayStart: suspend () -> String,
    private val onSyncLive: suspend () -> String,
    @Suppress("unused") private val onDumpFids: () -> String
) {
    enum class Tab { AC, SEATS, ALL }

    fun show(@Suppress("UNUSED_PARAMETER") initialTab: Tab = Tab.AC, autoSyncOnOpen: Boolean = false) {
        val isOcean = AppPrefs(context).activeCockpitTheme == CockpitTheme.OCEAN_SPATIAL
        val inflater = LayoutInflater.from(context)

        val rootView: View
        val renderFn: (VehicleSnapshot) -> Unit
        if (isOcean) {
            val b = LayoutOceanClimateSeatsBinding.inflate(inflater)
            b.oceanClimateTopBar.root.visibility = View.GONE
            b.oceanClimateBottomDock.root.visibility = View.GONE
            b.oceanClimateRoot.background = ObsidianTokens.surfaceDrawable(
                fillColor = ObsidianTokens.OCEAN_MODAL_BG,
                strokeColor = ObsidianTokens.OCEAN_BORDER,
                radiusPx = HmiUiUtils.dpF(context, ObsidianTokens.RADIUS_OCEAN_CARD_DP),
                strokeWidthPx = HmiUiUtils.dp(context, 1).coerceAtLeast(1)
            )
            val ctrl = OceanClimateAndSeatsController(
                context = context,
                binding = b,
                scope = scope,
                stateStoreProvider = { stateStore },
                onClimateCommand = onClimateCommand,
                onHotDayStart = onHotDayStart
            )
            rootView = b.root
            renderFn = ctrl::render
        } else {
            val b = DialogClimateSeatsBinding.inflate(inflater)
            val ctrl = ClimateAndSeatsController(
                context = context,
                binding = b,
                scope = scope,
                stateStoreProvider = { stateStore },
                onClimateCommand = onClimateCommand,
                onHotDayStart = onHotDayStart
            )
            rootView = b.root
            renderFn = ctrl::render
        }

        val dialog = Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(rootView)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        renderFn(stateStore.current)
        val collectorJob = scope.launch {
            stateStore.state.collectLatest { snap -> renderFn(snap) }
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
