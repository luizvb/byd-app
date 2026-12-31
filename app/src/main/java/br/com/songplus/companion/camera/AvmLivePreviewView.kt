package br.com.songplus.companion.camera

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.util.AttributeSet
import android.util.Log
import android.widget.FrameLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Hardware-accelerated OpenGL ES 2.0 live NV21 camera preview for BYD AVM 360° mosaic strips
 * (e.g. 5120×960 = 4 × 1280×960) and single-camera NV21 streams.
 *
 * Renders raw NV21 frames directly on the GPU (Y as GL_LUMINANCE, interleaved VU as
 * GL_LUMINANCE_ALPHA) using a triple-buffered direct ByteBuffer queue — zero JPEG compression,
 * zero BitmapFactory UI-thread decoding, and zero per-frame allocations.
 *
 * Automatically skips EGL/GLSurfaceView creation under Robolectric / layout preview so UI tests
 * remain fast and deterministic.
 */
class AvmLivePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private val glView: GLSurfaceView?
    private val renderer: Nv21Renderer?

    @Volatile
    private var paused: Boolean = true

    @Volatile
    private var firstFrameNotified: Boolean = false

    @Volatile
    var onFirstFrameRendered: (() -> Unit)? = null

    val renderedFps: Float
        get() = renderer?.renderedFps ?: 0f

    /** Lens projection modes to remove the ultra-wide AVM fisheye "magnifying glass" bulge. */
    enum class LensMode(val prefValue: String, val labelPt: String, val k1: Float) {
        ORIGINAL("ORIGINAL", "Original", 0.0f),
        NORMAL("NORMAL", "Normal", -0.22f),
        LINEAR("LINEAR", "Linear", -0.36f);

        fun next(): LensMode {
            val all = values()
            return all[(ordinal + 1) % all.size]
        }

        companion object {
            fun fromPref(raw: String?): LensMode =
                values().firstOrNull { it.prefValue.equals(raw?.trim(), ignoreCase = true) } ?: NORMAL
        }
    }

    /** Viewport scaling mode: preserve full camera FOV (FIT) or fill edge-to-edge without distortion (FILL). */
    enum class ScaleMode(val prefValue: String, val labelPt: String) {
        FIT_CENTER("FIT", "Ajustar"),
        COVER_CROP("FILL", "Preencher");

        fun next(): ScaleMode = if (this == FIT_CENTER) COVER_CROP else FIT_CENTER

        companion object {
            fun fromPref(raw: String?): ScaleMode =
                values().firstOrNull { it.prefValue.equals(raw?.trim(), ignoreCase = true) } ?: FIT_CENTER
        }
    }

    init {
        if (isInEditMode || isRobolectric()) {
            glView = null
            renderer = null
        } else {
            val r = Nv21Renderer {
                if (!firstFrameNotified) {
                    firstFrameNotified = true
                    post { onFirstFrameRendered?.invoke() }
                }
            }
            val view = GLSurfaceView(context).apply {
                setEGLContextClientVersion(2)
                preserveEGLContextOnPause = true
                setRenderer(r)
                renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
            }
            renderer = r
            glView = view
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    }

    /** Sets 0 for 2×2 quad grid or 1..4 for single-camera focus; redraws immediately. */
    fun setFocusedCamera(index: Int) {
        val r = renderer ?: return
        r.focusedCamera = index.coerceIn(0, 4)
        glView?.requestRender()
    }

    /** Selects the GPU barrel-distortion correction preset and redraws immediately. */
    fun setLensMode(mode: LensMode) {
        val r = renderer ?: return
        r.lensK1 = mode.k1
        glView?.requestRender()
    }

    /** Selects fit-center (full FOV) vs cover-crop (fills entire screen) and redraws immediately. */
    fun setScaleMode(mode: ScaleMode) {
        val r = renderer ?: return
        r.scaleMode = mode
        glView?.requestRender()
    }

    /** Sets half-gap (in pixels) between quadrants in 2×2 mode so tiles align with card margins. */
    fun setGridHalfGapPx(halfGapPx: Float) {
        val r = renderer ?: return
        r.gridHalfGapPx = halfGapPx.coerceAtLeast(0f)
        glView?.requestRender()
    }

    /**
     * Thread-safe raw NV21 frame submission — safe to call straight from the camera callback thread.
     */
    fun submitNv21Frame(
        data: ByteArray,
        size: Int,
        stripW: Int,
        height: Int,
        camCount: Int
    ) {
        if (paused) return
        val r = renderer ?: return
        val view = glView ?: return
        if (r.submitFrame(data, size, stripW, height, camCount)) {
            view.requestRender()
        }
    }

    fun onHostResume() {
        paused = false
        glView?.onResume()
        glView?.requestRender()
    }

    fun onHostPause() {
        paused = true
        glView?.onPause()
    }

    fun resetFrameState() {
        firstFrameNotified = false
        renderer?.clearFrame()
        glView?.requestRender()
    }

    fun release() {
        paused = true
        firstFrameNotified = false
        renderer?.releaseBuffers()
    }

    private class FrameSlot {
        var buffer: ByteBuffer? = null
        var yReadSlice: ByteBuffer? = null
        var uvSlice: ByteBuffer? = null
        var uvReadSlice: ByteBuffer? = null
        var ySize: Int = 0
        var stripW: Int = 0
        var height: Int = 0
        var camCount: Int = 0

        fun ensureCapacity(neededBytes: Int, yBytes: Int): ByteBuffer {
            val existing = buffer
            val buf: ByteBuffer = if (existing == null || existing.capacity() < neededBytes) {
                ByteBuffer.allocateDirect(neededBytes).order(ByteOrder.nativeOrder()).also {
                    buffer = it
                    yReadSlice = null
                    uvSlice = null
                    uvReadSlice = null
                }
            } else {
                existing
            }
            if (yReadSlice == null) {
                val dup = buf.duplicate()
                dup.position(0)
                dup.limit(neededBytes)
                yReadSlice = dup.slice()
            }
            if (uvSlice == null || uvReadSlice == null || ySize != yBytes) {
                ySize = yBytes
                val dup = buf.duplicate()
                dup.position(yBytes)
                dup.limit(neededBytes)
                val uv = dup.slice()
                uvSlice = uv
                uvReadSlice = uv.duplicate()
            }
            return buf
        }

        fun clear() {
            stripW = 0
            height = 0
            camCount = 0
            ySize = 0
            yReadSlice = null
            uvSlice = null
            uvReadSlice = null
            buffer = null
        }
    }

    private class Nv21Renderer(
        private val onFrameDrawn: () -> Unit
    ) : GLSurfaceView.Renderer {

        private val slotLock = Any()
        private val writeLock = Any()
        private val slots = Array(3) { FrameSlot() }
        private var writeIdx = 0
        private var readyIdx = 1
        private var readIdx = 2
        private var hasFreshFrame = false

        @Volatile
        var focusedCamera: Int = 0

        @Volatile
        var lensK1: Float = LensMode.NORMAL.k1

        @Volatile
        var scaleMode: ScaleMode = ScaleMode.FIT_CENTER

        @Volatile
        var gridHalfGapPx: Float = 0f

        @Volatile
        var renderedFps: Float = 0f
            private set

        private var viewW: Int = 1
        private var viewH: Int = 1
        private var maxTextureSize: Int = 4096

        private var program: Int = 0
        private var aPosLoc: Int = -1
        private var aTexLoc: Int = -1
        private var uTexYLoc: Int = -1
        private var uTexUVLoc: Int = -1
        private var uK1Loc: Int = -1
        private var uSrcAspectLoc: Int = -1
        private var uSliceOriginLoc: Int = -1
        private var uSliceSpanLoc: Int = -1

        private val stripTexIds = IntArray(2)
        private val tileYTexIds = IntArray(4)
        private val tileUvTexIds = IntArray(4)
        private var uploadedW: Int = 0
        private var uploadedH: Int = 0
        private var uploadedTileMode: Boolean = false
        private var hasUploadedFrame: Boolean = false

        // Reusable fallback extraction buffers for GPUs with GL_MAX_TEXTURE_SIZE < stripW
        private var tileYBuf: ByteBuffer? = null
        private var tileUvBuf: ByteBuffer? = null
        private var rowScratch: ByteArray? = null

        private val quadArray = FloatArray(16)
        private val quadBuf: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        private var fpsWindowStartMs: Long = 0L
        private var fpsWindowCount: Int = 0

        fun submitFrame(
            data: ByteArray,
            size: Int,
            stripW: Int,
            height: Int,
            camCount: Int
        ): Boolean {
            if (stripW <= 0 || height <= 0 || camCount <= 0) return false
            val yBytes = stripW * height
            val needed = yBytes + yBytes / 2
            if (size < needed || data.size < needed) return false

            synchronized(writeLock) {
                val wIdx: Int
                synchronized(slotLock) {
                    wIdx = writeIdx
                }
                val slot = slots[wIdx]
                val dst = slot.ensureCapacity(needed, yBytes)
                dst.clear()
                dst.put(data, 0, needed)
                dst.position(0)
                slot.stripW = stripW
                slot.height = height
                slot.camCount = camCount

                synchronized(slotLock) {
                    val prevReady = readyIdx
                    readyIdx = writeIdx
                    writeIdx = prevReady
                    hasFreshFrame = true
                }
            }
            return true
        }

        fun clearFrame() {
            synchronized(slotLock) {
                hasFreshFrame = false
                hasUploadedFrame = false
            }
            renderedFps = 0f
        }

        fun releaseBuffers() {
            synchronized(writeLock) {
                synchronized(slotLock) {
                    hasFreshFrame = false
                    hasUploadedFrame = false
                    for (s in slots) s.clear()
                }
            }
            tileYBuf = null
            tileUvBuf = null
            rowScratch = null
            renderedFps = 0f
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0.031f, 0.067f, 0.118f, 1.0f) // #08111E
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glDisable(GLES20.GL_BLEND)

            val maxTex = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            maxTextureSize = maxTex[0].coerceAtLeast(2048)

            program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            if (program != 0) {
                aPosLoc = GLES20.glGetAttribLocation(program, "aPosition")
                aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
                uTexYLoc = GLES20.glGetUniformLocation(program, "uTexY")
                uTexUVLoc = GLES20.glGetUniformLocation(program, "uTexUV")
                uK1Loc = GLES20.glGetUniformLocation(program, "uK1")
                uSrcAspectLoc = GLES20.glGetUniformLocation(program, "uSrcAspect")
                uSliceOriginLoc = GLES20.glGetUniformLocation(program, "uSliceOrigin")
                uSliceSpanLoc = GLES20.glGetUniformLocation(program, "uSliceSpan")
            }

            GLES20.glGenTextures(2, stripTexIds, 0)
            stripTexIds.forEach { configureTexture(it) }
            GLES20.glGenTextures(4, tileYTexIds, 0)
            tileYTexIds.forEach { configureTexture(it) }
            GLES20.glGenTextures(4, tileUvTexIds, 0)
            tileUvTexIds.forEach { configureTexture(it) }

            uploadedW = 0
            uploadedH = 0
            uploadedTileMode = false
            hasUploadedFrame = false
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewW = width.coerceAtLeast(1)
            viewH = height.coerceAtLeast(1)
            GLES20.glViewport(0, 0, viewW, viewH)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            if (program == 0) return

            var needUpload = false
            synchronized(slotLock) {
                if (hasFreshFrame) {
                    val prevRead = readIdx
                    readIdx = readyIdx
                    readyIdx = prevRead
                    hasFreshFrame = false
                    needUpload = true
                }
            }

            val slot = slots[readIdx]
            val stripW = slot.stripW
            val height = slot.height
            val camCount = slot.camCount
            val fullBuf = slot.buffer
            val yReadBuf = slot.yReadSlice ?: fullBuf
            val uvBuf = slot.uvSlice
            val uvReadBuf = slot.uvReadSlice ?: uvBuf
            if (stripW <= 0 || height <= 0 || camCount <= 0 || fullBuf == null || yReadBuf == null || uvBuf == null || uvReadBuf == null) {
                return
            }

            // Split wide multi-camera strips (>4096 px, e.g. 5120×960) into per-camera textures
            // to avoid Adreno wide-texture stride/cache jitter and cross-camera chroma bleed.
            val useTileMode = camCount > 1 && (stripW > maxTextureSize || stripW > TILE_MODE_WIDTH_THRESHOLD)
            if (needUpload || !hasUploadedFrame || uploadedTileMode != useTileMode) {
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                if (!useTileMode) {
                    uploadStrip(fullBuf, uvBuf, stripW, height)
                } else {
                    uploadTiles(yReadBuf, uvReadBuf, stripW, height, camCount)
                }
                hasUploadedFrame = true
                trackRenderFps()
            }

            GLES20.glUseProgram(program)
            GLES20.glUniform1i(uTexYLoc, 0)
            GLES20.glUniform1i(uTexUVLoc, 1)

            val focus = focusedCamera
            val camW = stripW / camCount
            val srcAspect = camW.toFloat() / height.toFloat()
            val k1 = lensK1
            GLES20.glUniform1f(uK1Loc, k1)
            GLES20.glUniform1f(uSrcAspectLoc, srcAspect)

            val mode = scaleMode
            if (camCount == 1 || focus in 1..camCount) {
                val camIdx = if (camCount == 1) 0 else (focus - 1).coerceIn(0, camCount - 1)
                bindTexturesForCamera(useTileMode, camIdx)
                drawSingle(useTileMode, camIdx, camCount, stripW, srcAspect, mode)
            } else {
                val halfGapX = (gridHalfGapPx * 2f / viewW.toFloat()).coerceIn(0f, 0.08f)
                val halfGapY = (gridHalfGapPx * 2f / viewH.toFloat()).coerceIn(0f, 0.08f)
                val tilePxW = (viewW / 2f - gridHalfGapPx).coerceAtLeast(1f)
                val tilePxH = (viewH / 2f - gridHalfGapPx).coerceAtLeast(1f)
                val dstAspect = tilePxW / tilePxH

                // 0: TL (Frontal), 1: TR (Traseira), 2: BL (Esquerda), 3: BR (Direita)
                val count = minOf(4, camCount)
                for (camIdx in 0 until count) {
                    val left = if (camIdx % 2 == 0) -1f else halfGapX
                    val right = if (camIdx % 2 == 0) -halfGapX else 1f
                    val top = if (camIdx < 2) 1f else -halfGapY
                    val bottom = if (camIdx < 2) halfGapY else -1f

                    bindTexturesForCamera(useTileMode, camIdx)
                    drawTile(
                        left = left,
                        bottom = bottom,
                        right = right,
                        top = top,
                        useTileMode = useTileMode,
                        camIdx = camIdx,
                        camCount = camCount,
                        stripW = stripW,
                        srcAspect = srcAspect,
                        dstAspect = dstAspect,
                        mode = mode
                    )
                }
            }

            onFrameDrawn()
        }

        private fun uploadStrip(fullBuf: ByteBuffer, uvBuf: ByteBuffer, stripW: Int, height: Int) {
            val realloc = uploadedTileMode || uploadedW != stripW || uploadedH != height
            fullBuf.position(0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stripTexIds[0])
            if (realloc) {
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
                    stripW, height, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, fullBuf
                )
            } else {
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, 0, 0,
                    stripW, height, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, fullBuf
                )
            }

            uvBuf.position(0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stripTexIds[1])
            if (realloc) {
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA,
                    stripW / 2, height / 2, 0, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, uvBuf
                )
            } else {
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, 0, 0,
                    stripW / 2, height / 2, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, uvBuf
                )
            }

            uploadedW = stripW
            uploadedH = height
            uploadedTileMode = false
        }

        private fun uploadTiles(
            yRead: ByteBuffer,
            uvRead: ByteBuffer,
            stripW: Int,
            height: Int,
            camCount: Int
        ) {
            val camW = stripW / camCount
            val yTileBytes = camW * height
            val uvTileBytes = yTileBytes / 2
            val realloc = !uploadedTileMode || uploadedW != camW || uploadedH != height

            val yDst = tileYBuf?.takeIf { it.capacity() >= yTileBytes }
                ?: ByteBuffer.allocateDirect(yTileBytes).order(ByteOrder.nativeOrder()).also { tileYBuf = it }
            val uvDst = tileUvBuf?.takeIf { it.capacity() >= uvTileBytes }
                ?: ByteBuffer.allocateDirect(uvTileBytes).order(ByteOrder.nativeOrder()).also { tileUvBuf = it }
            val scratch = rowScratch?.takeIf { it.size >= camW } ?: ByteArray(camW).also { rowScratch = it }

            val count = minOf(4, camCount)

            for (camIdx in 0 until count) {
                val x0 = (camW * camIdx) and 1.inv()

                yDst.clear()
                for (row in 0 until height) {
                    yRead.position(row * stripW + x0)
                    yRead.get(scratch, 0, camW)
                    yDst.put(scratch, 0, camW)
                }
                yDst.position(0)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tileYTexIds[camIdx])
                if (realloc) {
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
                        camW, height, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, yDst
                    )
                } else {
                    GLES20.glTexSubImage2D(
                        GLES20.GL_TEXTURE_2D, 0, 0, 0,
                        camW, height, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, yDst
                    )
                }

                uvDst.clear()
                for (row in 0 until height / 2) {
                    uvRead.position(row * stripW + x0)
                    uvRead.get(scratch, 0, camW)
                    uvDst.put(scratch, 0, camW)
                }
                uvDst.position(0)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tileUvTexIds[camIdx])
                if (realloc) {
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA,
                        camW / 2, height / 2, 0, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, uvDst
                    )
                } else {
                    GLES20.glTexSubImage2D(
                        GLES20.GL_TEXTURE_2D, 0, 0, 0,
                        camW / 2, height / 2, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, uvDst
                    )
                }
            }

            uploadedW = camW
            uploadedH = height
            uploadedTileMode = true
        }

        private fun bindTexturesForCamera(useTileMode: Boolean, camIdx: Int) {
            val yId = if (useTileMode) tileYTexIds[camIdx] else stripTexIds[0]
            val uvId = if (useTileMode) tileUvTexIds[camIdx] else stripTexIds[1]
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uvId)
        }

        private fun drawSingle(
            useTileMode: Boolean,
            camIdx: Int,
            camCount: Int,
            stripW: Int,
            srcAspect: Float,
            mode: ScaleMode
        ) {
            val viewAspect = viewW.toFloat() / viewH.toFloat()
            val (base0, base1) = sliceRangeU(useTileMode, camIdx, camCount, stripW, 0f, 1f)
            GLES20.glUniform1f(uSliceOriginLoc, base0)
            GLES20.glUniform1f(uSliceSpanLoc, (base1 - base0).coerceAtLeast(1e-5f))
            if (mode == ScaleMode.COVER_CROP) {
                val uv = coverCropUv(srcAspect, viewAspect)
                val (u0, u1) = sliceRangeU(useTileMode, camIdx, camCount, stripW, uv[0], uv[2])
                drawQuad(-1f, -1f, 1f, 1f, u0, uv[1], u1, uv[3])
            } else {
                val (l, b, r, t) = fitCenterRect(-1f, -1f, 1f, 1f, srcAspect, viewAspect)
                drawQuad(l, b, r, t, base0, 0f, base1, 1f)
            }
        }

        private fun drawTile(
            left: Float,
            bottom: Float,
            right: Float,
            top: Float,
            useTileMode: Boolean,
            camIdx: Int,
            camCount: Int,
            stripW: Int,
            srcAspect: Float,
            dstAspect: Float,
            mode: ScaleMode
        ) {
            val (base0, base1) = sliceRangeU(useTileMode, camIdx, camCount, stripW, 0f, 1f)
            GLES20.glUniform1f(uSliceOriginLoc, base0)
            GLES20.glUniform1f(uSliceSpanLoc, (base1 - base0).coerceAtLeast(1e-5f))
            if (mode == ScaleMode.COVER_CROP) {
                // Fill quadrant edge-to-edge without distortion while preserving lens center for dewarp
                val uv = coverCropUv(srcAspect, dstAspect)
                val (u0, u1) = sliceRangeU(useTileMode, camIdx, camCount, stripW, uv[0], uv[2])
                drawQuad(left, bottom, right, top, u0, uv[1], u1, uv[3])
            } else {
                // Preserve the full original camera FOV without center-cropping ("lupa" zoom)
                val (l, b, r, t) = fitCenterRect(left, bottom, right, top, srcAspect, dstAspect)
                drawQuad(l, b, r, t, base0, 0f, base1, 1f)
            }
        }

        /** Maps local [0, 1] U coords into a camera slice with a 1-texel inset to prevent strip bleed. */
        private fun sliceRangeU(
            useTileMode: Boolean,
            camIdx: Int,
            camCount: Int,
            stripW: Int,
            localU0: Float,
            localU1: Float
        ): Pair<Float, Float> {
            if (useTileMode || camCount <= 1) return localU0 to localU1
            val sliceW = 1f / camCount.toFloat()
            val eps = (1.5f / stripW.toFloat()).coerceAtMost(sliceW * 0.02f)
            val base0 = camIdx * sliceW + eps
            val base1 = (camIdx + 1) * sliceW - eps
            val span = base1 - base0
            return (base0 + localU0 * span) to (base0 + localU1 * span)
        }

        private fun drawQuad(
            left: Float,
            bottom: Float,
            right: Float,
            top: Float,
            u0: Float,
            v0: Float,
            u1: Float,
            v1: Float
        ) {
            quadArray[0] = left;  quadArray[1] = bottom; quadArray[2] = u0; quadArray[3] = v1
            quadArray[4] = right; quadArray[5] = bottom; quadArray[6] = u1; quadArray[7] = v1
            quadArray[8] = left;  quadArray[9] = top;    quadArray[10] = u0; quadArray[11] = v0
            quadArray[12] = right; quadArray[13] = top;  quadArray[14] = u1; quadArray[15] = v0

            quadBuf.clear()
            quadBuf.put(quadArray)

            quadBuf.position(0)
            GLES20.glEnableVertexAttribArray(aPosLoc)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 4 * 4, quadBuf)

            quadBuf.position(2)
            GLES20.glEnableVertexAttribArray(aTexLoc)
            GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 4 * 4, quadBuf)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(aPosLoc)
            GLES20.glDisableVertexAttribArray(aTexLoc)
        }

        private fun trackRenderFps() {
            val now = System.currentTimeMillis()
            if (fpsWindowStartMs == 0L) fpsWindowStartMs = now
            fpsWindowCount++
            val elapsed = now - fpsWindowStartMs
            if (elapsed >= 1_000L) {
                renderedFps = (fpsWindowCount * 1000f) / elapsed.toFloat()
                fpsWindowCount = 0
                fpsWindowStartMs = now
            }
        }

        private fun configureTexture(id: Int) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        private fun buildProgram(vsSrc: String, fsSrc: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
            if (vs == 0) return 0
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
            if (fs == 0) {
                GLES20.glDeleteShader(vs)
                return 0
            }
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            val status = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            if (status[0] == 0) {
                Log.e(TAG, "GL program link failed: ${GLES20.glGetProgramInfoLog(prog)}")
                GLES20.glDeleteProgram(prog)
                return 0
            }
            return prog
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                Log.e(TAG, "GL shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
                GLES20.glDeleteShader(shader)
                return 0
            }
            return shader
        }
    }

    companion object {
        private const val TAG = "AvmLivePreviewView"
        private const val TILE_MODE_WIDTH_THRESHOLD = 4096

        /**
         * Fits a source rect of aspect [srcAspect] inside NDC box ([left], [bottom], [right], [top])
         * of aspect [dstAspect] without cropping or magnifying.
         */
        internal fun fitCenterRect(
            left: Float,
            bottom: Float,
            right: Float,
            top: Float,
            srcAspect: Float,
            dstAspect: Float
        ): FloatArray {
            val cx = (left + right) * 0.5f
            val cy = (bottom + top) * 0.5f
            var halfW = (right - left) * 0.5f
            var halfH = (top - bottom) * 0.5f
            if (srcAspect > 0f && dstAspect > 0f) {
                if (dstAspect > srcAspect) {
                    halfW *= (srcAspect / dstAspect).coerceIn(0.1f, 1f)
                } else if (dstAspect < srcAspect) {
                    halfH *= (dstAspect / srcAspect).coerceIn(0.1f, 1f)
                }
            }
            return floatArrayOf(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        }

        /**
         * Returns symmetric local `[u0, v0, u1, v1]` crop coordinates within `[0, 1]` so a source
         * frame of aspect [srcAspect] fills a destination box of aspect [dstAspect] without distortion.
         */
        internal fun coverCropUv(srcAspect: Float, dstAspect: Float): FloatArray {
            if (srcAspect <= 0f || dstAspect <= 0f) return floatArrayOf(0f, 0f, 1f, 1f)
            return if (dstAspect > srcAspect) {
                val visV = (srcAspect / dstAspect).coerceIn(0.1f, 1f)
                val padV = (1f - visV) * 0.5f
                floatArrayOf(0f, padV, 1f, 1f - padV)
            } else if (dstAspect < srcAspect) {
                val visU = (dstAspect / srcAspect).coerceIn(0.1f, 1f)
                val padU = (1f - visU) * 0.5f
                floatArrayOf(padU, 0f, 1f - padU, 1f)
            } else {
                floatArrayOf(0f, 0f, 1f, 1f)
            }
        }

        /**
         * Pure-Kotlin mirror of the fragment shader's radial barrel-distortion correction.
         * Negative [k1] pulls fisheye corners inward so straight lines flatten out (no "lupa").
         */
        internal fun computeDewarpUv(
            localU: Float,
            localV: Float,
            srcAspect: Float,
            k1: Float
        ): Pair<Float, Float> {
            val px = (localU - 0.5f) * srcAspect
            val py = localV - 0.5f
            val r2 = px * px + py * py
            val scale = 1.0f + k1 * r2
            val wu = ((px * scale) / srcAspect) + 0.5f
            val wv = (py * scale) + 0.5f
            return wu to wv
        }

        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        // NV21: Y in GL_LUMINANCE (.r), interleaved V (.r) + U (.a) in GL_LUMINANCE_ALPHA
        // Includes optional aspect-corrected radial barrel undistortion (uK1 <= 0) for BYD AVM fisheye lenses.
        private const val FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexY;
            uniform sampler2D uTexUV;
            uniform float uK1;
            uniform float uSrcAspect;
            uniform float uSliceOrigin;
            uniform float uSliceSpan;
            void main() {
                float localU = (vTexCoord.x - uSliceOrigin) / uSliceSpan;
                float localV = vTexCoord.y;
                vec2 sampleUv = vTexCoord;
                if (uK1 != 0.0) {
                    vec2 p = vec2((localU - 0.5) * uSrcAspect, localV - 0.5);
                    float r2 = dot(p, p);
                    float scale = 1.0 + uK1 * r2;
                    vec2 warped = vec2((p.x * scale) / uSrcAspect + 0.5, p.y * scale + 0.5);
                    if (warped.x < 0.0 || warped.x > 1.0 || warped.y < 0.0 || warped.y > 1.0) {
                        gl_FragColor = vec4(0.031, 0.067, 0.118, 1.0);
                        return;
                    }
                    sampleUv = vec2(uSliceOrigin + warped.x * uSliceSpan, warped.y);
                }
                float y = texture2D(uTexY, sampleUv).r;
                vec4 vu = texture2D(uTexUV, sampleUv);
                float v = vu.r - 0.5;
                float u = vu.a - 0.5;
                float r = y + 1.402 * v;
                float g = y - 0.344136 * u - 0.714136 * v;
                float b = y + 1.772 * u;
                gl_FragColor = vec4(clamp(vec3(r, g, b), 0.0, 1.0), 1.0);
            }
        """

        internal fun isRobolectric(): Boolean {
            val fp = Build.FINGERPRINT.orEmpty()
            val hw = Build.HARDWARE.orEmpty()
            return fp.contains("robolectric", ignoreCase = true) ||
                hw.contains("robolectric", ignoreCase = true)
        }
    }
}
