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
    private val linePath = Path()
    private val fillPath = Path()

    private var drawPoints: List<AutonomyChartPoint> = emptyList()
    private var xs: FloatArray = FloatArray(0)
    private var ys: FloatArray = FloatArray(0)
    private var minV: Float = 0f
    private var maxV: Float = 10f
    private var spanV: Float = 10f
    private var avgV: Float = 0f
    private var avgY: Float = 0f
    private var useTimeAxis: Boolean = false
    private var tStartMs: Long = 0L
    private var tSpanMs: Long = 0L
    private var cachedAccent: Int = Color.parseColor("#FFB95F")
    private var cachedYLabels = arrayOf("", "", "", "")
    private var cachedXLabels = arrayOf("", "", "")
    private var cachedAvgLabel = ""
    private var lastLayoutW = -1
    private var lastLayoutH = -1
    private var geometryDirty = true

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
        cachedAccent = Color.parseColor(metric.accentHex)
        geometryDirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        geometryDirty = true
    }

    /** Largest-Triangle-Three-Buckets downsampling keeping visual peaks and valleys. */
    private fun downsampleLttb(input: List<AutonomyChartPoint>, threshold: Int): List<AutonomyChartPoint> {
        if (input.size <= threshold || threshold < 3) return input
        val out = ArrayList<AutonomyChartPoint>(threshold)
        val bucketSize = (input.size - 2).toDouble() / (threshold - 2).toDouble()
        var a = 0
        out.add(input[a])
        for (i in 0 until threshold - 2) {
            val avgRangeStart = (((i + 1) * bucketSize) + 1).toInt().coerceAtMost(input.size - 1)
            val avgRangeEnd = (((i + 2) * bucketSize) + 1).toInt().coerceAtMost(input.size)
            var avgX = 0.0
            var avgY = 0.0
            val avgCount = (avgRangeEnd - avgRangeStart).coerceAtLeast(1)
            for (j in avgRangeStart until avgRangeEnd) {
                avgX += (input[j].timestampMs ?: j.toLong()).toDouble()
                avgY += input[j].value.toDouble()
            }
            avgX /= avgCount
            avgY /= avgCount

            val rangeOffs = ((i * bucketSize) + 1).toInt()
            val rangeTo = (((i + 1) * bucketSize) + 1).toInt().coerceAtMost(input.size - 1)
            val pointAx = (input[a].timestampMs ?: a.toLong()).toDouble()
            val pointAy = input[a].value.toDouble()

            var maxArea = -1.0
            var nextA = rangeOffs
            for (j in rangeOffs until rangeTo) {
                val px = (input[j].timestampMs ?: j.toLong()).toDouble()
                val py = input[j].value.toDouble()
                val area = kotlin.math.abs((pointAx - avgX) * (py - pointAy) - (pointAx - px) * (avgY - pointAy))
                if (area > maxArea) {
                    maxArea = area
                    nextA = j
                }
            }
            out.add(input[nextA])
            a = nextA
        }
        out.add(input.last())
        return out
    }

    private fun rebuildGeometry(w: Float, h: Float, density: Float) {
        val padLeft = 44f * density
        val padRight = 16f * density
        val padTop = 26f * density
        val padBottom = 26f * density
        val plotW = (w - padLeft - padRight).coerceAtLeast(1f)
        val plotH = (h - padTop - padBottom).coerceAtLeast(1f)

        val maxPts = (plotW / 2f).toInt().coerceIn(64, 420)
        drawPoints = downsampleLttb(points, maxPts)
        if (drawPoints.size < 2) {
            geometryDirty = false
            return
        }

        var rawMin = Float.POSITIVE_INFINITY
        var rawMax = Float.NEGATIVE_INFINITY
        var sum = 0.0
        for (pt in drawPoints) {
            if (pt.value < rawMin) rawMin = pt.value
            if (pt.value > rawMax) rawMax = pt.value
            sum += pt.value
        }
        if (!rawMin.isFinite() || !rawMax.isFinite()) {
            rawMin = 0f; rawMax = 10f
        }
        val minPad = when (metric) {
            AutonomyChartMetric.BATTERY_12V -> 0.35f
            AutonomyChartMetric.SOC -> 6f
            AutonomyChartMetric.TOTAL_RANGE -> 25f
            AutonomyChartMetric.EV_RANGE -> 4f
            AutonomyChartMetric.ELEC_RATE -> 1.5f
            AutonomyChartMetric.ECONOMY -> 1.5f
        }
        val spanPad = ((rawMax - rawMin) * 0.16f).coerceAtLeast(minPad)
        minV = if (metric == AutonomyChartMetric.BATTERY_12V) rawMin - spanPad else (rawMin - spanPad).coerceAtLeast(0f)
        maxV = rawMax + spanPad
        spanV = (maxV - minV).coerceAtLeast(0.5f)
        avgV = (sum / drawPoints.size).toFloat()
        avgY = padTop + plotH * (1f - ((avgV - minV) / spanV).coerceIn(0f, 1f))

        val t0 = drawPoints.first().timestampMs
        val t1 = drawPoints.last().timestampMs
        useTimeAxis = t0 != null && t1 != null && t1 > t0 && drawPoints.all { it.timestampMs != null }
        if (useTimeAxis && t0 != null && t1 != null) {
            tStartMs = t0
            tSpanMs = (t1 - t0).coerceAtLeast(1L)
        } else {
            tStartMs = 0L
            tSpanMs = 0L
        }

        if (xs.size != drawPoints.size) {
            xs = FloatArray(drawPoints.size)
            ys = FloatArray(drawPoints.size)
        }
        val lastIdxF = drawPoints.lastIndex.coerceAtLeast(1).toFloat()
        for (i in drawPoints.indices) {
            val pt = drawPoints[i]
            xs[i] = if (useTimeAxis && pt.timestampMs != null) {
                padLeft + plotW * ((pt.timestampMs - tStartMs).toFloat() / tSpanMs.toFloat()).coerceIn(0f, 1f)
            } else {
                padLeft + (plotW * i) / lastIdxF
            }
            ys[i] = padTop + plotH * (1f - ((pt.value - minV) / spanV).coerceIn(0f, 1f))
        }

        val dec = metric.decimals
        for (row in 0..3) {
            val v = maxV - (spanV * row / 3f)
            cachedYLabels[row] = "%.${dec}f".format(ptBr, v)
        }
        fun fmtX(pt: AutonomyChartPoint, idx: Int): String {
            val ts = pt.timestampMs ?: return pt.label.ifBlank { "#${idx + 1}" }
            return if (tSpanMs > 28L * 3600_000L) timeFmt.format(Date(ts)) else shortTimeFmt.format(Date(ts))
        }
        val midIdx = drawPoints.size / 2
        cachedXLabels[0] = fmtX(drawPoints.first(), 0)
        cachedXLabels[1] = fmtX(drawPoints[midIdx], midIdx)
        cachedXLabels[2] = fmtX(drawPoints.last(), drawPoints.lastIndex)
        cachedAvgLabel = "méd ${"%.${dec}f".format(ptBr, avgV)}"

        linePath.reset()
        fillPath.reset()
        var lastX = xs[0]
        var lastY = ys[0]
        linePath.moveTo(lastX, lastY)
        fillPath.moveTo(lastX, padTop + plotH)
        fillPath.lineTo(lastX, lastY)
        for (idx in 1 until drawPoints.size) {
            val x = xs[idx]
            val y = ys[idx]
            val midX = (lastX + x) * 0.5f
            linePath.cubicTo(midX, lastY, midX, y, x, y)
            fillPath.cubicTo(midX, lastY, midX, y, x, y)
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, padTop + plotH)
        fillPath.close()

        val fillTop = Color.argb(66, Color.red(cachedAccent), Color.green(cachedAccent), Color.blue(cachedAccent))
        fillPaint.shader = LinearGradient(
            0f, padTop, 0f, padTop + plotH,
            fillTop,
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        linePaint.color = cachedAccent
        linePaint.strokeWidth = 2.6f * density
        lineGlowPaint.color = Color.argb(56, Color.red(cachedAccent), Color.green(cachedAccent), Color.blue(cachedAccent))
        lineGlowPaint.strokeWidth = 6.5f * density
        dotInnerPaint.color = cachedAccent
        dotHaloPaint.color = Color.argb(72, Color.red(cachedAccent), Color.green(cachedAccent), Color.blue(cachedAccent))
        tooltipStrokePaint.color = Color.argb(145, Color.red(cachedAccent), Color.green(cachedAccent), Color.blue(cachedAccent))

        lastLayoutW = width
        lastLayoutH = height
        geometryDirty = false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (points.size < 2) return super.onTouchEvent(event)
        val density = resources.displayMetrics.density
        val padLeft = 44f * density
        val padRight = 16f * density
        val plotW = (width - padLeft - padRight).coerceAtLeast(1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isScrubbing = true
                val ratio = ((event.x - padLeft) / plotW).coerceIn(0f, 1f)
                val idx = if (useTimeAxis && tSpanMs > 0L) {
                    val targetTs = tStartMs + (tSpanMs * ratio).toLong()
                    var best = 0
                    var bestDiff = Long.MAX_VALUE
                    for (i in points.indices) {
                        val ts = points[i].timestampMs ?: continue
                        val diff = kotlin.math.abs(ts - targetTs)
                        if (diff < bestDiff) {
                            bestDiff = diff
                            best = i
                        }
                    }
                    best
                } else {
                    (ratio * points.lastIndex).roundToInt().coerceIn(0, points.lastIndex)
                }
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

        if (geometryDirty || lastLayoutW != width || lastLayoutH != height) {
            rebuildGeometry(w, h, density)
        }
        if (drawPoints.size < 2) return

        axisTextPaint.textAlign = Paint.Align.RIGHT
        for (row in 0..3) {
            val y = padTop + plotH * (row / 3f) + 3.2f * density
            canvas.drawText(cachedYLabels[row], padLeft - 8f * density, y, axisTextPaint)
        }

        axisTextPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(cachedXLabels[0], padLeft, h - 7f * density, axisTextPaint)
        axisTextPaint.textAlign = Paint.Align.CENTER
        val midIdx = drawPoints.size / 2
        canvas.drawText(cachedXLabels[1], xs[midIdx], h - 7f * density, axisTextPaint)
        axisTextPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(cachedXLabels[2], w - padRight, h - 7f * density, axisTextPaint)

        canvas.drawLine(padLeft, avgY, w - padRight, avgY, avgLinePaint)
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, lineGlowPaint)
        canvas.drawPath(linePath, linePaint)

        avgBadgeTextPaint.textSize = 9f * density
        val avgTw = avgBadgeTextPaint.measureText(cachedAvgLabel)
        val abL = padLeft + 6f * density
        val abT = (avgY - 14f * density).coerceIn(padTop, maxOf(padTop, padTop + plotH - 16f * density))
        avgRect.set(abL, abT, abL + avgTw + 10f * density, abT + 15f * density)
        canvas.drawRoundRect(avgRect, 8f * density, 8f * density, avgBadgeBgPaint)
        canvas.drawText(cachedAvgLabel, abL + 5f * density, abT + 10.6f * density, avgBadgeTextPaint)

        if (selectedIndex in points.indices) {
            val pt = points[selectedIndex]
            val sx = if (useTimeAxis && pt.timestampMs != null) {
                padLeft + plotW * ((pt.timestampMs - tStartMs).toFloat() / tSpanMs.toFloat()).coerceIn(0f, 1f)
            } else {
                padLeft + (plotW * selectedIndex) / points.lastIndex.coerceAtLeast(1)
            }
            val sy = padTop + plotH * (1f - ((pt.value - minV) / spanV).coerceIn(0f, 1f))
            canvas.drawLine(sx, padTop, sx, padTop + plotH, cursorPaint)
            canvas.drawCircle(sx, sy, 9.5f * density, dotHaloPaint)
            canvas.drawCircle(sx, sy, 5.2f * density, dotOuterPaint)
            canvas.drawCircle(sx, sy, 3.2f * density, dotInnerPaint)

            if (isScrubbing || selectedIndex == points.lastIndex) {
                val valTxt = "${"%.${metric.decimals}f".format(ptBr, pt.value)} ${metric.unitLabel(showKmPerLiter)}"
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

