package br.com.songplus.companion.extras

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class OtaReleaseInfo(
    val currentVersion: String,
    val latestVersion: String,
    val hasUpdate: Boolean,
    val downloadUrl: String,
    val releaseNotes: String
)

object OtaUpdateChecker {

    /**
     * Compares two semantic version strings (e.g. "2.0.0" vs "v2.1.0").
     * Returns <0 if current < latest, 0 if equal, >0 if current > latest.
     */
    fun compareSemver(current: String, latest: String): Int {
        val c = current.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val l = latest.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(c.size, l.size)
        for (i in 0 until maxLen) {
            val cv = c.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (cv != lv) return cv.compareTo(lv)
        }
        return 0
    }

    suspend fun checkLatest(
        apiUrl: String,
        currentVersion: String
    ): Result<OtaReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) error("HTTP $code ao verificar atualizações")
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name", currentVersion)
                val htmlUrl = json.optString("html_url", "")
                val notes = json.optString("body", "")
                OtaReleaseInfo(
                    currentVersion = currentVersion,
                    latestVersion = tag.removePrefix("v"),
                    hasUpdate = compareSemver(currentVersion, tag) < 0,
                    downloadUrl = htmlUrl,
                    releaseNotes = notes
                )
            } finally {
                conn.disconnect()
            }
        }
    }
}
