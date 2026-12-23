package br.com.songplus.companion.connected

import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

class LanBackupManager(private val prefs: AppPrefs) {

    fun isOnHomeWifi(currentSsid: String): Boolean {
        val target = prefs.homeWifiSsid.trim().trim('"')
        val actual = currentSsid.trim().trim('"')
        if (target.isBlank() || actual.isBlank()) return false
        return actual.equals(target, ignoreCase = true)
    }

    suspend fun uploadBackup(url: String, payloadJson: String): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            require(url.isNotBlank()) { "URL de backup LAN/NAS não configurada." }
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            try {
                conn.outputStream.use { it.write(payloadJson.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299) error("HTTP $code no backup LAN")
                code
            } finally {
                conn.disconnect()
            }
        }
    }
}
