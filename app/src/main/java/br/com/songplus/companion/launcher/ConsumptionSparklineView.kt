package br.com.songplus.companion.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import br.com.songplus.companion.ui.HmiFonts
import br.com.songplus.companion.ui.ObsidianTokens

/**
 * Flat, glare-free consumption sparkline aligned with DESIGN.md (no radial glow/halos,
 * dp-scaled strokes, and honest empty/placeholder state when real samples are missing).
 */
class ConsumptionSparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var samples: List<Float> = emptyList()
    private val linePath = Path()
    private val fillPath = Path()

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ObsidianTokens.PRIMARY
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ObsidianTokens.withAlpha(ObsidianTokens.PRIMARY, 0x1E)
        style = Paint.Style.FILL
    }

    private val avgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ObsidianTokens.withAlpha(ObsidianTokens.ON_SURFACE_VARIANT, 0x66)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ObsidianTokens.PRIMARY
        style = Paint.Style.FILL
    }

    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ObsidianTokens.ON_SURFACE_VARIANT
        textSize = 11.5f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        typeface = HmiFonts.SANS_MEDIUM
    }

    fun applyPalette(primaryColor: Int, mutedColor: Int) {
        linePaint.color = primaryColor
        fillPaint.color = ObsidianTokens.withAlpha(primaryColor, 0x1E)
        dotPaint.color = primaryColor
        avgPaint.color = ObsidianTokens.withAlpha(mutedColor, 0x66)
        emptyPaint.color = mutedColor
        invalidate()
    }

    fun setSamples(values: List<Float>) {
        val cleaned = values.filter { it.isFinite() && it > 0f }
        if (cleaned != samples) {
            samples = cleaned
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= dp(6f) || h <= dp(6f)) return

        val padX = dp(6f)
        val padTop = dp(6f)
        val padBottom = dp(6f)

        if (samples.size < 2) {
            canvas.drawLine(padX, h * 0.5f, w - padX, h * 0.5f, avgPaint)
            val textY = h * 0.5f - (emptyPaint.descent() + emptyPaint.ascent()) * 0.5f
            canvas.drawText("Aguardando histórico real", w * 0.5f, textY, emptyPaint)
            return
        }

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

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
        canvas.drawCircle(lastX, lastY, dp(3.5f), dotPaint)
    }
}
