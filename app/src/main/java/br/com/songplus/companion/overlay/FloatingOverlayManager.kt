package br.com.songplus.companion.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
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
import java.util.Locale

/**
 * Manages optional draggable floating overlays over Waze / YouTube / CarPlay:
 * 1) Quick Button Pill (1-tap access to quick actions / Split / Alerts off)
 * 2) Telemetry Mini-Window (power kW, consumption, SoC %, EV range or charging status)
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

        val params = overlayLayoutParams(x = 32, y = 180)
        val pill = TextView(context).apply {
            text = "⚡ BYD Quick"
            setTextColor(Color.parseColor("#041019"))
            textSize = 13f
            setPadding(28, 16, 28, 16)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#00D4FF"))
                cornerRadius = 999f
                setStroke(2, Color.parseColor("#80FFFFFF"))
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
                        if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) moved = true
                        params.x = initX + dx
                        params.y = initY + dy
                        runCatching { windowManager.updateViewLayout(v, params) }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) onAction()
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

        val params = overlayLayoutParams(x = 32, y = 260)
        val primary = TextView(context).apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
        }
        val secondary = TextView(context).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 14, 24, 14)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60B121E"))
                cornerRadius = 24f
                setStroke(2, Color.parseColor("#2E4A6D"))
            }
            addView(primary)
            addView(secondary)

            var initX = 0
            var initY = 0
            var touchX = 0f
            var touchY = 0f
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = params.x
                        initY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initX + (event.rawX - touchX).toInt()
                        params.y = initY + (event.rawY - touchY).toInt()
                        runCatching { windowManager.updateViewLayout(v, params) }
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
        val pText: String
        val sText: String
        if (snapshot.isCharging) {
            pText = "⚡ ${snapshot.socPercent}% · +${"%.1f".format(snapshot.chargingPowerKw)} kW"
            sText = "ETA ${snapshot.chargeEtaMin} min · ${snapshot.evRangeKm} km EV"
        } else {
            pText = "${snapshot.socPercent}% · ${"%.1f".format(snapshot.powerKw)} kW · ${snapshot.evRangeKm} km"
            sText = "${"%.1f".format(snapshot.consumptionKwhPer100)} kWh/100 · ${snapshot.driveMode} · ${snapshot.evHevMode}"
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

    /**
     * Displays a sleek Obsidian floating trip summary card over Waze / YouTube / Split Screen
     * when the car shifts into P (Park) while the app is not in the foreground.
     */
    fun showTripSummaryOverlay(
        record: TripRecord,
        prefs: AppPrefs,
        onOpenApp: () -> Unit,
        onDismiss: () -> Unit
    ): Boolean {
        if (!canDrawOverlays() || windowManager == null) return false
        hideTripSummaryOverlay()

        val ptBr = Locale("pt", "BR")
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

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = 440
            setPadding(36, 28, 36, 24)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2111620"))
                cornerRadius = 28f
                setStroke(2, Color.parseColor("#38BDF8"))
            }

            addView(TextView(context).apply {
                text = "Viagem encerrada · Modo P"
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            addView(TextView(context).apply {
                text = "${"%.1f".format(ptBr, record.distanceKm)} km · ${record.formattedDuration()}"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12.5f
                setPadding(0, 4, 0, 14)
            })
            addView(TextView(context).apply {
                text = "Consumo: $consumptionTxt"
                setTextColor(Color.parseColor("#38BDF8"))
                textSize = 14.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            addView(TextView(context).apply {
                text = "Autonomia total: $rangeTxt"
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 13.5f
                setPadding(0, 6, 0, 2)
            })
            addView(TextView(context).apply {
                text = "Custo: R$ ${"%.2f".format(ptBr, record.totalCostBrl)} · Economia: ${savingsSign}R$ ${"%.2f".format(ptBr, record.savingsVsGasBrl)}"
                setTextColor(if (record.savingsVsGasBrl >= 0f) Color.parseColor("#34D399") else Color.parseColor("#F59E0B"))
                textSize = 12.5f
                setPadding(0, 2, 0, 16)
            })

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val btnClose = TextView(context).apply {
                text = "Fechar"
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 13f
                setPadding(24, 12, 24, 12)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1E293B"))
                    cornerRadius = 16f
                }
                setOnClickListener {
                    hideTripSummaryOverlay()
                    onDismiss()
                }
            }
            val btnDetails = TextView(context).apply {
                text = "Ver detalhes"
                setTextColor(Color.parseColor("#0B0F17"))
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(26, 12, 26, 12)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#38BDF8"))
                    cornerRadius = 16f
                }
                setOnClickListener {
                    hideTripSummaryOverlay()
                    onOpenApp()
                }
            }
            btnRow.addView(btnClose)
            btnRow.addView(btnDetails, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 12 })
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

    fun releaseAll() {
        hideQuickButton()
        hideTelemetryMini()
        hideTripSummaryOverlay()
        hideSplitResizeHandle()
        hideSplitAppOverlay()
    }
}
