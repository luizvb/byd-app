package br.com.songplus.companion.extras

import android.content.Context
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.DockRepository
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.LayoutContext
import br.com.songplus.companion.data.NavBarRepository
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.launcher.WidgetRepository
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Full local JSON backup & restore covering AppPrefs, all 3 contextual widget layouts,
 * driver profiles, split-screen presets, dock items, and trip/charge/SOH history.
 */
class BackupManager(
    private val context: Context,
    private val prefs: AppPrefs,
    private val widgetRepo: WidgetRepository,
    private val profileRepo: DriverProfileRepository,
    private val splitPresetRepo: SplitPresetRepository,
    private val dockRepo: DockRepository,
    private val tripRepo: TripAndBatteryRepository,
    private val navBarRepo: NavBarRepository? = null
) {
    private val backupDir = File(context.filesDir, "backups").apply { mkdirs() }
    private val latestBackupFile = File(backupDir, "song_plus_backup_latest.json")

    fun exportAllJson(): String {
        val widgetsObj = JSONObject()
        LayoutContext.entries.forEach { ctx ->
            val arr = JSONArray()
            widgetRepo.load(ctx).forEach { w ->
                arr.put(
                    JSONObject().apply {
                        put("id", w.id)
                        put("type", w.type.name)
                        put("title", w.title)
                        put("colSpan", w.colSpan)
                        put("accentHex", w.accentHex)
                    }
                )
            }
            widgetsObj.put(ctx.name, arr)
        }

        return JSONObject().apply {
            put("schemaVersion", 2)
            put("exportedAtMs", System.currentTimeMillis())
            put("prefs", prefs.exportRawMap())
            put("widgets", widgetsObj)
            put("profiles", JSONArray(profileRepo.exportJson()))
            put("splitPresets", JSONArray(splitPresetRepo.exportJson()))
            put("dock", JSONArray(dockRepo.exportJson()))
            if (navBarRepo != null) {
                put("navBar", JSONArray(navBarRepo.exportJson()))
            }
            put("tripsAndBattery", JSONObject(tripRepo.exportJson()))
        }.toString(2)
    }

    fun importAllJson(rawJson: String): Result<Unit> = runCatching {
        val root = JSONObject(rawJson)
        root.optJSONObject("prefs")?.let { prefs.importRawMap(it) }
        root.optJSONArray("profiles")?.let { profileRepo.importJson(it.toString()) }
        root.optJSONArray("splitPresets")?.let { splitPresetRepo.importJson(it.toString()) }
        root.optJSONArray("dock")?.let { dockRepo.importJson(it.toString()) }
        root.optJSONArray("navBar")?.let { navBarRepo?.importJson(it.toString()) }
        root.optJSONObject("tripsAndBattery")?.let { tripRepo.importJson(it.toString()) }
        root.optJSONObject("widgets")?.let { widgetsObj ->
            LayoutContext.entries.forEach { ctx ->
                val arr = widgetsObj.optJSONArray(ctx.name) ?: return@forEach
                widgetRepo.importJson(arr.toString(), ctx)
            }
        }
    }

    fun saveBackupFile(): File {
        if (!backupDir.exists()) backupDir.mkdirs()
        latestBackupFile.writeText(exportAllJson(), Charsets.UTF_8)
        return latestBackupFile
    }

    fun loadLatestBackupFile(): Result<String> = runCatching {
        require(latestBackupFile.exists()) { "Nenhum backup local encontrado." }
        latestBackupFile.readText(Charsets.UTF_8)
    }
}
