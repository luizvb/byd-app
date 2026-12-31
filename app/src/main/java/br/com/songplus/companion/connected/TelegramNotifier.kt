package br.com.songplus.companion.connected

import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class TelegramNotifier(
    private val prefs: AppPrefs,
    private val baseUrl: String = "https://api.telegram.org",
    private val maxRetries: Int = 2
) {
    suspend fun sendMessage(text: String): Result<Unit> = withContext(Dispatchers.IO) {
        val token = prefs.telegramBotToken.trim()
        val chatId = prefs.telegramChatId.trim()
        if (token.isBlank() || chatId.isBlank()) {
            return@withContext Result.failure(
                IllegalArgumentException("Configure o Bot Token e o Chat ID do Telegram.")
            )
        }

        val cleanBase = baseUrl.trimEnd('/')
        val baseParsed = runCatching { URL(cleanBase) }.getOrNull()
            ?: return@withContext Result.failure(IllegalArgumentException("URL base do Telegram inválida."))
        val scheme = baseParsed.protocol.lowercase(Locale.ROOT)
        val host = baseParsed.host.lowercase(Locale.ROOT)
        val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1"
        if (scheme != "https" && !isLoopback) {
            return@withContext Result.failure(
                SecurityException("Endpoint Telegram deve usar HTTPS.")
            )
        }

        val safeText = text.take(MAX_MESSAGE_CHARS)
        val payload = JSONObject().apply {
            put("chat_id", chatId)
            put("text", safeText)
        }.toString().toByteArray(Charsets.UTF_8)

        var lastError: Throwable? = null
        var attempt = 0
        while (attempt <= maxRetries) {
            val outcome = try {
                executeOnce("$cleanBase/bot$token/sendMessage", payload, token)
            } catch (t: Throwable) {
                AttemptResult.Retryable(sanitizeError(t.message ?: t::class.simpleName.orEmpty(), token), 1000L shl attempt)
            }

            when (outcome) {
                is AttemptResult.Success -> return@withContext Result.success(Unit)
                is AttemptResult.Fatal -> return@withContext Result.failure(IllegalStateException(outcome.message))
                is AttemptResult.Retryable -> {
                    lastError = IllegalStateException(outcome.message)
                    if (attempt >= maxRetries) break
                    delay(outcome.waitMs.coerceIn(250L, MAX_RETRY_WAIT_MS))
                }
            }
            attempt++
        }
        Result.failure(lastError ?: IllegalStateException("Falha ao enviar alerta Telegram."))
    }

    private sealed class AttemptResult {
        data object Success : AttemptResult()
        data class Retryable(val message: String, val waitMs: Long) : AttemptResult()
        data class Fatal(val message: String) : AttemptResult()
    }

    private fun executeOnce(urlStr: String, payload: ByteArray, token: String): AttemptResult {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5000
            readTimeout = 5000
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        return try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val body = readCapped(if (code in 200..299) conn.inputStream else conn.errorStream, MAX_RESPONSE_BYTES)

            if (code == 429) {
                val retryAfterSec = conn.getHeaderField("Retry-After")?.toLongOrNull()
                    ?: runCatching {
                        JSONObject(body).optJSONObject("parameters")?.optLong("retry_after", 0L) ?: 0L
                    }.getOrDefault(0L)
                val waitMs = if (retryAfterSec > 0L) retryAfterSec * 1000L else 1500L
                return AttemptResult.Retryable("Telegram HTTP 429 (rate limit)", waitMs)
            }

            if (code in 500..599) {
                return AttemptResult.Retryable("Telegram HTTP $code (erro temporário)", 1000L)
            }

            if (code !in 200..299) {
                val desc = runCatching { JSONObject(body).optString("description", "") }.getOrDefault("")
                val detail = if (desc.isNotBlank()) ": ${sanitizeError(desc, token)}" else ""
                return AttemptResult.Fatal("HTTP $code ao enviar alerta Telegram$detail")
            }

            val json = runCatching { JSONObject(body) }.getOrNull()
            if (json == null || !json.optBoolean("ok", false)) {
                val desc = json?.optString("description", "").orEmpty()
                return AttemptResult.Fatal(
                    "Resposta inválida do Telegram${if (desc.isNotBlank()) ": ${sanitizeError(desc, token)}" else ""}"
                )
            }
            AttemptResult.Success
        } finally {
            conn.disconnect()
        }
    }

    private fun readCapped(stream: java.io.InputStream?, maxBytes: Int): String {
        if (stream == null) return ""
        return stream.use { input ->
            val buf = ByteArray(1024)
            val out = ByteArrayOutputStream()
            var total = 0
            while (total < maxBytes) {
                val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toString("UTF-8")
        }
    }

    companion object {
        private const val MAX_MESSAGE_CHARS = 4096
        private const val MAX_RESPONSE_BYTES = 32 * 1024
        private const val MAX_RETRY_WAIT_MS = 5_000L
        private val BOT_TOKEN_PATH_REGEX = Regex("/bot[^/\\s]+")

        fun sanitizeError(raw: String, token: String): String {
            var sanitized = raw
            if (token.isNotBlank()) {
                sanitized = sanitized.replace(token, "[REDACTED]")
            }
            return sanitized.replace(BOT_TOKEN_PATH_REGEX, "/bot[REDACTED]").take(240)
        }
    }
}
