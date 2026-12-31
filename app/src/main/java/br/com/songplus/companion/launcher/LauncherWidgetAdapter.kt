package br.com.songplus.companion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import br.com.songplus.companion.R
import br.com.songplus.companion.automation.AcCycleMode
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SplitPreset
import br.com.songplus.companion.data.TripTotals
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.databinding.ItemLauncherWidgetBinding
import br.com.songplus.companion.ui.HmiFonts
import br.com.songplus.companion.ui.HmiPalette
import br.com.songplus.companion.ui.HmiShellController
import br.com.songplus.companion.ui.HmiUiUtils
import br.com.songplus.companion.ui.ObsidianTokens
import br.com.songplus.companion.ui.TelemetryFreshness
import com.google.android.material.switchmaterial.SwitchMaterial
import java.util.Collections
import java.util.Locale

class LauncherWidgetAdapter(
    private val context: Context,
    val items: MutableList<WidgetInstance>,
    private val prefs: AppPrefs,
    private val callbacks: Callbacks
) : RecyclerView.Adapter<LauncherWidgetAdapter.VH>() {

    interface Callbacks {
        fun onStartDrag(holder: RecyclerView.ViewHolder)
        fun onLayoutChanged()
        fun onRenameRequested(widget: WidgetInstance, position: Int)
        fun onApplyAutomationNow()
        fun onVehicleAction(action: VehicleAction)
        fun onLaunchSplitPreset(preset: SplitPreset?)
        fun onBassChanged(strength: Int)
        fun onEqToggleChanged(enabled: Boolean)
        fun onOpenDiagnostics()
        fun onHotDayStartNow()
        fun onOpenClimatePanel()
        fun onToggleSentry(enabled: Boolean)
        fun onToggleWebServer(enabled: Boolean)
        fun onDetectCarPlay()
        fun onStartVoice()
        fun onBackupNow()
        fun onCheckOta()
        fun getSnapshot(): VehicleSnapshot
        fun getTripTotals(): TripTotals?
        fun getSplitPresets(): List<SplitPreset>
        fun getClipsCount(): Int
        fun getClipsStorageMb(): Double = 0.0
        fun onOpenClips() {}
    }

    companion object {
        const val PAYLOAD_STATE = "payload_state"
    }

    private val ptBr = Locale("pt", "BR")
    private fun palette(): HmiPalette = ObsidianTokens.palette(context)

    var editMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            notifyItemRangeChanged(0, items.size, PAYLOAD_STATE)
        }

    fun submitItems(newItems: List<WidgetInstance>) {
        val oldCopy = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldCopy.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldCopy[oldItemPosition].id == newItems[newItemPosition].id
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val o = oldCopy[oldItemPosition]
                val n = newItems[newItemPosition]
                return o.type == n.type && o.title == n.title &&
                    o.colSpan == n.colSpan && o.accentHex == n.accentHex
            }
        })
        items.clear()
        items.addAll(newItems)
        diff.dispatchUpdatesTo(this)
    }

    fun refreshDynamic() {
        if (items.isNotEmpty()) {
            notifyItemRangeChanged(0, items.size, PAYLOAD_STATE)
        }
    }

    inner class VH(val binding: ItemLauncherWidgetBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemLauncherWidgetBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    fun moveItem(fromPos: Int, toPos: Int) {
        if (fromPos in items.indices && toPos in items.indices && fromPos != toPos) {
            Collections.swap(items, fromPos, toPos)
            notifyItemMoved(fromPos, toPos)
        }
    }

    fun setCardDragging(holder: RecyclerView.ViewHolder, dragging: Boolean) {
        val vh = holder as? VH ?: return
        applyCardBorder(vh.binding.widgetCard, highlighted = dragging || editMode, dragging = dragging)
    }

    private fun applyCardBorder(card: View, highlighted: Boolean, dragging: Boolean = false) {
        val p = palette()
        if (highlighted) {
            val strokeColor = if (dragging) p.primary else ObsidianTokens.withAlpha(p.primary, 165)
            card.background = ObsidianTokens.surfaceDrawable(
                fillColor = p.surfaceCard,
                strokeColor = strokeColor,
                radiusPx = dpF(p.cardRadiusDp),
                strokeWidthPx = dpF(1.5f).toInt().coerceAtLeast(1)
            )
            card.alpha = if (dragging) 0.94f else 1f
            card.elevation = if (dragging) dpF(8f) else 0f
        } else {
            card.setBackgroundResource(p.cardDrawableRes)
            card.alpha = 1f
            card.elevation = 0f
        }
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        onBindViewHolder(holder, position)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onBindViewHolder(holder: VH, position: Int) {
        val widget = items[position]
        val b = holder.binding
        val p = palette()

        val rawAccent = runCatching { Color.parseColor(widget.accentHex) }.getOrDefault(p.primary)
        val accent = if (p.isOcean && rawAccent == ObsidianTokens.PRIMARY) p.mint else rawAccent
        b.accentBar.backgroundTintList = ColorStateList.valueOf(accent)
        b.tvDragHandle.setTextColor(p.primary)
        b.tvWidgetTitle.text = widget.title
        b.tvWidgetTitle.setTextColor(p.onSurfaceVariant)

        applyCardBorder(b.widgetCard, highlighted = editMode)

        val editVis = if (editMode) View.VISIBLE else View.GONE
        b.tvDragHandle.visibility = editVis
        b.layoutEditControls.visibility = editVis
        b.viewEditDivider.setBackgroundColor(p.outlineVariant)
        b.btnResizeWidget.text = if (widget.colSpan >= 2) "2× Colunas" else "1× Coluna"
        b.btnResizeWidget.setBackgroundResource(p.secondaryBtnDrawableRes)
        b.btnResizeWidget.setTextColor(p.onSurface)
        b.btnRenameWidget.setBackgroundResource(p.secondaryBtnDrawableRes)
        b.btnRenameWidget.setTextColor(p.onSurfaceVariant)
        b.btnRemoveWidget.setBackgroundResource(p.secondaryBtnDrawableRes)
        b.btnRemoveWidget.setTextColor(p.error)

        b.tvDragHandle.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                callbacks.onStartDrag(holder)
            }
            false
        }

        b.btnResizeWidget.setOnClickListener {
            HmiShellController.haptic(it)
            val idx = holder.adapterPosition
            if (idx != RecyclerView.NO_POSITION) {
                val w = items[idx]
                w.colSpan = if (w.colSpan == 1) 2 else 1
                notifyItemChanged(idx)
                callbacks.onLayoutChanged()
            }
        }

        b.btnRenameWidget.setOnClickListener {
            HmiShellController.haptic(it)
            val idx = holder.adapterPosition
            if (idx != RecyclerView.NO_POSITION) {
                callbacks.onRenameRequested(items[idx], idx)
            }
        }

        b.btnRemoveWidget.setOnClickListener {
            HmiShellController.haptic(it)
            val idx = holder.adapterPosition
            if (idx != RecyclerView.NO_POSITION) {
                items.removeAt(idx)
                notifyItemRemoved(idx)
                callbacks.onLayoutChanged()
            }
        }

        b.widgetBody.removeAllViews()
        val badge = when (widget.type) {
            WidgetType.ECONOMY_ENERGY -> bindEconomy(p, b.widgetBody, b.tvWidgetBadge)
            WidgetType.DRIVE_MODES -> bindDriveModes(p, b.widgetBody, b.tvWidgetBadge)
            WidgetType.LANE_KEEP -> bindLaneKeep(p, b.widgetBody, b.tvWidgetBadge)
            WidgetType.SENSORS -> bindSensors(p, b.widgetBody, b.tvWidgetBadge)
            WidgetType.ALERTS -> bindAlerts(p, b.widgetBody, b.tvWidgetBadge)
            WidgetType.QUICK_SPLIT -> bindQuickSplit(p, b.widgetBody)
            WidgetType.AUDIO_BASS -> bindAudioBass(p, b.widgetBody, b.tvWidgetBadge)
            WidgetType.CLIMATE_COMFORT -> bindClimateComfort(p, b.widgetBody)
            WidgetType.TELEMETRY_TRIPS -> bindTelemetryTrips(p, b.widgetBody)
            WidgetType.SENTRY_DASHCAM -> bindSentryDashcam(p, b.widgetBody, b.tvWidgetBadge)
            WidgetType.REMOTE_CONNECTED -> bindRemoteConnected(p, b.widgetBody, b.tvWidgetBadge)
            WidgetType.CARPLAY_PROJECTION -> bindCarPlayProjection(p, b.widgetBody)
            WidgetType.VOICE_MAINTENANCE -> bindVoiceMaintenance(p, b.widgetBody)
        }
        applyBadge(b.tvWidgetBadge, badge.first, badge.second)
    }

    private fun applyBadge(badgeView: TextView, label: String, color: Int) {
        badgeView.text = label
        badgeView.setTextColor(color)
        badgeView.typeface = HmiFonts.MONO_BOLD
        badgeView.background = ObsidianTokens.surfaceDrawable(
            fillColor = ObsidianTokens.withAlpha(color, 30),
            strokeColor = ObsidianTokens.withAlpha(color, 100),
            radiusPx = dpF(ObsidianTokens.RADIUS_FULL_DP),
            strokeWidthPx = dp(1).coerceAtLeast(1)
        )
    }

    private fun bindEconomy(p: HmiPalette, container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        val s = callbacks.getSnapshot()
        val (freshness, _) = HmiShellController.resolveTelemetryFreshness(s)
        val rangeVal = if (freshness == TelemetryFreshness.OFFLINE) "--" else "${s.evRangeKm} km"
        val unitTxt = if (freshness == TelemetryFreshness.OFFLINE) {
            "EV · aguardando leitura"
        } else {
            "EV · ${"%.1f".format(ptBr, s.consumptionKwhPer100)} kWh/100"
        }
        container.addView(kpiRow(p = p, value = rangeVal, valueColor = p.cyan, unit = unitTxt))
        container.addView(switchRow(p, "Modo Eco ao ligar (boot)", prefs.ecoModeEnabled) { checked ->
            prefs.ecoModeEnabled = checked
            val label = if (checked) "ECO BOOT" else s.evHevMode
            val color = if (checked) p.mint else p.cyan
            applyBadge(badgeView, label, color)
        })
        container.addView(switchRow(p, "Regen Elevado ao ligar (boot)", prefs.highRegenEnabled) { checked ->
            prefs.highRegenEnabled = checked
        })
        container.addView(actionButton(p, "Aplicar Eco + Regen agora") {
            callbacks.onApplyAutomationNow()
        })
        return if (prefs.ecoModeEnabled) "ECO BOOT" to p.mint else s.evHevMode to p.cyan
    }

    private fun bindDriveModes(p: HmiPalette, container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        val s = callbacks.getSnapshot()
        val liveDriveMode = s.driveMode.ifBlank { prefs.driveMode }
        val liveBrake = s.brakeFeel.ifBlank { prefs.brakeFeel }
        val liveSteer = s.steeringFeel.ifBlank { prefs.steeringFeel }
        fun brakeLabel(v: String): String = if (v.equals("Sport", ignoreCase = true)) "Sport" else "Normal"
        fun steerLabel(v: String): String = if (v.equals("Sport", ignoreCase = true)) "Sport" else "Conforto"
        val status = infoText("Dir: ${steerLabel(liveSteer)} · Freio: ${brakeLabel(liveBrake)}", p.onSurfaceVariant)
        val kpi = kpiRow(p, liveDriveMode, driveModeColor(p, liveDriveMode), "estado atual")
        container.addView(kpi)
        container.addView(status)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val modeOptions = listOf(
            "Eco" to VehicleAction.DRIVE_MODE_ECO,
            "Normal" to VehicleAction.DRIVE_MODE_NORMAL,
            "Sport" to VehicleAction.DRIVE_MODE_SPORT,
            "Neve" to VehicleAction.DRIVE_MODE_SNOW
        )
        modeOptions.forEachIndexed { idx, (mode, action) ->
            val btn = pillButton(p, mode, primary = mode.equals(liveDriveMode, ignoreCase = true)) {
                applyBadge(badgeView, "ENVIANDO", p.warning)
                callbacks.onVehicleAction(action)
            }
            val lp = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                if (idx < modeOptions.lastIndex) marginEnd = dp(5)
            }
            row.addView(btn, lp)
        }
        container.addView(row)

        val brakeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(4))
        }
        listOf("Normal" to VehicleAction.BRAKE_COMFORT, "Sport" to VehicleAction.BRAKE_SPORT).forEachIndexed { idx, (feel, action) ->
            val btn = pillButton(p, "Freio $feel", primary = feel.equals(brakeLabel(liveBrake), ignoreCase = true)) {
                applyBadge(badgeView, "ENVIANDO", p.warning)
                callbacks.onVehicleAction(action)
            }
            val lp = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                if (idx == 0) marginEnd = dp(6)
            }
            brakeRow.addView(btn, lp)
        }
        container.addView(brakeRow)
        container.addView(switchRow(p, "Somente em P (Park)", prefs.applyOnlyInPark) { prefs.applyOnlyInPark = it })
        return liveDriveMode.uppercase(ptBr) to driveModeColor(p, liveDriveMode)
    }

    private fun driveModeColor(p: HmiPalette, mode: String): Int = when {
        mode.equals("Eco", true) -> p.mint
        mode.equals("Sport", true) -> p.secondary
        else -> p.cyan
    }

    private fun bindLaneKeep(p: HmiPalette, container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        val s = callbacks.getSnapshot()
        val liveLaneMode = s.laneAssistMode.ifBlank { prefs.laneAssistMode }
        val liveLaneFeel = s.laneAssistFeel.ifBlank { prefs.laneAssistFeel }
        fun modeLabel(mode: String): String = when {
            mode.equals("Avisos", true) -> "Avisos"
            mode.equals("Manutencao", true) || mode.equals("Manutenção", true) -> "Manutenção"
            else -> "Off"
        }
        val activeColor = if (liveLaneMode.equals("Off", true)) p.onSurfaceVariant else p.mint
        val kpiView = kpiRow(p, modeLabel(liveLaneMode), activeColor, "· Assist. $liveLaneFeel")
        container.addView(kpiView)

        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(4))
        }
        listOf(
            Triple("Off", "Off", VehicleAction.LKA_OFF),
            Triple("Avisos", "Avisos", VehicleAction.LANE_ASSIST_WARNING),
            Triple("Manutencao", "Manut.", VehicleAction.LANE_ASSIST_KEEP)
        ).forEachIndexed { idx, (key, label, action) ->
            val btn = pillButton(p, label, primary = key.equals(liveLaneMode, ignoreCase = true)) {
                applyBadge(badgeView, "ENVIANDO", p.warning)
                callbacks.onVehicleAction(action)
            }
            val lp = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                if (idx < 2) marginEnd = dp(6)
            }
            modeRow.addView(btn, lp)
        }
        container.addView(modeRow)

        val feelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(2))
        }
        listOf(
            "Normal" to VehicleAction.LANE_ASSIST_NORMAL,
            "Sport" to VehicleAction.LANE_ASSIST_SPORT
        ).forEachIndexed { idx, (feel, action) ->
            val btn = pillButton(p, feel, primary = feel.equals(liveLaneFeel, ignoreCase = true)) {
                applyBadge(badgeView, "ENVIANDO", p.warning)
                callbacks.onVehicleAction(action)
            }
            val lp = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                if (idx == 0) marginEnd = dp(6)
            }
            feelRow.addView(btn, lp)
        }
        container.addView(feelRow)
        return modeLabel(liveLaneMode).uppercase(ptBr) to activeColor
    }

    private fun bindSensors(p: HmiPalette, container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        val s = callbacks.getSnapshot()
        fun refreshBadge() {
            val active = prefs.blindSpotEnabled || prefs.parkingSensorsEnabled
            applyBadge(
                badgeView,
                if (active) "ATIVO" else "STANDBY",
                if (active) p.mint else p.secondary
            )
        }
        val tpmsLine = if (prefs.showTpmsBar) {
            "TPMS: ${s.tpmsBar.joinToString(" / ") { "%.2f".format(ptBr, it) }} bar"
        } else {
            "TPMS: ${s.tpmsPsi.joinToString("/")} PSI"
        }
        container.addView(kpiRow(p, "${s.socPercent}%", p.cyan, "SoC · Ext ${s.outsideTempC}°C"))
        container.addView(infoMono(tpmsLine, p.onSurfaceVariant))
        container.addView(switchRow(p, "Ponto Cego (BSD)", prefs.blindSpotEnabled) {
            prefs.blindSpotEnabled = it
            refreshBadge()
        })
        container.addView(switchRow(p, "Estacionamento", prefs.parkingSensorsEnabled) {
            prefs.parkingSensorsEnabled = it
            refreshBadge()
        })
        val active = prefs.blindSpotEnabled || prefs.parkingSensorsEnabled
        return if (active) "ATIVO" to p.mint else "STANDBY" to p.secondary
    }

    private fun bindAlerts(p: HmiPalette, container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        container.addView(kpiRow(p, "SLW / TSR", p.onSurface, "· limite de velocidade"))
        container.addView(switchRow(p, "Desligar Alerta Limite Velocidade ao ligar", prefs.speedLimitAlertOff) {
            prefs.speedLimitAlertOff = it
            applyBadge(
                badgeView,
                if (it) "AUTO-OFF" else "ATIVO",
                if (it) p.mint else p.secondary
            )
        })
        container.addView(actionButton(p, "Desligar Alerta Velocidade agora") {
            callbacks.onVehicleAction(VehicleAction.SPEED_LIMIT_OFF)
        })
        return if (prefs.speedLimitAlertOff) "AUTO-OFF" to p.mint else "ATIVO" to p.secondary
    }

    private fun bindQuickSplit(p: HmiPalette, container: LinearLayout): Pair<String, Int> {
        val presets = callbacks.getSplitPresets()
        val ratioLabel = "${prefs.splitRatioPercent} / ${100 - prefs.splitRatioPercent}"
        val primaryName = presets.firstOrNull()?.name ?: "Waze + YouTube"
        container.addView(infoText(primaryName, p.onSurface, bold = true, sizeSp = 15f))
        if (presets.isEmpty()) {
            container.addView(actionButton(p, "Abrir Split $ratioLabel") {
                callbacks.onLaunchSplitPreset(null)
            })
            return ratioLabel to p.cyan
        }
        presets.take(3).forEachIndexed { idx, preset ->
            val label = if (preset.isSingleFullscreen) preset.name else "${preset.name} (${preset.ratioPercent}%)"
            val btn = pillButton(p, label, primary = idx == 0) {
                callbacks.onLaunchSplitPreset(preset)
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = if (idx == 0) dp(6) else dp(0)
                bottomMargin = if (idx < 2) dp(6) else dp(0)
            }
            container.addView(btn, lp)
        }
        return ratioLabel to p.cyan
    }

    private fun bindAudioBass(p: HmiPalette, container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        val kpi = kpiRow(
            p = p,
            value = "+${prefs.bassBoostStrength / 10}% Bass",
            valueColor = if (prefs.eqEnabled) p.mint else p.onSurfaceVariant,
            unit = "· ${prefs.eqPreset}"
        )
        val kpiVal = kpi.getChildAt(0) as? TextView
        container.addView(kpi)
        container.addView(switchRow(p, "Bass & EQ Global", prefs.eqEnabled) {
            callbacks.onEqToggleChanged(it)
            kpiVal?.setTextColor(if (it) p.mint else p.onSurfaceVariant)
            applyBadge(
                badgeView,
                if (it) "ATIVO" else "OFF",
                if (it) p.mint else p.onSurfaceVariant
            )
        })
        container.addView(SeekBar(context).apply {
            max = 1000
            progress = prefs.bassBoostStrength
            progressTintList = ColorStateList.valueOf(p.primary)
            thumbTintList = ColorStateList.valueOf(p.onSurface)
            setPadding(dp(8), dp(8), dp(8), dp(6))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    kpiVal?.text = "+${progress / 10}% Bass"
                    if (fromUser) callbacks.onBassChanged(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        })
        return if (prefs.eqEnabled) "ATIVO" to p.mint else "OFF" to p.onSurfaceVariant
    }

    private fun bindClimateComfort(p: HmiPalette, container: LinearLayout): Pair<String, Int> {
        val s = callbacks.getSnapshot()
        val (freshness, _) = HmiShellController.resolveTelemetryFreshness(s)
        val cycleShort = if (s.acCycleMode == AcCycleMode.INTERNAL) "Recirc." else "Externo"
        val tempTxt = if (freshness == TelemetryFreshness.OFFLINE) "--" else "${s.cabinTempC}°C"
        container.addView(
            kpiRow(
                p = p,
                value = tempTxt,
                valueColor = if (s.acOn) p.cyan else p.onSurface,
                unit = "· ${s.climateShortLabel()} · $cycleShort"
            )
        )
        container.addView(infoText("Bancos: ${if (s.hasAnySeatActive()) s.seatShortLabel() else "Desligados"}", p.onSurfaceVariant))
        container.addView(switchRow(p, "Hot Day Start (≥ ${prefs.hotDayTempThresholdC}°C: A/C Max + bancos + fresta)", prefs.hotDayStartEnabled) {
            prefs.hotDayStartEnabled = it
        })
        container.addView(switchRow(p, "Manter Wi-Fi Ligado (CarPlay/AA)", prefs.keepWifiOn) {
            prefs.keepWifiOn = it
        })
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        val btnPanel = pillButton(p, "Clima & Bancos", primary = true) { callbacks.onOpenClimatePanel() }
        val btnHot = pillButton(p, "Hot Day", primary = false) { callbacks.onHotDayStartNow() }.apply {
            contentDescription = "Hot Day Start: A/C máximo, ventilação dos bancos dianteiros e fresta nos vidros"
        }
        val btnDefrost = pillButton(p, "Desemb.", primary = false) { callbacks.onVehicleAction(VehicleAction.AC_DEFROST) }
        row.addView(btnPanel, LinearLayout.LayoutParams(0, dp(42), 1.3f).apply { marginEnd = dp(6) })
        row.addView(btnHot, LinearLayout.LayoutParams(0, dp(42), 0.9f).apply { marginEnd = dp(6) })
        row.addView(btnDefrost, LinearLayout.LayoutParams(0, dp(42), 0.9f))
        container.addView(row)
        return if (s.acOn) "A/C ON" to p.cyan else "A/C OFF" to p.onSurfaceVariant
    }

    private fun bindTelemetryTrips(p: HmiPalette, container: LinearLayout): Pair<String, Int> {
        val s = callbacks.getSnapshot()
        val (freshness, _) = HmiShellController.resolveTelemetryFreshness(s)
        val totals = callbacks.getTripTotals()
        val sohTxt = totals?.lastSohPercent?.let { "SOH ${"%.0f".format(ptBr, it)}%" } ?: "DM-i"
        val badgeColor = if (s.isCharging) p.cyan else p.mint
        if (freshness == TelemetryFreshness.OFFLINE) {
            container.addView(kpiRow(p = p, value = "--", valueColor = p.onSurfaceVariant, unit = "· aguardando leitura"))
        } else if (s.isCharging) {
            container.addView(
                kpiRow(
                    p = p,
                    value = "+${"%.1f".format(ptBr, s.chargingPowerKw)} kW",
                    valueColor = p.cyan,
                    unit = "· SoC ${s.socPercent}% · ETA ${s.chargeEtaMin} min"
                )
            )
        } else {
            container.addView(
                kpiRow(
                    p = p,
                    value = "${s.totalRangeKm} km",
                    valueColor = p.mint,
                    unit = "· EV ${s.evRangeKm} km · SoC ${s.socPercent}%"
                )
            )
        }
        val sohLabel = totals?.lastSohPercent?.let { "${"%.1f".format(ptBr, it)}%" } ?: "N/D"
        container.addView(
            infoMono(
                "Viagens: ${totals?.tripCount ?: 0} · Econ.: R$ ${"%.2f".format(ptBr, totals?.totalSavingsBrl ?: 0f)} · SOH: $sohLabel",
                p.onSurfaceVariant
            )
        )
        return (if (s.isCharging) "CARGA" else sohTxt) to badgeColor
    }

    private fun bindSentryDashcam(p: HmiPalette, container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        val clips = callbacks.getClipsCount()
        val storageMb = callbacks.getClipsStorageMb()
        val overQuota = storageMb > prefs.dashcamMaxStorageMb.toDouble()
        val storageTxt = "${"%.1f".format(ptBr, storageMb)} MB"
        container.addView(kpiRow(p, "$clips clipes", if (overQuota) p.warning else p.onSurface, "· $storageTxt"))
        container.addView(
            infoText(
                if (overQuota) "Acima da quota (${prefs.dashcamMaxStorageMb} MB) · Loop D → P"
                else "Grava automaticamente em D e encerra ao voltar para P",
                if (overQuota) p.warning else p.onSurfaceVariant
            )
        )
        container.addView(switchRow(p, "Loop ao dirigir (D → P)", prefs.dashcamEnabled) {
            prefs.dashcamEnabled = it
            applyBadge(
                badgeView,
                if (it) "ARMADA" else "OFF",
                if (it) p.mint else p.secondary
            )
            callbacks.onToggleSentry(it)
        })
        container.addView(compactOutlinedButton(p, "Abrir gravações") {
            callbacks.onOpenClips()
        })
        val snap = callbacks.getSnapshot()
        return when {
            snap.dashcamRecording -> "GRAVANDO" to p.warning
            prefs.dashcamEnabled -> "ARMADA" to p.mint
            else -> "OFF" to p.secondary
        }
    }

    private fun bindRemoteConnected(p: HmiPalette, container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        container.addView(kpiRow(p, "Web :${prefs.webServerPort}", p.onSurface, "local"))
        val mqttTxt = if (prefs.mqttEnabled) "Home Assistant ✓" else "OFF"
        val tgTxt = if (prefs.telegramAlertsEnabled) "ON" else "OFF"
        container.addView(infoMono("MQTT: $mqttTxt · TG: $tgTxt", p.onSurfaceVariant))
        container.addView(switchRow(p, "Servidor Web Local", prefs.webServerEnabled) {
            prefs.webServerEnabled = it
            applyBadge(
                badgeView,
                if (it) "ONLINE" else "OFFLINE",
                if (it) p.mint else p.onSurfaceVariant
            )
            callbacks.onToggleWebServer(it)
        })
        return if (prefs.webServerEnabled) "ONLINE" to p.mint else "OFFLINE" to p.onSurfaceVariant
    }

    private fun bindCarPlayProjection(p: HmiPalette, container: LinearLayout): Pair<String, Int> {
        container.addView(kpiRow(p, "CarPlay / AA", p.onSurface, ""))
        container.addView(infoText("DiPlay · DiAuto · CarLink", p.onSurfaceVariant))
        container.addView(compactOutlinedButton(p, "Detectar CarPlay / AA") {
            callbacks.onDetectCarPlay()
        })
        return "PROJEÇÃO" to p.cyan
    }

    private fun bindVoiceMaintenance(p: HmiPalette, container: LinearLayout): Pair<String, Int> {
        container.addView(kpiRow(p, "Voz & Sistema", p.onSurface, ""))
        container.addView(infoText("Comandos PT-BR, backup JSON e OTA", p.onSurfaceVariant))
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        row.addView(pillButton(p, "Voz", primary = true) { callbacks.onStartVoice() }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) })
        row.addView(pillButton(p, "Backup", primary = false) { callbacks.onBackupNow() }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) })
        row.addView(pillButton(p, "OTA", primary = false) { callbacks.onCheckOta() }, LinearLayout.LayoutParams(0, dp(42), 1f))
        container.addView(row)
        return "PT-BR" to p.secondary
    }

    private fun dp(value: Int): Int = HmiUiUtils.dp(context, value)
    private fun dpF(value: Float): Float = HmiUiUtils.dpF(context, value)

    private fun kpiRow(p: HmiPalette, value: String, valueColor: Int, unit: String): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, 0, 0, dp(4))
            addView(TextView(context).apply {
                text = value
                setTextColor(valueColor)
                textSize = 23f
                typeface = if (p.isOcean) HmiFonts.SANS_BOLD else HmiFonts.MONO_BOLD
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (unit.isNotBlank()) {
                addView(TextView(context).apply {
                    text = unit
                    setTextColor(p.onSurfaceVariant)
                    textSize = 12f
                    typeface = HmiFonts.SANS_REGULAR
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(6), 0, 0, dp(2))
                })
            }
        }

    private fun infoText(text: String, color: Int, bold: Boolean = false, sizeSp: Float = 12f): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(color)
            textSize = sizeSp
            typeface = HmiFonts.sans(bold)
            fontFeatureSettings = "tnum"
            setPadding(0, dp(1), 0, dp(3))
        }

    private fun infoMono(text: String, color: Int): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(color)
            textSize = 11.5f
            typeface = HmiFonts.MONO_REGULAR
            fontFeatureSettings = "tnum"
            setPadding(0, dp(1), 0, dp(4))
        }

    private fun switchRow(p: HmiPalette, label: String, checked: Boolean, onChange: (Boolean) -> Unit): SwitchMaterial =
        SwitchMaterial(context).apply {
            text = label
            isChecked = checked
            setTextColor(p.onSurface)
            typeface = HmiFonts.SANS_REGULAR
            textSize = 12.5f
            if (p.isOcean) {
                isUseMaterialThemeColors = false
                thumbDrawable = ContextCompat.getDrawable(context, R.drawable.ocean_switch_thumb)
                trackDrawable = ContextCompat.getDrawable(context, R.drawable.ocean_switch_track)
                thumbTintList = null
                trackTintList = null
                switchMinWidth = dp(48)
            } else {
                trackTintList = ContextCompat.getColorStateList(context, R.color.switch_track_obsidian)
                thumbTintList = ContextCompat.getColorStateList(context, R.color.switch_thumb_obsidian)
            }
            minHeight = dp(44)
            setPadding(0, dp(2), 0, dp(2))
            setOnCheckedChangeListener { v, isChecked ->
                HmiShellController.haptic(v)
                onChange(isChecked)
            }
        }

    private fun stylePillBtn(p: HmiPalette, tv: TextView, primary: Boolean) {
        tv.setBackgroundResource(if (primary) p.primaryBtnDrawableRes else p.secondaryBtnDrawableRes)
        tv.setTextColor(if (primary) p.onPrimary else p.onSurface)
        tv.typeface = if (primary || !p.isOcean) HmiFonts.SANS_BOLD else HmiFonts.SANS_MEDIUM
    }

    private fun pillButton(p: HmiPalette, label: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 12.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = "tnum"
            stylePillBtn(p, this, primary)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                HmiShellController.haptic(it)
                onClick()
            }
        }

    private fun actionButton(p: HmiPalette, label: String, onClick: () -> Unit): TextView =
        pillButton(p, label, primary = true, onClick = onClick).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(6)
            }
        }

    private fun compactOutlinedButton(p: HmiPalette, label: String, onClick: () -> Unit): TextView =
        pillButton(p, label, primary = false, onClick = onClick).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = dp(6)
            }
        }
}
