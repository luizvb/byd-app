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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

class MobileRouteProfileChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var points: List<RoutePointItem> = emptyList()
    private var metric: RouteColorMetric = RouteColorMetric.CONSUMPTION
    private var selectedIndex: Int = -1
    var onPointSelected: ((Int) -> Unit)? = null

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E2D45")
        strokeWidth = 1.5f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
    }

    private val elevFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val elevLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6638BDF8")
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }

    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 4f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }

    private val dotOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F8FAFC") }
    private val dotInner = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#00D4FF") }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 22f
    }

    fun setData(newPoints: List<RoutePointItem>, newMetric: RouteColorMetric, newSelectedIndex: Int) {
        points = newPoints
        metric = newMetric
        selectedIndex = newSelectedIndex
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (points.size < 2) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val pad = 18f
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
        val pad = 18f
        val padTop = 28f
        val chartW = (w - pad * 2f).coerceAtLeast(1f)
        val chartH = (h - padTop - 16f).coerceAtLeast(1f)
        canvas.drawLine(pad, padTop, w - pad, padTop, gridPaint)
        canvas.drawLine(pad, padTop + chartH, w - pad, padTop + chartH, gridPaint)
        if (points.size < 2) return

        fun xFor(i: Int): Float = pad + (i.toFloat() / points.lastIndex) * chartW

        val alts = points.mapNotNull { it.altitudeM }
        if (alts.size >= 2) {
            val minA = alts.minOrNull() ?: 0.0
            val maxA = alts.maxOrNull() ?: (minA + 1.0)
            val spanA = (maxA - minA).coerceAtLeast(5.0)
            val path = Path()
            val fill = Path()
            var started = false
            var lx = pad
            for (i in points.indices) {
                val a = points[i].altitudeM ?: continue
                val x = xFor(i)
                val y = padTop + chartH * (1f - ((a - minA) / spanA).toFloat().coerceIn(0f, 1f) * 0.85f)
                if (!started) {
                    path.moveTo(x, y)
                    fill.moveTo(x, padTop + chartH)
                    fill.lineTo(x, y)
                    started = true
                } else {
                    path.lineTo(x, y)
                    fill.lineTo(x, y)
                }
                lx = x
            }
            if (started) {
                fill.lineTo(lx, padTop + chartH)
                fill.close()
                elevFillPaint.shader = LinearGradient(
                    0f, padTop, 0f, padTop + chartH,
                    Color.parseColor("#3338BDF8"), Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                canvas.drawPath(fill, elevFillPaint)
                canvas.drawPath(path, elevLinePaint)
            }
        }

        val vals = points.map { valueFor(it) }
        val nonNull = vals.filterNotNull()
        if (nonNull.isNotEmpty()) {
            var vMin = nonNull.minOrNull() ?: 0f
            var vMax = nonNull.maxOrNull() ?: 1f
            if (metric == RouteColorMetric.SLOPE || metric == RouteColorMetric.POWER_KW) {
                val b = max(abs(vMin), abs(vMax)).coerceAtLeast(5f)
                vMin = -b
                vMax = b
            }
            val span = (vMax - vMin).coerceAtLeast(0.5f)
            fun yFor(v: Float): Float = padTop + chartH * (1f - ((v - vMin) / span).coerceIn(0f, 1f))
            for (i in 1 until points.size) {
                val p = vals[i - 1] ?: continue
                val c = vals[i] ?: continue
                segPaint.color = RoutePointItem.colorForPoint(points[i], metric)
                canvas.drawLine(xFor(i - 1), yFor(p), xFor(i), yFor(c), segPaint)
            }
            if (selectedIndex in points.indices) {
                val sx = xFor(selectedIndex)
                canvas.drawLine(sx, padTop, sx, padTop + chartH, cursorPaint)
                vals[selectedIndex]?.let { sv ->
                    val sy = yFor(sv)
                    dotInner.color = RoutePointItem.colorForPoint(points[selectedIndex], metric)
                    canvas.drawCircle(sx, sy, 8.5f, dotOuter)
                    canvas.drawCircle(sx, sy, 5.2f, dotInner)
                }
            }
        }
        canvas.drawText("${metric.labelPt} (${metric.legendLow} → ${metric.legendHigh})", pad, 20f, labelPaint)
    }

    private fun valueFor(p: RoutePointItem): Float? = when (metric) {
        RouteColorMetric.CONSUMPTION -> p.kmPerL ?: p.elecKwhPer100Km
        RouteColorMetric.SLOPE -> p.slopePercent
        RouteColorMetric.POWER_KW -> p.powerKw
        RouteColorMetric.SPEED -> p.speedKmh
        RouteColorMetric.SOC -> p.socExactPercent
    }
}
