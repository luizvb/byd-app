package br.com.songplus.mobile.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import br.com.songplus.mobile.data.RouteColorMetric
import br.com.songplus.mobile.data.RoutePointItem
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MobileRouteProfileChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * scaledDensity

    private val ptBr = Locale("pt", "BR")

    private var points: List<RoutePointItem> = emptyList()
    private var metric: RouteColorMetric = RouteColorMetric.CONSUMPTION
    private var selectedIndex: Int = -1
    var onPointSelected: ((Int) -> Unit)? = null

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E3036")
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(4f)), 0f)
    }

    private val elevFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val elevLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6638BDF8")
        strokeWidth = dp(1.5f)
        style = Paint.Style.STROKE
    }

    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(2.2f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val evPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        strokeWidth = dp(1.8f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }

    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E1E2E9")
        strokeWidth = dp(1.2f)
        style = Paint.Style.STROKE
    }

    private val dotOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E1E2E9") }
    private val dotInner = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#38BDF8") }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A9ABB2")
        textSize = sp(10f)
        fontFeatureSettings = "tnum"
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#75777D")
        textSize = sp(11.5f)
        textAlign = Paint.Align.CENTER
    }

    private val elevPath = Path()
    private val elevFillPath = Path()
    private var cachedVals: Array<Float?> = emptyArray()
    private var cachedEvVals: Array<Float?> = emptyArray()
    private var cachedColors = IntArray(0)
    private var vMin = 0f
    private var vSpan = 1f
    private var evMin = 0f
    private var evSpan = 1f
    private var hasPrimary = false
    private var hasEv = false
    private var cachedAltLabel = ""
    private var cachedLegend = ""
    private var lastW = -1
    private var lastH = -1
    private var cacheDirty = true

    fun setData(newPoints: List<RoutePointItem>, newMetric: RouteColorMetric, newSelectedIndex: Int) {
        points = newPoints
        metric = newMetric
        selectedIndex = newSelectedIndex
        cacheDirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cacheDirty = true
    }

    private fun rebuildCache(w: Float, h: Float) {
        val pad = dp(8f)
        val padTop = dp(18f)
        val padBottom = dp(8f)
        val chartW = (w - pad * 2f).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)

        elevPath.reset()
        elevFillPath.reset()
        hasPrimary = false
        hasEv = false
        cachedAltLabel = ""
        cachedLegend = ""

        if (points.size < 2) {
            lastW = width; lastH = height; cacheDirty = false
            return
        }

        fun xFor(i: Int): Float = pad + (i.toFloat() / points.lastIndex) * chartW

        var minA = Double.POSITIVE_INFINITY
        var maxA = Double.NEGATIVE_INFINITY
        var altCount = 0
        for (p in points) {
            val a = p.altitudeM ?: continue
            if (a < minA) minA = a
            if (a > maxA) maxA = a
            altCount++
        }
        if (altCount >= 2 && minA.isFinite() && maxA.isFinite()) {
            val spanA = (maxA - minA).coerceAtLeast(5.0)
            var started = false
            var lx = pad
            for (i in points.indices) {
                val a = points[i].altitudeM ?: continue
                val x = xFor(i)
                val y = padTop + chartH * (1f - ((a - minA) / spanA).toFloat().coerceIn(0f, 1f) * 0.85f)
                if (!started) {
                    elevPath.moveTo(x, y)
                    elevFillPath.moveTo(x, padTop + chartH)
                    elevFillPath.lineTo(x, y)
                    started = true
                } else {
                    elevPath.lineTo(x, y)
                    elevFillPath.lineTo(x, y)
                }
                lx = x
            }
            if (started) {
                elevFillPath.lineTo(lx, padTop + chartH)
                elevFillPath.close()
                elevFillPaint.shader = LinearGradient(
                    0f, padTop, 0f, padTop + chartH,
                    Color.parseColor("#3338BDF8"), Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                cachedAltLabel = "Alt ${"%.0f".format(ptBr, minA)}–${"%.0f".format(ptBr, maxA)} m"
            }
        }

        cachedVals = arrayOfNulls(points.size)
        cachedEvVals = arrayOfNulls(points.size)
        if (cachedColors.size != points.size) cachedColors = IntArray(points.size)
        var pMin = Float.POSITIVE_INFINITY
        var pMax = Float.NEGATIVE_INFINITY
        var eMin = Float.POSITIVE_INFINITY
        var eMax = Float.NEGATIVE_INFINITY

        for (i in points.indices) {
            val pt = points[i]
            cachedColors[i] = RoutePointItem.colorForPoint(pt, metric)
            if (metric == RouteColorMetric.CONSUMPTION) {
                val fuelV = pt.kmPerL?.takeIf { it > 0.1f }?.let { min(it, 50f) }
                val elecV = pt.elecKwhPer100Km
                cachedVals[i] = fuelV
                cachedEvVals[i] = elecV
                if (fuelV != null) {
                    if (fuelV < pMin) pMin = fuelV
                    if (fuelV > pMax) pMax = fuelV
                    hasPrimary = true
                }
                if (elecV != null) {
                    if (elecV < eMin) eMin = elecV
                    if (elecV > eMax) eMax = elecV
                    hasEv = true
                }
            } else {
                val v = valueFor(pt)
                cachedVals[i] = v
                if (v != null) {
                    if (v < pMin) pMin = v
                    if (v > pMax) pMax = v
                    hasPrimary = true
                }
            }
        }

        if (hasPrimary) {
            var lo = pMin; var hi = pMax
            if (metric == RouteColorMetric.SLOPE || metric == RouteColorMetric.POWER_KW) {
                val b = max(abs(lo), abs(hi)).coerceAtLeast(5f)
                lo = -b; hi = b
            } else if (hi - lo < 1f) {
                lo = (lo - 1f).coerceAtLeast(0f); hi += 1f
            }
            vMin = lo
            vSpan = (hi - lo).coerceAtLeast(0.5f)
        }
        if (hasEv) {
            evMin = min(eMin, 0f)
            evSpan = (max(eMax, 10f) - evMin).coerceAtLeast(1f)
        }

        cachedLegend = when {
            metric == RouteColorMetric.CONSUMPTION && hasPrimary && hasEv -> "HEV km/L · EV kWh/100 (tracej.)"
            metric == RouteColorMetric.CONSUMPTION && hasEv -> "EV kWh/100km (tracej.)"
            else -> "${metric.labelPt} (${metric.legendLow} → ${metric.legendHigh})"
        }
        lastW = width; lastH = height; cacheDirty = false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (points.size < 2) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val pad = dp(8f)
                val w = (width - pad * 2f).coerceAtLeast(1f)
                val idx = (((event.x - pad) / w).coerceIn(0f, 1f) * points.lastIndex).roundToInt()
                selectedIndex = idx
                invalidate()
                onPointSelected?.invoke(idx)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 10f || h <= 10f) return

        val pad = dp(8f)
        val padTop = dp(18f)
        val padBottom = dp(8f)
        val chartW = (w - pad * 2f).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)
        canvas.drawLine(pad, padTop, w - pad, padTop, gridPaint)
        canvas.drawLine(pad, padTop + chartH / 2f, w - pad, padTop + chartH / 2f, gridPaint)
        canvas.drawLine(pad, padTop + chartH, w - pad, padTop + chartH, gridPaint)

        if (points.size < 2) {
            canvas.drawText("Sem pontos suficientes para o perfil", w / 2f, padTop + chartH / 2f + dp(4f), emptyPaint)
            return
        }

        if (cacheDirty || lastW != width || lastH != height) {
            rebuildCache(w, h)
        }

        fun xFor(i: Int): Float = pad + (i.toFloat() / points.lastIndex) * chartW

        if (cachedAltLabel.isNotEmpty()) {
            canvas.drawPath(elevFillPath, elevFillPaint)
            canvas.drawPath(elevPath, elevLinePaint)
            labelPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(cachedAltLabel, w - pad, dp(12f), labelPaint)
        }

        if (hasEv && metric == RouteColorMetric.CONSUMPTION) {
            fun yEv(v: Float): Float = padTop + chartH * (1f - ((v - evMin) / evSpan).coerceIn(0f, 1f))
            for (i in 1 until points.size) {
                val p = cachedEvVals[i - 1] ?: continue
                val c = cachedEvVals[i] ?: continue
                canvas.drawLine(xFor(i - 1), yEv(p), xFor(i), yEv(c), evPaint)
            }
        }

        if (hasPrimary) {
            fun yFor(v: Float): Float = padTop + chartH * (1f - ((v - vMin) / vSpan).coerceIn(0f, 1f))
            for (i in 1 until points.size) {
                val p = cachedVals[i - 1] ?: continue
                val c = cachedVals[i] ?: continue
                segPaint.color = cachedColors[i]
                canvas.drawLine(xFor(i - 1), yFor(p), xFor(i), yFor(c), segPaint)
            }
        }

        if (selectedIndex in points.indices) {
            val sx = xFor(selectedIndex)
            canvas.drawLine(sx, padTop, sx, padTop + chartH, cursorPaint)
            val sv = cachedVals[selectedIndex]
            val evv = cachedEvVals[selectedIndex]
            val sy = when {
                hasPrimary && sv != null -> padTop + chartH * (1f - ((sv - vMin) / vSpan).coerceIn(0f, 1f))
                hasEv && evv != null -> padTop + chartH * (1f - ((evv - evMin) / evSpan).coerceIn(0f, 1f))
                else -> null
            }
            if (sy != null) {
                dotInner.color = cachedColors[selectedIndex]
                canvas.drawCircle(sx, sy, dp(4.5f), dotOuter)
                canvas.drawCircle(sx, sy, dp(2.8f), dotInner)
            }
        }
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(cachedLegend, pad, dp(12f), labelPaint)
    }

    private fun valueFor(p: RoutePointItem): Float? = when (metric) {
        RouteColorMetric.CONSUMPTION -> p.kmPerL
        RouteColorMetric.SLOPE -> p.slopePercent
        RouteColorMetric.POWER_KW -> p.powerKw
        RouteColorMetric.SPEED -> p.speedKmh
        RouteColorMetric.SOC -> p.socExactPercent
    }
}

