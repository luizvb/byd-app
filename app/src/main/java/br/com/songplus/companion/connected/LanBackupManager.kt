package br.com.songplus.companion.connected

import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.extras.BackupManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LanBackupManager(private val prefs: AppPrefs) {

    fun isOnHomeWifi(currentSsid: String): Boolean {
        val target = prefs.homeWifiSsid.trim().trim('"')
        val actual = currentSsid.trim().trim('"')
        if (target.isBlank() || actual.isBlank()) return false
        return actual.equals(target, ignoreCase = true)
    }

    /**
     * Uploads a JSON backup to the configured LAN/NAS endpoint.
     * - If [currentSsid] is supplied, refuses to upload outside the configured home Wi-Fi SSID.
     * - Sends optional bearer/custom auth token and `X-Backup-Sha256` integrity header.
     */
    suspend fun uploadBackup(
        url: String,
        payloadJson: String,
        currentSsid: String? = null,
        authToken: String = prefs.remoteApiToken
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanUrl = url.trim()
            require(cleanUrl.isNotBlank()) { "URL de backup LAN/NAS não configurada." }
            val parsed = URL(cleanUrl)
            val scheme = parsed.protocol.lowercase(Locale.ROOT)
            require(scheme == "https" || scheme == "http") { "Esquema de URL inválido para backup LAN." }
            if (currentSsid != null && !isOnHomeWifi(currentSsid)) {
                error("Backup LAN cancelado: fora do Wi-Fi doméstico configurado.")
            }

            val bytes = payloadJson.toByteArray(Charsets.UTF_8)
            val sha256 = BackupManager.sha256Hex(bytes)
            val token = authToken.trim()

            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("X-Backup-Sha256", sha256)
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("X-SongPlus-Token", token)
                }
            }
            try {
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    val err = runCatching {
                        conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { r ->
                            val buf = CharArray(512)
                            val n = r.read(buf)
                            if (n > 0) String(buf, 0, n) else ""
                        }.orEmpty()
                    }.getOrDefault("")
                    error("HTTP $code no backup LAN${if (err.isNotBlank()) ": $err" else ""}")
                }
                code
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Saves an atomic rotated backup copy locally (keeping up to [maxKeep] snapshots). */
    fun saveRotatedLocalSnapshot(
        dir: File,
        payloadJson: String,
        maxKeep: Int = BackupManager.MAX_ROTATED_BACKUPS,
        nowMs: Long = System.currentTimeMillis()
    ): File {
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val target = File(dir, "song_plus_backup_$stamp.json")
        val bytes = payloadJson.toByteArray(Charsets.UTF_8)
        BackupManager.writeAtomic(target, bytes)
        BackupManager.pruneRotatedBackups(dir, maxKeep)
        return target
    }
}
