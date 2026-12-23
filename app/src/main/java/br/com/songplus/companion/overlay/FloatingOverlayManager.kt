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
import br.com.songplus.companion.data.VehicleSnapshot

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
    private var telemetryPrimaryText: TextView? = null
    private var telemetrySecondaryText: TextView? = null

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
        if (snapshot.isCharging) {
            primary.text = "⚡ ${snapshot.socPercent}% · +${"%.1f".format(snapshot.chargingPowerKw)} kW"
            secondary.text = "ETA ${snapshot.chargeEtaMin} min · ${snapshot.evRangeKm} km EV"
        } else {
            primary.text = "${snapshot.socPercent}% · ${"%.1f".format(snapshot.powerKw)} kW · ${snapshot.evRangeKm} km"
            secondary.text = "${"%.1f".format(snapshot.consumptionKwhPer100)} kWh/100 · ${snapshot.driveMode} · ${snapshot.evHevMode}"
        }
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

    fun releaseAll() {
        hideQuickButton()
        hideTelemetryMini()
    }
}
