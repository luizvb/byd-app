package br.com.songplus.mobile.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MobileCacheRepository(private val rootDir: File) {

    constructor(context: Context) : this(File(context.filesDir, "mobile_cache"))

    private val bundleFile: File get() = File(rootDir, "latest_bundle.json")
    private val snapshotFile: File get() = File(rootDir, "latest_snapshot.jpg")
    private val routesDir: File get() = File(rootDir, "routes")
    val clipsDir: File get() = File(rootDir, "clips")

    init {
        rootDir.mkdirs()
        routesDir.mkdirs()
        clipsDir.mkdirs()
    }

    @Synchronized
    fun saveBundle(bundle: CarSyncBundle) {
        rootDir.mkdirs()
        bundleFile.writeText(bundle.toJson(includeSnapshotBase64 = false).toString(), Charsets.UTF_8)
        bundle.latestSnapshotJpeg?.takeIf { it.isNotEmpty() }?.let { bytes ->
            snapshotFile.writeBytes(bytes)
        }
    }

    @Synchronized
    fun loadBundle(): CarSyncBundle? {
        if (!bundleFile.exists()) return null
        return runCatching {
            val base = CarSyncBundle.fromJson(JSONObject(bundleFile.readText(Charsets.UTF_8)))
            val snap = if (snapshotFile.exists() && snapshotFile.length() > 0L) {
                snapshotFile.readBytes()
            } else {
                base.latestSnapshotJpeg
            }
            base.copy(latestSnapshotJpeg = snap)
        }.getOrNull()
    }

    @Synchronized
    fun saveSnapshot(jpegBytes: ByteArray) {
        rootDir.mkdirs()
        snapshotFile.writeBytes(jpegBytes)
    }

    @Synchronized
    fun loadSnapshot(): ByteArray? =
        if (snapshotFile.exists() && snapshotFile.length() > 0L) snapshotFile.readBytes() else null

    @Synchronized
    fun saveRouteDetail(routeId: String, json: String) {
        routesDir.mkdirs()
        File(routesDir, "${safeFileName(routeId)}.json").writeText(json, Charsets.UTF_8)
    }

    @Synchronized
    fun loadRouteDetail(routeId: String): String? {
        val f = File(routesDir, "${safeFileName(routeId)}.json")
        return if (f.exists()) f.readText(Charsets.UTF_8) else null
    }

    fun clipCacheFile(clipName: String): File {
        clipsDir.mkdirs()
        return File(clipsDir, safeFileName(clipName))
    }

    @Synchronized
    fun clearCache() {
        bundleFile.delete()
        snapshotFile.delete()
        routesDir.listFiles()?.forEach { it.delete() }
        clipsDir.listFiles()?.forEach { it.delete() }
    }

    @Synchronized
    fun cacheSummary(): String {
        val total = dirSize(rootDir)
        val mb = total / (1024.0 * 1024.0)
        val clips = clipsDir.listFiles()?.size ?: 0
        val routes = routesDir.listFiles()?.size ?: 0
        return "${"%.2f".format(Locale("pt", "BR"), mb)} MB · $clips clipe(s) · $routes rota(s) em cache"
    }

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun safeFileName(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "item" }
}
