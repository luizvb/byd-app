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
    val isSentry: Boolean,
    val isValidMp4: Boolean = true,
    val hasAudio: Boolean = false,
    val durationMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("path", path)
        put("sizeBytes", sizeBytes)
        put("timestampMs", timestampMs)
        put("isSentry", isSentry)
        put("isValidMp4", isValidMp4)
        put("hasAudio", hasAudio)
        put("durationMs", durationMs)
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
     * Copies a loop clip into `sentry/` atomically so the ring-buffer quota pruner protects it.
     */
    fun promoteClipToSentry(sourceFile: File, label: String = "event"): File? {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) return null
        if (Mp4Validator.isTempOrIncompleteName(sourceFile.name)) return null
        val dest = allocateClipFile(isSentry = true, label = label)
        val tmp = Mp4Validator.tempFileFor(dest)
        return runCatching {
            sourceFile.copyTo(tmp, overwrite = true)
            if (tmp.length() != sourceFile.length()) {
                runCatching { tmp.delete() }
                return@runCatching null
            }
            if (tmp.renameTo(dest)) {
                dest
            } else {
                tmp.copyTo(dest, overwrite = true)
                runCatching { tmp.delete() }
                dest.takeIf { it.isFile && it.length() == sourceFile.length() }
            }
        }.onFailure {
            runCatching { tmp.delete() }
        }.getOrNull()
    }

    fun isValidPlayableMp4(file: File): Boolean = Mp4Validator.isPlayableMp4(file)

    fun latestLoopClip(): File? {
        val candidates = loopDir.listFiles()?.filter { isListableClipFile(it) }.orEmpty()
        if (candidates.isEmpty()) return null
        return candidates.filter { Mp4Validator.isPlayableMp4(it) }.maxByOrNull { it.lastModified() }
            ?: candidates.maxByOrNull { it.lastModified() }
    }

    /**
     * Safe lookup by bare filename (blocks path traversal like `../`, temp files, non-MP4, and 0-byte files).
     */
    fun findClipFileByName(rawName: String): File? {
        val safeName = rawName.trim()
        if (safeName.isEmpty() || safeName.contains('/') || safeName.contains('\\') || safeName.contains("..")) {
            return null
        }
        if (Mp4Validator.isTempOrIncompleteName(safeName) || !safeName.endsWith(".mp4", ignoreCase = true)) {
            return null
        }
        val sentryCandidate = File(sentryDir, safeName)
        if (isListableClipFile(sentryCandidate)) return sentryCandidate
        val loopCandidate = File(loopDir, safeName)
        if (isListableClipFile(loopCandidate)) return loopCandidate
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

    /**
     * Removes orphaned `.tmp`/`.part` files older than [maxAgeMs] and 0-byte `.mp4` files,
     * skipping any canonical path listed in [excludePaths] (e.g. an actively recording segment).
     */
    fun cleanupStaleTempFiles(
        maxAgeMs: Long = 3_600_000L,
        excludePaths: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val excluded = excludePaths.mapNotNull { runCatching { File(it).canonicalPath }.getOrNull() }.toSet()
        var deleted = 0
        listOf(loopDir, sentryDir).forEach { dir ->
            dir.listFiles()?.forEach files@{ file ->
                if (!file.isFile) return@files
                val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return@files
                if (canonical in excluded) return@files
                val isTemp = Mp4Validator.isTempOrIncompleteName(file.name)
                val isEmptyMp4 = file.name.endsWith(".mp4", ignoreCase = true) && file.length() <= 0L
                val isStale = (nowMs - file.lastModified()) >= maxAgeMs
                if ((isTemp && isStale) || isEmptyMp4) {
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        deleted++
                    }
                }
            }
        }
        return deleted
    }

    fun totalStorageBytes(): Long = listClips().sumOf { it.sizeBytes }

    fun listClips(): List<ClipItem> {
        val loops = loopDir.listFiles()?.filter { isListableClipFile(it) }?.map {
            toClipItem(it, isSentry = false)
        }.orEmpty()
        val sentries = sentryDir.listFiles()?.filter { isListableClipFile(it) }?.map {
            toClipItem(it, isSentry = true)
        }.orEmpty()
        return (sentries + loops).sortedByDescending { it.timestampMs }
    }

    /** Lists only clips that pass structural MP4 container validation (`ftyp` + `moov` + `mdat`). */
    fun listPlayableClips(): List<ClipItem> = listClips().filter { it.isValidMp4 }

    private fun isListableClipFile(file: File): Boolean =
        file.isFile &&
            file.name.endsWith(".mp4", ignoreCase = true) &&
            !Mp4Validator.isTempOrIncompleteName(file.name) &&
            file.length() > 0L

    private fun toClipItem(file: File, isSentry: Boolean): ClipItem {
        val info = Mp4Validator.inspect(file)
        return ClipItem(
            name = file.name,
            path = file.absolutePath,
            sizeBytes = file.length(),
            timestampMs = file.lastModified(),
            isSentry = isSentry,
            isValidMp4 = info.isValid,
            hasAudio = info.hasAudio,
            durationMs = info.durationMs
        )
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
