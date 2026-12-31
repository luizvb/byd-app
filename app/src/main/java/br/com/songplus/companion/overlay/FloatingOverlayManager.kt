package br.com.songplus.companion.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.TripRecord
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.ui.HmiFonts
import br.com.songplus.companion.ui.HmiUiUtils
import br.com.songplus.companion.ui.ObsidianTokens
import java.util.Locale

/**
 * Manages optional draggable floating overlays over Waze / YouTube / CarPlay,
 * automatically harmonized with active Oceano Translúcido or Obsidian Graphite tokens.
 */
class FloatingOverlayManager(private val context: Context) {

    private val windowManager: WindowManager? =
        runCatching { context.getSystemService(Context.WINDOW_SERVICE) as WindowManager }.getOrNull()

    private var quickButtonView: View? = null
    private var telemetryView: View? = null
    private var tripSummaryOverlayView: View? = null
    private var telemetryPrimaryText: TextView? = null
    private var telemetrySecondaryText: TextView? = null
    private val splitResizeOverlay = SplitResizeOverlay(context)
    private val splitAppOverlay = SplitAppOverlay(context)

    fun canDrawOverlays(): Boolean = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    private fun overlayLayoutParams(x: Int, y: Int): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showQuickButton(onAction: () -> Unit): Boolean {
        if (!canDrawOverlays() || windowManager == null) return false
        if (quickButtonView != null) return true

        val p = ObsidianTokens.palette(context)
        val prefs = AppPrefs(context)
        val dm = context.resources.displayMetrics
        fun dp(v: Int): Int = HmiUiUtils.dp(context, v)
        val defaultX = (dm.widthPixels - dp(180)).coerceAtLeast(dp(16))
        val startX = if (prefs.overlayQuickX != Int.MIN_VALUE) {
            prefs.overlayQuickX.coerceIn(0, (dm.widthPixels - dp(80)).coerceAtLeast(0))
        } else {
            defaultX
        }
        val startY = if (prefs.overlayQuickY != Int.MIN_VALUE) {
            prefs.overlayQuickY.coerceIn(0, (dm.heightPixels - dp(60)).coerceAtLeast(0))
        } else {
            dp(210)
        }
        val params = overlayLayoutParams(x = startX, y = startY)
        val pill = TextView(context).apply {
            text = "⚡ BYD Quick"
            setTextColor(p.onCyan)
            textSize = 13f
            typeface = HmiFonts.SANS_BOLD
            minimumHeight = dp(44)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                setColor(p.cyan)
                cornerRadius = HmiUiUtils.dpF(context, ObsidianTokens.RADIUS_FULL_DP)
                setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(p.onSurface, 128))
            }
            var initX = 0
            var initY = 0
            var touchX = 0f
            var touchY = 0f
            var moved = false
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = params.x
                        initY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (kotlin.math.abs(dx) > dp(4) || kotlin.math.abs(dy) > dp(4)) moved = true
                        params.x = (initX + dx).coerceIn(0, (dm.widthPixels - v.width.coerceAtLeast(dp(80))).coerceAtLeast(0))
                        params.y = (initY + dy).coerceAtLeast(0).coerceAtMost((dm.heightPixels - v.height.coerceAtLeast(dp(44))).coerceAtLeast(0))
                        runCatching { windowManager.updateViewLayout(v, params) }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                            onAction()
                        } else {
                            prefs.overlayQuickX = params.x
                            prefs.overlayQuickY = params.y
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        return runCatching {
            val wm = windowManager ?: return@runCatching false
            wm.addView(pill, params)
            quickButtonView = pill
            true
        }.getOrDefault(false)
    }

    fun hideQuickButton() {
        quickButtonView?.let { v ->
            runCatching { windowManager?.removeView(v) }
            quickButtonView = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showTelemetryMini(snapshot: VehicleSnapshot): Boolean {
        if (!canDrawOverlays() || windowManager == null) return false
        if (telemetryView != null) {
            updateTelemetry(snapshot)
            return true
        }

        val p = ObsidianTokens.palette(context)
        val prefs = AppPrefs(context)
        val dm = context.resources.displayMetrics
        fun dp(v: Int): Int = HmiUiUtils.dp(context, v)
        val defaultX = (dm.widthPixels - dp(230)).coerceAtLeast(dp(16))
        val startX = if (prefs.overlayTelemetryX != Int.MIN_VALUE) {
            prefs.overlayTelemetryX.coerceIn(0, (dm.widthPixels - dp(120)).coerceAtLeast(0))
        } else {
            defaultX
        }
        val startY = if (prefs.overlayTelemetryY != Int.MIN_VALUE) {
            prefs.overlayTelemetryY.coerceIn(0, (dm.heightPixels - dp(70)).coerceAtLeast(0))
        } else {
            dp(265)
        }
        val params = overlayLayoutParams(x = startX, y = startY)
        val primary = TextView(context).apply {
            setTextColor(p.onSurface)
            textSize = 13f
            typeface = HmiFonts.MONO_BOLD
            fontFeatureSettings = "tnum"
        }
        val secondary = TextView(context).apply {
            setTextColor(p.onSurfaceVariant)
            textSize = 11.5f
            typeface = HmiFonts.MONO_REGULAR
            fontFeatureSettings = "tnum"
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(p.modalBg)
                cornerRadius = HmiUiUtils.dpF(context, if (p.isOcean) 20f else 12f)
                setStroke(dp(1).coerceAtLeast(1), p.outlineVariant)
            }
            addView(primary)
            addView(secondary)

            var initX = 0
            var initY = 0
            var touchX = 0f
            var touchY = 0f
            var moved = false
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = params.x
                        initY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (kotlin.math.abs(dx) > dp(4) || kotlin.math.abs(dy) > dp(4)) moved = true
                        params.x = (initX + dx).coerceIn(0, (dm.widthPixels - v.width.coerceAtLeast(dp(100))).coerceAtLeast(0))
                        params.y = (initY + dy).coerceIn(0, (dm.heightPixels - v.height.coerceAtLeast(dp(56))).coerceAtLeast(0))
                        runCatching { windowManager.updateViewLayout(v, params) }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (moved) {
                            prefs.overlayTelemetryX = params.x
                            prefs.overlayTelemetryY = params.y
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        telemetryPrimaryText = primary
        telemetrySecondaryText = secondary
        telemetryView = box
        updateTelemetry(snapshot)

        return runCatching {
            val wm = windowManager ?: return@runCatching false
            wm.addView(box, params)
            true
        }.getOrDefault(false)
    }

    fun updateTelemetry(snapshot: VehicleSnapshot) {
        val primary = telemetryPrimaryText ?: return
        val secondary = telemetrySecondaryText ?: return
        val ptBr = Locale("pt", "BR")
        val pText: String
        val sText: String
        val (freshness, ageMs) = br.com.songplus.companion.ui.HmiShellController.resolveTelemetryFreshness(snapshot)
        if (freshness == br.com.songplus.companion.ui.TelemetryFreshness.OFFLINE) {
            pText = "Telemetria offline"
            sText = "Aguardando conexão CANFD/ADB"
        } else if (snapshot.isCharging) {
            pText = "⚡ ${snapshot.socPercent}% · +${"%.1f".format(ptBr, snapshot.chargingPowerKw)} kW"
            sText = "ETA ${snapshot.chargeEtaMin} min · ${snapshot.evRangeKm} km EV"
        } else {
            val staleSuffix = if (freshness == br.com.songplus.companion.ui.TelemetryFreshness.STALE) {
                " · ${br.com.songplus.companion.ui.HmiShellController.formatAgeLabel(ageMs)}"
            } else ""
            pText = "${snapshot.socPercent}% · ${"%.1f".format(ptBr, snapshot.powerKw)} kW · ${snapshot.evRangeKm} km"
            sText = "${"%.1f".format(ptBr, snapshot.consumptionKwhPer100)} kWh/100 · ${snapshot.driveMode} · ${snapshot.evHevMode}$staleSuffix"
        }
        if (primary.text.toString() != pText) primary.text = pText
        if (secondary.text.toString() != sText) secondary.text = sText
    }

    fun hideTelemetryMini() {
        telemetryView?.let { v ->
            runCatching { windowManager?.removeView(v) }
            telemetryView = null
            telemetryPrimaryText = null
            telemetrySecondaryText = null
        }
    }

    fun isQuickButtonVisible(): Boolean = quickButtonView != null
    fun isTelemetryVisible(): Boolean = telemetryView != null
    fun isTripSummaryVisible(): Boolean = tripSummaryOverlayView != null

    fun showTripSummaryOverlay(
        record: TripRecord,
        prefs: AppPrefs,
        onOpenApp: () -> Unit,
        onDismiss: () -> Unit
    ): Boolean {
        if (!canDrawOverlays() || windowManager == null) return false
        hideTripSummaryOverlay()

        val p = ObsidianTokens.palette(prefs.activeCockpitTheme, ObsidianTokens.isHighContrastDay(context))
        val ptBr = Locale("pt", "BR")
        fun dp(v: Int): Int = HmiUiUtils.dp(context, v)
        val kmL = record.effectiveAvgKmPerL
        val consumptionTxt = when {
            kmL != null && prefs.showKmPerLiter -> "${"%.1f".format(ptBr, kmL)} km/L"
            kmL != null && !prefs.showKmPerLiter -> "${"%.1f".format(ptBr, 100f / kmL)} L/100"
            record.electricKwh >= 0.05f -> "100% EV (${"%.1f".format(ptBr, record.electricKwh)} kWh)"
            else -> "--"
        }
        val rangeTxt = record.endTotalRangeKm?.let { end ->
            val delta = record.totalRangeDeltaKm?.let { d -> " (${if (d > 0) "+$d" else "$d"} km)" }.orEmpty()
            "$end km$delta"
        } ?: "--"
        val savingsSign = if (record.savingsVsGasBrl >= 0f) "+" else ""

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        val btnRadius = HmiUiUtils.dpF(context, if (p.isOcean) 999f else 8f)
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = dp(320)
            setPadding(dp(24), dp(20), dp(24), dp(18))
            background = GradientDrawable().apply {
                setColor(p.modalBg)
                cornerRadius = HmiUiUtils.dpF(context, p.cardRadiusDp)
                setStroke(dp(1).coerceAtLeast(1), p.cyan)
            }

            addView(TextView(context).apply {
                text = "Viagem encerrada · Modo P"
                setTextColor(p.onSurface)
                textSize = 16f
                typeface = HmiFonts.SANS_BOLD
            })
            addView(TextView(context).apply {
                text = "${"%.1f".format(ptBr, record.distanceKm)} km · ${record.formattedDuration()}"
                setTextColor(p.onSurfaceVariant)
                typeface = HmiFonts.MONO_REGULAR
                fontFeatureSettings = "tnum"
                textSize = 12.5f
                setPadding(0, dp(3), 0, dp(10))
            })
            addView(TextView(context).apply {
                text = "Consumo: $consumptionTxt"
                setTextColor(p.cyan)
                textSize = 14.5f
                typeface = HmiFonts.MONO_BOLD
                fontFeatureSettings = "tnum"
            })
            addView(TextView(context).apply {
                text = "Autonomia total: $rangeTxt"
                setTextColor(p.onSurface)
                typeface = HmiFonts.SANS_MEDIUM
                fontFeatureSettings = "tnum"
                textSize = 13.5f
                setPadding(0, dp(4), 0, dp(2))
            })
            addView(TextView(context).apply {
                text = "Custo: R$ ${"%.2f".format(ptBr, record.totalCostBrl)} · Economia: ${savingsSign}R$ ${"%.2f".format(ptBr, record.savingsVsGasBrl)}"
                setTextColor(if (record.savingsVsGasBrl >= 0f) p.mint else p.warning)
                typeface = HmiFonts.MONO_MEDIUM
                fontFeatureSettings = "tnum"
                textSize = 12.5f
                setPadding(0, dp(2), 0, dp(14))
            })

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val btnClose = TextView(context).apply {
                text = "Fechar"
                setTextColor(p.onSurface)
                textSize = 13f
                typeface = HmiFonts.SANS_MEDIUM
                minimumHeight = dp(44)
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(8), dp(18), dp(8))
                background = GradientDrawable().apply {
                    setColor(p.surfaceHigh)
                    cornerRadius = btnRadius
                    setStroke(dp(1).coerceAtLeast(1), p.outlineVariant)
                }
                setOnClickListener {
                    it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    hideTripSummaryOverlay()
                    onDismiss()
                }
            }
            val btnDetails = TextView(context).apply {
                text = "Ver detalhes"
                setTextColor(p.onPrimary)
                textSize = 13f
                typeface = HmiFonts.SANS_BOLD
                minimumHeight = dp(44)
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(8), dp(20), dp(8))
                background = GradientDrawable().apply {
                    setColor(p.primary)
                    cornerRadius = btnRadius
                }
                setOnClickListener {
                    it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    hideTripSummaryOverlay()
                    onOpenApp()
                }
            }
            btnRow.addView(btnClose)
            btnRow.addView(btnDetails, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) })
            addView(btnRow)
        }

        return runCatching {
            val wm = windowManager ?: return@runCatching false
            wm.addView(card, params)
            tripSummaryOverlayView = card
            true
        }.getOrDefault(false)
    }

    fun hideTripSummaryOverlay() {
        tripSummaryOverlayView?.let { v ->
            runCatching { windowManager?.removeView(v) }
            tripSummaryOverlayView = null
        }
    }

    fun showOrUpdateSplitResizeHandle(
        session: br.com.songplus.companion.split.ActiveSplitSession,
        callbacks: SplitResizeOverlay.Callbacks
    ): Boolean = splitResizeOverlay.showOrUpdate(session, callbacks)

    fun hideSplitResizeHandle() = splitResizeOverlay.hideAll()

    fun toggleSplitResizeToolbar() = splitResizeOverlay.toggleToolbar()

    fun isSplitResizeHandleVisible(): Boolean = splitResizeOverlay.isVisible()

    fun showOrUpdateSplitAppOverlay(
        session: br.com.songplus.companion.split.ActiveSplitSession,
        callbacks: SplitAppOverlay.Callbacks
    ): Boolean = splitAppOverlay.showOrUpdate(session, callbacks)

    fun hideSplitAppOverlay() = splitAppOverlay.hide()

    fun isSplitAppOverlayVisible(): Boolean = splitAppOverlay.isVisible()

    fun loadUrlInSplitAppOverlay(url: String): Boolean = splitAppOverlay.loadUrl(url)

    fun releaseAll() {
        hideQuickButton()
        hideTelemetryMini()
        hideTripSummaryOverlay()
        hideSplitResizeHandle()
        hideSplitAppOverlay()
    }
}
