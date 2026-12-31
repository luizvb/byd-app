package br.com.songplus.companion.camera

import android.util.Log
import dalvik.system.PathClassLoader
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Reflection bridge to BYD's vendor surround-view camera class `android.hardware.AVMCamera`
 * (DiLink 3.0 / 4.0). Standard Camera2 does NOT expose the 4 AVM cameras on these head-units,
 * which is why Camera2 probing returned "no cameras" on the car.
 *
 * The class lives in `/system/framework/bmmcamera.jar`. It is either part of the boot classpath
 * or must be loaded explicitly with a [PathClassLoader] (done as a fallback below).
 * Requires the privileged permissions `BYDAUTO_PANORAMA_COMMON/GET/SET`
 * (granted over local ADB by [PERMISSIONS_TO_GRANT]).
 *
 * Frame: a single NV21 "mosaic strip" with the 4 cameras side by side (typically 5120×960).
 */
class AvmCameraBackend {

    interface Listener {
        /** [data] is only valid during the call – copy it. */
        fun onFrame(data: ByteArray, dataSize: Int, width: Int, height: Int, timestamp: Long)
        fun onState(message: String)
    }

    @Volatile private var camera: Any? = null
    @Volatile private var running = false
    private var cls: Class<*>? = null
    private var listener: Listener? = null
    private var worker: Thread? = null

    @Volatile var lastDiagnostics: String = ""
        private set

    val isRunning: Boolean get() = running

    @Synchronized
    fun start(l: Listener, cameraId: Int = 0, previewW: Int = PREVIEW_WIDTH, previewH: Int = PREVIEW_HEIGHT) {
        if (running) return
        listener = l
        running = true
        worker = Thread({ openAndStream(cameraId, previewW, previewH) }, "avm-camera-open").also { it.start() }
    }

    @Synchronized
    fun stop() {
        running = false
        val w = worker
        worker = null
        val cam = camera
        camera = null
        val c = cls
        if (cam != null && c != null) {
            closeCameraReflective(c, cam)
        }
        // Wait briefly for an in-flight openAndStream() so restart never races the old worker thread.
        if (w != null && w !== Thread.currentThread()) {
            runCatching { w.join(STOP_JOIN_TIMEOUT_MS) }
        }
    }

    private fun closeCameraReflective(c: Class<*>, cam: Any) {
        runCatching { c.getMethod("disablePreviewCallback", Int::class.javaPrimitiveType).invoke(cam, 0) }
        runCatching { findMethod(c, "setPreviewCallback").invoke(cam, null) }
        runCatching { findMethod(c, "setEventCallback").invoke(cam, null) }
        runCatching { c.getMethod("stopPreview").invoke(cam) }
        runCatching { c.getMethod("close").invoke(cam) }
    }

    private fun state(msg: String) {
        Log.i(TAG, msg)
        lastDiagnostics = msg
        listener?.onState(msg)
    }

    private fun findMethod(c: Class<*>, name: String): Method =
        c.methods.first { it.name == name && it.parameterTypes.size == 1 }

