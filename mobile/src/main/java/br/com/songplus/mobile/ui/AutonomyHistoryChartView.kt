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
import br.com.songplus.mobile.data.AutonomyMetric
import br.com.songplus.mobile.data.AutonomySample
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Interactive Canvas chart displaying battery SoC, EV/Total autonomy, fuel economy, or 12V
 * voltage over time in the Obsidian luxury theme. Touch or drag to scrub any data point.
 * Uses dp/sp scaling, zero per-frame allocations in onDraw(), LTTB downsampling, and a
 * time-proportional X-axis.
 */
class AutonomyHistoryChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * scaledDensity

    private val ptBr = Locale("pt", "BR")
    private val timeFmt = SimpleDateFormat("dd/MM HH:mm", ptBr)

    private var samples: List<AutonomySample> = emptyList()
    private var drawSamples: List<AutonomySample> = emptyList()
    private var metric: AutonomyMetric = AutonomyMetric.SOC
    private var selectedIndex: Int = -1
    var onPointSelected: ((AutonomySample) -> Unit)? = null

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E3036")
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(4f)), 0f)
    }

    private val avgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55CBD5E1")
        strokeWidth = dp(1.2f)
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(5f)), 0f)
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        strokeWidth = dp(2.4f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E1E2E9")
        strokeWidth = dp(1.2f)
        style = Paint.Style.STROKE
    }

    private val dotOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E1E2E9")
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
        textSize = sp(12f)
        textAlign = Paint.Align.CENTER
    }

    private val linePath = Path()
    private val fillPath = Path()
    private var minV = 0f
    private var maxV = 100f
    private var spanV = 100f
    private var avgY = 0f
    private var tStartMs = 0L
    private var tSpanMs = 1L
    private var cachedAccent = Color.parseColor("#38BDF8")
    private var cachedTopLeft = ""
    private var cachedTopRight = ""
    private var cachedStartLabel = ""
    private var cachedEndLabel = ""
    private var lastW = -1
    private var lastH = -1
    private var geometryDirty = true

    fun setData(newSamples: List<AutonomySample>, newMetric: AutonomyMetric) {
        samples = newSamples.sortedBy { it.timestampMs }
        metric = newMetric
        selectedIndex = if (samples.isNotEmpty()) samples.lastIndex else -1
        cachedAccent = Color.parseColor(metric.colorHex)
        linePaint.color = cachedAccent
        dotInnerPaint.color = cachedAccent
        geometryDirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        geometryDirty = true
    }

    private fun downsampleLttb(input: List<AutonomySample>, threshold: Int): List<AutonomySample> {
        if (input.size <= threshold || threshold < 3) return input
        val out = ArrayList<AutonomySample>(threshold)
        val bucketSize = (input.size - 2).toDouble() / (threshold - 2).toDouble()
        var a = 0
        out.add(input[a])
        for (i in 0 until threshold - 2) {
            val avgRangeStart = (((i + 1) * bucketSize) + 1).toInt().coerceAtMost(input.size - 1)
            val avgRangeEnd = (((i + 2) * bucketSize) + 1).toInt().coerceAtMost(input.size)
            var avgX = 0.0
            var avgY = 0.0
            val count = (avgRangeEnd - avgRangeStart).coerceAtLeast(1)
            for (j in avgRangeStart until avgRangeEnd) {
                avgX += input[j].timestampMs.toDouble()
                avgY += input[j].valueFor(metric).toDouble()
            }
            avgX /= count
            avgY /= count

            val rangeOffs = ((i * bucketSize) + 1).toInt()
            val rangeTo = (((i + 1) * bucketSize) + 1).toInt().coerceAtMost(input.size - 1)
            val pointAx = input[a].timestampMs.toDouble()
            val pointAy = input[a].valueFor(metric).toDouble()
            var maxArea = -1.0
            var nextA = rangeOffs
            for (j in rangeOffs until rangeTo) {
                val px = input[j].timestampMs.toDouble()
                val py = input[j].valueFor(metric).toDouble()
                val area = abs((pointAx - avgX) * (py - pointAy) - (pointAx - px) * (avgY - pointAy))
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

    private fun rebuildGeometry(w: Float, h: Float) {
        val padX = dp(12f)
        val padTop = dp(20f)
        val padBottom = dp(20f)
        val plotW = (w - padX * 2f).coerceAtLeast(1f)
        val plotH = (h - padTop - padBottom).coerceAtLeast(1f)

        val maxPts = (plotW / 2f).toInt().coerceIn(48, 360)
        drawSamples = downsampleLttb(samples, maxPts)
        if (drawSamples.size < 2) {
            geometryDirty = false
            return
        }

        var rawMin = Float.POSITIVE_INFINITY
        var rawMax = Float.NEGATIVE_INFINITY
        var sum = 0.0
        for (s in drawSamples) {
            val v = s.valueFor(metric)
            if (v < rawMin) rawMin = v
            if (v > rawMax) rawMax = v
            sum += v
        }
        val pad = ((rawMax - rawMin) * 0.14f).coerceAtLeast(
            when (metric) {
                AutonomyMetric.BATTERY_12V -> 0.4f
                AutonomyMetric.SOC -> 5f
                else -> 3f
            }
        )
        minV = if (metric == AutonomyMetric.BATTERY_12V) rawMin - pad else (rawMin - pad).coerceAtLeast(0f)
        maxV = rawMax + pad
        spanV = (maxV - minV).coerceAtLeast(0.5f)
        val avgV = (sum / drawSamples.size).toFloat()
        avgY = padTop + plotH * (1f - ((avgV - minV) / spanV).coerceIn(0f, 1f))

        tStartMs = drawSamples.first().timestampMs
        tSpanMs = (drawSamples.last().timestampMs - tStartMs).coerceAtLeast(1L)

        fun xForTs(ts: Long): Float = padX + plotW * ((ts - tStartMs).toFloat() / tSpanMs.toFloat()).coerceIn(0f, 1f)
        fun yForV(v: Float): Float = padTop + plotH * (1f - ((v - minV) / spanV).coerceIn(0f, 1f))

        linePath.reset()
        fillPath.reset()
        var lastX = xForTs(drawSamples[0].timestampMs)
        var lastY = yForV(drawSamples[0].valueFor(metric))
        linePath.moveTo(lastX, lastY)
        fillPath.moveTo(lastX, padTop + plotH)
        fillPath.lineTo(lastX, lastY)
        for (i in 1 until drawSamples.size) {
            val s = drawSamples[i]
            val x = xForTs(s.timestampMs)
            val y = yForV(s.valueFor(metric))
            val midX = (lastX + x) * 0.5f
            linePath.cubicTo(midX, lastY, midX, y, x, y)
            fillPath.cubicTo(midX, lastY, midX, y, x, y)
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, padTop + plotH)
        fillPath.close()

        val topFill = Color.argb(72, Color.red(cachedAccent), Color.green(cachedAccent), Color.blue(cachedAccent))
        fillPaint.shader = LinearGradient(
            0f, padTop, 0f, padTop + plotH,
            topFill, Color.TRANSPARENT, Shader.TileMode.CLAMP
        )

        val dec = if (metric == AutonomyMetric.BATTERY_12V || metric == AutonomyMetric.CONSUMPTION_KML) 1 else 0
        cachedTopLeft = "Máx ${"%.${dec}f".format(ptBr, rawMax)} ${metric.unit}  ·  Mín ${"%.${dec}f".format(ptBr, rawMin)} ${metric.unit}"
        cachedTopRight = "Média ${"%.${dec}f".format(ptBr, avgV)} ${metric.unit}"
        cachedStartLabel = timeFmt.format(Date(samples.first().timestampMs))
        cachedEndLabel = timeFmt.format(Date(samples.last().timestampMs))
        lastW = width; lastH = height; geometryDirty = false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (samples.size < 2) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val padX = dp(12f)
                val plotW = (width - padX * 2f).coerceAtLeast(1f)
                val ratio = ((event.x - padX) / plotW).coerceIn(0f, 1f)
                val targetTs = tStartMs + (tSpanMs * ratio).toLong()
                var best = 0
                var bestDiff = Long.MAX_VALUE
                for (i in samples.indices) {
                    val diff = abs(samples[i].timestampMs - targetTs)
                    if (diff < bestDiff) {
                        bestDiff = diff
                        best = i
                    }
                }
                selectedIndex = best
                invalidate()
                onPointSelected?.invoke(samples[best])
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

        val padX = dp(12f)
        val padTop = dp(20f)
        val padBottom = dp(20f)
        val plotW = (w - padX * 2f).coerceAtLeast(1f)
        val plotH = (h - padTop - padBottom).coerceAtLeast(1f)

        canvas.drawLine(padX, padTop, w - padX, padTop, gridPaint)
        canvas.drawLine(padX, padTop + plotH / 2f, w - padX, padTop + plotH / 2f, gridPaint)
        canvas.drawLine(padX, padTop + plotH, w - padX, padTop + plotH, gridPaint)

        if (samples.size < 2) {
            canvas.drawText(
                "Aguardando amostras de autonomia do carro",
                w / 2f,
                h / 2f + dp(4f),
                emptyPaint
            )
            return
        }

        if (geometryDirty || lastLayoutWInvalid()) {
            rebuildGeometry(w, h)
        }
        if (drawSamples.size < 2) return

        canvas.drawLine(padX, avgY, w - padX, avgY, avgPaint)
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)

        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.color = Color.parseColor("#A9ABB2")
        canvas.drawText(cachedTopLeft, padX, dp(13f), labelPaint)
        labelPaint.textAlign = Paint.Align.RIGHT
        labelPaint.color = cachedAccent
        canvas.drawText(cachedTopRight, w - padX, dp(13f), labelPaint)

        labelPaint.color = Color.parseColor("#75777D")
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(cachedStartLabel, padX, h - dp(5f), labelPaint)
        labelPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(cachedEndLabel, w - padX, h - dp(5f), labelPaint)

        if (selectedIndex in samples.indices) {
            val s = samples[selectedIndex]
            val sx = padX + plotW * ((s.timestampMs - tStartMs).toFloat() / tSpanMs.toFloat()).coerceIn(0f, 1f)
            val sy = padTop + plotH * (1f - ((s.valueFor(metric) - minV) / spanV).coerceIn(0f, 1f))
            canvas.drawLine(sx, padTop, sx, padTop + plotH, cursorPaint)
            canvas.drawCircle(sx, sy, dp(5.5f), dotOuterPaint)
            canvas.drawCircle(sx, sy, dp(3.4f), dotInnerPaint)
        }
    }

    private fun lastLayoutWInvalid(): Boolean = lastW != width || lastH != height
}

