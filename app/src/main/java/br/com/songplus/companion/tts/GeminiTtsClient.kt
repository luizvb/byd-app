package br.com.songplus.companion.tts

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class TtsAudioResult(
    val wavBytes: ByteArray,
    val file: File,
    val fromCache: Boolean,
    val mimeType: String
)

data class TtsCacheStats(
    val fileCount: Int,
    val totalBytes: Long
)

data class TtsHttpResponse(
    val statusCode: Int,
    val body: String
)

/**
 * Pure-Kotlin client for the Gemini Text-to-Speech REST API (`generateContent`),
 * using pooled `OkHttpClient` (HTTP/2 keep-alive) and LRU-bounded local WAV disk caching.
 *
 * Automatically handles both RIFF/WAV outputs (e.g. `gemini-3.8-flash-lite-tts` / `gemini-3.8-flash-tts`)
 * and raw headerless L16 PCM outputs (e.g. `audio/L16;codec=pcm;rate=24000` on legacy 2.5 preview models).
 */
class GeminiTtsClient(
    private val cacheDir: File,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
    private val transport: (url: String, apiKey: String, jsonBody: String) -> TtsHttpResponse = ::defaultHttpPost
) {

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val DEFAULT_MODEL = "gemini-3.8-flash-lite-tts"
        const val DEFAULT_VOICE = "Kore"
        const val DEFAULT_SAMPLE_RATE_HZ = 24_000
        const val DEFAULT_MAX_CACHE_BYTES = 20L * 1024L * 1024L // 20 MB LRU

        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()

        val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        val AVAILABLE_MODELS: List<Pair<String, String>> = listOf(
            "gemini-3.8-flash-lite-tts" to "Gemini 3.8 Flash-Lite TTS (Rápido · Recomendado)",
            "gemini-3.8-flash-tts" to "Gemini 3.8 Flash TTS (Alta qualidade)",
            "gemini-2.5-flash-preview-tts" to "Gemini 2.5 Flash Preview TTS (Legado)"
        )

        val AVAILABLE_VOICES: List<String> = listOf(
            "Kore",
            "Aoede",
            "Puck",
            "Charon",
            "Zephyr",
            "Leda",
            "Orus",
            "Fenrir"
        )

        fun buildEndpointUrl(model: String, baseUrl: String = DEFAULT_BASE_URL): String {
            val cleanBase = baseUrl.trimEnd('/')
            val cleanModel = model.trim().removePrefix("models/")
            return "$cleanBase/models/$cleanModel:generateContent"
        }

        fun buildRequestJson(
            text: String,
            voiceName: String = DEFAULT_VOICE,
            style: String = "",
            model: String = DEFAULT_MODEL
        ): JSONObject {
            val part = JSONObject().put("text", text.trim())
            if (style.isNotBlank() && model.trim().startsWith("gemini-3.8")) {
                part.put("speechMetadata", JSONObject().put("style", style.trim()))
            }

            val speechConfig = JSONObject()
                .put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", voiceName.trim().ifBlank { DEFAULT_VOICE })
                    )
                )

            return JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put("parts", JSONArray().put(part))
                    )
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", speechConfig)
                )
        }

        fun computeCacheKey(
            model: String,
            voiceName: String,
            style: String,
            text: String
        ): String {
            val raw = "${model.trim()}|${voiceName.trim()}|${style.trim()}|${text.trim()}"
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(32)
        }

        fun parseInlineAudio(responseBody: String): Result<Pair<ByteArray, String>> = runCatching {
            val root = JSONObject(responseBody)
            val candidates = root.optJSONArray("candidates")
                ?: error("Resposta Gemini sem 'candidates'.")
            if (candidates.length() == 0) {
                error("Resposta Gemini retornou 'candidates' vazio.")
            }
            val parts = candidates.getJSONObject(0)
                .optJSONObject("content")
                ?.optJSONArray("parts")
                ?: error("Resposta Gemini sem conteúdo de áudio.")

            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val base64Data = inline.optString("data", "").trim()
                if (base64Data.isNotEmpty()) {
                    val mime = inline.optString("mimeType", "audio/L16;codec=pcm;rate=$DEFAULT_SAMPLE_RATE_HZ")
                    val bytes = Base64.getDecoder().decode(base64Data)
                    return@runCatching ensureWavBytes(bytes, mime) to mime
                }
            }
            error("Nenhum dado de áudio ('inlineData') encontrado na resposta Gemini.")
        }

        /**
         * Ensures the audio payload is a playable RIFF/WAVE byte array.
         * Leaves already-wrapped WAV files untouched; wraps headerless 16-bit mono PCM.
         */
        fun ensureWavBytes(rawBytes: ByteArray, mimeType: String): ByteArray {
            if (rawBytes.size >= 12 &&
                rawBytes[0] == 'R'.code.toByte() &&
                rawBytes[1] == 'I'.code.toByte() &&
                rawBytes[2] == 'F'.code.toByte() &&
                rawBytes[3] == 'F'.code.toByte() &&
                rawBytes[8] == 'W'.code.toByte() &&
                rawBytes[9] == 'A'.code.toByte() &&
                rawBytes[10] == 'V'.code.toByte() &&
                rawBytes[11] == 'E'.code.toByte()
            ) {
                return rawBytes
            }
            val sampleRate = extractSampleRateHz(mimeType)
            return wrapPcm16MonoInWav(rawBytes, sampleRate)
        }

        fun extractSampleRateHz(mimeType: String): Int {
            val match = Regex("""rate=(\d+)""", RegexOption.IGNORE_CASE).find(mimeType)
            val parsed = match?.groupValues?.get(1)?.toIntOrNull()
            return if (parsed != null && parsed in 8_000..96_000) parsed else DEFAULT_SAMPLE_RATE_HZ
        }

        fun wrapPcm16MonoInWav(
            pcmBytes: ByteArray,
            sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
            channels: Int = 1,
            bitsPerSample: Int = 16
        ): ByteArray {
            val byteRate = sampleRateHz * channels * (bitsPerSample / 8)
            val blockAlign = channels * (bitsPerSample / 8)
            val headerSize = 44
            val totalDataLen = pcmBytes.size + 36
            val buf = ByteBuffer.allocate(headerSize + pcmBytes.size).order(ByteOrder.LITTLE_ENDIAN)

            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(totalDataLen)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16) // PCM chunk size
            buf.putShort(1.toShort()) // PCM audio format
            buf.putShort(channels.toShort())
            buf.putInt(sampleRateHz)
            buf.putInt(byteRate)
            buf.putShort(blockAlign.toShort())
            buf.putShort(bitsPerSample.toShort())
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(pcmBytes.size)
            buf.put(pcmBytes)
            return buf.array()
        }

        fun okHttpTransport(client: OkHttpClient): (String, String, String) -> TtsHttpResponse =
            { urlStr, apiKey, jsonBody ->
                val req = Request.Builder()
                    .url(urlStr)
                    .addHeader("x-goog-api-key", apiKey)
                    .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    TtsHttpResponse(resp.code, body)
                }
            }

        private fun sanitizeError(statusCode: Int, responseBody: String, apiKey: String): String {
            val extracted = runCatching {
                JSONObject(responseBody).optJSONObject("error")?.optString("message", "").orEmpty()
            }.getOrDefault("")
            val raw = extracted.ifBlank { responseBody.take(180).replace("\n", " ").trim() }
            val safe = if (apiKey.isNotBlank()) raw.replace(apiKey, "***") else raw
            return when (statusCode) {
                401, 403 -> "Chave da API Gemini inválida ou sem permissão (HTTP $statusCode)."
                404 -> "Modelo Gemini TTS não encontrado (HTTP 404). Verifique o modelo configurado."
                429 -> "Limite de uso da API Gemini atingido (HTTP 429)."
                else -> if (safe.isNotBlank()) "Erro Gemini HTTP $statusCode: $safe" else "Erro Gemini HTTP $statusCode"
            }
        }

        private fun defaultHttpPost(urlStr: String, apiKey: String, jsonBody: String): TtsHttpResponse =
            okHttpTransport(sharedHttpClient)(urlStr, apiKey, jsonBody)
    }

    fun cacheFileFor(model: String, voiceName: String, style: String, text: String): File {
        val key = computeCacheKey(model, voiceName, style, text)
        return File(cacheDir, "$key.wav")
    }

    fun getOrSynthesizeWav(
        apiKey: String,
        text: String,
        model: String = DEFAULT_MODEL,
        voiceName: String = DEFAULT_VOICE,
        style: String = "",
        useCache: Boolean = true,
        forceRefresh: Boolean = false
    ): Result<TtsAudioResult> {
        val cleanKey = apiKey.trim()
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            return Result.failure(IllegalArgumentException("Texto vazio para síntese de voz."))
        }

        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
        val targetFile = cacheFileFor(model, voiceName, style, cleanText)
        if (useCache && !forceRefresh && targetFile.exists() && targetFile.length() > 44L) {
            return runCatching {
                targetFile.setLastModified(System.currentTimeMillis())
                TtsAudioResult(
                    wavBytes = targetFile.readBytes(),
                    file = targetFile,
                    fromCache = true,
                    mimeType = "audio/wav"
                )
            }
        }

        if (cleanKey.isEmpty()) {
            return Result.failure(IllegalStateException("Chave da API Gemini não configurada."))
        }

        val url = buildEndpointUrl(model, baseUrl)
        var payload = buildRequestJson(cleanText, voiceName, style, model)
        var response = runCatching { transport(url, cleanKey, payload.toString()) }
            .getOrElse { err ->
                val msg = (err.message ?: err.javaClass.simpleName).let {
                    if (cleanKey.isNotBlank()) it.replace(cleanKey, "***") else it
                }
                return Result.failure(RuntimeException("Falha de rede Gemini TTS: $msg", err))
            }

        // Retry once without speechMetadata if a specific model rejects the optional style field
        if (response.statusCode == 400 &&
            response.body.contains("speechMetadata", ignoreCase = true) &&
            style.isNotBlank()
        ) {
            payload = buildRequestJson(cleanText, voiceName, style = "", model = model)
            response = runCatching { transport(url, cleanKey, payload.toString()) }
                .getOrElse { err ->
                    val msg = (err.message ?: err.javaClass.simpleName).replace(cleanKey, "***")
                    return Result.failure(RuntimeException("Falha de rede Gemini TTS: $msg", err))
                }
        }

        if (response.statusCode !in 200..299) {
            return Result.failure(RuntimeException(sanitizeError(response.statusCode, response.body, cleanKey)))
        }

        val parsed = parseInlineAudio(response.body)
            .getOrElse { return Result.failure(it) }

        val (wavBytes, mimeType) = parsed
        runCatching {
            val tmp = File(cacheDir, "${targetFile.name}.tmp")
            tmp.writeBytes(wavBytes)
            if (targetFile.exists()) targetFile.delete()
            if (!tmp.renameTo(targetFile)) {
                targetFile.writeBytes(wavBytes)
                tmp.delete()
            }
            evictCacheLru(maxCacheBytes)
        }

        return Result.success(
            TtsAudioResult(
                wavBytes = wavBytes,
                file = targetFile,
                fromCache = false,
                mimeType = mimeType
            )
        )
    }

    /**
     * Evicts oldest cached WAV files (`lastModified`) until total disk usage fits within [maxBytes].
     */
    fun evictCacheLru(maxBytes: Long = maxCacheBytes): Int {
        if (maxBytes <= 0L || !cacheDir.exists()) return 0
        val files = cacheDir.listFiles { f -> f.isFile && f.extension.equals("wav", ignoreCase = true) }
            ?.sortedBy { it.lastModified() }
            ?: return 0
        var total = files.sumOf { it.length() }
        var removed = 0
        for (file in files) {
            if (total <= maxBytes) break
            val len = file.length()
            if (file.delete()) {
                total -= len
                removed++
            }
        }
        return removed
    }

    fun getCacheStats(): TtsCacheStats {
        if (!cacheDir.exists()) return TtsCacheStats(0, 0L)
        val files = cacheDir.listFiles { f -> f.isFile && f.extension.equals("wav", ignoreCase = true) }
            ?: return TtsCacheStats(0, 0L)
        return TtsCacheStats(
            fileCount = files.size,
            totalBytes = files.sumOf { it.length() }
        )
    }

    fun clearCache(): Int {
        if (!cacheDir.exists()) return 0
        val files = cacheDir.listFiles { f -> f.isFile && (f.extension.equals("wav", ignoreCase = true) || f.extension.equals("tmp", ignoreCase = true)) }
            ?: return 0
        var removed = 0
        files.forEach {
            if (it.delete()) removed++
        }
        return removed
    }
}