    private fun openAndStream(cameraId: Int, previewW: Int, previewH: Int) {
        try {
            val avm = loadAvmClass()
            if (avm == null) {
                state("AVMCamera indisponível nesta central (classe não encontrada).")
                running = false
                return
            }
            if (!running) return
            cls = avm
            state("Abrindo câmera AVM $cameraId…")
            val cam = avm.getMethod("open", Int::class.javaPrimitiveType).invoke(null, cameraId)
            if (cam == null) {
                state("AVM open() devolveu null – câmera em uso por outro app (feche a vista 360° da BYD).")
                running = false
                return
            }
            if (!running) {
                runCatching { avm.getMethod("close").invoke(cam) }
                return
            }
            camera = cam

            val loader = avm.classLoader
            val previewIface = loadNested(avm, loader, "IPreviewCallback")
            val eventIface = loadNested(avm, loader, "IEventCallback")

            if (eventIface != null && running) {
                val eventProxy = Proxy.newProxyInstance(eventIface.classLoader, arrayOf(eventIface), InvocationHandler { _, m, args ->
                    if (m.name == "onEvent" && args != null && args.size >= 4) {
                        Log.i(TAG, "AVM event ${args[1]} (${args[2]}, ${args[3]})")
                    }
                    null
                })
                runCatching { findMethod(avm, "setEventCallback").invoke(cam, eventProxy) }
            }

            if (previewIface == null) {
                state("AVMCamera sem interface IPreviewCallback – firmware não suportado.")
                running = false
                closeCameraReflective(avm, cam)
                if (camera === cam) camera = null
                return
            }
            if (!running) {
                closeCameraReflective(avm, cam)
                if (camera === cam) camera = null
                return
            }
            var firstFrame = true
            var lastFrameTs = Long.MIN_VALUE
            var duplicateStreak = 0
            val previewProxy = Proxy.newProxyInstance(previewIface.classLoader, arrayOf(previewIface), InvocationHandler { _, m, args ->
                if (m.name == "onPreview" && running && args != null && args.size >= 8) {
                    val data = args[1] as? ByteArray
                    val width = (args[2] as? Int) ?: 0
                    val height = (args[3] as? Int) ?: 0
                    val dataSize = (args[5] as? Int) ?: (data?.size ?: 0)
                    val ts = (args[7] as? Long) ?: 0L
                    if (data != null) {
                        // Drop duplicate or out-of-order HAL timestamps, but accept HAL restart/wrap after 5 drops.
                        if (ts > 0L && ts <= lastFrameTs) {
                            duplicateStreak++
                            if (duplicateStreak < TS_RESET_AFTER_DROPS) return@InvocationHandler null
                        }
                        duplicateStreak = 0
                        if (ts > 0L) lastFrameTs = ts
                        if (firstFrame) {
                            firstFrame = false
                            state("AVM transmitindo: ${width}×${height} fmt=${args[4]} bytes=$dataSize")
                        }
                        listener?.onFrame(data, minOf(dataSize, data.size), width, height, ts)
                    }
                }
                null
            })
            if (!running) {
                closeCameraReflective(avm, cam)
                if (camera === cam) camera = null
                return
            }
            findMethod(avm, "setPreviewCallback").invoke(cam, previewProxy)

            val sizeOk = runCatching {
                avm.getMethod("setPreviewSize", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(cam, previewW, previewH) as? Boolean
            }.getOrNull()
            if (!running) {
                closeCameraReflective(avm, cam)
                if (camera === cam) camera = null
                return
            }
            val fpsSet = runCatching {
                val method = avm.getMethod("setCameraFps", Int::class.javaPrimitiveType)
                when {
                    (method.invoke(cam, TARGET_PREVIEW_FPS) as? Boolean) == true -> TARGET_PREVIEW_FPS.toString()
                    (method.invoke(cam, FALLBACK_FPS) as? Boolean) == true -> FALLBACK_FPS.toString()
                    else -> "native"
                }
            }.getOrDefault("native")
            if (!running) {
                closeCameraReflective(avm, cam)
                if (camera === cam) camera = null
                return
            }
            val cbOk = runCatching {
                avm.getMethod("enablePreviewCallback", Int::class.javaPrimitiveType).invoke(cam, 0) as? Boolean
            }.getOrNull()
            if (!running) {
                closeCameraReflective(avm, cam)
                if (camera === cam) camera = null
                return
            }
            val started = runCatching { avm.getMethod("startPreview").invoke(cam) as? Boolean }.getOrNull()
            if (!running) {
                closeCameraReflective(avm, cam)
                if (camera === cam) camera = null
                return
            }
            state("AVM configurada: size=$sizeOk fps=$fpsSet callback=$cbOk preview=$started · aguardando frame…")
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            val msg = when {
                cause is SecurityException || cause.message?.contains("permission", true) == true ->
                    "AVM sem permissão BYDAUTO_PANORAMA_* – ative o ADB local para conceder automaticamente."
                else -> "Falha ao abrir AVM: ${cause.javaClass.simpleName}: ${cause.message}"
            }
            Log.e(TAG, "AVM open failed", t)
            state(msg)
            running = false
            val cam = camera
            camera = null
            val c = cls
            if (cam != null && c != null) {
                closeCameraReflective(c, cam)
            }
        }
    }

    private fun loadNested(avm: Class<*>, loader: ClassLoader?, simple: String): Class<*>? {
        avm.declaredClasses.firstOrNull { it.simpleName == simple }?.let { return it }
        return runCatching { Class.forName("android.hardware.AVMCamera\$$simple", false, loader) }.getOrNull()
    }

    companion object {
        private const val TAG = "AvmCameraBackend"
        private const val STOP_JOIN_TIMEOUT_MS = 500L
        private const val TS_RESET_AFTER_DROPS = 5
        const val CLASS_NAME = "android.hardware.AVMCamera"
        const val VENDOR_JAR = "/system/framework/bmmcamera.jar"
        const val PREVIEW_WIDTH = 1280
        const val PREVIEW_HEIGHT = 960
        // BYD DiLink 3.0 AVM sensors run natively at 25/30 fps; forcing 60 fps causes HAL judder/shaking.
        const val TARGET_PREVIEW_FPS = 30
        const val FALLBACK_FPS = 25
        const val MAX_FPS = TARGET_PREVIEW_FPS

        val PERMISSIONS_TO_GRANT = listOf(
            "android.permission.BYDAUTO_PANORAMA_COMMON",
            "android.permission.BYDAUTO_PANORAMA_GET",
            "android.permission.BYDAUTO_PANORAMA_SET",
            "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO"
        )

        @Volatile private var cachedClass: Class<*>? = null

        /** Boot classpath first, then explicit load of the vendor jar. */
        fun loadAvmClass(): Class<*>? {
            cachedClass?.let { return it }
            val boot = runCatching { Class.forName(CLASS_NAME) }.getOrNull()
            if (boot != null) return boot.also { cachedClass = it }
            val jar = File(VENDOR_JAR)
            if (!jar.isFile) return null
            return runCatching {
                val loader = PathClassLoader(
                    VENDOR_JAR,
                    "/system/lib64:/system/lib:/vendor/lib64:/vendor/lib",
                    AvmCameraBackend::class.java.classLoader
                )
                Class.forName(CLASS_NAME, true, loader)
            }.onFailure { Log.w(TAG, "Vendor jar load failed", it) }.getOrNull()?.also { cachedClass = it }
        }

        fun isSupported(): Boolean = loadAvmClass() != null

        /** Human readable probe for the Diagnostics/camera status line. */
        fun probeSummary(): String {
            val bootOk = runCatching { Class.forName(CLASS_NAME) }.isSuccess
            val jarOk = File(VENDOR_JAR).isFile
            val loaded = loadAvmClass() != null
            return "AVMCamera: classe=${if (loaded) "OK" else "ausente"} " +
                "(boot=${if (bootOk) "sim" else "não"}, bmmcamera.jar=${if (jarOk) "sim" else "não"})"
        }

        /** Shell commands (run over local ADB) that grant BYD camera permissions to [pkg]. */
        fun grantCommands(pkg: String): List<String> =
            PERMISSIONS_TO_GRANT.map { "pm grant $pkg $it" }
    }
}
