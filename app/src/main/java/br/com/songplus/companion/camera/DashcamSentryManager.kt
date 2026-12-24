package br.com.songplus.companion.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaRecorder
import android.util.Size
import br.com.songplus.companion.data.AppPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

data class ClipItem(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val timestampMs: Long,
    val isSentry: Boolean
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("path", path)
        put("sizeBytes", sizeBytes)
        put("timestampMs", timestampMs)
        put("isSentry", isSentry)
    }

    fun formattedSize(): String = when {
        sizeBytes >= 1024L * 1024L -> "${"%.1f".format(Locale("pt", "BR"), sizeBytes / (1024.0 * 1024.0))} MB"
        sizeBytes >= 1024L -> "${sizeBytes / 1024L} KB"
        else -> "$sizeBytes B"
    }
}

data class CameraDescriptor(
    val id: String,
    val facingLabel: String,
    val lensFacing: Int,
    val bestVideoWidth: Int,
    val bestVideoHeight: Int,
    val analysisWidth: Int,
    val analysisHeight: Int
) {
    fun displayLabel(): String {
        val res = if (bestVideoWidth > 0 && bestVideoHeight > 0) "${bestVideoWidth}×${bestVideoHeight}" else "res. padrão"
        return "Câm $id · $facingLabel ($res)"
    }
}

/**
 * Local Dashcam & Sentry clip manager with ring-buffer quota pruning,
 * locked Sentry clip preservation, low-SoC battery auto-pause (default 20%),
 * Camera2 descriptor/size selection, safe file lookup, and event clip promotion.
 */
