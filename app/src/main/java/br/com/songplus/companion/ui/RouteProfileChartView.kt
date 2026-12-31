package br.com.songplus.companion.ui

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
import br.com.songplus.companion.data.RouteColorMetric
import br.com.songplus.companion.data.RouteGeometry
import br.com.songplus.companion.data.RoutePoint
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Interactive elevation + metric profile chart drawn underneath the internal route map.
 * Styled with Obsidian Graphite HMI tokens:
 * - #4EDEA3 primary altitude curve with #2E10B981 filled area gradient
 * - #38BDF8 dashed vertical cursor line
 * - #2E3036 subtle dashed grid lines
 * - #A9ABB2 tabular labels
 * - Per-segment heatmap coloring preserved from RouteGeometry.colorForPoint()
 * Touch or drag anywhere to scrub and select the matching point on the map.
 */
class RouteProfileChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * context.resources.displayMetrics.scaledDensity

    private var points: List<RoutePoint> = emptyList()
    private var metric: RouteColorMetric = RouteColorMetric.CONSUMPTION
    private var selectedIndex: Int = -1
    private var oceanMode: Boolean = false
    var onPointSelected: ((Int) -> Unit)? = null

    private val oceanLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        strokeWidth = dp(2f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val oceanFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(56, 34, 211, 238) // #22D3EE @ 0.22 opacity
        style = Paint.Style.FILL
    }

    private val oceanGhostLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 34, 211, 238)
        strokeWidth = dp(1.8f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val oceanGhostFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(28, 34, 211, 238)
        style = Paint.Style.FILL
    }

    private val oceanDotStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#061325")
        style = Paint.Style.FILL
    }

    private val oceanDotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399")
        style = Paint.Style.FILL
    }

    fun setOceanMode(enabled: Boolean) {
        if (oceanMode != enabled) {
            oceanMode = enabled
            cacheDirty = true
            invalidate()
        }
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E3036")
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(4f)), 0f)
    }

    private val zeroLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#75777D")
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
    }

    private val elevFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val elevLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4EDEA3")
        strokeWidth = dp(2f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val metricSegPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(2.4f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        strokeWidth = dp(1.5f)
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(3f)), 0f)
    }

    private val dotOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B0E13")
        style = Paint.Style.FILL
    }

    private val dotInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.FILL
    }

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

    private val ptBr = Locale("pt", "BR")
    private val elevPath = Path()
    private val elevFillPath = Path()
    private val evSeriesPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        strokeWidth = dp(2.0f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }

    private var cachedAltLabel = ""
    private var cachedMetricLabel = ""
    private var cachedColors = IntArray(0)
    private var cachedVals: Array<Float?> = emptyArray()
    private var cachedEvVals: Array<Float?> = emptyArray()
    private var vMin = 0f
    private var vMax = 1f
    private var vSpan = 1f
    private var evMin = 0f
    private var evMax = 1f
    private var evSpan = 1f
    private var hasPrimarySeries = false
    private var hasEvSeries = false
    private var lastW = -1
    private var lastH = -1
    private var cacheDirty = true

    fun setData(newPoints: List<RoutePoint>, newMetric: RouteColorMetric, newSelectedIndex: Int) {
        points = newPoints
        metric = newMetric
        selectedIndex = newSelectedIndex
        cacheDirty = true
        invalidate()
    }

    fun setSelectedIndex(index: Int) {
        if (selectedIndex != index) {
            selectedIndex = index
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cacheDirty = true
    }

    private fun rebuildCache(w: Float, h: Float) {
        val padLeft = dp(6f)
        val padRight = dp(6f)
        val padTop = dp(18f)
        val padBottom = dp(6f)
        val chartW = (w - padLeft - padRight).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)
        val baseY = padTop + chartH

        elevPath.reset()
        elevFillPath.reset()
        cachedAltLabel = ""
        cachedMetricLabel = ""
        hasPrimarySeries = false
        hasEvSeries = false

        if (points.size < 2) {
            lastW = width; lastH = height; cacheDirty = false
            return
        }

        val lastIdx = points.lastIndex.toFloat()
        fun xFor(i: Int): Float = padLeft + (i / lastIdx) * chartW

        // 1. Altitude curve
        var altMin = Double.POSITIVE_INFINITY
        var altMax = Double.NEGATIVE_INFINITY
        var altCount = 0
        for (p in points) {
            val a = p.altitudeM ?: continue
            if (a < altMin) altMin = a
            if (a > altMax) altMax = a
            altCount++
        }
        if (altCount >= 2 && altMin.isFinite() && altMax.isFinite()) {
            val altSpan = (altMax - altMin).coerceAtLeast(5.0)
            var started = false
            var lastX = padLeft
            for (i in points.indices) {
                val alt = points[i].altitudeM ?: continue
                val x = xFor(i)
                val norm = ((alt - altMin) / altSpan).toFloat().coerceIn(0f, 1f)
                val y = padTop + chartH * (1f - norm * 0.85f)
                if (!started) {
                    elevPath.moveTo(x, y)
                    elevFillPath.moveTo(x, baseY)
                    elevFillPath.lineTo(x, y)
                    started = true
                } else {
                    elevPath.lineTo(x, y)
                    elevFillPath.lineTo(x, y)
                }
                lastX = x
            }
            if (started) {
                elevFillPath.lineTo(lastX, baseY)
                elevFillPath.close()
                elevFillPaint.shader = LinearGradient(
                    0f, padTop, 0f, baseY,
                    Color.parseColor("#2E10B981"),
                    Color.parseColor("#0310B981"),
                    Shader.TileMode.CLAMP
                )
                oceanFillPaint.shader = LinearGradient(
                    0f, padTop, 0f, baseY,
                    Color.argb(64, 34, 211, 238),
                    Color.argb(8, 34, 211, 238),
                    Shader.TileMode.CLAMP
                )
                cachedAltLabel = "Alt ${"%.0f".format(ptBr, altMin)}–${"%.0f".format(ptBr, altMax)} m"
            }
        }

        // 2. Metric arrays — separate km/L vs kWh/100km scales in CONSUMPTION mode
        cachedVals = arrayOfNulls(points.size)
        cachedEvVals = arrayOfNulls(points.size)
        if (cachedColors.size != points.size) cachedColors = IntArray(points.size)

        var pMin = Float.POSITIVE_INFINITY
        var pMax = Float.NEGATIVE_INFINITY
        var eMin = Float.POSITIVE_INFINITY
        var eMax = Float.NEGATIVE_INFINITY

        for (i in points.indices) {
            val pt = points[i]
            cachedColors[i] = if (oceanMode) RouteGeometry.colorForOceanPoint(pt, metric)
            else RouteGeometry.colorForPoint(pt, metric)

            if (metric == RouteColorMetric.CONSUMPTION) {
                val fuelV = pt.kmPerL?.takeIf { it > 0.1f }?.coerceAtMost(50f)
                val elecV = pt.elecKwhPer100Km
                cachedVals[i] = fuelV
                cachedEvVals[i] = elecV
                if (fuelV != null) {
                    if (fuelV < pMin) pMin = fuelV
                    if (fuelV > pMax) pMax = fuelV
                    hasPrimarySeries = true
                }
                if (elecV != null) {
                    if (elecV < eMin) eMin = elecV
                    if (elecV > eMax) eMax = elecV
                    hasEvSeries = true
                }
            } else {
                val v = valueForMetric(pt, metric)
                cachedVals[i] = v
                if (v != null) {
                    if (v < pMin) pMin = v
                    if (v > pMax) pMax = v
                    hasPrimarySeries = true
                }
            }
        }

        if (hasPrimarySeries) {
            vMin = pMin; vMax = pMax
            if (metric == RouteColorMetric.SLOPE || metric == RouteColorMetric.POWER_KW) {
                val bound = max(abs(vMin), abs(vMax)).coerceAtLeast(if (metric == RouteColorMetric.SLOPE) 4f else 10f)
                vMin = -bound; vMax = bound
            } else if (vMax - vMin < 1f) {
                vMin = (vMin - 1f).coerceAtLeast(0f)
                vMax += 1f
            }
            vSpan = (vMax - vMin).coerceAtLeast(0.1f)
        }
        if (hasEvSeries) {
            val boundMin = min(eMin, 0f)
            val boundMax = max(eMax, 10f)
            evMin = boundMin
            evMax = boundMax
            evSpan = (evMax - evMin).coerceAtLeast(1f)
        }

        cachedMetricLabel = when {
            metric == RouteColorMetric.CONSUMPTION && hasPrimarySeries && hasEvSeries ->
                "HEV km/L (sólida) · EV kWh/100 (tracejada)"
            metric == RouteColorMetric.CONSUMPTION && hasEvSeries ->
                "EV kWh/100km (tracejada)"
            hasPrimarySeries ->
                "${metric.labelPt} (${metric.legendLow} → ${metric.legendHigh})"
            else ->
                "Sem dados de ${metric.shortLabel} nesta rota"
        }

        lastW = width; lastH = height; cacheDirty = false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (points.size < 2) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val padLeft = dp(6f)
                val padRight = dp(6f)
                val usableW = (width - padLeft - padRight).coerceAtLeast(1f)
                val ratio = ((event.x - padLeft) / usableW).coerceIn(0f, 1f)
                val idx = (ratio * points.lastIndex).roundToInt().coerceIn(0, points.lastIndex)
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
        if (w <= 0f || h <= 0f) return

        val padLeft = dp(6f)
        val padRight = dp(6f)
        val padTop = dp(18f)
        val padBottom = dp(6f)
        val chartW = (w - padLeft - padRight).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)

        if (oceanMode) {
            gridPaint.color = Color.argb(42, 148, 163, 184)
            labelPaint.color = Color.parseColor("#CBD5E1")
        } else {
            gridPaint.color = Color.parseColor("#2E3036")
            labelPaint.color = Color.parseColor("#A9ABB2")
        }

        canvas.drawLine(padLeft, padTop, w - padRight, padTop, gridPaint)
        canvas.drawLine(padLeft, padTop + chartH / 2f, w - padRight, padTop + chartH / 2f, gridPaint)
        canvas.drawLine(padLeft, padTop + chartH, w - padRight, padTop + chartH, gridPaint)

        if (points.size < 2) {
            canvas.drawText(
                "Aguardando pontos GPS para traçar perfil de altitude, inclinação e consumo",
                w / 2f,
                padTop + chartH / 2f + dp(4f),
                emptyPaint
            )
            return
        }

        if (cacheDirty || lastW != width || lastH != height) {
            rebuildCache(w, h)
        }

        val lastIdx = points.lastIndex.toFloat()
        fun xFor(i: Int): Float = padLeft + (i / lastIdx) * chartW

        // Altitude area + curve (both Ocean and Obsidian show full elevation axes/labels)
        if (cachedAltLabel.isNotEmpty()) {
            if (oceanMode) {
                canvas.drawPath(elevFillPath, oceanFillPaint)
                canvas.drawPath(elevPath, oceanLinePaint)
            } else {
                canvas.drawPath(elevFillPath, elevFillPaint)
                canvas.drawPath(elevPath, elevLinePaint)
            }
            labelPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(cachedAltLabel, w - padRight, dp(12f), labelPaint)
        }

        // EV dashed series (independent Y-scale in CONSUMPTION mode)
        if (hasEvSeries && metric == RouteColorMetric.CONSUMPTION) {
            fun yEv(v: Float): Float = padTop + chartH * (1f - ((v - evMin) / evSpan).coerceIn(0f, 1f))
            if (evMin < 0f && evMax > 0f) {
                val zy = yEv(0f)
                canvas.drawLine(padLeft, zy, w - padRight, zy, zeroLinePaint)
            }
            for (i in 1 until points.size) {
                val prevV = cachedEvVals[i - 1] ?: continue
                val currV = cachedEvVals[i] ?: continue
                canvas.drawLine(xFor(i - 1), yEv(prevV), xFor(i), yEv(currV), evSeriesPaint)
            }
        }

        // Primary heatmap series
        if (hasPrimarySeries) {
            fun yFor(v: Float): Float = padTop + chartH * (1f - ((v - vMin) / vSpan).coerceIn(0f, 1f))
            if (vMin < 0f && vMax > 0f) {
                val zeroY = yFor(0f)
                canvas.drawLine(padLeft, zeroY, w - padRight, zeroY, zeroLinePaint)
            }
            for (i in 1 until points.size) {
                val prevV = cachedVals[i - 1] ?: continue
                val currV = cachedVals[i] ?: continue
                metricSegPaint.color = cachedColors[i]
                canvas.drawLine(xFor(i - 1), yFor(prevV), xFor(i), yFor(currV), metricSegPaint)
            }
        }

        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(cachedMetricLabel, padLeft, dp(12f), labelPaint)

        // Cursor + dot
        if (selectedIndex in points.indices) {
            val sx = xFor(selectedIndex)
            canvas.drawLine(sx, padTop - dp(2f), sx, padTop + chartH, cursorPaint)
            val sv = cachedVals[selectedIndex]
            val evv = cachedEvVals[selectedIndex]
            val sy = when {
                hasPrimarySeries && sv != null -> padTop + chartH * (1f - ((sv - vMin) / vSpan).coerceIn(0f, 1f))
                hasEvSeries && evv != null -> padTop + chartH * (1f - ((evv - evMin) / evSpan).coerceIn(0f, 1f))
                else -> null
            }
            if (sy != null) {
                if (oceanMode) {
                    oceanDotFillPaint.color = cachedColors[selectedIndex]
                    canvas.drawCircle(sx, sy, dp(5.5f), oceanDotStrokePaint)
                    canvas.drawCircle(sx, sy, dp(3.5f), oceanDotFillPaint)
                } else {
                    dotInnerPaint.color = cachedColors[selectedIndex]
                    canvas.drawCircle(sx, sy, dp(5f), dotOuterPaint)
                    canvas.drawCircle(sx, sy, dp(3f), dotInnerPaint)
                }
            }
        }
    }

    private fun valueForMetric(p: RoutePoint, metric: RouteColorMetric): Float? = when (metric) {
        RouteColorMetric.CONSUMPTION -> p.kmPerL?.takeIf { it > 0.1f }?.let { min(it, 50f) }
        RouteColorMetric.SLOPE -> p.slopePercent
        RouteColorMetric.POWER_KW -> p.powerKw
        RouteColorMetric.SPEED -> p.speedKmh
        RouteColorMetric.SOC -> p.socExactPercent
    }
}

