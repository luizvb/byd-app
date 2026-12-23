package br.com.songplus.companion.camera

import android.content.Context
import android.hardware.camera2.CameraManager
import br.com.songplus.companion.data.AppPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
}

/**
 * Local Dashcam & Sentry clip manager with ring-buffer quota pruning,
 * locked Sentry clip preservation, low-SoC battery auto-pause (default 20%),
 * motion trigger hook, and safe Camera2 probe.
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

    fun createClip(isSentry: Boolean, label: String = "cam", payloadBytes: ByteArray = ByteArray(0)): File {
        val dir = if (isSentry) sentryDir else loopDir
        if (!dir.exists()) dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val safeLabel = label.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val prefix = if (isSentry) "SENTRY" else "LOOP"
        val file = File(dir, "${prefix}_${stamp}_${safeLabel}.mp4")
        file.writeBytes(payloadBytes)
        return file
    }

    fun listClips(): List<ClipItem> {
        val loops = loopDir.listFiles()?.map {
            ClipItem(it.name, it.absolutePath, it.length(), it.lastModified(), isSentry = false)
        }.orEmpty()
        val sentries = sentryDir.listFiles()?.map {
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
}