class DashcamSentryManager(
    private val context: Context,
    private val prefs: AppPrefs,
    private val baseDir: File = File(context.filesDir, "dashcam_clips")
) {
    private val loopDir = File(baseDir, "loop").apply { mkdirs() }
    private val sentryDir = File(baseDir, "sentry").apply { mkdirs() }

    fun shouldPauseForLowBattery(socPercent: Int): Boolean {
        return socPercent <= prefs.sentryMinBatteryPercent
    }

    fun probeCameras(): List<String> {
        return runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return emptyList()
            cm.cameraIdList.toList()
        }.getOrDefault(emptyList())
    }

    /** BYD AVM views (grid + 4 cameras) when `android.hardware.AVMCamera` exists on the head-unit. */
    fun describeAvmViews(): List<CameraDescriptor> {
        if (!AvmCameraBackend.isSupported()) return emptyList()
        val grid = CameraDescriptor(
            id = AvmFrameCropper.VIEW_GRID, facingLabel = "360° · 4 câmeras (grade 2×2)", lensFacing = LENS_AVM,
            bestVideoWidth = 1280, bestVideoHeight = 960, analysisWidth = 320, analysisHeight = 240
        )
        val singles = AvmFrameCropper.DEFAULT_CAMERA_LABELS.mapIndexed { i, label ->
            CameraDescriptor(
                id = AvmFrameCropper.cameraIdForIndex(i + 1), facingLabel = "360° · $label", lensFacing = LENS_AVM,
                bestVideoWidth = 1280, bestVideoHeight = 960, analysisWidth = 320, analysisHeight = 240
            )
        }
        return listOf(grid) + singles
    }

    fun describeCameras(): List<CameraDescriptor> {
        val avm = describeAvmViews()
        return avm + describeCamera2()
    }

    private fun describeCamera2(): List<CameraDescriptor> {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return emptyList()
        return runCatching {
            cm.cameraIdList.map { id ->
                val chars = cm.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: -1
                val facingLabel = when (facing) {
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "Externa/AVM"
                    CameraCharacteristics.LENS_FACING_BACK -> "Traseira/Frontal"
                    CameraCharacteristics.LENS_FACING_FRONT -> "Interna/Frontal"
                    else -> "Desconhecida"
                }
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val videoSizes = map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
                val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
                val bestVideo = pickBestVideoSize(videoSizes.map { it.width to it.height })
                val bestYuv = pickBestAnalysisSize(yuvSizes.map { it.width to it.height })
                CameraDescriptor(
                    id = id,
                    facingLabel = facingLabel,
                    lensFacing = facing,
                    bestVideoWidth = bestVideo.first,
                    bestVideoHeight = bestVideo.second,
                    analysisWidth = bestYuv.first,
                    analysisHeight = bestYuv.second
                )
            }
        }.getOrDefault(emptyList())
    }

    fun resolvePreferredCamera(descriptors: List<CameraDescriptor> = describeCameras()): CameraDescriptor? {
        if (descriptors.isEmpty()) return null
        val preferredId = prefs.dashcamCameraId
        if (preferredId.isBlank()) {
            descriptors.firstOrNull { it.lensFacing == LENS_AVM }?.let { return it }
        }
        if (preferredId.isNotBlank()) {
            descriptors.firstOrNull { it.id == preferredId }?.let { return it }
        }
        return descriptors.firstOrNull { it.lensFacing == CameraCharacteristics.LENS_FACING_EXTERNAL }
            ?: descriptors.firstOrNull { it.lensFacing == CameraCharacteristics.LENS_FACING_BACK }
            ?: descriptors.firstOrNull { it.lensFacing == CameraCharacteristics.LENS_FACING_FRONT }
            ?: descriptors.first()
    }

    fun createClip(isSentry: Boolean, label: String = "cam", payloadBytes: ByteArray = ByteArray(0)): File {
        val file = allocateClipFile(isSentry, label)
        if (payloadBytes.isNotEmpty()) {
            file.writeBytes(payloadBytes)
        }
        return file
    }

    fun allocateClipFile(isSentry: Boolean, label: String = "cam"): File {
        val dir = if (isSentry) sentryDir else loopDir
        if (!dir.exists()) dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val safeLabel = label.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val prefix = if (isSentry) "SENTRY" else "LOOP"
        return File(dir, "${prefix}_${stamp}_${safeLabel}.mp4")
    }

    /**
     * Copies a loop clip into `sentry/` so the ring-buffer quota pruner protects it.
     */
    fun promoteClipToSentry(sourceFile: File, label: String = "event"): File? {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return null
        val dest = allocateClipFile(isSentry = true, label = label)
        return runCatching {
            sourceFile.copyTo(dest, overwrite = true)
            dest
        }.getOrNull()
    }

    fun latestLoopClip(): File? =
        loopDir.listFiles()?.filter { it.isFile && it.length() > 0L }?.maxByOrNull { it.lastModified() }

    /**
     * Safe lookup by bare filename (blocks path traversal like `../`).
     */
    fun findClipFileByName(rawName: String): File? {
        val safeName = rawName.trim()
        if (safeName.isEmpty() || safeName.contains('/') || safeName.contains('\\') || safeName.contains("..")) {
            return null
        }
        val sentryCandidate = File(sentryDir, safeName)
        if (sentryCandidate.isFile && sentryCandidate.exists()) return sentryCandidate
        val loopCandidate = File(loopDir, safeName)
        if (loopCandidate.isFile && loopCandidate.exists()) return loopCandidate
        return null
    }

    fun deleteClip(path: String): Boolean {
        val target = runCatching { File(path).canonicalFile }.getOrNull() ?: return false
        val root = runCatching { baseDir.canonicalFile }.getOrNull() ?: return false
        if (!target.path.startsWith(root.path + File.separator)) return false
        return target.isFile && target.delete()
    }

    /**
     * Permanently deletes every recorded clip (loop and protected) inside [baseDir].
     * Returns `(deletedFileCount, freedBytes)`.
     */
    fun deleteAllClips(): Pair<Int, Long> {
        var deletedCount = 0
        var freedBytes = 0L
        listOf(loopDir, sentryDir).forEach { dir ->
            dir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    val len = file.length().coerceAtLeast(0L)
                    if (file.delete()) {
                        deletedCount++
                        freedBytes += len
                    }
                }
            }
        }
        return deletedCount to freedBytes
    }

    fun totalStorageBytes(): Long = listClips().sumOf { it.sizeBytes }

    fun listClips(): List<ClipItem> {
        val loops = loopDir.listFiles()?.filter { it.isFile && it.length() >= 0L }?.map {
            ClipItem(it.name, it.absolutePath, it.length(), it.lastModified(), isSentry = false)
        }.orEmpty()
        val sentries = sentryDir.listFiles()?.filter { it.isFile && it.length() >= 0L }?.map {
            ClipItem(it.name, it.absolutePath, it.length(), it.lastModified(), isSentry = true)
        }.orEmpty()
        return (sentries + loops).sortedByDescending { it.timestampMs }
    }

    fun listClipsJson(): JSONArray = JSONArray().apply {
        listClips().forEach { put(it.toJson()) }
    }

    /**
     * Deletes oldest unlocked loop clips first until total clip storage <= [maxStorageMb].
     * Preserves locked Sentry clips unless all loop clips are gone and storage still exceeds limit.
     */
    fun pruneOldClips(maxStorageMb: Int = prefs.dashcamMaxStorageMb): Int {
        val maxBytes = maxStorageMb.toLong().coerceAtLeast(1L) * 1024L * 1024L
        return pruneOldClipsBytes(maxBytes)
    }

    fun pruneOldClipsBytes(maxBytes: Long): Int {
        val all = listClips().toMutableList()
        var total = all.sumOf { it.sizeBytes }
        var deleted = 0

        val oldLoops = all.filter { !it.isSentry }.sortedBy { it.timestampMs }
        for (clip in oldLoops) {
            if (total <= maxBytes) break
            val f = File(clip.path)
            if (f.delete()) {
                total -= clip.sizeBytes
                deleted++
            }
        }

        if (total > maxBytes) {
            val oldSentries = all.filter { it.isSentry }.sortedBy { it.timestampMs }
            for (clip in oldSentries) {
                if (total <= maxBytes) break
                val f = File(clip.path)
                if (f.delete()) {
                    total -= clip.sizeBytes
                    deleted++
                }
            }
        }

        return deleted
    }

    fun handleMotionFrame(
        prev: ByteArray,
        curr: ByteArray,
        socPercent: Int,
        onAlert: ((String) -> Unit)? = null
    ): Boolean {
        if (!prefs.sentryEnabled) return false
        if (shouldPauseForLowBattery(socPercent)) {
            onAlert?.invoke("Sentinela pausado: bateria em $socPercent% (limite ${prefs.sentryMinBatteryPercent}%).")
            return false
        }
        val diff = MotionDetector.computeFrameDiffPercent(prev, curr)
        if (MotionDetector.isMotionTriggered(diff, prefs.sentryMotionThresholdPercent)) {
            createClip(isSentry = true, label = "motion", payloadBytes = curr)
            onAlert?.invoke("Sentinela: movimento detectado (${"%.1f".format(diff)}%). Clipe salvo.")
            return true
        }
        return false
    }

    companion object {
        const val LENS_AVM = -100

        /**
         * Picks the best practical MP4 video size <= 1280x720 (preferred for DiLink 3.0 stability & storage).
         */
        fun pickBestVideoSize(sizes: List<Pair<Int, Int>>): Pair<Int, Int> {
            if (sizes.isEmpty()) return 1280 to 720
            val capped = sizes.filter { (w, h) -> w <= 1280 && h <= 720 && w >= 320 && h >= 240 }
            val exact720 = capped.firstOrNull { (w, h) -> w == 1280 && h == 720 }
            if (exact720 != null) return exact720
            if (capped.isNotEmpty()) {
                return capped.maxByOrNull { (w, h) -> w * h } ?: (1280 to 720)
            }
            return sizes.minByOrNull { (w, h) -> abs(w * h - (640 * 480)) } ?: (640 to 480)
        }

        /**
         * Picks a lightweight YUV_420_888 size near 320x240 for low-CPU motion analysis.
         */
        fun pickBestAnalysisSize(sizes: List<Pair<Int, Int>>): Pair<Int, Int> {
            if (sizes.isEmpty()) return 320 to 240
            val target = 320 * 240
            return sizes.minByOrNull { (w, h) -> abs(w * h - target) } ?: (320 to 240)
        }

        fun toSize(pair: Pair<Int, Int>): Size = Size(pair.first, pair.second)
    }
}
