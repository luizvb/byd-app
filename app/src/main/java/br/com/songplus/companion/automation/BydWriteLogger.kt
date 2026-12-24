package br.com.songplus.companion.automation

import android.os.Build
import br.com.songplus.companion.BuildConfig
import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class BydWriteLogEntry(
    val timestampMs: Long,
    val appVersion: String = BuildConfig.VERSION_NAME,
    val firmware: String = "",
    val actionLabel: String = "",
    val mode: String = "single",
    val batchSize: Int = 1,
    val batchIndex: Int = 0,
    val deviceType: Int = 0,
    val featureId: Int = 0,
    val fieldName: String = "",
    val value: Int = 0,
    val optional: Boolean = false,
    val exitCode: Int = 0,
    val rawStdout: String = "",
    val rawStderr: String = "",
    val parsedAccepted: Boolean = false,
    val parsedRc: Int? = null,
    val finalAccepted: Boolean = false,
    val confirmedByReadback: Boolean = false,
    val readbackFid: Int? = null,
    val readbackExpected: String = "",
    val readbackRaw: String = "",
    val readbackValue: Int? = null,
    val readbackDelayMs: Long = 0L,
    val durationMs: Long = 0L,
    val notes: String = ""
) {
    val isoTime: String
        get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(timestampMs))

    fun toJson(): JSONObject = JSONObject().apply {
        put("timestampMs", timestampMs)
        put("isoTime", isoTime)
        put("appVersion", appVersion)
        put("firmware", firmware)
        put("actionLabel", actionLabel)
        put("mode", mode)
        put("batchSize", batchSize)
        put("batchIndex", batchIndex)
        put("deviceType", deviceType)
        put("featureId", featureId)
        put("fieldName", fieldName)
        put("value", value)
        put("optional", optional)
        put("exitCode", exitCode)
        put("rawStdout", rawStdout.take(600))
        put("rawStderr", rawStderr.take(400))
        put("parsedAccepted", parsedAccepted)
        if (parsedRc != null) put("parsedRc", parsedRc) else put("parsedRc", JSONObject.NULL)
        put("finalAccepted", finalAccepted)
        put("confirmedByReadback", confirmedByReadback)
        if (readbackFid != null) put("readbackFid", readbackFid) else put("readbackFid", JSONObject.NULL)
        put("readbackExpected", readbackExpected)
        put("readbackRaw", readbackRaw.take(400))
        if (readbackValue != null) put("readbackValue", readbackValue) else put("readbackValue", JSONObject.NULL)
        put("readbackDelayMs", readbackDelayMs)
        put("durationMs", durationMs)
        put("notes", notes.take(300))
    }

    fun formatCompact(): String {
        val status = when {
            confirmedByReadback -> "OK_RB"
            finalAccepted -> "OK"
            optional -> "OPC_FAIL"
            else -> "FAIL"
        }
        val rbPart = if (readbackFid != null) {
            " rb=${readbackValue ?: "null"}(@${readbackDelayMs}ms exp=[$readbackExpected])"
        } else ""
        val errPart = if (rawStderr.isNotBlank()) " err=${rawStderr.take(80)}" else ""
        val notePart = if (notes.isNotBlank()) " [$notes]" else ""
        return "[$status] ${actionLabel.ifBlank { fieldName }} dev=$deviceType fid=$featureId val=$value " +
            "exit=$exitCode rc=${parsedRc ?: "null"} ${durationMs}ms out=${rawStdout.replace("\n", " ").take(120)}" +
            "$rbPart$errPart$notePart"
    }
}

/**
 * Records raw BYD `autoservice 6` write replies (exitCode, raw Parcel stdout, stderr, read-back)
 * in a bounded in-memory ring buffer for Diagnostics, and optionally POSTs batches asynchronously
 * to a Google Apps Script Web App (`doPost`) that appends rows to a Google Sheet.
 *
 * All network I/O runs on [Dispatchers.IO] so vehicle buttons are never blocked or delayed.
 */
