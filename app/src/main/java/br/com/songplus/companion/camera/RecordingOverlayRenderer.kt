package br.com.songplus.companion.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import br.com.songplus.companion.data.VehicleSnapshot
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Snapshot of vehicle telemetry burned directly into recorded video frames and echoed by the live HUD.
 */
data class RecordingTelemetry(
    val timestampMs: Long = System.currentTimeMillis(),
    val fuelRangeKm: Int? = null,
    val evRangeKm: Int? = null,
    val socPercent: Int? = null,
    val hasAudio: Boolean = false
)

/**
 * Renders a sleek translucent telemetry HUD bar directly onto the bottom strip of an NV21 frame
 * before encoding to H.264. Rasterization runs only when the formatted text changes (~1 Hz),
 * keeping per-frame CPU work to a tight YUV alpha blend over the bottom ~5.5% of the frame.
 *
 * Not thread-safe: invoke [applyToNv21] and [release] from the single recording worker thread.
 */
class RecordingOverlayRenderer {

    private var cachedKey: String? = null
    private var cachedWidth: Int = 0
    private var cachedStripH: Int = 0
    private var bitmap: Bitmap? = null
    private var pixels: IntArray? = null
    private var stripY: IntArray? = null
    private var stripA: IntArray? = null
    private var stripU: IntArray? = null
    private var stripV: IntArray? = null
    private var stripUvA: IntArray? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(188, 11, 18, 32)
        style = Paint.Style.FILL
    }
    private val accentLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(115, 56, 189, 248)
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        color = Color.rgb(248, 250, 252)
        setShadowLayer(2f, 0f, 1f, Color.argb(210, 0, 0, 0))
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val sepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        color = Color.argb(135, 148, 163, 184)
    }

    /** Burns the telemetry strip onto the bottom rows of [nv21] (width×height NV21) in place. */
    fun applyToNv21(nv21: ByteArray, width: Int, height: Int, telemetry: RecordingTelemetry) {
        if (width < 16 || height < 32) return
        val w = width and 1.inv()
        val h = height and 1.inv()
        if (nv21.size < w * h * 3 / 2) return

        val stripH = ((h * 0.055f).toInt().coerceIn(32, 60)) and 1.inv()
        val topY = (h - stripH) and 1.inv()
        val textKey = formatHudText(telemetry)

        if (cachedKey != textKey || cachedWidth != w || cachedStripH != stripH) {
            rasterizeStrip(w, stripH, telemetry)
            cachedKey = textKey
            cachedWidth = w
            cachedStripH = stripH
        }

        val ySrc = stripY ?: return
        val aSrc = stripA ?: return
        val uSrc = stripU ?: return
        val vSrc = stripV ?: return
        val uvASrc = stripUvA ?: return

        // Blend Y plane for rows [topY, topY + stripH)
        var sIdx = 0
        for (row in 0 until stripH) {
            val dstRowBase = (topY + row) * w
            for (col in 0 until w) {
                val a = aSrc[sIdx]
                if (a > 0) {
                    val dst = nv21[dstRowBase + col].toInt() and 0xFF
                    nv21[dstRowBase + col] = ((dst * (255 - a) + ySrc[sIdx] * a) / 255).coerceIn(0, 255).toByte()
                }
                sIdx++
            }
        }

        // Blend interleaved VU chroma plane (NV21 order: V then U)
        val uvBase = w * h
        val uvW = w / 2
        val uvH = stripH / 2
        val uvTopRow = topY / 2
        var cIdx = 0
        for (row in 0 until uvH) {
            val dstRowBase = uvBase + (uvTopRow + row) * w
            for (col in 0 until uvW) {
                val a = uvASrc[cIdx]
                if (a > 0) {
                    val pos = dstRowBase + col * 2
                    val invA = 255 - a
                    val dstV = nv21[pos].toInt() and 0xFF
                    val dstU = nv21[pos + 1].toInt() and 0xFF
                    nv21[pos] = ((dstV * invA + vSrc[cIdx] * a) / 255).coerceIn(0, 255).toByte()
                    nv21[pos + 1] = ((dstU * invA + uSrc[cIdx] * a) / 255).coerceIn(0, 255).toByte()
                }
                cIdx++
            }
        }
    }

    private fun rasterizeStrip(w: Int, stripH: Int, t: RecordingTelemetry) {
        val bmp = bitmap?.takeIf { it.width == w && it.height == stripH && !it.isRecycled }
            ?: run {
                bitmap?.recycle()
                Bitmap.createBitmap(w, stripH, Bitmap.Config.ARGB_8888).also { bitmap = it }
            }
        bmp.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bmp)

        canvas.drawRect(0f, 0f, w.toFloat(), stripH.toFloat(), bgPaint)
        val lineH = (stripH * 0.05f).coerceAtLeast(1f)
        canvas.drawRect(0f, 0f, w.toFloat(), lineH, accentLinePaint)

        val segments = buildColoredSegments(t)
        val textSize = computeFittingTextSize(w, stripH, segments)
        textPaint.textSize = textSize
        labelPaint.textSize = textSize
        sepPaint.textSize = textSize

        val fm = textPaint.fontMetrics
        val baseline = (stripH - (fm.descent + fm.ascent)) / 2f + lineH * 0.25f
        val padX = (w * 0.018f).coerceAtLeast(10f)
        var x = padX
        val sep = "  |  "
        val sepWidth = sepPaint.measureText(sep)

        segments.forEachIndexed { idx, seg ->
            if (idx > 0) {
                canvas.drawText(sep, x, baseline, sepPaint)
                x += sepWidth
            }
            if (seg.label.isNotEmpty()) {
                labelPaint.color = seg.labelColor
                canvas.drawText(seg.label, x, baseline, labelPaint)
                x += labelPaint.measureText(seg.label)
            }
            if (seg.value.isNotEmpty()) {
                textPaint.color = seg.valueColor
                canvas.drawText(seg.value, x, baseline, textPaint)
                x += textPaint.measureText(seg.value)
            }
        }

        val total = w * stripH
        val argb = pixels?.takeIf { it.size == total } ?: IntArray(total).also { pixels = it }
        bmp.getPixels(argb, 0, w, 0, 0, w, stripH)

        val yOut = stripY?.takeIf { it.size == total } ?: IntArray(total).also { stripY = it }
        val aOut = stripA?.takeIf { it.size == total } ?: IntArray(total).also { stripA = it }
        for (i in 0 until total) {
            val c = argb[i]
            val a = (c ushr 24) and 0xFF
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            yOut[i] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(16, 235)
            aOut[i] = a
        }

        val uvW = w / 2
        val uvH = stripH / 2
        val uvTotal = uvW * uvH
        val uOut = stripU?.takeIf { it.size == uvTotal } ?: IntArray(uvTotal).also { stripU = it }
        val vOut = stripV?.takeIf { it.size == uvTotal } ?: IntArray(uvTotal).also { stripV = it }
        val uvAOut = stripUvA?.takeIf { it.size == uvTotal } ?: IntArray(uvTotal).also { stripUvA = it }
        var ci = 0
        for (row in 0 until uvH) {
            val row0 = (row * 2) * w
            val row1 = row0 + w
            for (col in 0 until uvW) {
                val x0 = col * 2
                var rSum = 0
                var gSum = 0
                var bSum = 0
                var aSum = 0
                val p00 = argb[row0 + x0]
                val p01 = argb[row0 + x0 + 1]
                val p10 = argb[row1 + x0]
                val p11 = argb[row1 + x0 + 1]
                aSum += (p00 ushr 24) and 0xFF
                aSum += (p01 ushr 24) and 0xFF
                aSum += (p10 ushr 24) and 0xFF
                aSum += (p11 ushr 24) and 0xFF
                rSum += ((p00 ushr 16) and 0xFF) + ((p01 ushr 16) and 0xFF) + ((p10 ushr 16) and 0xFF) + ((p11 ushr 16) and 0xFF)
                gSum += ((p00 ushr 8) and 0xFF) + ((p01 ushr 8) and 0xFF) + ((p10 ushr 8) and 0xFF) + ((p11 ushr 8) and 0xFF)
                bSum += (p00 and 0xFF) + (p01 and 0xFF) + (p10 and 0xFF) + (p11 and 0xFF)
                val r = rSum shr 2
                val g = gSum shr 2
                val b = bSum shr 2
                uOut[ci] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(16, 240)
                vOut[ci] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(16, 240)
                uvAOut[ci] = aSum shr 2
                ci++
            }
        }
    }

    private data class HudSegment(
        val label: String,
        val labelColor: Int,
        val value: String,
        val valueColor: Int = Color.rgb(248, 250, 252)
    )

    private fun buildColoredSegments(t: RecordingTelemetry): List<HudSegment> {
        val batColor = when (t.socPercent) {
            null -> Color.rgb(148, 163, 184)
            in 0..15 -> Color.rgb(248, 113, 113)
            in 16..30 -> Color.rgb(251, 191, 36)
            in 31..100 -> Color.rgb(52, 211, 153)
            else -> Color.rgb(148, 163, 184)
        }
        val list = mutableListOf(
            HudSegment(
                label = "",
                labelColor = Color.WHITE,
                value = formatTimestamp(t.timestampMs),
                valueColor = Color.rgb(226, 232, 240)
            ),
            HudSegment(
                label = "GAS: ",
                labelColor = Color.rgb(251, 191, 36),
                value = formatFuelRange(t.fuelRangeKm)
            ),
            HudSegment(
                label = "EV: ",
                labelColor = Color.rgb(56, 189, 248),
                value = formatEvRange(t.evRangeKm)
            ),
            HudSegment(
                label = "BAT: ",
                labelColor = batColor,
                value = formatBatterySoc(t.socPercent)
            )
        )
        if (t.hasAudio) {
            list.add(
                HudSegment(
                    label = "● ",
                    labelColor = Color.rgb(52, 211, 153),
                    value = "MIC",
                    valueColor = Color.rgb(209, 250, 229)
                )
            )
        }
        return list
    }

    private fun computeFittingTextSize(w: Int, stripH: Int, segments: List<HudSegment>): Float {
        var size = (stripH * 0.46f).coerceIn(13f, 26f)
        val maxTextW = (w * 0.96f).coerceAtLeast(100f)
        val full = buildString {
            segments.forEachIndexed { idx, s ->
                if (idx > 0) append("  |  ")
                append(s.label)
                append(s.value)
            }
        }
        textPaint.textSize = size
        val measured = textPaint.measureText(full)
        if (measured > maxTextW && measured > 0f) {
            size = (size * (maxTextW / measured)).coerceAtLeast(10f)
        }
        return size
    }

    fun release() {
        cachedKey = null
        bitmap?.recycle()
        bitmap = null
        pixels = null
        stripY = null
        stripA = null
        stripU = null
        stripV = null
        stripUvA = null
    }

    companion object {
        private val ptBrLocale = Locale("pt", "BR")
        private val timestampFormat = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("dd/MM/yyyy HH:mm:ss", ptBrLocale)
        }

        fun formatTimestamp(timestampMs: Long): String =
            timestampFormat.get()!!.format(Date(timestampMs))

        fun formatFuelRange(fuelRangeKm: Int?): String =
            if (fuelRangeKm != null && fuelRangeKm >= 0) "$fuelRangeKm km" else "-- km"

        fun formatEvRange(evRangeKm: Int?): String =
            if (evRangeKm != null && evRangeKm >= 0) "$evRangeKm km" else "-- km"

        fun formatBatterySoc(socPercent: Int?): String =
            if (socPercent != null && socPercent in 0..100) "$socPercent%" else "--%"

        fun formatHudText(t: RecordingTelemetry): String {
            val base = "${formatTimestamp(t.timestampMs)}  |  " +
                "GAS: ${formatFuelRange(t.fuelRangeKm)}  |  " +
                "EV: ${formatEvRange(t.evRangeKm)}  |  " +
                "BAT: ${formatBatterySoc(t.socPercent)}"
            return if (t.hasAudio) "$base  |  MIC" else base
        }

        fun fromVehicleSnapshot(
            snapshot: VehicleSnapshot?,
            timestampMs: Long = System.currentTimeMillis(),
            fallbackSocPercent: Int? = null,
            hasAudio: Boolean = false
        ): RecordingTelemetry {
            val fuel = snapshot?.fuelRangeKm?.takeIf { it >= 0 }
            val ev = snapshot?.evRangeKm?.takeIf { it >= 0 }
            val soc = snapshot?.socPercent?.takeIf { it in 0..100 }
                ?: fallbackSocPercent?.takeIf { it in 0..100 }
            return RecordingTelemetry(
                timestampMs = timestampMs,
                fuelRangeKm = fuel,
                evRangeKm = ev,
                socPercent = soc,
                hasAudio = hasAudio
            )
        }
    }
}
