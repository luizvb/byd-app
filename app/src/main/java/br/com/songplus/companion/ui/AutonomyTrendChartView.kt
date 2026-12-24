package br.com.songplus.companion.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

enum class AutonomyChartMetric(
    val shortLabel: String,
    val accentHex: String,
    val decimals: Int
) {
    ECONOMY("km/L", "#FFB95F", 1),
    TOTAL_RANGE("Total km", "#E1E2E9", 0),
    EV_RANGE("EV km", "#38BDF8", 0),
    SOC("SoC %", "#22D3EE", 0),
    ELEC_RATE("kWh/100", "#4EDEA3", 1),
    BATTERY_12V("12V", "#A78BFA", 1);

    fun unitLabel(showKmPerLiter: Boolean): String = when (this) {
        ECONOMY -> if (showKmPerLiter) "km/L" else "L/100"
        TOTAL_RANGE -> "km"
        EV_RANGE -> "km"
        SOC -> "%"
        ELEC_RATE -> "kWh/100"
        BATTERY_12V -> "V"
    }

    fun chipLabel(showKmPerLiter: Boolean): String = when (this) {
        ECONOMY -> if (showKmPerLiter) "km/L" else "L/100"
        else -> shortLabel
    }
}

data class AutonomyChartPoint(
    val timestampMs: Long?,
    val value: Float,
    val label: String,
    val subLabel: String = ""
)

/**
 * Interactive Obsidian precision trend chart for the dedicated Autonomy & Consumption page.
 * Supports touch/drag scrubbing with a floating tooltip pill, dashed average line, gradient area,
 * and automatic unit formatting.
 */
class AutonomyTrendChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val ptBr = Locale("pt", "BR")
    private val timeFmt = SimpleDateFormat("dd/MM HH:mm", ptBr)
    private val shortTimeFmt = SimpleDateFormat("HH:mm", ptBr)

    private var points: List<AutonomyChartPoint> = emptyList()
    private var metric: AutonomyChartMetric = AutonomyChartMetric.ECONOMY
    private var showKmPerLiter: Boolean = true
    private var selectedIndex: Int = -1
    private var isScrubbing: Boolean = false

    var onPointSelected: ((AutonomyChartPoint?, Int) -> Unit)? = null

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#18FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1f
        pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
    }

    private val avgLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66CBD5E1")
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
        pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
    }

    private val lineGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88E2E8F0")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }

    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E1E2E9")
        style = Paint.Style.FILL
    }

    private val dotInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#75777D")
    }

    private val avgBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D8151D2B")
        style = Paint.Style.FILL
    }

    private val avgBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A9ABB2")
        isFakeBoldText = true
    }

    private val tooltipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F0111827")
        style = Paint.Style.FILL
    }

    private val tooltipStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.3f
    }

    private val tooltipValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E1E2E9")
        isFakeBoldText = true
    }

    private val tooltipSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A9ABB2")
    }

    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#75777D")
        textAlign = Paint.Align.CENTER
    }

    private val tooltipRect = RectF()
    private val avgRect = RectF()

    fun applyPalette(p: HmiPalette) {
        axisTextPaint.color = p.outline
        emptyPaint.color = p.outline
        dotOuterPaint.color = p.onSurface
        avgBadgeBgPaint.color = ObsidianTokens.withAlpha(p.modalBg, 0xDF)
        avgBadgeTextPaint.color = p.onSurfaceVariant
        tooltipBgPaint.color = ObsidianTokens.withAlpha(p.modalBg, 0xF2)
        tooltipValuePaint.color = p.onSurface
        tooltipSubPaint.color = p.onSurfaceVariant
        gridPaint.color = if (p.isOcean) ObsidianTokens.OCEAN_BORDER_SUBTLE else Color.parseColor("#18FFFFFF")
        invalidate()
    }

    fun setData(
        newPoints: List<AutonomyChartPoint>,
        newMetric: AutonomyChartMetric,
        kmPerLiterUnit: Boolean
    ) {
        points = newPoints
        metric = newMetric
        showKmPerLiter = kmPerLiterUnit
        selectedIndex = if (points.isNotEmpty()) points.lastIndex else -1
        isScrubbing = false
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (points.size < 2) return super.onTouchEvent(event)
        val density = resources.displayMetrics.density
        val padLeft = 42f * density
        val padRight = 14f * density
        val plotW = (width - padLeft - padRight).coerceAtLeast(1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isScrubbing = true
                val ratio = ((event.x - padLeft) / plotW).coerceIn(0f, 1f)
                val idx = (ratio * points.lastIndex).roundToInt().coerceIn(0, points.lastIndex)
                if (idx != selectedIndex || event.actionMasked == MotionEvent.ACTION_DOWN) {
                    selectedIndex = idx
                    onPointSelected?.invoke(points[idx], idx)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isScrubbing = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 20f || h <= 20f) return

        val density = resources.displayMetrics.density
        val padLeft = 44f * density
        val padRight = 16f * density
        val padTop = 26f * density
        val padBottom = 26f * density
        val plotW = (w - padLeft - padRight).coerceAtLeast(1f)
        val plotH = (h - padTop - padBottom).coerceAtLeast(1f)

        axisTextPaint.textSize = 9.5f * density
        emptyPaint.textSize = 12f * density

        // Subtle horizontal dashed gridlines
        for (row in 0..3) {
            val y = padTop + plotH * (row / 3f)
            canvas.drawLine(padLeft, y, w - padRight, y, gridPaint)
        }

        if (points.size < 2) {
            canvas.drawText(
                "Aguardando amostras de telemetria para traçar o gráfico",
                padLeft + plotW * 0.5f,
                padTop + plotH * 0.5f + 4f * density,
                emptyPaint
            )
            return
        }

        val values = points.map { it.value }
        val rawMin = values.minOrNull() ?: 0f
        val rawMax = values.maxOrNull() ?: 10f
        val minPad = when (metric) {
            AutonomyChartMetric.BATTERY_12V -> 0.35f
            AutonomyChartMetric.SOC -> 6f
            AutonomyChartMetric.TOTAL_RANGE -> 25f
            AutonomyChartMetric.EV_RANGE -> 4f
            AutonomyChartMetric.ELEC_RATE -> 1.5f
            AutonomyChartMetric.ECONOMY -> 1.5f
        }
        val spanPad = ((rawMax - rawMin) * 0.16f).coerceAtLeast(minPad)
        val minV = if (metric == AutonomyChartMetric.BATTERY_12V) rawMin - spanPad else (rawMin - spanPad).coerceAtLeast(0f)
        val maxV = rawMax + spanPad
        val span = (maxV - minV).coerceAtLeast(0.5f)
        val avgV = values.average().toFloat()

        fun xFor(idx: Int): Float = padLeft + (plotW * idx) / points.lastIndex.coerceAtLeast(1)
        fun yFor(v: Float): Float = padTop + plotH * (1f - ((v - minV) / span).coerceIn(0f, 1f))

        // Y-axis tick labels
        axisTextPaint.textAlign = Paint.Align.RIGHT
        val dec = metric.decimals
        for (row in 0..3) {
            val v = maxV - (span * row / 3f)
            val y = padTop + plotH * (row / 3f) + 3.2f * density
            canvas.drawText("%.${dec}f".format(ptBr, v), padLeft - 8f * density, y, axisTextPaint)
        }

        // X-axis first, middle, last labels
        val spanMs = run {
            val t0 = points.first().timestampMs
            val t1 = points.last().timestampMs
            if (t0 != null && t1 != null) (t1 - t0).coerceAtLeast(0L) else 0L
        }
        fun xLabel(pt: AutonomyChartPoint, idx: Int): String {
            val ts = pt.timestampMs ?: return pt.label.ifBlank { "#${idx + 1}" }
            return if (spanMs > 28L * 3600_000L) timeFmt.format(Date(ts)) else shortTimeFmt.format(Date(ts))
        }
        axisTextPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(xLabel(points.first(), 0), padLeft, h - 7f * density, axisTextPaint)
        axisTextPaint.textAlign = Paint.Align.CENTER
        val midIdx = points.size / 2
        canvas.drawText(xLabel(points[midIdx], midIdx), xFor(midIdx), h - 7f * density, axisTextPaint)
        axisTextPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(xLabel(points.last(), points.lastIndex), w - padRight, h - 7f * density, axisTextPaint)

        // Average dashed reference line
        val avgY = yFor(avgV)
        canvas.drawLine(padLeft, avgY, w - padRight, avgY, avgLinePaint)

        val accent = Color.parseColor(metric.accentHex)
        linePaint.color = accent
        linePaint.strokeWidth = 2.6f * density
        lineGlowPaint.color = Color.argb(56, Color.red(accent), Color.green(accent), Color.blue(accent))
        lineGlowPaint.strokeWidth = 6.5f * density
        dotInnerPaint.color = accent
        dotHaloPaint.color = Color.argb(72, Color.red(accent), Color.green(accent), Color.blue(accent))
        tooltipStrokePaint.color = Color.argb(145, Color.red(accent), Color.green(accent), Color.blue(accent))

        // Smooth cubic-bezier curve & gradient area
        val linePath = Path()
        val fillPath = Path()
        var lastX = padLeft
        var lastY = yFor(values[0])
        values.forEachIndexed { idx, v ->
            val x = xFor(idx)
            val y = yFor(v)
            if (idx == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, padTop + plotH)
                fillPath.lineTo(x, y)
            } else {
                val midX = (lastX + x) * 0.5f
                linePath.cubicTo(midX, lastY, midX, y, x, y)
                fillPath.cubicTo(midX, lastY, midX, y, x, y)
            }
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, padTop + plotH)
        fillPath.close()

        val fillTop = Color.argb(66, Color.red(accent), Color.green(accent), Color.blue(accent))
        fillPaint.shader = LinearGradient(
            0f, padTop, 0f, padTop + plotH,
            fillTop,
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, lineGlowPaint)
        canvas.drawPath(linePath, linePaint)

        // Small "Média" pill on left side of average line
        avgBadgeTextPaint.textSize = 9f * density
        val avgTxt = "méd ${"%.${dec}f".format(ptBr, avgV)}"
        val avgTw = avgBadgeTextPaint.measureText(avgTxt)
        val abL = padLeft + 6f * density
        val abT = (avgY - 14f * density).coerceIn(padTop, maxOf(padTop, padTop + plotH - 16f * density))
        avgRect.set(abL, abT, abL + avgTw + 10f * density, abT + 15f * density)
        canvas.drawRoundRect(avgRect, 8f * density, 8f * density, avgBadgeBgPaint)
        canvas.drawText(avgTxt, abL + 5f * density, abT + 10.6f * density, avgBadgeTextPaint)

        // Active marker & cursor
        if (selectedIndex in points.indices) {
            val sx = xFor(selectedIndex)
            val sy = yFor(values[selectedIndex])
            canvas.drawLine(sx, padTop, sx, padTop + plotH, cursorPaint)
            canvas.drawCircle(sx, sy, 9.5f * density, dotHaloPaint)
            canvas.drawCircle(sx, sy, 5.2f * density, dotOuterPaint)
            canvas.drawCircle(sx, sy, 3.2f * density, dotInnerPaint)

            if (isScrubbing || selectedIndex == points.lastIndex) {
                val pt = points[selectedIndex]
                val valTxt = "${"%.${dec}f".format(ptBr, pt.value)} ${metric.unitLabel(showKmPerLiter)}"
                val subTxt = pt.subLabel.ifBlank { pt.label }
                tooltipValuePaint.textSize = 10.5f * density
                tooltipSubPaint.textSize = 8.8f * density
                val tw = maxOf(tooltipValuePaint.measureText(valTxt), tooltipSubPaint.measureText(subTxt)) + 16f * density
                val th = if (subTxt.isNotBlank()) 31f * density else 20f * density
                val preferredLeft = if (sx > padLeft + plotW * 0.72f) sx - tw - 12f * density else sx - tw * 0.5f
                val tx = preferredLeft.coerceIn(padLeft, maxOf(padLeft, w - padRight - tw))
                val ty = if (sy - th - 12f * density >= 2f * density) {
                    sy - th - 12f * density
                } else {
                    (sy + 12f * density).coerceAtMost(padTop + plotH - th)
                }
                tooltipRect.set(tx, ty, tx + tw, ty + th)
                canvas.drawRoundRect(tooltipRect, 8f * density, 8f * density, tooltipBgPaint)
                canvas.drawRoundRect(tooltipRect, 8f * density, 8f * density, tooltipStrokePaint)
                canvas.drawText(valTxt, tx + 8f * density, ty + 13.5f * density, tooltipValuePaint)
                if (subTxt.isNotBlank()) {
                    canvas.drawText(subTxt, tx + 8f * density, ty + 25f * density, tooltipSubPaint)
                }
            }
        }
    }
}
