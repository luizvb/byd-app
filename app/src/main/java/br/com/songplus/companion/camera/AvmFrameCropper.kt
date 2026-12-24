package br.com.songplus.companion.camera

/**
 * Pure NV21 helpers for the BYD AVM (360°) "mosaic strip": the vendor HAL (`android.hardware.AVMCamera`)
 * delivers ONE NV21 frame holding the 4 surround cameras side by side
 * (e.g. 5120×960 = 4 × 1280×960). These helpers slice a single camera out of the strip or
 * compose a 2×2 grid (each camera sub-sampled 2×) into a single camW×camH NV21 frame.
 */
object AvmFrameCropper {

    /** Camera order inside the strip (0-based). Labels are user-facing PT-BR defaults. */
    val DEFAULT_CAMERA_LABELS = listOf("Frontal", "Traseira", "Esquerda", "Direita")

    const val VIEW_GRID = "avm:grid"
    const val VIEW_PREFIX = "avm:"

    fun cameraIdForIndex(index1Based: Int): String = "$VIEW_PREFIX$index1Based"

    /** Returns 0 for grid, 1..4 for single camera, or null if [id] is not an AVM view id. */
    fun parseViewId(id: String): Int? {
        if (!id.startsWith(VIEW_PREFIX)) return null
        val tail = id.removePrefix(VIEW_PREFIX)
        if (tail == "grid") return 0
        val n = tail.toIntOrNull() ?: return null
        return if (n in 1..4) n else null
    }

    fun nv21Size(width: Int, height: Int): Int = width * height * 3 / 2

    /**
     * Slices camera [camIndex] (0-based) of [camCount] side-by-side cameras from a strip NV21 frame.
     * [stripWidth] must be camCount × camW. Output is camW×[height] NV21.
     */
    fun extractCamera(
        src: ByteArray,
        stripWidth: Int,
        height: Int,
        camCount: Int,
        camIndex: Int,
        out: ByteArray? = null
    ): ByteArray {
        val camW = stripWidth / camCount
        val x0 = (camW * camIndex) and 1.inv()
        val dst = if (out != null && out.size >= nv21Size(camW, height)) out else ByteArray(nv21Size(camW, height))
        for (row in 0 until height) {
            System.arraycopy(src, row * stripWidth + x0, dst, row * camW, camW)
        }
        val srcUvBase = stripWidth * height
        val dstUvBase = camW * height
        for (row in 0 until height / 2) {
            System.arraycopy(src, srcUvBase + row * stripWidth + x0, dst, dstUvBase + row * camW, camW)
        }
        return dst
    }

    /**
     * 2×2 grid: cameras 0..3 down-sampled by 2 into quadrants (TL, TR, BL, BR) of a camW×height frame.
     * With a single-camera source the camera is simply returned.
     */
    fun buildGrid(
        src: ByteArray,
        stripWidth: Int,
        height: Int,
        camCount: Int,
        out: ByteArray? = null
    ): ByteArray {
        if (camCount < 2) return extractCamera(src, stripWidth, height, 1, 0, out)
        val camW = stripWidth / camCount
        val qW = camW / 2 and 1.inv()
        val qH = height / 2 and 1.inv()
        val outW = qW * 2
        val outH = qH * 2
        val dst = if (out != null && out.size >= nv21Size(outW, outH)) out else ByteArray(nv21Size(outW, outH))
        val srcUvBase = stripWidth * height
        val dstUvBase = outW * outH
        for (cam in 0 until minOf(4, camCount)) {
            val camX0 = (camW * cam) and 1.inv()
            val qx = (cam % 2) * qW
            val qy = (cam / 2) * qH
            for (r in 0 until qH) {
                val srcRow = (r * 2) * stripWidth + camX0
                val dstRow = (qy + r) * outW + qx
                var sx = 0
                for (c in 0 until qW) {
                    dst[dstRow + c] = src[srcRow + sx]
                    sx += 2
                }
            }
            // Chroma: interleaved VU pairs, sub-sample every other pair vertically + horizontally
            for (r in 0 until qH / 2) {
                val srcRow = srcUvBase + (r * 2) * stripWidth + camX0
                val dstRow = dstUvBase + (qy / 2 + r) * outW + qx
                var sx = 0
                var c = 0
                while (c < qW) {
                    dst[dstRow + c] = src[srcRow + sx]
                    dst[dstRow + c + 1] = src[srcRow + sx + 1]
                    sx += 4
                    c += 2
                }
            }
        }
        return dst
    }

    /** Output dimensions for the grid view. */
    fun gridSize(stripWidth: Int, height: Int, camCount: Int): Pair<Int, Int> {
        if (camCount < 2) return (stripWidth / camCount) to height
        val camW = stripWidth / camCount
        return ((camW / 2 and 1.inv()) * 2) to ((height / 2 and 1.inv()) * 2)
    }

    /** Converts NV21 (VU interleaved) → NV12 (UV interleaved) in-place on the chroma plane. */
    fun nv21ToNv12InPlace(data: ByteArray, width: Int, height: Int) {
        var i = width * height
        val end = minOf(data.size - 1, width * height * 3 / 2 - 1)
        while (i < end) {
            val v = data[i]
            data[i] = data[i + 1]
            data[i + 1] = v
            i += 2
        }
    }

    /** Sub-sampled luma (every [step]th pixel/row) used by Sentry motion detection. */
    fun sampleLuma(nv21: ByteArray, width: Int, height: Int, step: Int = 16): ByteArray {
        val cols = (width + step - 1) / step
        val rows = (height + step - 1) / step
        val out = ByteArray(cols * rows)
        var idx = 0
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                out[idx++] = nv21[y * width + x]
                x += step
            }
            y += step
        }
        return out
    }

    /**
     * Zero-copy sub-sampled luma extractor for a single camera inside an NV21 strip frame.
     * Used to run per-camera motion analysis on all 4 surround cameras simultaneously.
     */
    fun sampleCameraLuma(
        stripNv21: ByteArray,
        stripWidth: Int,
        height: Int,
        camCount: Int,
        camIndex: Int,
        step: Int = 16
    ): ByteArray {
        val camW = stripWidth / camCount
        val x0 = (camW * camIndex) and 1.inv()
        val cols = (camW + step - 1) / step
        val rows = (height + step - 1) / step
        val out = ByteArray(cols * rows)
        var idx = 0
        var y = 0
        while (y < height) {
            val rowBase = y * stripWidth + x0
            var x = 0
            while (x < camW) {
                val pos = rowBase + x
                out[idx++] = if (pos < stripNv21.size) stripNv21[pos] else 0
                x += step
            }
            y += step
        }
        return out
    }
}
