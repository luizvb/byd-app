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
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full local JSON backup & restore covering AppPrefs, all 3 contextual widget layouts,
 * driver profiles, split-screen presets, dock items, and trip/charge/SOH history.
 *
 * Uses atomic writes (`.tmp` + fsync + rename), rotated snapshots (up to [MAX_ROTATED_BACKUPS]),
 * SHA-256 sidecar checksum, and blocks shell-command / secret keys during restore by default.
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
    private val latestBackupFile = File(backupDir, LATEST_BACKUP_NAME)
    private val latestChecksumFile = File(backupDir, "$LATEST_BACKUP_NAME.sha256")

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

        val prefsObj = prefs.exportRawMap()
        // Never include custom ADB shell command definitions in portable backups
        stripKeys(prefsObj, DANGEROUS_SHELL_KEYS, stripCmdSuffix = true)

        return JSONObject().apply {
            put("schemaVersion", CURRENT_SCHEMA_VERSION)
            put("exportedAtMs", System.currentTimeMillis())
            put("prefs", prefsObj)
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

    /**
     * Restores a backup JSON payload.
     * By default ([allowShellCommands] = false), ignores `custom_commands_json` and `*_cmd` keys
     * to prevent importing untrusted ADB shell commands, while preserving local configured commands
     * and secrets.
     */
    fun importAllJson(
        rawJson: String,
        allowShellCommands: Boolean = false
    ): Result<Unit> = runCatching {
        val root = JSONObject(rawJson)
        val schemaVersion = root.optInt("schemaVersion", 1)
        require(schemaVersion in 1..CURRENT_SCHEMA_VERSION) {
            "Versão de schema de backup não suportada: $schemaVersion"
        }

        root.optJSONObject("prefs")?.let { incoming ->
            val sanitized = JSONObject(incoming.toString())
            // Never allow backup restore to overwrite stored secrets
            stripKeys(sanitized, SECRET_KEYS, stripCmdSuffix = false)

            val preservedCommands = if (!allowShellCommands) {
                stripKeys(sanitized, DANGEROUS_SHELL_KEYS, stripCmdSuffix = true)
                prefs.getAllCommands()
            } else {
                emptyMap()
            }
            val preservedParkCmd = if (!allowShellCommands) prefs.parkCheckCmd else ""
            val preservedEcoCmd = if (!allowShellCommands) prefs.ecoModeCmd else ""
            val preservedHighRegenCmd = if (!allowShellCommands) prefs.highRegenCmd else ""

            prefs.importRawMap(sanitized)

            if (!allowShellCommands) {
                if (preservedCommands.isNotEmpty()) {
                    preservedCommands.forEach { (k, v) -> prefs.setCommand(k, v) }
                }
                if (preservedParkCmd.isNotBlank()) prefs.parkCheckCmd = preservedParkCmd
                if (preservedEcoCmd.isNotBlank()) prefs.ecoModeCmd = preservedEcoCmd
                if (preservedHighRegenCmd.isNotBlank()) prefs.highRegenCmd = preservedHighRegenCmd
            }
        }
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

    fun saveBackupFile(nowMs: Long = System.currentTimeMillis()): File {
        if (!backupDir.exists()) backupDir.mkdirs()
        val json = exportAllJson()
        val bytes = json.toByteArray(Charsets.UTF_8)
        val shaHex = sha256Hex(bytes)

        writeAtomic(latestBackupFile, bytes)
        writeAtomic(latestChecksumFile, shaHex.toByteArray(Charsets.UTF_8))

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val rotated = File(backupDir, "$ROTATED_PREFIX$stamp.json")
        writeAtomic(rotated, bytes)
        pruneRotatedBackups(backupDir, MAX_ROTATED_BACKUPS)
        return latestBackupFile
    }

    fun listBackupFiles(): List<File> =
        backupDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(ROTATED_PREFIX) && it.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

    fun loadLatestBackupFile(): Result<String> = runCatching {
        require(latestBackupFile.exists()) { "Nenhum backup local encontrado." }
        val bytes = latestBackupFile.readBytes()
        if (latestChecksumFile.exists()) {
            val expected = latestChecksumFile.readText(Charsets.UTF_8).trim().lowercase(Locale.ROOT)
            val actual = sha256Hex(bytes)
            if (expected.isNotBlank() && !MessageDigest.isEqual(
                    expected.toByteArray(Charsets.UTF_8),
                    actual.toByteArray(Charsets.UTF_8)
                )
            ) {
                error("Checksum SHA-256 do backup local não confere (arquivo corrompido).")
            }
        }
        String(bytes, Charsets.UTF_8)
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
        const val MAX_ROTATED_BACKUPS = 7
        private const val LATEST_BACKUP_NAME = "song_plus_backup_latest.json"
        private const val ROTATED_PREFIX = "song_plus_backup_"

        private val SECRET_KEYS = setOf(
            "gemini_api_key",
            "remote_api_token",
            "telegram_bot_token",
            "mqtt_password",
            "debug_sheet_token"
        )

        private val DANGEROUS_SHELL_KEYS = setOf(
            "custom_commands_json",
            "park_check_cmd",
            "eco_mode_cmd",
            "high_regen_cmd"
        )

        private fun stripKeys(obj: JSONObject, blockedKeys: Set<String>, stripCmdSuffix: Boolean) {
            val toRemove = mutableListOf<String>()
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                if (k in blockedKeys || (stripCmdSuffix && k.endsWith("_cmd", ignoreCase = true))) {
                    toRemove.add(k)
                }
            }
            toRemove.forEach { obj.remove(it) }
        }

        fun writeAtomic(target: File, bytes: ByteArray) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    runCatching { out.fd.sync() }
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }

        fun pruneRotatedBackups(dir: File, maxKeep: Int = MAX_ROTATED_BACKUPS) {
            val files = dir.listFiles()
                ?.filter {
                    it.isFile &&
                        it.name.startsWith(ROTATED_PREFIX) &&
                        it.name.endsWith(".json") &&
                        it.name != LATEST_BACKUP_NAME
                }
                ?.sortedByDescending { it.name }
                .orEmpty()
            files.drop(maxKeep.coerceAtLeast(1)).forEach { runCatching { it.delete() } }
        }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
