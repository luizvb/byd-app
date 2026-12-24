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
import kotlin.math.roundToInt

/**
 * Interactive Canvas chart displaying battery SoC, EV/Total autonomy, fuel economy, or 12V
 * voltage over time in the Obsidian luxury theme. Touch or drag to scrub any data point.
 */
class AutonomyHistoryChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var samples: List<AutonomySample> = emptyList()
    private var metric: AutonomyMetric = AutonomyMetric.SOC
    private var selectedIndex: Int = -1
    var onPointSelected: ((AutonomySample) -> Unit)? = null

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E3036")
        strokeWidth = 1.5f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
    }

    private val avgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55CBD5E1")
        strokeWidth = 1.8f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        strokeWidth = 4.0f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E1E2E9")
        strokeWidth = 2.0f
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
        textSize = 24f
    }

    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#75777D")
        textSize = 28f
        textAlign = Paint.Align.CENTER
    }

    fun setData(newSamples: List<AutonomySample>, newMetric: AutonomyMetric) {
        samples = newSamples.sortedBy { it.timestampMs }
        metric = newMetric
        selectedIndex = if (samples.isNotEmpty()) samples.lastIndex else -1
        val accent = Color.parseColor(metric.colorHex)
        linePaint.color = accent
        dotInnerPaint.color = accent
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (samples.size < 2) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val padX = 28f
                val plotW = (width - padX * 2f).coerceAtLeast(1f)
                val ratio = ((event.x - padX) / plotW).coerceIn(0f, 1f)
                val idx = (ratio * samples.lastIndex).roundToInt().coerceIn(0, samples.lastIndex)
                selectedIndex = idx
                invalidate()
                onPointSelected?.invoke(samples[idx])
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

        val padX = 28f
        val padTop = 36f
        val padBottom = 42f
        val plotW = (w - padX * 2f).coerceAtLeast(1f)
        val plotH = (h - padTop - padBottom).coerceAtLeast(1f)

        canvas.drawLine(padX, padTop, w - padX, padTop, gridPaint)
        canvas.drawLine(padX, padTop + plotH / 2f, w - padX, padTop + plotH / 2f, gridPaint)
        canvas.drawLine(padX, padTop + plotH, w - padX, padTop + plotH, gridPaint)

        if (samples.size < 2) {
            canvas.drawText(
                "Aguardando amostras de autonomia do carro",
                w / 2f,
                h / 2f + 8f,
                emptyPaint
            )
            return
        }

        val values = samples.map { it.valueFor(metric) }
        val rawMin = values.minOrNull() ?: 0f
        val rawMax = values.maxOrNull() ?: 100f
        val pad = ((rawMax - rawMin) * 0.14f).coerceAtLeast(
            when (metric) {
                AutonomyMetric.BATTERY_12V -> 0.4f
                AutonomyMetric.SOC -> 5f
                else -> 3f
            }
        )
        val minV = if (metric == AutonomyMetric.BATTERY_12V) rawMin - pad else (rawMin - pad).coerceAtLeast(0f)
        val maxV = rawMax + pad
        val span = (maxV - minV).coerceAtLeast(0.5f)
        val avgV = values.average().toFloat()

        fun xFor(i: Int): Float = padX + (plotW * i) / samples.lastIndex.coerceAtLeast(1)
        fun yFor(v: Float): Float = padTop + plotH * (1f - ((v - minV) / span).coerceIn(0f, 1f))

        // Average dashed line
        val avgY = yFor(avgV)
        canvas.drawLine(padX, avgY, w - padX, avgY, avgPaint)

        val linePath = Path()
        val fillPath = Path()
        var lastX = padX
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

        val accent = Color.parseColor(metric.colorHex)
        val topFill = Color.argb(72, Color.red(accent), Color.green(accent), Color.blue(accent))
        fillPaint.shader = LinearGradient(
            0f, padTop, 0f, padTop + plotH,
            topFill,
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)

        // Top min/max/avg labels
        val ptBr = Locale("pt", "BR")
        val dec = if (metric == AutonomyMetric.BATTERY_12V || metric == AutonomyMetric.CONSUMPTION_KML) 1 else 0
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.color = Color.parseColor("#A9ABB2")
        canvas.drawText(
            "Máx ${"%.${dec}f".format(ptBr, rawMax)} ${metric.unit}  ·  Mín ${"%.${dec}f".format(ptBr, rawMin)} ${metric.unit}",
            padX,
            24f,
            labelPaint
        )
        labelPaint.textAlign = Paint.Align.RIGHT
        labelPaint.color = accent
        canvas.drawText(
            "Média ${"%.${dec}f".format(ptBr, avgV)} ${metric.unit}",
            w - padX,
            24f,
            labelPaint
        )

        // Bottom time range labels
        val fmt = SimpleDateFormat("dd/MM HH:mm", ptBr)
        labelPaint.color = Color.parseColor("#75777D")
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(fmt.format(Date(samples.first().timestampMs)), padX, h - 10f, labelPaint)
        labelPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(fmt.format(Date(samples.last().timestampMs)), w - padX, h - 10f, labelPaint)

        // Cursor + dot
        if (selectedIndex in samples.indices) {
            val sx = xFor(selectedIndex)
            val sy = yFor(values[selectedIndex])
            canvas.drawLine(sx, padTop, sx, padTop + plotH, cursorPaint)
            canvas.drawCircle(sx, sy, 10f, dotOuterPaint)
            canvas.drawCircle(sx, sy, 6.2f, dotInnerPaint)
        }
    }
}
