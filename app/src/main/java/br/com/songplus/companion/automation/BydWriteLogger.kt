package br.com.songplus.companion.automation

import android.os.Build
import br.com.songplus.companion.BuildConfig
import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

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

    companion object {
        fun fromJson(obj: JSONObject): BydWriteLogEntry = BydWriteLogEntry(
            timestampMs = obj.optLong("timestampMs", 0L),
            appVersion = obj.optString("appVersion", BuildConfig.VERSION_NAME),
            firmware = obj.optString("firmware", ""),
            actionLabel = obj.optString("actionLabel", ""),
            mode = obj.optString("mode", "single"),
            batchSize = obj.optInt("batchSize", 1),
            batchIndex = obj.optInt("batchIndex", 0),
            deviceType = obj.optInt("deviceType", 0),
            featureId = obj.optInt("featureId", 0),
            fieldName = obj.optString("fieldName", ""),
            value = obj.optInt("value", 0),
            optional = obj.optBoolean("optional", false),
            exitCode = obj.optInt("exitCode", 0),
            rawStdout = obj.optString("rawStdout", ""),
            rawStderr = obj.optString("rawStderr", ""),
            parsedAccepted = obj.optBoolean("parsedAccepted", false),
            parsedRc = if (obj.isNull("parsedRc")) null else obj.optInt("parsedRc"),
            finalAccepted = obj.optBoolean("finalAccepted", false),
            confirmedByReadback = obj.optBoolean("confirmedByReadback", false),
            readbackFid = if (obj.isNull("readbackFid")) null else obj.optInt("readbackFid"),
            readbackExpected = obj.optString("readbackExpected", ""),
            readbackRaw = obj.optString("readbackRaw", ""),
            readbackValue = if (obj.isNull("readbackValue")) null else obj.optInt("readbackValue"),
            readbackDelayMs = obj.optLong("readbackDelayMs", 0L),
            durationMs = obj.optLong("durationMs", 0L),
            notes = obj.optString("notes", "")
        )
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
 * All network I/O and normal disk persistence run on [Dispatchers.IO] with atomic writes
 * (`tmp` + `fsync` + `renameTo`) and debounced batching so vehicle buttons are never blocked.
 */
class BydWriteLogger(
    private val prefs: AppPrefs,
    private val poster: (suspend (url: String, jsonBody: String) -> Pair<Int, String>)? = null
) {
    companion object {
        const val MAX_RING_ENTRIES = 80
        const val MAX_PENDING_ENTRIES = 150
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val FLUSH_DEBOUNCE_MS = 3_000L

        @Volatile
        var lastRedirectWarning: String? = null
            internal set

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

        private fun writeFileAtomically(file: File, content: String) {
            val parent = file.parentFile ?: File(".")
            parent.mkdirs()
            val tmp = File(parent, "${file.name}.tmp")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                if (!tmp.renameTo(file)) {
                    file.writeText(content, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }

        /**
         * Posts JSON to a Google Apps Script Web App URL, handling the standard `302 Found`
         * redirect from `script.google.com` to `script.googleusercontent.com` via `GET`.
         *
         * When [treatEcho5xxAsAccepted] is `true` (default, required for Apps Script because
         * `doPost()` already executed before the 302), HTTP 5xx or read timeout on the echo GET
         * returns `200 to "redirect_ok"` to prevent duplicate rows while recording [lastRedirectWarning].
         * Non-timeout network/TLS exceptions are surfaced to the caller.
         */
        fun postJsonFollowRedirect(
            urlStr: String,
            jsonBody: String,
            treatEcho5xxAsAccepted: Boolean = true
        ): Pair<Int, String> {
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
                return try {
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
                        if (ec >= 500 && treatEcho5xxAsAccepted) {
                            lastRedirectWarning = "Echo GET após redirect retornou HTTP $ec (POST não repetido para evitar duplicata)"
                            200 to "redirect_ok"
                        } else {
                            if (ec in 200..299) lastRedirectWarning = null
                            ec to eb
                        }
                    } finally {
                        echoConn.disconnect()
                    }
                } catch (timeout: SocketTimeoutException) {
                    if (treatEcho5xxAsAccepted) {
                        lastRedirectWarning = "Timeout no echo GET após redirect (POST não repetido para evitar duplicata)"
                        200 to "redirect_ok"
                    } else {
                        throw timeout
                    }
                }
            }
            if (code in 200..299) lastRedirectWarning = null
            return code to body
        }
    }

    private val lock = Any()
    private val ringBuffer = ArrayDeque<BydWriteLogEntry>(MAX_RING_ENTRIES)
    private val pendingQueue = ArrayDeque<BydWriteLogEntry>(MAX_PENDING_ENTRIES)
    private val throttleTimestamps = mutableMapOf<String, Long>()
    private val flushMutex = Mutex()
    private val persistMutex = Mutex()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var debouncedFlushJob: Job? = null

    @Volatile
    private var persistJob: Job? = null
    private val sentCounter = AtomicInteger(0)

    @Volatile
    private var persistenceFile: File? = null

    @Volatile
    private var crashHandlerInstalled: Boolean = false

    val sentCount: Int
        get() = sentCounter.get()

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

    /**
     * Attaches a local JSON file used to persist unsent logs/errors across offline driving,
     * service restarts, and uncaught crashes. Flushes immediately if queued items are found.
     */
    fun attachPersistence(file: File) {
        persistenceFile = file
        val loaded = runCatching {
            if (!file.isFile) return@runCatching emptyList()
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(BydWriteLogEntry.fromJson(obj))
                }
            }
        }.getOrDefault(emptyList())

        if (loaded.isNotEmpty()) {
            synchronized(lock) {
                loaded.forEach { entry ->
                    if (ringBuffer.size >= MAX_RING_ENTRIES) ringBuffer.removeFirst()
                    ringBuffer.addLast(entry)
                    if (pendingQueue.size >= MAX_PENDING_ENTRIES) pendingQueue.removeFirst()
                    pendingQueue.addLast(entry)
                }
            }
            if (isRemoteEnabled()) {
                ioScope.launch { flushPending() }
            }
        }
    }

    /**
     * Installs an uncaught-exception hook that synchronously persists the crash summary/stack
     * into [persistenceFile] before delegating to the previous handler.
     */
    fun installCrashHandler() {
        if (crashHandlerInstalled) return
        crashHandlerInstalled = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val trace = throwable.stackTraceToString().take(400)
                val entry = BydWriteLogEntry(
                    timestampMs = System.currentTimeMillis(),
                    firmware = Build.DISPLAY.orEmpty().trim(),
                    actionLabel = "UNCAUGHT_EXCEPTION",
                    mode = "crash",
                    fieldName = thread.name,
                    exitCode = -1,
                    rawStdout = "${throwable::class.java.simpleName}: ${throwable.message.orEmpty()}".take(600),
                    rawStderr = trace,
                    parsedAccepted = false,
                    finalAccepted = false,
                    notes = "thread=${thread.name}"
                )
                val file: File?
                val json: String?
                synchronized(lock) {
                    if (pendingQueue.size >= MAX_PENDING_ENTRIES) pendingQueue.removeFirst()
                    pendingQueue.addLast(entry)
                    file = persistenceFile
                    json = if (file != null) serializePendingLocked() else null
                }
                if (file != null && json != null) {
                    runCatching { writeFileAtomically(file, json) }
                }
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun serializePendingLocked(): String {
        if (pendingQueue.isEmpty()) return ""
        val arr = JSONArray()
        pendingQueue.forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    private suspend fun persistCurrentQueueAtomic() {
        val file = persistenceFile ?: return
        persistMutex.withLock {
            val serialized = synchronized(lock) { serializePendingLocked() }
            runCatching {
                if (serialized.isEmpty()) {
                    if (file.exists()) file.delete()
                    val tmp = File(file.parentFile ?: File("."), "${file.name}.tmp")
                    if (tmp.exists()) tmp.delete()
                } else {
                    writeFileAtomically(file, serialized)
                }
            }
        }
    }

    private fun schedulePersistAsync() {
        if (persistenceFile == null) return
        persistJob = ioScope.launch { persistCurrentQueueAtomic() }
    }

    /** Awaits any queued background disk persistence write (useful before shutdown or in tests). */
    suspend fun awaitPendingPersist() {
        persistJob?.join()
        persistCurrentQueueAtomic()
    }

    private fun scheduleDebouncedFlush() {
        if (!isRemoteEnabled()) return
        synchronized(lock) {
            debouncedFlushJob?.cancel()
            debouncedFlushJob = ioScope.launch {
                delay(FLUSH_DEBOUNCE_MS)
                flushPending()
            }
        }
    }

    /**
     * Records any non-write error, failure, abort, or warning so it shows up in Diagnostics and
     * is sent to the Google Sheet. Optional [throttleKey]/[throttleMs] prevents repeating loops
     * (like offline ADB or polling errors) from flooding the sheet.
     */
    fun recordError(
        actionLabel: String,
        mode: String = "error",
        message: String,
        rawStdout: String = "",
        rawStderr: String = "",
        exitCode: Int = -1,
        firmware: String = "",
        notes: String = "",
        throttleKey: String? = null,
        throttleMs: Long = 0L
    ) {
        val now = System.currentTimeMillis()
        if (throttleKey != null && throttleMs > 0L) {
            synchronized(lock) {
                val last = throttleTimestamps[throttleKey] ?: 0L
                if (now - last in 0L until throttleMs) return
                throttleTimestamps[throttleKey] = now
            }
        }
        record(
            BydWriteLogEntry(
                timestampMs = now,
                firmware = firmware.ifBlank { Build.DISPLAY.orEmpty().trim() },
                actionLabel = actionLabel,
                mode = mode,
                fieldName = actionLabel,
                exitCode = exitCode,
                rawStdout = rawStdout.ifBlank { message },
                rawStderr = rawStderr,
                parsedAccepted = false,
                finalAccepted = false,
                notes = notes.ifBlank { message }
            )
        )
    }

    fun record(entry: BydWriteLogEntry) {
        var shouldPersist = false
        synchronized(lock) {
            if (ringBuffer.size >= MAX_RING_ENTRIES) ringBuffer.removeFirst()
            ringBuffer.addLast(entry)
            if (isRemoteEnabled()) {
                if (pendingQueue.size >= MAX_PENDING_ENTRIES) pendingQueue.removeFirst()
                pendingQueue.addLast(entry)
                shouldPersist = true
            }
        }
        if (shouldPersist) {
            schedulePersistAsync()
            scheduleDebouncedFlush()
        }
    }

    fun recordAll(entries: List<BydWriteLogEntry>) {
        if (entries.isEmpty()) return
        var shouldPersist = false
        synchronized(lock) {
            entries.forEach { entry ->
                if (ringBuffer.size >= MAX_RING_ENTRIES) ringBuffer.removeFirst()
                ringBuffer.addLast(entry)
                if (isRemoteEnabled()) {
                    if (pendingQueue.size >= MAX_PENDING_ENTRIES) pendingQueue.removeFirst()
                    pendingQueue.addLast(entry)
                    shouldPersist = true
                }
            }
        }
        if (shouldPersist) {
            schedulePersistAsync()
            scheduleDebouncedFlush()
        }
    }

    fun recentEntries(limit: Int = 20): List<BydWriteLogEntry> = synchronized(lock) {
        ringBuffer.takeLast(limit.coerceAtLeast(1))
    }

    fun pendingCount(): Int = synchronized(lock) { pendingQueue.size }

    fun clearLocal() {
        synchronized(lock) {
            debouncedFlushJob?.cancel()
            debouncedFlushJob = null
            ringBuffer.clear()
            pendingQueue.clear()
            throttleTimestamps.clear()
        }
        lastError = null
        lastRedirectWarning = null
        schedulePersistAsync()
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
        val warn = lastRedirectWarning?.let { " · Aviso: $it" }.orEmpty()
        return "$remoteState · Local: ${recentEntries(MAX_RING_ENTRIES).size} · Fila: ${pendingCount()} · Enviados: $sentCount$err$warn"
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
                        persistCurrentQueueAtomic()
                        sentCounter.addAndGet(snapshot.size)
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
            sentCounter.incrementAndGet()
            lastSentAtMs = System.currentTimeMillis()
            lastError = null
            "Ping enviado com sucesso (HTTP $code)!"
        }.onFailure { err ->
            lastError = err.message ?: "Falha de rede"
        }
    }
}
