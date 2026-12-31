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
        sizeBytes >= 1024L * 1024L * 1024L -> "${"%.2f".format(Locale("pt", "BR"), sizeBytes / (1024.0 * 1024.0 * 1024.0))} GB"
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

    private val mp4InfoCache = java.util.concurrent.ConcurrentHashMap<String, CachedMp4Info>()

    private data class CachedMp4Info(
        val sizeBytes: Long,
        val lastModifiedMs: Long,
        val info: Mp4Validator.Mp4Info
    )

    fun invalidateCache(path: String? = null) {
        if (path == null) mp4InfoCache.clear() else mp4InfoCache.remove(path)
    }

    @Deprecated("Parked Sentry mode was retired in commit 625b738; kept for legacy SongPlusV2FeaturesTest.")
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
            invalidateCache(file.absolutePath)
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
     * Protects a loop clip into `sentry/` using a zero-copy hard link (`Os.link`) when supported
     * by the filesystem, falling back to an atomic copy + rename if hard linking fails.
     * Keeps [sourceFile] intact so existing callers remain unaffected while avoiding doubled disk usage.
     */
    fun promoteClipToSentry(sourceFile: File, label: String = "event"): File? {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) return null
        if (Mp4Validator.isTempOrIncompleteName(sourceFile.name)) return null
        val dest = allocateClipFile(isSentry = true, label = label)
        val hardLinked = runCatching {
            android.system.Os.link(sourceFile.absolutePath, dest.absolutePath)
            dest.isFile && dest.length() == sourceFile.length()
        }.getOrDefault(false)
        if (hardLinked) {
            invalidateCache(dest.absolutePath)
            return dest
        }
        runCatching { if (dest.exists()) dest.delete() }
        val tmp = Mp4Validator.tempFileFor(dest)
        return runCatching {
            sourceFile.copyTo(tmp, overwrite = true)
            if (tmp.length() != sourceFile.length()) {
                runCatching { tmp.delete() }
                return@runCatching null
            }
            val result = if (tmp.renameTo(dest)) {
                dest
            } else {
                tmp.copyTo(dest, overwrite = true)
                runCatching { tmp.delete() }
                dest.takeIf { it.isFile && it.length() == sourceFile.length() }
            }
            if (result != null) invalidateCache(result.absolutePath)
            result
        }.onFailure {
            runCatching { tmp.delete() }
        }.getOrNull()
    }

    fun isValidPlayableMp4(file: File): Boolean = inspectCached(file).isValid && !Mp4Validator.isTempOrIncompleteName(file.name)

    fun latestLoopClip(): File? {
        val candidates = loopDir.listFiles()?.filter { isListableClipFile(it) }.orEmpty()
        if (candidates.isEmpty()) return null
        return candidates.filter { isValidPlayableMp4(it) }.maxByOrNull { it.lastModified() }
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
        val deleted = target.isFile && target.delete()
        if (deleted) invalidateCache(target.absolutePath)
        return deleted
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
        mp4InfoCache.clear()
        return deletedCount to freedBytes
    }

    /**
     * Recovers any valid fragmented MP4 `.tmp` recordings (`ftyp` + `moov` + `moof` + `mdat`)
     * left behind after an abrupt shutdown, and deletes stale non-recoverable `.tmp`/`.part` or
     * 0-byte `.mp4` files, skipping active canonical paths listed in [excludePaths].
     */
    fun recoverOrCleanupTempFiles(
        maxAgeMs: Long = 3_600_000L,
        excludePaths: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis()
    ): Pair<Int, Int> {
        val excluded = excludePaths.mapNotNull { runCatching { File(it).canonicalPath }.getOrNull() }.toSet()
        var recovered = 0
        var deleted = 0
        listOf(loopDir, sentryDir).forEach { dir ->
            dir.listFiles()?.forEach files@{ file ->
                if (!file.isFile) return@files
                val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return@files
                if (canonical in excluded) return@files
                val isTemp = Mp4Validator.isTempOrIncompleteName(file.name)
                if (isTemp && Mp4Validator.isRecoverableFmp4(file)) {
                    val finalName = file.name.replace(Regex("\\.(tmp|part)$", RegexOption.IGNORE_CASE), "")
                    if (finalName.endsWith(".mp4", ignoreCase = true)) {
                        val target = File(dir, finalName)
                        if (!target.exists() && file.renameTo(target)) {
                            invalidateCache(target.absolutePath)
                            recovered++
                            return@files
                        }
                    }
                }
                val isEmptyMp4 = file.name.endsWith(".mp4", ignoreCase = true) && file.length() <= 0L
                val isStale = (nowMs - file.lastModified()) >= maxAgeMs
                if ((isTemp && isStale) || isEmptyMp4) {
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        invalidateCache(file.absolutePath)
                        deleted++
                    }
                }
            }
        }
        return recovered to deleted
    }

    /** Backwards-compatible wrapper returning deleted count after attempting fMP4 recovery first. */
    fun cleanupStaleTempFiles(
        maxAgeMs: Long = 3_600_000L,
        excludePaths: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis()
    ): Int = recoverOrCleanupTempFiles(maxAgeMs, excludePaths, nowMs).second

    /** Hook for `ACTION_SHUTDOWN` / emergency flush: attempts to recover active fMP4 `.tmp` files. */
    fun finalizeAndFlushQuickly(excludePaths: Set<String> = emptySet()): Int {
        return recoverOrCleanupTempFiles(maxAgeMs = Long.MAX_VALUE, excludePaths = excludePaths).first
    }

    fun totalStorageBytes(): Long = listClips().sumOf { it.sizeBytes }

    fun listClips(): List<ClipItem> {
        val seen = HashSet<String>()
        val loops = loopDir.listFiles()?.filter { isListableClipFile(it) }?.map {
            seen.add(it.absolutePath)
            toClipItem(it, isSentry = false)
        }.orEmpty()
        val sentries = sentryDir.listFiles()?.filter { isListableClipFile(it) }?.map {
            seen.add(it.absolutePath)
            toClipItem(it, isSentry = true)
        }.orEmpty()
        if (mp4InfoCache.size > seen.size + 16) {
            mp4InfoCache.keys.retainAll(seen)
        }
        return (sentries + loops).sortedByDescending { it.timestampMs }
    }

    /** Lists only clips that pass structural MP4 container validation (`ftyp` + `moov` + `mdat`). */
    fun listPlayableClips(): List<ClipItem> = listClips().filter { it.isValidMp4 }

    private fun isListableClipFile(file: File): Boolean =
        file.isFile &&
            file.name.endsWith(".mp4", ignoreCase = true) &&
            !Mp4Validator.isTempOrIncompleteName(file.name) &&
            file.length() > 0L

    private fun inspectCached(file: File): Mp4Validator.Mp4Info {
        val path = file.absolutePath
        val size = file.length()
        val mod = file.lastModified()
        val cached = mp4InfoCache[path]
        if (cached != null && cached.sizeBytes == size && cached.lastModifiedMs == mod) {
            return cached.info
        }
        val info = Mp4Validator.inspect(file)
        mp4InfoCache[path] = CachedMp4Info(size, mod, info)
        return info
    }

    private fun toClipItem(file: File, isSentry: Boolean): ClipItem {
        val info = inspectCached(file)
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
     * Deletes oldest unlocked loop clips until loop storage fits within [maxStorageMb],
     * preserving protected clips under a separate protected quota (`maxProtectedMb`)
     * and optionally keeping canonical paths listed in [excludePaths] (e.g. a just-finished trip).
     */
    fun pruneOldClips(
        maxStorageMb: Int = prefs.dashcamMaxStorageMb,
        maxProtectedMb: Int = maxOf(maxStorageMb, DEFAULT_MIN_PROTECTED_QUOTA_MB),
        excludePaths: Set<String> = emptySet()
    ): Int {
        val maxLoopBytes = maxStorageMb.toLong().coerceAtLeast(1L) * 1024L * 1024L
        val maxProtectedBytes = maxProtectedMb.toLong().coerceAtLeast(1L) * 1024L * 1024L
        return pruneOldClipsBytes(
            maxBytes = maxLoopBytes,
            maxProtectedBytes = maxProtectedBytes,
            excludePaths = excludePaths
        )
    }

    fun pruneOldClipsBytes(
        maxBytes: Long,
        maxProtectedBytes: Long = maxOf(maxBytes, DEFAULT_MIN_PROTECTED_QUOTA_BYTES),
        excludePaths: Set<String> = emptySet()
    ): Int {
        val excluded = if (excludePaths.isEmpty()) {
            emptySet()
        } else {
            excludePaths.mapNotNull { runCatching { File(it).canonicalPath }.getOrNull() }.toSet()
        }
        val all = listClips()
        val loops = all.filter { !it.isSentry }.sortedBy { it.timestampMs }
        val sentries = all.filter { it.isSentry }.sortedBy { it.timestampMs }
        var total = all.sumOf { it.sizeBytes }
        var protectedTotal = sentries.sumOf { it.sizeBytes }
        var deleted = 0

        for (clip in loops) {
            if (total <= maxBytes) break
            val f = File(clip.path)
            if (excluded.isNotEmpty()) {
                val canonical = runCatching { f.canonicalPath }.getOrNull()
                if (canonical != null && canonical in excluded) continue
            }
            if (f.delete()) {
                invalidateCache(clip.path)
                total -= clip.sizeBytes
                deleted++
            }
        }

        // Protected clips have their own quota and are only pruned if they exceed maxProtectedBytes.
        if (protectedTotal > maxProtectedBytes) {
            for (clip in sentries) {
                if (protectedTotal <= maxProtectedBytes) break
                val f = File(clip.path)
                if (excluded.isNotEmpty()) {
                    val canonical = runCatching { f.canonicalPath }.getOrNull()
                    if (canonical != null && canonical in excluded) continue
                }
                if (f.delete()) {
                    invalidateCache(clip.path)
                    protectedTotal -= clip.sizeBytes
                    deleted++
                }
            }
        }

        return deleted
    }

    @Deprecated("Parked Sentry mode was retired in commit 625b738; kept for legacy SongPlusV2FeaturesTest.")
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
        const val DEFAULT_MIN_PROTECTED_QUOTA_MB = 1024
        const val DEFAULT_MIN_PROTECTED_QUOTA_BYTES = DEFAULT_MIN_PROTECTED_QUOTA_MB.toLong() * 1024L * 1024L

        /**
         * Formats the effective maximum single-file trip recording size for [maxStorageMb]
         * (e.g. `"3,7 GB"` or `"448 MB"`), reflecting the safe MP4 container ceiling and quota cap.
         */
        fun formatFileLimitGb(maxStorageMb: Int, freeDiskBytes: Long? = null): String {
            val maxBytes = AvmRecordingPipeline.computeEffectiveMaxFileBytes(maxStorageMb, freeDiskBytes)
            val ptBr = Locale("pt", "BR")
            return if (maxBytes >= 1024L * 1024L * 1024L) {
                "${"%.1f".format(ptBr, maxBytes / (1024.0 * 1024.0 * 1024.0))} GB"
            } else {
                "${maxBytes / (1024L * 1024L)} MB"
            }
        }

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
