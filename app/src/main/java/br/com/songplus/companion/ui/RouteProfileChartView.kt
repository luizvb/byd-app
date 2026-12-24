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
    var onPointSelected: ((Int) -> Unit)? = null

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

    fun setData(newPoints: List<RoutePoint>, newMetric: RouteColorMetric, newSelectedIndex: Int) {
        points = newPoints
        metric = newMetric
        selectedIndex = newSelectedIndex
        invalidate()
    }

    fun setSelectedIndex(index: Int) {
        if (selectedIndex != index) {
            selectedIndex = index
            invalidate()
        }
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
        val padTop = dp(16f)
        val padBottom = dp(4f)
        val chartW = (w - padLeft - padRight).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)

        // Subtle horizontal Obsidian grid lines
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

        val lastIdx = points.lastIndex.toFloat()
        fun xFor(i: Int): Float = padLeft + (i / lastIdx) * chartW

        // 1. Primary elevation curve (#4EDEA3) + area gradient (#2E10B981 -> #0310B981)
        val alts = points.mapNotNull { it.altitudeM }
        var altMin = 0.0
        var altSpan = 1.0
        if (alts.size >= 2) {
            altMin = alts.minOrNull() ?: 0.0
            val maxAlt = alts.maxOrNull() ?: (altMin + 1.0)
            altSpan = (maxAlt - altMin).coerceAtLeast(5.0)
            val baseY = padTop + chartH
            val elevPath = Path()
            val fillPath = Path()
            var started = false
            var lastX = padLeft

            for (i in points.indices) {
                val alt = points[i].altitudeM ?: continue
                val x = xFor(i)
                val norm = ((alt - altMin) / altSpan).toFloat().coerceIn(0f, 1f)
                val y = padTop + chartH * (1f - norm * 0.85f)
                if (!started) {
                    elevPath.moveTo(x, y)
                    fillPath.moveTo(x, baseY)
                    fillPath.lineTo(x, y)
                    started = true
                } else {
                    elevPath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
                lastX = x
            }
            if (started) {
                fillPath.lineTo(lastX, baseY)
                fillPath.close()
                elevFillPaint.shader = LinearGradient(
                    0f, padTop, 0f, baseY,
                    Color.parseColor("#2E10B981"),
                    Color.parseColor("#0310B981"),
                    Shader.TileMode.CLAMP
                )
                canvas.drawPath(fillPath, elevFillPaint)
                canvas.drawPath(elevPath, elevLinePaint)
            }

            labelPaint.color = Color.parseColor("#A9ABB2")
            labelPaint.textAlign = Paint.Align.RIGHT
            val ptBr = Locale("pt", "BR")
            canvas.drawText(
                "Alt ${"%.0f".format(ptBr, altMin)}–${"%.0f".format(ptBr, maxAlt)} m",
                w - padRight,
                dp(11f),
                labelPaint
            )
        }

        // 2. Selected metric overlay line (preserves RouteGeometry heatmap colors)
        val vals = points.map { valueForMetric(it, metric) }
        val nonNullVals = vals.filterNotNull()
        if (nonNullVals.isNotEmpty()) {
            var vMin = nonNullVals.minOrNull() ?: 0f
            var vMax = nonNullVals.maxOrNull() ?: 1f
            if (metric == RouteColorMetric.SLOPE || metric == RouteColorMetric.POWER_KW) {
                val bound = max(abs(vMin), abs(vMax)).coerceAtLeast(if (metric == RouteColorMetric.SLOPE) 4f else 10f)
                vMin = -bound
                vMax = bound
            } else if (vMax - vMin < 1f) {
                vMin = (vMin - 1f).coerceAtLeast(0f)
                vMax += 1f
            }
            val span = (vMax - vMin).coerceAtLeast(0.1f)
            fun yFor(v: Float): Float = padTop + chartH * (1f - ((v - vMin) / span).coerceIn(0f, 1f))

            if (vMin < 0f && vMax > 0f) {
                val zeroY = yFor(0f)
                canvas.drawLine(padLeft, zeroY, w - padRight, zeroY, zeroLinePaint)
            }

            for (i in 1 until points.size) {
                val prevV = vals[i - 1] ?: continue
                val currV = vals[i] ?: continue
                metricSegPaint.color = RouteGeometry.colorForPoint(points[i], metric)
                canvas.drawLine(xFor(i - 1), yFor(prevV), xFor(i), yFor(currV), metricSegPaint)
            }

            labelPaint.color = Color.parseColor("#A9ABB2")
            labelPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(
                "${metric.labelPt} (${metric.legendLow} → ${metric.legendHigh})",
                padLeft,
                dp(11f),
                labelPaint
            )

            // Dashed vertical cursor (#38BDF8) + marker dot
            if (selectedIndex in points.indices) {
                val sx = xFor(selectedIndex)
                canvas.drawLine(sx, padTop - dp(2f), sx, padTop + chartH, cursorPaint)
                val sv = vals[selectedIndex]
                if (sv != null) {
                    val sy = yFor(sv)
                    dotInnerPaint.color = RouteGeometry.colorForPoint(points[selectedIndex], metric)
                    canvas.drawCircle(sx, sy, dp(5f), dotOuterPaint)
                    canvas.drawCircle(sx, sy, dp(3f), dotInnerPaint)
                }
            }
        } else {
            labelPaint.color = Color.parseColor("#A9ABB2")
            labelPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(
                "Sem dados de ${metric.shortLabel} nesta rota",
                padLeft,
                dp(11f),
                labelPaint
            )
            if (selectedIndex in points.indices) {
                val sx = xFor(selectedIndex)
                canvas.drawLine(sx, padTop - dp(2f), sx, padTop + chartH, cursorPaint)
            }
        }
    }

    private fun valueForMetric(p: RoutePoint, metric: RouteColorMetric): Float? = when (metric) {
        RouteColorMetric.CONSUMPTION -> when {
            p.kmPerL != null && p.kmPerL > 0.1f -> min(p.kmPerL, 50f)
            p.elecKwhPer100Km != null -> p.elecKwhPer100Km
            else -> null
        }
        RouteColorMetric.SLOPE -> p.slopePercent
        RouteColorMetric.POWER_KW -> p.powerKw
        RouteColorMetric.SPEED -> p.speedKmh
        RouteColorMetric.SOC -> p.socExactPercent
    }
}
