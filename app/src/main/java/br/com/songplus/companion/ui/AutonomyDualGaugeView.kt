package br.com.songplus.companion.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Precision dual-arc instrument gauge for BYD Song Plus DM-i 2024:
 *   - Left luminous cyan arc: Blade Battery SoC (0..100%)
 *   - Right warm champagne arc: Fuel Tank Level (0..100%)
 * Center typography is layered in XML for razor-sharp rendering.
 */
class AutonomyDualGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var targetEvPct: Float = 18f
    private var targetFuelPct: Float = 92f
    private var evPct: Float = 18f
    private var fuelPct: Float = 92f
    private var isCharging: Boolean = false
    private var hasInitialized = false
    private var animator: ValueAnimator? = null

    private val arcRect = RectF()
    private val innerRect = RectF()

    private val evTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2438BDF8")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val fuelTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ObsidianTokens.withAlpha(ObsidianTokens.SECONDARY, 0x24)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val evArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val fuelArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#18FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
    }

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33CBD5E1")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        style = Paint.Style.FILL
    }

    private val capLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private var cachedCx = -1f
    private var cachedCy = -1f
    private var cachedRadius = -1f
    private var cachedCharging = false
    private var cachedEvColorEnd = ObsidianTokens.EV_CYAN
    private var cachedFuelColorEnd = ObsidianTokens.SECONDARY

    private fun ensureShaders(cx: Float, cy: Float, radius: Float) {
        if (cx == cachedCx && cy == cachedCy && radius == cachedRadius && isCharging == cachedCharging) return
        cachedCx = cx
        cachedCy = cy
        cachedRadius = radius
        cachedCharging = isCharging

        val evColorStart = if (isCharging) ObsidianTokens.PRIMARY_CONTAINER else Color.parseColor("#0284C7")
        val evColorEnd = if (isCharging) ObsidianTokens.PRIMARY else ObsidianTokens.EV_CYAN
        cachedEvColorEnd = evColorEnd
        evArcPaint.shader = LinearGradient(
            cx - radius, cy + radius * 0.6f,
            cx - radius * 0.3f, cy - radius,
            evColorStart, evColorEnd,
            Shader.TileMode.CLAMP
        )

        val fuelColorStart = ObsidianTokens.SECONDARY_CONTAINER
        val fuelColorEnd = ObsidianTokens.SECONDARY
        cachedFuelColorEnd = fuelColorEnd
        fuelArcPaint.shader = LinearGradient(
            cx + radius, cy + radius * 0.6f,
            cx + radius * 0.3f, cy - radius,
            fuelColorStart, fuelColorEnd,
            Shader.TileMode.CLAMP
        )
    }

    fun setLevels(
        evPercent: Float,
        fuelPercent: Float,
        charging: Boolean = false,
        animate: Boolean = true
    ) {
        val clampedEv = evPercent.coerceIn(0f, 100f)
        val clampedFuel = fuelPercent.coerceIn(0f, 100f)
        isCharging = charging

        if (!hasInitialized || !animate || isInEditMode) {
            hasInitialized = true
            animator?.cancel()
            targetEvPct = clampedEv
            targetFuelPct = clampedFuel
            evPct = clampedEv
            fuelPct = clampedFuel
            invalidate()
            return
        }

        if (clampedEv == targetEvPct && clampedFuel == targetFuelPct) {
            invalidate()
            return
        }

        val startEv = evPct
        val startFuel = fuelPct
        targetEvPct = clampedEv
        targetFuelPct = clampedFuel

        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 480L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                evPct = startEv + (clampedEv - startEv) * f
                fuelPct = startFuel + (clampedFuel - startFuel) * f
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 20f || h <= 20f) return

        val density = resources.displayMetrics.density
        val strokeW = (8.0f * density).coerceIn(6.5f, 14f)
        val pad = strokeW * 1.55f
        val diameter = min(w, h) - pad * 1.6f
        if (diameter <= 20f) return

        val cx = w * 0.5f
        val cy = h * 0.51f
        val radius = diameter * 0.5f
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        val innerR = radius - strokeW * 1.45f
        innerRect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)

        evTrackPaint.strokeWidth = strokeW
        fuelTrackPaint.strokeWidth = strokeW
        evArcPaint.strokeWidth = strokeW
        fuelArcPaint.strokeWidth = strokeW
        glowPaint.strokeWidth = strokeW * 2.0f

        val evStart = 142f
        val maxSweep = 104f
        val fuelStart = 38f

        canvas.drawArc(innerRect, evStart, maxSweep, false, innerRingPaint)
        canvas.drawArc(innerRect, fuelStart, -maxSweep, false, innerRingPaint)

        tickPaint.strokeWidth = 1.4f * density
        drawTicks(canvas, cx, cy, radius + strokeW * 0.92f, evStart, maxSweep, 10, density)
        drawTicks(canvas, cx, cy, radius + strokeW * 0.92f, fuelStart, -maxSweep, 10, density)

        canvas.drawArc(arcRect, evStart, maxSweep, false, evTrackPaint)
        canvas.drawArc(arcRect, fuelStart, -maxSweep, false, fuelTrackPaint)

        ensureShaders(cx, cy, radius)

        val evSweep = maxSweep * (evPct / 100f)
        val evColorEnd = cachedEvColorEnd
        if (evSweep > 0.6f) {
            glowPaint.color = ObsidianTokens.withAlpha(evColorEnd, 0x2A)
            canvas.drawArc(arcRect, evStart, evSweep, false, glowPaint)
            canvas.drawArc(arcRect, evStart, evSweep, false, evArcPaint)
            drawTipDot(canvas, cx, cy, radius, evStart + evSweep, evColorEnd, density)
        }

        val fuelSweep = -maxSweep * (fuelPct / 100f)
        val fuelColorEnd = cachedFuelColorEnd
        if (fuelSweep < -0.6f) {
            glowPaint.color = ObsidianTokens.withAlpha(ObsidianTokens.SECONDARY, 0x24)
            canvas.drawArc(arcRect, fuelStart, fuelSweep, false, glowPaint)
            canvas.drawArc(arcRect, fuelStart, fuelSweep, false, fuelArcPaint)
            drawTipDot(canvas, cx, cy, radius, fuelStart + fuelSweep, fuelColorEnd, density)
        }

        capLabelPaint.textSize = 9.0f * density
        val labelY = cy + radius * 0.88f
        capLabelPaint.color = evColorEnd
        canvas.drawText(if (isCharging) "EV ⚡" else "EV", cx - radius * 0.72f, labelY, capLabelPaint)
        capLabelPaint.color = fuelColorEnd
        canvas.drawText("COMB", cx + radius * 0.72f, labelY, capLabelPaint)
    }

    private fun drawTicks(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        outerR: Float,
        startDeg: Float,
        sweepDeg: Float,
        steps: Int,
        density: Float
    ) {
        for (i in 0..steps) {
            val angleRad = Math.toRadians((startDeg + sweepDeg * (i / steps.toFloat())).toDouble())
            val len = if (i % 5 == 0) 5.5f * density else 3.0f * density
            val x1 = cx + cos(angleRad).toFloat() * outerR
            val y1 = cy + sin(angleRad).toFloat() * outerR
            val x2 = cx + cos(angleRad).toFloat() * (outerR + len)
            val y2 = cy + sin(angleRad).toFloat() * (outerR + len)
            canvas.drawLine(x1, y1, x2, y2, tickPaint)
        }
    }

    private fun drawTipDot(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        angleDeg: Float,
        accentColor: Int,
        density: Float
    ) {
        val rad = Math.toRadians(angleDeg.toDouble())
        val x = cx + cos(rad).toFloat() * radius
        val y = cy + sin(rad).toFloat() * radius
        dotHaloPaint.color = Color.argb(90, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        canvas.drawCircle(x, y, 7.5f * density, dotHaloPaint)
        dotPaint.color = Color.parseColor("#F8FAFC")
        canvas.drawCircle(x, y, 3.3f * density, dotPaint)
    }
}
