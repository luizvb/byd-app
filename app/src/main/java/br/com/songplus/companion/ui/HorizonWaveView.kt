package br.com.songplus.companion.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/**
 * Full-width animated dual-wave visualizer for the "Horizonte Acústico" Gemini Live HUD.
 *
 * Matches the layered aurora (`#38BDF8`) and mint (`#2DD4BF`) horizon waves from the
 * full-bleed voice concept, reacting smoothly to microphone input level and live AI state.
 */
class HorizonWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class WaveMode {
        CALM,
        LISTENING,
        THINKING,
        SPEAKING,
        ERROR
    }

    private val density = resources.displayMetrics.density
    private val backPath = Path()
    private val backStrokePath = Path()
    private val frontPath = Path()
    private val frontStrokePath = Path()

    private val backFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(62, 0x38, 0xBD, 0xF8) // #38BDF8 @ 24%
    }
    private val backGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(46, 0x38, 0xBD, 0xF8)
    }
    private val backStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#38BDF8")
    }
    private val frontFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(72, 0x2D, 0xD4, 0xBF) // #2DD4BF @ 28%
    }
    private val frontStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = Color.argb(96, 0x2D, 0xD4, 0xBF)
    }

    private var mode: WaveMode = WaveMode.LISTENING
    private var targetMicLevel: Float = 0f
    private var smoothedMicLevel: Float = 0f
    private var phaseRad: Float = 0.65f
    private var currentAmp: Float = 1f
    private var currentSpeed: Float = 1.75f
    private var lastFrameMs: Long = 0L
    private var running: Boolean = false
    private var staticPreview: Boolean = false

    fun setWaveMode(newMode: WaveMode) {
        if (mode == newMode) return
        mode = newMode
        if (newMode == WaveMode.ERROR) {
            backFillPaint.color = Color.argb(54, 0xFB, 0x71, 0x85)
            backGlowPaint.color = Color.argb(38, 0xFB, 0x71, 0x85)
            backStrokePaint.color = Color.parseColor("#FB7185")
            frontFillPaint.color = Color.argb(42, 0x38, 0xBD, 0xF8)
            frontStrokePaint.color = Color.argb(70, 0x38, 0xBD, 0xF8)
        } else {
            backFillPaint.color = Color.argb(62, 0x38, 0xBD, 0xF8)
            backGlowPaint.color = Color.argb(46, 0x38, 0xBD, 0xF8)
            backStrokePaint.color = Color.parseColor("#38BDF8")
            frontFillPaint.color = Color.argb(72, 0x2D, 0xD4, 0xBF)
            frontStrokePaint.color = Color.argb(96, 0x2D, 0xD4, 0xBF)
        }
        invalidate()
    }

    fun setAudioLevel(level: Float) {
        targetMicLevel = level.coerceIn(0f, 1f)
    }

    /** Freezes the wave at a specific phase for deterministic screenshot previews. */
    fun setStaticPreview(phase: Float, amp: Float = 1f) {
        staticPreview = true
        running = false
        phaseRad = phase
        currentAmp = amp
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!staticPreview) {
            running = true
            lastFrameMs = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (running && !staticPreview && visibility == VISIBLE) {
            val now = SystemClock.uptimeMillis()
            val dt = ((now - lastFrameMs).coerceIn(0L, 64L)) / 1000f
            lastFrameMs = now

            smoothedMicLevel += (targetMicLevel - smoothedMicLevel) * (dt * 10f).coerceIn(0.08f, 0.45f)

            val (targetSpeed, targetAmp) = when (mode) {
                WaveMode.CALM -> 1.15f to 0.72f
                WaveMode.LISTENING -> (1.7f + smoothedMicLevel * 2.2f) to (0.85f + smoothedMicLevel * 0.95f)
                WaveMode.THINKING -> 2.85f to 1.05f
                WaveMode.SPEAKING -> 5.2f to 1.38f
                WaveMode.ERROR -> 0.85f to 0.42f
            }

            currentSpeed += (targetSpeed - currentSpeed) * (dt * 6f).coerceIn(0.05f, 0.35f)
            currentAmp += (targetAmp - currentAmp) * (dt * 7f).coerceIn(0.05f, 0.35f)
            phaseRad += currentSpeed * dt
            if (phaseRad > (PI * 200.0).toFloat()) {
                phaseRad -= (PI * 200.0).toFloat()
            }
        }

        val steps = 84
        val stepX = w / steps

        val backBaseY = h * 0.50f
        val backPrimaryAmp = h * 0.17f * currentAmp
        val backSecondaryAmp = h * (if (mode == WaveMode.SPEAKING) 0.085f else 0.045f) * currentAmp

        val frontBaseY = h * 0.68f
        val frontPrimaryAmp = h * 0.13f * currentAmp
        val frontSecondaryAmp = h * (if (mode == WaveMode.SPEAKING) 0.065f else 0.032f) * currentAmp

        backPath.reset()
        backStrokePath.reset()
        frontPath.reset()
        frontStrokePath.reset()

        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = i * stepX

            // Gentle edge taper on speaking/thinking so crests stay elegant across 1280dp
            val backEnv = 0.88f + 0.12f * sin(t * PI).toFloat()
            val yBack = (
                backBaseY +
                    sin(t * 2.85 * PI * 2.0 + phaseRad) * backPrimaryAmp * backEnv +
                    sin(t * 1.4 * PI * 2.0 - phaseRad * 0.65 + 0.8) * backSecondaryAmp
                ).toFloat().coerceIn(h * 0.08f, h * 0.90f)

            val yFront = (
                frontBaseY +
                    sin(t * 2.25 * PI * 2.0 - phaseRad * 0.82 + 1.9) * frontPrimaryAmp +
                    sin(t * 4.1 * PI * 2.0 + phaseRad * 1.15) * frontSecondaryAmp
                ).toFloat().coerceIn(h * 0.24f, h * 0.95f)

            if (i == 0) {
                backPath.moveTo(x, h)
                backPath.lineTo(x, yBack)
                backStrokePath.moveTo(x, yBack)
                frontPath.moveTo(x, h)
                frontPath.lineTo(x, yFront)
                frontStrokePath.moveTo(x, yFront)
            } else {
                backPath.lineTo(x, yBack)
                backStrokePath.lineTo(x, yBack)
                frontPath.lineTo(x, yFront)
                frontStrokePath.lineTo(x, yFront)
            }
        }

        backPath.lineTo(w, h)
        backPath.close()
        frontPath.lineTo(w, h)
        frontPath.close()

        canvas.drawPath(backPath, backFillPaint)
        canvas.drawPath(frontPath, frontFillPaint)
        canvas.drawPath(frontStrokePath, frontStrokePaint)
        canvas.drawPath(backStrokePath, backGlowPaint)
        canvas.drawPath(backStrokePath, backStrokePaint)

        if (running && !staticPreview && visibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }
}