class BydWriteLogger(
    private val prefs: AppPrefs,
    private val poster: (suspend (url: String, jsonBody: String) -> Pair<Int, String>)? = null
) {
    companion object {
        const val MAX_RING_ENTRIES = 80
        const val MAX_PENDING_ENTRIES = 150
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val READ_TIMEOUT_MS = 8_000

        /**
         * Builds the JSON payload sent to Google Apps Script.
         * Token is embedded in the body because Apps Script Web Apps (`doPost(e)`) do not expose
         * arbitrary HTTP request headers.
         */
        fun buildPayloadJson(entries: List<BydWriteLogEntry>, token: String): String {
            val arr = JSONArray()
            entries.forEach { arr.put(it.toJson()) }
            return JSONObject().apply {
                if (token.isNotBlank()) put("token", token.trim())
                put("source", "byd-song-plus-companion")
                put("appVersion", BuildConfig.VERSION_NAME)
                put("entries", arr)
            }.toString()
        }

        /**
         * Posts JSON to a Google Apps Script Web App URL, handling the standard `302 Found`
         * redirect from `script.google.com` to `script.googleusercontent.com` via `GET`.
         */
        fun postJsonFollowRedirect(urlStr: String, jsonBody: String): Pair<Int, String> {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
            }
            val (code, location, body) = try {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                val c = conn.responseCode
                val loc = conn.getHeaderField("Location").orEmpty()
                val stream = if (c in 200..299) conn.inputStream else conn.errorStream
                val b = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                Triple(c, loc, b)
            } finally {
                conn.disconnect()
            }

            if (code in setOf(301, 302, 303, 307, 308) && location.isNotBlank()) {
                return runCatching {
                    val echoConn = (URL(location).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        instanceFollowRedirects = true
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        setRequestProperty("Accept", "application/json")
                    }
                    try {
                        val ec = echoConn.responseCode
                        val es = if (ec in 200..299) echoConn.inputStream else echoConn.errorStream
                        val eb = es?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        ec to eb
                    } finally {
                        echoConn.disconnect()
                    }
                }.getOrElse {
                    // Apps Script executes doPost() BEFORE issuing the 302 redirect.
                    200 to "redirect_ok"
                }
            }
            return code to body
        }
    }

    private val lock = Any()
    private val ringBuffer = ArrayDeque<BydWriteLogEntry>(MAX_RING_ENTRIES)
    private val pendingQueue = ArrayDeque<BydWriteLogEntry>(MAX_PENDING_ENTRIES)
    private val flushMutex = Mutex()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var sentCount: Int = 0
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var lastSentAtMs: Long = 0L
        private set

    fun isRemoteEnabled(): Boolean {
        if (poster == null && Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
            return false
        }
        val url = prefs.debugSheetUrl
        return prefs.debugWriteLogEnabled &&
            (url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true))
    }

    fun record(entry: BydWriteLogEntry) {
        synchronized(lock) {
            if (ringBuffer.size >= MAX_RING_ENTRIES) ringBuffer.removeFirst()
            ringBuffer.addLast(entry)
            if (isRemoteEnabled()) {
                if (pendingQueue.size >= MAX_PENDING_ENTRIES) pendingQueue.removeFirst()
                pendingQueue.addLast(entry)
            }
        }
        if (isRemoteEnabled()) {
            ioScope.launch { flushPending() }
        }
    }

    fun recordAll(entries: List<BydWriteLogEntry>) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            entries.forEach { entry ->
                if (ringBuffer.size >= MAX_RING_ENTRIES) ringBuffer.removeFirst()
                ringBuffer.addLast(entry)
                if (isRemoteEnabled()) {
                    if (pendingQueue.size >= MAX_PENDING_ENTRIES) pendingQueue.removeFirst()
                    pendingQueue.addLast(entry)
                }
            }
        }
        if (isRemoteEnabled()) {
            ioScope.launch { flushPending() }
        }
    }

    fun recentEntries(limit: Int = 20): List<BydWriteLogEntry> = synchronized(lock) {
        ringBuffer.takeLast(limit.coerceAtLeast(1))
    }

    fun pendingCount(): Int = synchronized(lock) { pendingQueue.size }

    fun clearLocal() {
        synchronized(lock) {
            ringBuffer.clear()
            pendingQueue.clear()
        }
        lastError = null
    }

    fun formatRecentReport(limit: Int = 20): String {
        val items = recentEntries(limit)
        if (items.isEmpty()) return "(nenhuma escrita registrada nesta sessão)"
        return items.asReversed().joinToString("\n") { it.formatCompact() }
    }

    fun statusSummary(): String {
        val remoteState = when {
            !prefs.debugWriteLogEnabled -> "Desativado"
            prefs.debugSheetUrl.isBlank() -> "Sem URL"
            else -> "Ativo"
        }
        val err = lastError?.let { " · Erro: $it" }.orEmpty()
        return "$remoteState · Local: ${recentEntries(MAX_RING_ENTRIES).size} · Fila: ${pendingCount()} · Enviados: $sentCount$err"
    }

    suspend fun flushPending(): Result<Int> = withContext(Dispatchers.IO) {
        val url = prefs.debugSheetUrl
        if (!prefs.debugWriteLogEnabled || url.isBlank()) {
            return@withContext Result.success(0)
        }
        flushMutex.withLock {
            val snapshot = synchronized(lock) {
                if (pendingQueue.isEmpty()) return@withLock Result.success(0)
                pendingQueue.toList()
            }
            val payload = buildPayloadJson(snapshot, prefs.debugSheetToken)
            val sendFn = poster ?: { target, body -> postJsonFollowRedirect(target, body) }
            val result = runCatching { sendFn(url, payload) }
            result.fold(
                onSuccess = { (code, body) ->
                    val bodyRejected = body.contains("\"ok\":false", ignoreCase = true) ||
                        body.contains("\"ok\": false", ignoreCase = true)
                    if (code in 200..299 && !bodyRejected) {
                        synchronized(lock) {
                            repeat(minOf(snapshot.size, pendingQueue.size)) {
                                pendingQueue.removeFirst()
                            }
                        }
                        sentCount += snapshot.size
                        lastSentAtMs = System.currentTimeMillis()
                        lastError = null
                        Result.success(snapshot.size)
                    } else {
                        val msg = "HTTP $code ${body.take(100)}".trim()
                        lastError = msg
                        Result.failure(IllegalStateException(msg))
                    }
                },
                onFailure = { err ->
                    lastError = err.message ?: "Falha de rede"
                    Result.failure(err)
                }
            )
        }
    }

    suspend fun sendTestPing(firmware: String = ""): Result<String> = withContext(Dispatchers.IO) {
        val url = prefs.debugSheetUrl
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Informe a URL do Google Apps Script."))
        }
        val ping = BydWriteLogEntry(
            timestampMs = System.currentTimeMillis(),
            firmware = firmware,
            actionLabel = "TEST_PING",
            mode = "ping",
            fieldName = "APPS_SCRIPT_PING",
            exitCode = 0,
            rawStdout = "ping",
            parsedAccepted = true,
            finalAccepted = true,
            notes = "Teste de conexão da central BYD"
        )
        val payload = buildPayloadJson(listOf(ping), prefs.debugSheetToken)
        val sendFn = poster ?: { target, body -> postJsonFollowRedirect(target, body) }
        runCatching {
            val (code, body) = sendFn(url, payload)
            val bodyRejected = body.contains("\"ok\":false", ignoreCase = true) ||
                body.contains("\"ok\": false", ignoreCase = true)
            if (code !in 200..299 || bodyRejected) {
                val msg = "HTTP $code ${body.take(120)}".trim()
                lastError = msg
                error(msg)
            }
            sentCount += 1
            lastSentAtMs = System.currentTimeMillis()
            lastError = null
            "Ping enviado com sucesso (HTTP $code)!"
        }.onFailure { err ->
            lastError = err.message ?: "Falha de rede"
        }
    }
}
