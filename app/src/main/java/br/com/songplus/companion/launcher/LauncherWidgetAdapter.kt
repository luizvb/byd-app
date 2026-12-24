package br.com.songplus.companion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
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
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SplitPreset
import br.com.songplus.companion.data.TripTotals
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.databinding.ItemLauncherWidgetBinding
import com.google.android.material.switchmaterial.SwitchMaterial
import java.util.Collections

import br.com.songplus.companion.ui.ObsidianTokens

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

    @SuppressLint("ClickableViewAccessibility")
    override fun onBindViewHolder(holder: VH, position: Int) {
        val widget = items[position]
        val b = holder.binding

        val accent = runCatching { Color.parseColor(widget.accentHex) }.getOrDefault(ObsidianTokens.PRIMARY)
        b.accentBar.backgroundTintList = ColorStateList.valueOf(accent)
        b.tvWidgetTitle.text = widget.title

        val vis = if (editMode) View.VISIBLE else View.GONE
        b.tvDragHandle.visibility = vis
        b.btnResizeWidget.visibility = vis
        b.btnRenameWidget.visibility = vis
        b.btnRemoveWidget.visibility = vis
        b.btnResizeWidget.text = if (widget.colSpan == 2) "2x" else "1x"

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
        when (widget.type) {
            WidgetType.ECONOMY_ENERGY -> bindEconomy(b.widgetBody)
            WidgetType.DRIVE_MODES -> bindDriveModes(b.widgetBody)
            WidgetType.LANE_KEEP -> bindLaneKeep(b.widgetBody)
            WidgetType.SENSORS -> bindSensors(b.widgetBody)
            WidgetType.ALERTS -> bindAlerts(b.widgetBody)
            WidgetType.QUICK_SPLIT -> bindQuickSplit(b.widgetBody)
            WidgetType.AUDIO_BASS -> bindAudioBass(b.widgetBody)
            WidgetType.CLIMATE_COMFORT -> bindClimateComfort(b.widgetBody)
            WidgetType.TELEMETRY_TRIPS -> bindTelemetryTrips(b.widgetBody)
            WidgetType.SENTRY_DASHCAM -> bindSentryDashcam(b.widgetBody)
            WidgetType.REMOTE_CONNECTED -> bindRemoteConnected(b.widgetBody)
            WidgetType.CARPLAY_PROJECTION -> bindCarPlayProjection(b.widgetBody)
            WidgetType.VOICE_MAINTENANCE -> bindVoiceMaintenance(b.widgetBody)
        }
    }

    private fun bindEconomy(container: LinearLayout) {
        val s = callbacks.getSnapshot()
        container.addView(
            infoText("EV ${s.evRangeKm} km · ${"%.1f".format(s.consumptionKwhPer100)} kWh/100km · ${s.evHevMode}", ObsidianTokens.ON_SURFACE_VARIANT)
        )
        container.addView(switchRow("Modo Eco ao ligar", prefs.ecoModeEnabled) { checked ->
            prefs.ecoModeEnabled = checked
            if (checked) prefs.driveMode = "Eco"
        })
        container.addView(switchRow("Regen Elevado", prefs.highRegenEnabled) { checked ->
            prefs.highRegenEnabled = checked
        })
        container.addView(actionButton("Aplicar Eco + Regen") {
            callbacks.onApplyAutomationNow()
        })
    }

    private fun bindDriveModes(container: LinearLayout) {
        fun brakeLabel(): String = if (prefs.brakeFeel.equals("Sport", ignoreCase = true)) "Sport" else "Normal"
        val status = infoText("Modo: ${prefs.driveMode} · Dir: ${prefs.steeringFeel} · Freio: ${brakeLabel()}", ObsidianTokens.ON_SURFACE_VARIANT)
        container.addView(status)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(4))
        }
        val modeButtons = mutableListOf<Pair<String, TextView>>()
        fun updateModeStyles(activeMode: String) {
            modeButtons.forEach { (m, btn) ->
                val active = m.equals(activeMode, ignoreCase = true)
                btn.setBackgroundResource(if (active) R.drawable.bg_btn_primary_obsidian else R.drawable.bg_btn_secondary_obsidian)
                btn.setTextColor(if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)
            }
        }
        listOf("Eco" to VehicleAction.DRIVE_MODE_ECO, "Normal" to VehicleAction.DRIVE_MODE_NORMAL, "Sport" to VehicleAction.DRIVE_MODE_SPORT).forEachIndexed { idx, (mode, action) ->
            val btn = pillButton(mode, primary = mode.equals(prefs.driveMode, ignoreCase = true)) {
                prefs.driveMode = mode
                prefs.ecoModeEnabled = (mode == "Eco")
                status.text = "Modo: $mode · Dir: ${prefs.steeringFeel} · Freio: ${brakeLabel()}"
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

        container.addView(infoText("Sistema de Freio", ObsidianTokens.ON_SURFACE_VARIANT))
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
            val btn = pillButton(feel, primary = feel.equals(brakeLabel(), ignoreCase = true)) {
                prefs.brakeFeel = feel
                status.text = "Modo: ${prefs.driveMode} · Dir: ${prefs.steeringFeel} · Freio: $feel"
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
    }

    private fun bindLaneKeep(container: LinearLayout) {
        fun modeLabel(mode: String): String = when {
            mode.equals("Avisos", true) -> "Avisos"
            mode.equals("Manutencao", true) || mode.equals("Manutenção", true) -> "Manutenção"
            else -> "Off"
        }
        val status = infoText("Faixa: ${modeLabel(prefs.laneAssistMode)} · Assist.: ${prefs.laneAssistFeel}", ObsidianTokens.ON_SURFACE_VARIANT)
        container.addView(status)

        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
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
                status.text = "Faixa: ${modeLabel(key)} · Assist.: ${prefs.laneAssistFeel}"
                callbacks.onVehicleAction(action)
            }
            modeButtons.add(key to btn)
            val lp = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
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
                status.text = "Faixa: ${modeLabel(prefs.laneAssistMode)} · Assist.: $feel"
                callbacks.onVehicleAction(action)
            }
            feelButtons.add(feel to btn)
            val lp = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                if (idx == 0) marginEnd = dp(6)
            }
            feelRow.addView(btn, lp)
        }
        container.addView(feelRow)
    }

    private fun bindSensors(container: LinearLayout) {
        val s = callbacks.getSnapshot()
        container.addView(infoText("TPMS: ${s.tpmsPsi.joinToString("/")} PSI · Ext ${s.outsideTempC}°C", ObsidianTokens.ON_SURFACE))
        container.addView(switchRow("Ponto Cego (BSD)", prefs.blindSpotEnabled) { prefs.blindSpotEnabled = it })
        container.addView(switchRow("Estacionamento", prefs.parkingSensorsEnabled) { prefs.parkingSensorsEnabled = it })
    }

    private fun bindAlerts(container: LinearLayout) {
        container.addView(switchRow("Desligar Alerta Limite Velocidade ao ligar", prefs.speedLimitAlertOff) {
            prefs.speedLimitAlertOff = it
        })
        container.addView(actionButton("Desligar Alerta Velocidade agora") {
            callbacks.onVehicleAction(VehicleAction.SPEED_LIMIT_OFF)
        })
    }

    private fun bindQuickSplit(container: LinearLayout) {
        val presets = callbacks.getSplitPresets()
        if (presets.isEmpty()) {
            container.addView(actionButton("Split ${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}") {
                callbacks.onLaunchSplitPreset(null)
            })
            return
        }
        presets.take(3).forEachIndexed { idx, preset ->
            val label = if (preset.isSingleFullscreen) preset.name else "${preset.name} (${preset.ratioPercent}%)"
            val btn = pillButton(label, primary = idx == 0) {
                callbacks.onLaunchSplitPreset(preset)
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                bottomMargin = dp(6)
            }
            container.addView(btn, lp)
        }
    }

    private fun bindAudioBass(container: LinearLayout) {
        val label = infoText("Bass Boost: ${prefs.bassBoostStrength / 10}% (${prefs.eqPreset})", ObsidianTokens.ON_SURFACE)
        container.addView(switchRow("Bass & EQ Global", prefs.eqEnabled) {
            callbacks.onEqToggleChanged(it)
        })
        container.addView(label)
        container.addView(SeekBar(context).apply {
            max = 1000
            progress = prefs.bassBoostStrength
            progressTintList = ColorStateList.valueOf(ObsidianTokens.PRIMARY)
            thumbTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    label.text = "Bass Boost: ${progress / 10}% (${prefs.eqPreset})"
                    if (fromUser) callbacks.onBassChanged(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        })
    }

    private fun bindClimateComfort(container: LinearLayout) {
        val s = callbacks.getSnapshot()
        val cycleShort = if (s.acCycleMode == br.com.songplus.companion.automation.AcCycleMode.INTERNAL) "Recirc." else "Externo"
        container.addView(
            infoText(
                "A/C: ${s.climateShortLabel()} · $cycleShort · Bancos: ${s.seatShortLabel()}",
                ObsidianTokens.ON_SURFACE
            )
        )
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
    }

    private fun bindTelemetryTrips(container: LinearLayout) {
        val s = callbacks.getSnapshot()
        val totals = callbacks.getTripTotals()
        val sohTxt = totals?.lastSohPercent?.let { "${"%.1f".format(it)}%" } ?: "N/D (rode teste ≥50%)"
        val mainLine = if (s.isCharging) {
            "⚡ Carregando +${"%.1f".format(s.chargingPowerKw)} kW · SoC ${s.socPercent}% · ETA ${s.chargeEtaMin} min"
        } else {
            "SoC ${s.socPercent}% · EV ${s.evRangeKm} km · Total ${s.totalRangeKm} km · ${"%.1f".format(s.consumptionKwhPer100)} kWh/100"
        }
        container.addView(infoText(mainLine, ObsidianTokens.ON_SURFACE))
        container.addView(
            infoText(
                "Viagens: ${totals?.tripCount ?: 0} · Economia vs gas.: R$ ${"%.2f".format(totals?.totalSavingsBrl ?: 0f)} · SOH: $sohTxt",
                ObsidianTokens.ON_SURFACE_VARIANT
            )
        )
    }

    private fun bindSentryDashcam(container: LinearLayout) {
        container.addView(switchRow("Modo Sentinela", prefs.sentryEnabled) {
            prefs.sentryEnabled = it
            callbacks.onToggleSentry(it)
        })
        container.addView(
            infoText("Corte bateria: ≤${prefs.sentryMinBatteryPercent}% · Clipes: ${callbacks.getClipsCount()}", ObsidianTokens.ON_SURFACE_VARIANT)
        )
    }

    private fun bindRemoteConnected(container: LinearLayout) {
        container.addView(switchRow("Web App :${prefs.webServerPort}", prefs.webServerEnabled) {
            prefs.webServerEnabled = it
            callbacks.onToggleWebServer(it)
        })
        val mqttTxt = if (prefs.mqttEnabled) "ON" else "OFF"
        val tgTxt = if (prefs.telegramAlertsEnabled) "ON" else "OFF"
        container.addView(infoText("MQTT/HA: $mqttTxt · Telegram: $tgTxt", ObsidianTokens.ON_SURFACE_VARIANT))
    }

    private fun bindCarPlayProjection(container: LinearLayout) {
        container.addView(infoText("Receptores CarPlay / Android Auto (DiPlay/DiAuto/CarLink)", ObsidianTokens.ON_SURFACE_VARIANT))
        container.addView(compactOutlinedButton("Detectar CarPlay / AA") {
            callbacks.onDetectCarPlay()
        })
    }

    private fun bindVoiceMaintenance(container: LinearLayout) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        row.addView(pillButton("Voz", primary = true) { callbacks.onStartVoice() }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        row.addView(pillButton("Backup", primary = false) { callbacks.onBackupNow() }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        row.addView(pillButton("OTA", primary = false) { callbacks.onCheckOta() }, LinearLayout.LayoutParams(0, dp(36), 1f))
        container.addView(row)
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    private fun infoText(text: String, color: Int): TextView = TextView(context).apply {
        this.text = text
        setTextColor(color)
        textSize = 11.5f
        setPadding(0, dp(2), 0, dp(4))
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
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundResource(if (primary) R.drawable.bg_btn_primary_obsidian else R.drawable.bg_btn_secondary_obsidian)
            setTextColor(if (primary) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)
            setPadding(dp(12), dp(8), dp(12), dp(8))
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
                topMargin = dp(4)
            }
        }
}
