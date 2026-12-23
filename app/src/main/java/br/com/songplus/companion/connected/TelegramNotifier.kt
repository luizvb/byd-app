package br.com.songplus.companion.connected

import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class TelegramNotifier(
    private val prefs: AppPrefs,
    private val baseUrl: String = "https://api.telegram.org"
) {
    suspend fun sendMessage(text: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val token = prefs.telegramBotToken.trim()
            val chatId = prefs.telegramChatId.trim()
            require(token.isNotBlank() && chatId.isNotBlank()) {
                "Configure o Bot Token e o Chat ID do Telegram."
            }
            val cleanBase = baseUrl.trimEnd('/')
            val url = URL("$cleanBase/bot$token/sendMessage")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 5000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            try {
                val payload = JSONObject().apply {
                    put("chat_id", chatId)
                    put("text", text)
                }.toString().toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(payload) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    error("HTTP $code ao enviar alerta Telegram")
                }
            } finally {
                conn.disconnect()
            }
        }
    }
}
