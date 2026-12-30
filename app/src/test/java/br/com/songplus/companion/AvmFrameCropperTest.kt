package br.com.songplus.companion

import br.com.songplus.companion.camera.AvmFrameCropper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AvmFrameCropperTest {

    /** Strip of 4 cameras (each 16×8) where every Y byte = camera index+1 and every chroma byte = 100+index. */
    private fun strip(camW: Int = 16, h: Int = 8, count: Int = 4): ByteArray {
        val w = camW * count
        val data = ByteArray(w * h * 3 / 2)
        for (r in 0 until h) for (x in 0 until w) data[r * w + x] = (x / camW + 1).toByte()
        for (r in 0 until h / 2) for (x in 0 until w) data[w * h + r * w + x] = (100 + x / camW).toByte()
        return data
    }

    @Test
    fun parseViewId_handlesGridSingleAndForeign() {
        assertEquals(0, AvmFrameCropper.parseViewId("avm:grid"))
        assertEquals(3, AvmFrameCropper.parseViewId("avm:3"))
        assertNull(AvmFrameCropper.parseViewId("avm:9"))
        assertNull(AvmFrameCropper.parseViewId("0"))
        assertNull(AvmFrameCropper.parseViewId(""))
    }

    @Test
    fun extractCamera_returnsOnlyThatCamera() {
        val src = strip()
        for (cam in 0..3) {
            val out = AvmFrameCropper.extractCamera(src, 64, 8, 4, cam)
            assertEquals(16 * 8 * 3 / 2, out.size)
            for (i in 0 until 16 * 8) assertEquals((cam + 1).toByte(), out[i])
            for (i in 16 * 8 until out.size) assertEquals((100 + cam).toByte(), out[i])
        }
    }

    @Test
    fun buildGrid_putsCamerasInQuadrants() {
        val src = strip(camW = 16, h = 8)
        val (gw, gh) = AvmFrameCropper.gridSize(64, 8, 4)
        assertEquals(16, gw)
        assertEquals(8, gh)
        val out = AvmFrameCropper.buildGrid(src, 64, 8, 4)
        assertEquals(gw * gh * 3 / 2, out.size)
        // TL=cam1, TR=cam2, BL=cam3, BR=cam4 (Y plane)
        assertEquals(1.toByte(), out[0])
        assertEquals(2.toByte(), out[gw - 1])
        assertEquals(3.toByte(), out[(gh - 1) * gw])
        assertEquals(4.toByte(), out[gh * gw - 1])
        // chroma: top-left quadrant of chroma plane belongs to cam1, bottom-right to cam4
        val uv = gw * gh
        assertEquals(100.toByte(), out[uv])
        assertEquals(103.toByte(), out[out.size - 1])
    }

    @Test
    fun nv21ToNv12_swapsChromaPairs() {
        val d = byteArrayOf(1, 1, 1, 1, 10, 20, 30, 40)
        AvmFrameCropper.nv21ToNv12InPlace(d, 2, 2 * 4 / 4 * 2 / 2) // 2x2 → 4 Y + 2 chroma
        // width*height=4 → chroma starts at 4: swap (10,20) → (20,10)
        assertEquals(20.toByte(), d[4])
        assertEquals(10.toByte(), d[5])
    }

    @Test
    fun sampleLuma_subsamples() {
        val frame = ByteArray(32 * 32 * 3 / 2) { 7 }
        val s = AvmFrameCropper.sampleLuma(frame, 32, 32, 16)
        assertEquals(4, s.size)
    }

    @Test
    fun sampleCameraLuma_extractsPerCameraRegionWithoutCrossTalk() {
        val src = strip(camW = 32, h = 16, count = 4)
        for (cam in 0..3) {
            val luma = AvmFrameCropper.sampleCameraLuma(src, stripWidth = 128, height = 16, camCount = 4, camIndex = cam, step = 16)
            assertEquals(2, luma.size)
            for (b in luma) {
                assertEquals((cam + 1).toByte(), b)
            }
        }
    }

    @Test
    fun previewFitCenterRect_letterboxesWiderViewport() {
        val r = br.com.songplus.companion.camera.AvmLivePreviewView.fitCenterRect(
            left = -1f, bottom = -1f, right = 1f, top = 1f,
            srcAspect = 4f / 3f,
            dstAspect = 16f / 9f
        )
        assertEquals(-0.75f, r[0], 0.001f)
        assertEquals(-1f, r[1], 0.001f)
        assertEquals(0.75f, r[2], 0.001f)
        assertEquals(1f, r[3], 0.001f)
    }

    @Test
    fun previewCoverCropUv_fillsWiderViewportSymmetrically() {
        val uv = br.com.songplus.companion.camera.AvmLivePreviewView.coverCropUv(
            srcAspect = 4f / 3f,
            dstAspect = 16f / 9f
        )
        assertEquals(0f, uv[0], 0.001f)
        assertEquals(0.125f, uv[1], 0.001f)
        assertEquals(1f, uv[2], 0.001f)
        assertEquals(0.875f, uv[3], 0.001f)
    }

    @Test
    fun previewCoverCropUv_fillsTallerViewportSymmetrically() {
        val uv = br.com.songplus.companion.camera.AvmLivePreviewView.coverCropUv(
            srcAspect = 16f / 9f,
            dstAspect = 4f / 3f
        )
        assertEquals(0.125f, uv[0], 0.001f)
        assertEquals(0f, uv[1], 0.001f)
        assertEquals(0.875f, uv[2], 0.001f)
        assertEquals(1f, uv[3], 0.001f)
    }

    @Test
    fun previewScaleMode_parsesAndCycles() {
        val fit = br.com.songplus.companion.camera.AvmLivePreviewView.ScaleMode.fromPref("FIT")
        val fill = br.com.songplus.companion.camera.AvmLivePreviewView.ScaleMode.fromPref("fill")
        assertEquals(br.com.songplus.companion.camera.AvmLivePreviewView.ScaleMode.FIT_CENTER, fit)
        assertEquals(br.com.songplus.companion.camera.AvmLivePreviewView.ScaleMode.COVER_CROP, fill)
        assertEquals(fill, fit.next())
        assertEquals(fit, fill.next())
    }
}
