package br.com.songplus.companion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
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
import androidx.recyclerview.widget.RecyclerView
import br.com.songplus.companion.R
import br.com.songplus.companion.automation.AcCycleMode
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SplitPreset
import br.com.songplus.companion.data.TripTotals
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.databinding.ItemLauncherWidgetBinding
import br.com.songplus.companion.ui.ObsidianTokens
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
    }

    private val ptBr = Locale("pt", "BR")

    var editMode: Boolean = false
        @SuppressLint("NotifyDataSetChanged")
        set(value) {
            field = value
            notifyDataSetChanged()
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
        if (highlighted) {
            val strokeColor = if (dragging) {
                ObsidianTokens.PRIMARY
            } else {
                ObsidianTokens.withAlpha(ObsidianTokens.PRIMARY, 165)
            }
            card.background = ObsidianTokens.surfaceDrawable(
                fillColor = ObsidianTokens.SURFACE_CARD,
                strokeColor = strokeColor,
                radiusPx = dpF(ObsidianTokens.RADIUS_CARD_DP),
                strokeWidthPx = dpF(1.5f).toInt().coerceAtLeast(1)
            )
            card.alpha = if (dragging) 0.94f else 1f
            card.elevation = if (dragging) dpF(8f) else 0f
        } else {
            card.setBackgroundResource(R.drawable.bg_widget_card)
            card.alpha = 1f
            card.elevation = 0f
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onBindViewHolder(holder: VH, position: Int) {
        val widget = items[position]
        val b = holder.binding

        val accent = runCatching { Color.parseColor(widget.accentHex) }.getOrDefault(ObsidianTokens.PRIMARY)
        b.accentBar.backgroundTintList = ColorStateList.valueOf(accent)
        b.tvWidgetTitle.text = widget.title

        applyCardBorder(b.widgetCard, highlighted = editMode)

        val editVis = if (editMode) View.VISIBLE else View.GONE
        b.tvDragHandle.visibility = editVis
        b.layoutEditControls.visibility = editVis
        b.btnResizeWidget.text = if (widget.colSpan >= 2) "2× Colunas" else "1× Coluna"

        b.tvDragHandle.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                callbacks.onStartDrag(holder)
            }
            false
        }

        b.btnResizeWidget.setOnClickListener {
            val idx = holder.adapterPosition
            if (idx != RecyclerView.NO_POSITION) {
                val w = items[idx]
                w.colSpan = if (w.colSpan == 1) 2 else 1
                notifyItemChanged(idx)
                callbacks.onLayoutChanged()
            }
        }

        b.btnRenameWidget.setOnClickListener {
            val idx = holder.adapterPosition
            if (idx != RecyclerView.NO_POSITION) {
                callbacks.onRenameRequested(items[idx], idx)
            }
        }

        b.btnRemoveWidget.setOnClickListener {
            val idx = holder.adapterPosition
            if (idx != RecyclerView.NO_POSITION) {
                items.removeAt(idx)
                notifyItemRemoved(idx)
                callbacks.onLayoutChanged()
            }
        }

        b.widgetBody.removeAllViews()
        val badge = when (widget.type) {
            WidgetType.ECONOMY_ENERGY -> bindEconomy(b.widgetBody, b.tvWidgetBadge)
            WidgetType.DRIVE_MODES -> bindDriveModes(b.widgetBody, b.tvWidgetBadge)
            WidgetType.LANE_KEEP -> bindLaneKeep(b.widgetBody, b.tvWidgetBadge)
            WidgetType.SENSORS -> bindSensors(b.widgetBody, b.tvWidgetBadge)
            WidgetType.ALERTS -> bindAlerts(b.widgetBody, b.tvWidgetBadge)
            WidgetType.QUICK_SPLIT -> bindQuickSplit(b.widgetBody)
            WidgetType.AUDIO_BASS -> bindAudioBass(b.widgetBody, b.tvWidgetBadge)
            WidgetType.CLIMATE_COMFORT -> bindClimateComfort(b.widgetBody)
            WidgetType.TELEMETRY_TRIPS -> bindTelemetryTrips(b.widgetBody)
            WidgetType.SENTRY_DASHCAM -> bindSentryDashcam(b.widgetBody, b.tvWidgetBadge)
            WidgetType.REMOTE_CONNECTED -> bindRemoteConnected(b.widgetBody, b.tvWidgetBadge)
            WidgetType.CARPLAY_PROJECTION -> bindCarPlayProjection(b.widgetBody)
            WidgetType.VOICE_MAINTENANCE -> bindVoiceMaintenance(b.widgetBody)
        }
        applyBadge(b.tvWidgetBadge, badge.first, badge.second)
    }

    private fun applyBadge(badgeView: TextView, label: String, color: Int) {
        badgeView.text = label
        badgeView.setTextColor(color)
        badgeView.background = ObsidianTokens.surfaceDrawable(
            fillColor = ObsidianTokens.withAlpha(color, 30),
            strokeColor = ObsidianTokens.withAlpha(color, 100),
            radiusPx = dpF(ObsidianTokens.RADIUS_FULL_DP),
            strokeWidthPx = dp(1).coerceAtLeast(1)
        )
    }

    private fun bindEconomy(container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        val s = callbacks.getSnapshot()
        container.addView(
            kpiRow(
                value = "${s.evRangeKm} km",
                valueColor = ObsidianTokens.EV_CYAN,
                unit = "EV · ${"%.1f".format(ptBr, s.consumptionKwhPer100)} kWh/100"
            )
        )
        container.addView(switchRow("Modo Eco ao ligar", prefs.ecoModeEnabled) { checked ->
            prefs.ecoModeEnabled = checked
            if (checked) prefs.driveMode = "Eco"
            val label = if (checked) "ECO ATIVO" else s.evHevMode
            val color = if (checked) ObsidianTokens.PRIMARY else ObsidianTokens.EV_CYAN
            applyBadge(badgeView, label, color)
        })
        container.addView(switchRow("Regen Elevado", prefs.highRegenEnabled) { checked ->
            prefs.highRegenEnabled = checked
        })
        container.addView(actionButton("Aplicar Eco + Regen") {
            callbacks.onApplyAutomationNow()
        })
        return if (prefs.ecoModeEnabled) "ECO ATIVO" to ObsidianTokens.PRIMARY else s.evHevMode to ObsidianTokens.EV_CYAN
    }

    private fun bindDriveModes(container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        fun brakeLabel(): String = if (prefs.brakeFeel.equals("Sport", ignoreCase = true)) "Sport" else "Normal"
        val status = infoText("Dir: ${prefs.steeringFeel} · Freio: ${brakeLabel()}", ObsidianTokens.ON_SURFACE_VARIANT)
        val kpi = kpiRow(prefs.driveMode, driveModeColor(prefs.driveMode), "modo ativo")
        val kpiVal = kpi.getChildAt(0) as? TextView
        container.addView(kpi)
        container.addView(status)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val modeButtons = mutableListOf<Pair<String, TextView>>()
        fun updateModeStyles(activeMode: String) {
            modeButtons.forEach { (m, btn) ->
                val active = m.equals(activeMode, ignoreCase = true)
                btn.setBackgroundResource(if (active) R.drawable.bg_btn_primary_obsidian else R.drawable.bg_btn_secondary_obsidian)
                btn.setTextColor(if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)
            }
        }
        listOf(
            "Eco" to VehicleAction.DRIVE_MODE_ECO,
            "Normal" to VehicleAction.DRIVE_MODE_NORMAL,
            "Sport" to VehicleAction.DRIVE_MODE_SPORT
        ).forEachIndexed { idx, (mode, action) ->
            val btn = pillButton(mode, primary = mode.equals(prefs.driveMode, ignoreCase = true)) {
                prefs.driveMode = mode
                prefs.ecoModeEnabled = (mode == "Eco")
                val c = driveModeColor(mode)
                kpiVal?.text = mode
                kpiVal?.setTextColor(c)
                applyBadge(badgeView, mode.uppercase(ptBr), c)
                status.text = "Dir: ${prefs.steeringFeel} · Freio: ${brakeLabel()}"
                updateModeStyles(mode)
                callbacks.onVehicleAction(action)
            }
            modeButtons.add(mode to btn)
            val lp = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                if (idx < 2) marginEnd = dp(6)
            }
            row.addView(btn, lp)
        }
        container.addView(row)

        val brakeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(4))
        }
        val brakeButtons = mutableListOf<Pair<String, TextView>>()
        fun updateBrakeStyles(activeBrake: String) {
            brakeButtons.forEach { (b, btn) ->
                val active = b.equals(activeBrake, ignoreCase = true)
                btn.setBackgroundResource(if (active) R.drawable.bg_btn_primary_obsidian else R.drawable.bg_btn_secondary_obsidian)
                btn.setTextColor(if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)
            }
        }
        listOf("Normal" to VehicleAction.BRAKE_COMFORT, "Sport" to VehicleAction.BRAKE_SPORT).forEachIndexed { idx, (feel, action) ->
            val btn = pillButton("Freio $feel", primary = feel.equals(brakeLabel(), ignoreCase = true)) {
                prefs.brakeFeel = feel
                status.text = "Dir: ${prefs.steeringFeel} · Freio: $feel"
                updateBrakeStyles(feel)
                callbacks.onVehicleAction(action)
            }
            brakeButtons.add(feel to btn)
            val lp = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                if (idx == 0) marginEnd = dp(6)
            }
            brakeRow.addView(btn, lp)
        }
        container.addView(brakeRow)
        container.addView(switchRow("Somente em P (Park)", prefs.applyOnlyInPark) { prefs.applyOnlyInPark = it })
        return prefs.driveMode.uppercase(ptBr) to driveModeColor(prefs.driveMode)
    }

    private fun driveModeColor(mode: String): Int = when {
        mode.equals("Eco", true) -> ObsidianTokens.PRIMARY
        mode.equals("Sport", true) -> ObsidianTokens.SECONDARY
        else -> ObsidianTokens.EV_CYAN
    }

    private fun bindLaneKeep(container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        fun modeLabel(mode: String): String = when {
            mode.equals("Avisos", true) -> "Avisos"
            mode.equals("Manutencao", true) || mode.equals("Manutenção", true) -> "Manutenção"
            else -> "Off"
        }
        val activeColor = if (prefs.laneAssistMode.equals("Off", true)) ObsidianTokens.ON_SURFACE_VARIANT else ObsidianTokens.PRIMARY
        val kpiView = kpiRow(modeLabel(prefs.laneAssistMode), activeColor, "· Assist. ${prefs.laneAssistFeel}")
        val kpiVal = kpiView.getChildAt(0) as? TextView
        val kpiUnit = kpiView.getChildAt(1) as? TextView
        container.addView(kpiView)

        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(4))
        }
        val modeButtons = mutableListOf<Pair<String, TextView>>()
        fun updateModeStyles(active: String) {
            modeButtons.forEach { (key, btn) ->
                val isActive = key.equals(active, ignoreCase = true)
                btn.setBackgroundResource(if (isActive) R.drawable.bg_btn_primary_obsidian else R.drawable.bg_btn_secondary_obsidian)
                btn.setTextColor(if (isActive) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)
            }
        }
        listOf(
            Triple("Off", "Off", VehicleAction.LKA_OFF),
            Triple("Avisos", "Avisos", VehicleAction.LANE_ASSIST_WARNING),
            Triple("Manutencao", "Manut.", VehicleAction.LANE_ASSIST_KEEP)
        ).forEachIndexed { idx, (key, label, action) ->
            val btn = pillButton(label, primary = key.equals(prefs.laneAssistMode, ignoreCase = true)) {
                prefs.laneAssistMode = key
                updateModeStyles(key)
                val c = if (key.equals("Off", true)) ObsidianTokens.ON_SURFACE_VARIANT else ObsidianTokens.PRIMARY
                val modeText = modeLabel(key)
                kpiVal?.text = modeText
                kpiVal?.setTextColor(c)
                applyBadge(badgeView, modeText.uppercase(ptBr), c)
                callbacks.onVehicleAction(action)
            }
            modeButtons.add(key to btn)
            val lp = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                if (idx < 2) marginEnd = dp(6)
            }
            modeRow.addView(btn, lp)
        }
        container.addView(modeRow)

        val feelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(2))
        }
        val feelButtons = mutableListOf<Pair<String, TextView>>()
        fun updateFeelStyles(active: String) {
            feelButtons.forEach { (key, btn) ->
                val isActive = key.equals(active, ignoreCase = true)
                btn.setBackgroundResource(if (isActive) R.drawable.bg_btn_primary_obsidian else R.drawable.bg_btn_secondary_obsidian)
                btn.setTextColor(if (isActive) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)
            }
        }
        listOf(
            "Normal" to VehicleAction.LANE_ASSIST_NORMAL,
            "Sport" to VehicleAction.LANE_ASSIST_SPORT
        ).forEachIndexed { idx, (feel, action) ->
            val btn = pillButton(feel, primary = feel.equals(prefs.laneAssistFeel, ignoreCase = true)) {
                prefs.laneAssistFeel = feel
                updateFeelStyles(feel)
                kpiUnit?.text = "· Assist. $feel"
                callbacks.onVehicleAction(action)
            }
            feelButtons.add(feel to btn)
            val lp = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                if (idx == 0) marginEnd = dp(6)
            }
            feelRow.addView(btn, lp)
        }
        container.addView(feelRow)
        return modeLabel(prefs.laneAssistMode).uppercase(ptBr) to activeColor
    }

    private fun bindSensors(container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        val s = callbacks.getSnapshot()
        fun refreshBadge() {
            val active = prefs.blindSpotEnabled || prefs.parkingSensorsEnabled
            applyBadge(
                badgeView,
                if (active) "ATIVO" else "STANDBY",
                if (active) ObsidianTokens.PRIMARY else ObsidianTokens.SECONDARY
            )
        }
        container.addView(kpiRow("${s.socPercent}%", ObsidianTokens.EV_CYAN, "SoC · Ext ${s.outsideTempC}°C"))
        container.addView(infoMono("TPMS: ${s.tpmsPsi.joinToString("/")} PSI", ObsidianTokens.ON_SURFACE_VARIANT))
        container.addView(switchRow("Ponto Cego (BSD)", prefs.blindSpotEnabled) {
            prefs.blindSpotEnabled = it
            refreshBadge()
        })
        container.addView(switchRow("Estacionamento", prefs.parkingSensorsEnabled) {
            prefs.parkingSensorsEnabled = it
            refreshBadge()
        })
        val active = prefs.blindSpotEnabled || prefs.parkingSensorsEnabled
        return if (active) "ATIVO" to ObsidianTokens.PRIMARY else "STANDBY" to ObsidianTokens.SECONDARY
    }

    private fun bindAlerts(container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        container.addView(kpiRow("SLW / TSR", ObsidianTokens.ON_SURFACE, "· limite de velocidade"))
        container.addView(switchRow("Desligar Alerta Limite Velocidade ao ligar", prefs.speedLimitAlertOff) {
            prefs.speedLimitAlertOff = it
            applyBadge(
                badgeView,
                if (it) "AUTO-OFF" else "ATIVO",
                if (it) ObsidianTokens.PRIMARY else ObsidianTokens.SECONDARY
            )
        })
        container.addView(actionButton("Desligar Alerta Velocidade agora") {
            callbacks.onVehicleAction(VehicleAction.SPEED_LIMIT_OFF)
        })
        return if (prefs.speedLimitAlertOff) "AUTO-OFF" to ObsidianTokens.PRIMARY else "ATIVO" to ObsidianTokens.SECONDARY
    }

    private fun bindQuickSplit(container: LinearLayout): Pair<String, Int> {
        val presets = callbacks.getSplitPresets()
        val ratioLabel = "${prefs.splitRatioPercent} / ${100 - prefs.splitRatioPercent}"
        val primaryName = presets.firstOrNull()?.name ?: "Waze + YouTube"
        container.addView(infoText(primaryName, ObsidianTokens.ON_SURFACE, bold = true, sizeSp = 15f))
        if (presets.isEmpty()) {
            container.addView(actionButton("Abrir Split $ratioLabel") {
                callbacks.onLaunchSplitPreset(null)
            })
            return ratioLabel to ObsidianTokens.EV_CYAN
        }
        presets.take(3).forEachIndexed { idx, preset ->
            val label = if (preset.isSingleFullscreen) preset.name else "${preset.name} (${preset.ratioPercent}%)"
            val btn = pillButton(label, primary = idx == 0) {
                callbacks.onLaunchSplitPreset(preset)
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                topMargin = if (idx == 0) dp(6) else dp(0)
                bottomMargin = if (idx < 2) dp(6) else dp(0)
            }
            container.addView(btn, lp)
        }
        return ratioLabel to ObsidianTokens.EV_CYAN
    }

    private fun bindAudioBass(container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        val kpi = kpiRow(
            value = "+${prefs.bassBoostStrength / 10}% Bass",
            valueColor = if (prefs.eqEnabled) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT,
            unit = "· ${prefs.eqPreset}"
        )
        val kpiVal = kpi.getChildAt(0) as? TextView
        container.addView(kpi)
        container.addView(switchRow("Bass & EQ Global", prefs.eqEnabled) {
            callbacks.onEqToggleChanged(it)
            kpiVal?.setTextColor(if (it) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
            applyBadge(
                badgeView,
                if (it) "ATIVO" else "OFF",
                if (it) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT
            )
        })
        container.addView(SeekBar(context).apply {
            max = 1000
            progress = prefs.bassBoostStrength
            progressTintList = ColorStateList.valueOf(ObsidianTokens.PRIMARY)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(8), dp(6), dp(8), dp(4))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    kpiVal?.text = "+${progress / 10}% Bass"
                    if (fromUser) callbacks.onBassChanged(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        })
        return if (prefs.eqEnabled) "ATIVO" to ObsidianTokens.PRIMARY else "OFF" to ObsidianTokens.ON_SURFACE_VARIANT
    }

    private fun bindClimateComfort(container: LinearLayout): Pair<String, Int> {
        val s = callbacks.getSnapshot()
        val cycleShort = if (s.acCycleMode == AcCycleMode.INTERNAL) "Recirc." else "Externo"
        container.addView(
            kpiRow(
                value = "${s.cabinTempC}°C",
                valueColor = if (s.acOn) ObsidianTokens.EV_CYAN else ObsidianTokens.ON_SURFACE,
                unit = "· ${s.climateShortLabel()} · $cycleShort"
            )
        )
        container.addView(infoText("Bancos: ${s.seatShortLabel()}", ObsidianTokens.ON_SURFACE_VARIANT))
        container.addView(switchRow("Hot Day Start (≥ ${prefs.hotDayTempThresholdC}°C: A/C Max + fresta)", prefs.hotDayStartEnabled) {
            prefs.hotDayStartEnabled = it
        })
        container.addView(switchRow("Manter Wi-Fi Ligado (CarPlay/AA)", prefs.keepWifiOn) {
            prefs.keepWifiOn = it
        })
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        val btnPanel = pillButton("Clima & Bancos", primary = true) { callbacks.onOpenClimatePanel() }
        val btnHot = pillButton("Hot Day", primary = false) { callbacks.onHotDayStartNow() }
        val btnDefrost = pillButton("Desemb.", primary = false) { callbacks.onVehicleAction(VehicleAction.AC_DEFROST) }
        row.addView(btnPanel, LinearLayout.LayoutParams(0, dp(36), 1.3f).apply { marginEnd = dp(6) })
        row.addView(btnHot, LinearLayout.LayoutParams(0, dp(36), 0.9f).apply { marginEnd = dp(6) })
        row.addView(btnDefrost, LinearLayout.LayoutParams(0, dp(36), 0.9f))
        container.addView(row)
        return if (s.acOn) "A/C ON" to ObsidianTokens.EV_CYAN else "A/C OFF" to ObsidianTokens.ON_SURFACE_VARIANT
    }

    private fun bindTelemetryTrips(container: LinearLayout): Pair<String, Int> {
        val s = callbacks.getSnapshot()
        val totals = callbacks.getTripTotals()
        val sohTxt = totals?.lastSohPercent?.let { "SOH ${"%.0f".format(ptBr, it)}%" } ?: "DM-i"
        val badgeColor = if (s.isCharging) ObsidianTokens.EV_CYAN else ObsidianTokens.PRIMARY
        if (s.isCharging) {
            container.addView(
                kpiRow(
                    value = "+${"%.1f".format(ptBr, s.chargingPowerKw)} kW",
                    valueColor = ObsidianTokens.EV_CYAN,
                    unit = "· SoC ${s.socPercent}% · ETA ${s.chargeEtaMin} min"
                )
            )
        } else {
            container.addView(
                kpiRow(
                    value = "${s.totalRangeKm} km",
                    valueColor = ObsidianTokens.PRIMARY,
                    unit = "· EV ${s.evRangeKm} km · SoC ${s.socPercent}%"
                )
            )
        }
        val sohLabel = totals?.lastSohPercent?.let { "${"%.1f".format(ptBr, it)}%" } ?: "N/D"
        container.addView(
            infoMono(
                "Viagens: ${totals?.tripCount ?: 0} · Econ.: R$ ${"%.2f".format(ptBr, totals?.totalSavingsBrl ?: 0f)} · SOH: $sohLabel",
                ObsidianTokens.ON_SURFACE_VARIANT
            )
        )
        return (if (s.isCharging) "CARGA" else sohTxt) to badgeColor
    }

    private fun bindSentryDashcam(container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        val clips = callbacks.getClipsCount()
        container.addView(kpiRow("$clips clipes", ObsidianTokens.ON_SURFACE, "gravados localmente"))
        container.addView(
            infoText("Corte automático de segurança em SoC ≤ ${prefs.sentryMinBatteryPercent}%", ObsidianTokens.ON_SURFACE_VARIANT)
        )
        container.addView(switchRow("Modo Sentinela", prefs.sentryEnabled) {
            prefs.sentryEnabled = it
            applyBadge(
                badgeView,
                if (it) "ATIVO" else "STANDBY",
                if (it) ObsidianTokens.PRIMARY else ObsidianTokens.SECONDARY
            )
            callbacks.onToggleSentry(it)
        })
        return if (prefs.sentryEnabled) "ATIVO" to ObsidianTokens.PRIMARY else "STANDBY" to ObsidianTokens.SECONDARY
    }

    private fun bindRemoteConnected(container: LinearLayout, badgeView: TextView): Pair<String, Int> {
        container.addView(kpiRow("Web :${prefs.webServerPort}", ObsidianTokens.ON_SURFACE, "local"))
        val mqttTxt = if (prefs.mqttEnabled) "Home Assistant ✓" else "OFF"
        val tgTxt = if (prefs.telegramAlertsEnabled) "ON" else "OFF"
        container.addView(infoMono("MQTT: $mqttTxt · TG: $tgTxt", ObsidianTokens.ON_SURFACE_VARIANT))
        container.addView(switchRow("Servidor Web Local", prefs.webServerEnabled) {
            prefs.webServerEnabled = it
            applyBadge(
                badgeView,
                if (it) "ONLINE" else "OFFLINE",
                if (it) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT
            )
            callbacks.onToggleWebServer(it)
        })
        return if (prefs.webServerEnabled) "ONLINE" to ObsidianTokens.PRIMARY else "OFFLINE" to ObsidianTokens.ON_SURFACE_VARIANT
    }

    private fun bindCarPlayProjection(container: LinearLayout): Pair<String, Int> {
        container.addView(kpiRow("CarPlay / AA", ObsidianTokens.ON_SURFACE, ""))
        container.addView(infoText("DiPlay · DiAuto · CarLink", ObsidianTokens.ON_SURFACE_VARIANT))
        container.addView(compactOutlinedButton("Detectar CarPlay / AA") {
            callbacks.onDetectCarPlay()
        })
        return "PROJEÇÃO" to ObsidianTokens.EV_CYAN
    }

    private fun bindVoiceMaintenance(container: LinearLayout): Pair<String, Int> {
        container.addView(kpiRow("Voz & Sistema", ObsidianTokens.ON_SURFACE, ""))
        container.addView(infoText("Comandos PT-BR, backup JSON e OTA", ObsidianTokens.ON_SURFACE_VARIANT))
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        row.addView(pillButton("Voz", primary = true) { callbacks.onStartVoice() }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        row.addView(pillButton("Backup", primary = false) { callbacks.onBackupNow() }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        row.addView(pillButton("OTA", primary = false) { callbacks.onCheckOta() }, LinearLayout.LayoutParams(0, dp(36), 1f))
        container.addView(row)
        return "PT-BR" to ObsidianTokens.SECONDARY
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
    private fun dpF(value: Float): Float = value * context.resources.displayMetrics.density

    private fun kpiRow(value: String, valueColor: Int, unit: String): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, 0, 0, dp(4))
            addView(TextView(context).apply {
                text = value
                setTextColor(valueColor)
                textSize = 23f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (unit.isNotBlank()) {
                addView(TextView(context).apply {
                    text = unit
                    setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
                    textSize = 11.5f
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(6), 0, 0, dp(2))
                })
            }
        }

    private fun infoText(text: String, color: Int, bold: Boolean = false, sizeSp: Float = 11.5f): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(color)
            textSize = sizeSp
            if (bold) typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, dp(1), 0, dp(3))
        }

    private fun infoMono(text: String, color: Int): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(color)
            textSize = 11.5f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            setPadding(0, dp(1), 0, dp(4))
        }

    private fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit): SwitchMaterial =
        SwitchMaterial(context).apply {
            text = label
            isChecked = checked
            setTextColor(ObsidianTokens.ON_SURFACE)
            textSize = 12f
            trackTintList = ContextCompat.getColorStateList(context, R.color.switch_track_obsidian)
            thumbTintList = ContextCompat.getColorStateList(context, R.color.switch_thumb_obsidian)
            minHeight = dp(38)
            setPadding(0, dp(2), 0, dp(2))
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }

    private fun pillButton(label: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundResource(if (primary) R.drawable.bg_btn_primary_obsidian else R.drawable.bg_btn_secondary_obsidian)
            setTextColor(if (primary) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun actionButton(label: String, onClick: () -> Unit): TextView =
        pillButton(label, primary = true, onClick = onClick).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)).apply {
                topMargin = dp(6)
            }
        }

    private fun compactOutlinedButton(label: String, onClick: () -> Unit): TextView =
        pillButton(label, primary = false, onClick = onClick).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                topMargin = dp(6)
            }
        }
}
