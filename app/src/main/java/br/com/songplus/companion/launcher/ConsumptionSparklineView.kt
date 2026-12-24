package br.com.songplus.companion.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

import br.com.songplus.companion.ui.ObsidianTokens

/**
 * Smooth glowing consumption sparkline view for real-time km/L (or L/100km / kWh/100km) trends
 * inside the Song Plus DM-i luxury cockpit.
 */
class ConsumptionSparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var samples: List<Float> = listOf(18.5f, 19.2f, 20.4f, 19.8f, 18.9f, 20.1f, 21.0f, 19.2f)
    private val linePath = Path()
    private val fillPath = Path()
    private var lastGradientHeight = -1f

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ObsidianTokens.PRIMARY
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val avgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ObsidianTokens.withAlpha(ObsidianTokens.ON_SURFACE_VARIANT, 0x55)
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ObsidianTokens.PRIMARY
        style = Paint.Style.FILL
    }

    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ObsidianTokens.withAlpha(ObsidianTokens.PRIMARY, 0x44)
        style = Paint.Style.FILL
    }

    fun setSamples(values: List<Float>) {
        if (values.size >= 2 && values != samples) {
            samples = values
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 8f || h <= 8f || samples.size < 2) return

        val padX = 10f
        val padTop = 10f
        val padBottom = 10f
        val plotW = w - padX * 2f
        val plotH = h - padTop - padBottom

        val minV = (samples.minOrNull() ?: 0f) - 1.5f
        val maxV = (samples.maxOrNull() ?: 25f) + 1.5f
        val span = (maxV - minV).coerceAtLeast(1f)

        val avgV = samples.average().toFloat()
        val avgY = padTop + plotH * (1f - ((avgV - minV) / span).coerceIn(0f, 1f))
        canvas.drawLine(padX, avgY, w - padX, avgY, avgPaint)

        linePath.reset()
        fillPath.reset()
        var lastX = padX
        var lastY = padTop + plotH * 0.5f

        samples.forEachIndexed { idx, v ->
            val x = padX + (plotW * idx) / (samples.size - 1).coerceAtLeast(1)
            val y = padTop + plotH * (1f - ((v - minV) / span).coerceIn(0f, 1f))
            if (idx == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h - padBottom)
                fillPath.lineTo(x, y)
            } else {
                val midX = (lastX + x) * 0.5f
                linePath.cubicTo(midX, lastY, midX, y, x, y)
                fillPath.cubicTo(midX, lastY, midX, y, x, y)
            }
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, h - padBottom)
        fillPath.close()

        if (lastGradientHeight != h) {
            lastGradientHeight = h
            fillPaint.shader = LinearGradient(
                0f, padTop, 0f, h - padBottom,
                ObsidianTokens.withAlpha(ObsidianTokens.PRIMARY, 0x48),
                ObsidianTokens.withAlpha(ObsidianTokens.SURFACE, 0x00),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)

        // Glowing current-value endpoint
        canvas.drawCircle(lastX, lastY, 8.5f, dotHaloPaint)
        canvas.drawCircle(lastX, lastY, 4.2f, dotPaint)
    }
}
