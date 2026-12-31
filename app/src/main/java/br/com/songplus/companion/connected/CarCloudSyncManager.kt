package br.com.songplus.companion.connected

import br.com.songplus.companion.camera.DashcamCaptureEngine
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.AutonomyHistoryRepository
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.extras.BackupManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.Collections
import java.util.LinkedHashMap

data class CloudSyncStatus(
    val state: String = "Inativo",
    val lastSyncMs: Long = 0L,
    val syncCount: Int = 0,
    val lastError: String? = null,
    val lastCommandAck: String? = null,
    val consecutiveFailures: Int = 0,
    val nextRetryAtMs: Long = 0L
)

/**
 * Shared JSON payload builders used by both the embedded WebDashboardServer
 * and outbound CarCloudSyncManager pushes.
 */
object CarSyncPayloadBuilder {

    const val MAX_INLINE_SNAPSHOT_BYTES = 160_000

    fun buildCameraOverviewJson(
        dashcamManager: DashcamSentryManager,
        dashcamEngine: DashcamCaptureEngine?,
        stateStore: VehicleStateStore
    ): JSONObject {
        val camerasArr = JSONArray()
        runCatching { dashcamManager.describeCameras() }.getOrDefault(emptyList()).forEach { c ->
            camerasArr.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("facingLabel", c.facingLabel)
                    put("bestVideoWidth", c.bestVideoWidth)
                    put("bestVideoHeight", c.bestVideoHeight)
                }
            )
        }
        val snapshot = dashcamEngine?.getLatestSnapshot()
        val snap = stateStore.current
        return JSONObject().apply {
            put("cameras", camerasArr)
            put("dashcamRecording", dashcamEngine?.isRecording?.value ?: snap.dashcamRecording)
            put("sentryArmed", false)
            put("cameraStatus", dashcamEngine?.status?.value ?: "Câmera parada")
            put("clipsCount", dashcamManager.listClips().size)
            put("storageUsedBytes", dashcamManager.totalStorageBytes())
            put("hasLiveSnapshot", snapshot != null)
            put("snapshotTimestampMs", snapshot?.second ?: 0L)
            put("snapshotCameraId", snapshot?.third ?: "")
        }
    }

    fun buildLightTelemetryJson(
        vehicleName: String,
        stateStore: VehicleStateStore,
        dashcamManager: DashcamSentryManager,
        dashcamEngine: DashcamCaptureEngine?
    ): JSONObject = JSONObject().apply {
        put("schemaVersion", 2)
        put("syncedAtMs", System.currentTimeMillis())
        put("vehicleName", vehicleName)
        put("status", stateStore.toJson())
        put("cameras", buildCameraOverviewJson(dashcamManager, dashcamEngine, stateStore))
    }

    fun buildSyncBundleJson(
        vehicleName: String,
        stateStore: VehicleStateStore,
        dashcamManager: DashcamSentryManager,
        dashcamEngine: DashcamCaptureEngine?,
        tripRepo: TripAndBatteryRepository?,
        routeRepo: RouteRepository?,
        autonomyRepo: AutonomyHistoryRepository?,
        includeSnapshot: Boolean
    ): JSONObject {
        val routesArr = JSONArray()
        routeRepo?.listSessions()?.forEach { routesArr.put(it.toJson()) }

        val obj = JSONObject().apply {
            put("schemaVersion", 1)
            put("syncedAtMs", System.currentTimeMillis())
            put("vehicleName", vehicleName)
            put("status", stateStore.toJson())
            autonomyRepo?.let { put("autonomyHistory", it.exportJsonObject()) }
            tripRepo?.let {
                put("history", JSONObject(it.exportHistoryJson()))
            }
            put("routes", routesArr)
            put("cameras", buildCameraOverviewJson(dashcamManager, dashcamEngine, stateStore))
            put("clips", dashcamManager.listClipsJson())
        }

        if (includeSnapshot) {
            val snap = dashcamEngine?.getLatestSnapshot()
            if (snap != null && snap.first.isNotEmpty() && snap.first.size <= MAX_INLINE_SNAPSHOT_BYTES) {
                val b64 = Base64.getEncoder().encodeToString(snap.first)
                obj.put("latestSnapshotBase64", b64)
            }
        }
        return obj
    }
}

/**
 * Sends vehicle telemetry from the car to an internet HTTP/REST or Firebase Realtime Database
 * relay endpoint, and polls pending remote commands issued by the Android mobile companion app.
 *
 * Includes persisted command-id deduplication, 60 s command TTL expiration, exponential backoff
 * on network errors, lightweight vs snapshot-separated pushes, and capped HTTP response reading.
 */
class CarCloudSyncManager(
    private val prefs: AppPrefs,
    private val stateStore: VehicleStateStore,
    private val dashcamManager: DashcamSentryManager,
    private val dashcamEngine: DashcamCaptureEngine?,
    private val tripRepo: TripAndBatteryRepository?,
    private val routeRepo: RouteRepository?,
    private val autonomyRepo: AutonomyHistoryRepository?,
    private val commandStateFile: File? = null
) {
    private val _syncStatus = MutableStateFlow(CloudSyncStatus())
    val syncStatus: StateFlow<CloudSyncStatus> = _syncStatus.asStateFlow()

    private val handledIdsLock = Any()
    private val handledCommandIds: MutableSet<String> = Collections.newSetFromMap(
        object : LinkedHashMap<String, Boolean>(MAX_TRACKED_COMMAND_IDS, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
                size > MAX_TRACKED_COMMAND_IDS
        }
    )

    @Volatile
    private var lastHandledCommandId: String? = null

    init {
        loadPersistedCommandIds()
    }

    fun isFirebaseRtdbUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("firebaseio.com") || lower.contains("firebasedatabase.app")
    }

    fun buildEndpointUrl(baseUrl: String, path: String, token: String): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val cleanPath = path.trim().trimStart('/')
        return if (isFirebaseRtdbUrl(cleanBase)) {
            val suffix = if (token.isNotBlank()) {
                "?auth=${URLEncoder.encode(token.trim(), "UTF-8")}"
            } else {
                ""
            }
            "$cleanBase/$cleanPath.json$suffix"
        } else {
            "$cleanBase/$cleanPath"
        }
    }

    fun shouldAttemptPush(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs >= _syncStatus.value.nextRetryAtMs

    fun computeBackoffMs(failures: Int): Long {
        if (failures <= 0) return 0L
        val exp = (failures - 1).coerceAtMost(5)
        return (BASE_BACKOFF_MS shl exp).coerceAtMost(MAX_BACKOFF_MS)
    }

    /** Sends full bundle (respecting `includeSnapshotOverride` or `prefs.cloudSyncIncludeSnapshot`). */
    suspend fun pushTelemetryNow(
        includeSnapshotOverride: Boolean? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        val baseUrl = prefs.cloudSyncUrl.trim()
        if (baseUrl.isBlank()) {
            _syncStatus.value = _syncStatus.value.copy(
                state = "URL não configurada",
                lastError = "Configure a URL de sincronização nas credenciais."
            )
            return@withContext Result.failure(IllegalStateException("URL de nuvem não configurada"))
        }

        val includeSnap = includeSnapshotOverride ?: prefs.cloudSyncIncludeSnapshot
        val payload = CarSyncPayloadBuilder.buildSyncBundleJson(
            vehicleName = prefs.vehicleDisplayName,
            stateStore = stateStore,
            dashcamManager = dashcamManager,
            dashcamEngine = dashcamEngine,
            tripRepo = tripRepo,
            routeRepo = routeRepo,
            autonomyRepo = autonomyRepo,
            includeSnapshot = includeSnap
        ).toString()
        pushPayloadToPath(baseUrl, "telemetry", payload)
    }

    /** Lightweight status-only push without routes/history/snapshot (saves mobile data). */
    suspend fun pushLightTelemetryNow(): Result<String> = withContext(Dispatchers.IO) {
        val baseUrl = prefs.cloudSyncUrl.trim()
        if (baseUrl.isBlank()) {
            return@withContext Result.failure(IllegalStateException("URL de nuvem não configurada"))
        }
        val payload = CarSyncPayloadBuilder.buildLightTelemetryJson(
            vehicleName = prefs.vehicleDisplayName,
            stateStore = stateStore,
            dashcamManager = dashcamManager,
            dashcamEngine = dashcamEngine
        ).toString()
        pushPayloadToPath(baseUrl, "telemetry_light", payload)
    }

    /** Uploads latest JPEG camera snapshot separately on demand (`/snapshot`). */
    suspend fun pushSnapshotNow(): Result<String> = withContext(Dispatchers.IO) {
        val baseUrl = prefs.cloudSyncUrl.trim()
        if (baseUrl.isBlank()) {
            return@withContext Result.failure(IllegalStateException("URL de nuvem não configurada"))
        }
        val snap = dashcamEngine?.getLatestSnapshot()
            ?: return@withContext Result.failure(IllegalStateException("Snapshot indisponível no momento."))
        if (snap.first.isEmpty() || snap.first.size > CarSyncPayloadBuilder.MAX_INLINE_SNAPSHOT_BYTES) {
            return@withContext Result.failure(IllegalStateException("Snapshot vazio ou acima do limite permitido."))
        }
        val payload = JSONObject().apply {
            put("timestampMs", snap.second)
            put("cameraId", snap.third.orEmpty())
            put("latestSnapshotBase64", Base64.getEncoder().encodeToString(snap.first))
        }.toString()
        pushPayloadToPath(baseUrl, "snapshot", payload)
    }

    private fun pushPayloadToPath(baseUrl: String, path: String, payload: String): Result<String> {
        val token = prefs.remoteApiToken.trim()
        return runCatching {
            val targetUrl = buildEndpointUrl(baseUrl, path, token)
            val (code, body) = executeHttp(
                method = "PUT",
                urlStr = targetUrl,
                token = token,
                jsonBody = payload
            )
            if (code !in 200..299) {
                error("HTTP $code ao enviar $path${if (body.isNotBlank()) ": ${sanitizeToken(body.take(120), token)}" else ""}")
            }
            val now = System.currentTimeMillis()
            val count = _syncStatus.value.syncCount + 1
            _syncStatus.value = _syncStatus.value.copy(
                state = "Online",
                lastSyncMs = now,
                syncCount = count,
                lastError = null,
                consecutiveFailures = 0,
                nextRetryAtMs = 0L
            )
            "Sincronizado (#$count) · HTTP $code"
        }.onFailure { err ->
            val failures = _syncStatus.value.consecutiveFailures + 1
            val waitMs = computeBackoffMs(failures)
            _syncStatus.value = _syncStatus.value.copy(
                state = "Erro",
                lastError = sanitizeToken(err.message ?: "Falha de rede", token),
                consecutiveFailures = failures,
                nextRetryAtMs = System.currentTimeMillis() + waitMs
            )
        }
    }

    suspend fun pollAndExecuteRemoteCommand(
        nowMs: Long = System.currentTimeMillis(),
        onCommand: suspend (String) -> String
    ): Result<String?> = withContext(Dispatchers.IO) {
        val baseUrl = prefs.cloudSyncUrl.trim()
        if (baseUrl.isBlank()) return@withContext Result.success(null)

        runCatching {
            val token = prefs.remoteApiToken.trim()
            val cmdUrl = buildEndpointUrl(baseUrl, "command", token)
            val (getCode, rawBody) = executeHttp(
                method = "GET",
                urlStr = cmdUrl,
                token = token,
                jsonBody = null
            )
            if (getCode == 404 || getCode == 204) return@runCatching null
            if (getCode !in 200..299) error("HTTP $getCode ao ler comando")
            val trimmed = rawBody.trim()
            if (trimmed.isEmpty() || trimmed == "null" || trimmed == "{}") return@runCatching null

            val obj = JSONObject(trimmed)
            val cmd = obj.optString("cmd", "").trim()
            val id = obj.optString("id", "").trim()
            val createdAtMs = obj.optLong("createdAtMs", 0L)
            if (cmd.isEmpty()) return@runCatching null
            if (id.isNotEmpty() && wasCommandHandled(id)) {
                return@runCatching null
            }

            // Expire stale queued commands (> 60s) to avoid surprise delayed vehicle actions
            if (createdAtMs > 0L && (nowMs - createdAtMs) > MAX_COMMAND_AGE_MS) {
                if (id.isNotEmpty()) markCommandHandled(id)
                val expiredMsg = "Comando expirado (>60s) e descartado por segurança."
                sendAck(baseUrl, token, id, cmd, ok = false, message = expiredMsg, nowMs = nowMs)
                deletePendingCommand(cmdUrl, token)
                _syncStatus.value = _syncStatus.value.copy(lastCommandAck = "$cmd: $expiredMsg")
                return@runCatching expiredMsg
            }

            // Record ID before running to prevent replay if process restarts before DELETE completes
            if (id.isNotEmpty()) markCommandHandled(id)

            val message = onCommand(cmd)
            val ok = !isFailureMessage(message)
            sendAck(baseUrl, token, id, cmd, ok = ok, message = message, nowMs = nowMs)
            deletePendingCommand(cmdUrl, token)

            _syncStatus.value = _syncStatus.value.copy(
                lastCommandAck = "$cmd: $message"
            )
            message
        }
    }

    private fun sendAck(
        baseUrl: String,
        token: String,
        id: String,
        cmd: String,
        ok: Boolean,
        message: String,
        nowMs: Long
    ) {
        val ack = JSONObject().apply {
            put("id", id)
            put("cmd", cmd)
            put("ok", ok)
            put("message", message)
            put("executedAtMs", nowMs)
        }.toString()
        val ackUrl = buildEndpointUrl(baseUrl, "command_ack", token)
        runCatching {
            executeHttp(
                method = if (isFirebaseRtdbUrl(baseUrl)) "PUT" else "POST",
                urlStr = ackUrl,
                token = token,
                jsonBody = ack
            )
        }
    }

    private fun deletePendingCommand(cmdUrl: String, token: String) {
        runCatching {
            executeHttp(
                method = "DELETE",
                urlStr = cmdUrl,
                token = token,
                jsonBody = null
            )
        }
    }

    private fun wasCommandHandled(id: String): Boolean = synchronized(handledIdsLock) {
        id == lastHandledCommandId || id in handledCommandIds
    }

    private fun markCommandHandled(id: String) {
        val snapshot: List<String>
        synchronized(handledIdsLock) {
            lastHandledCommandId = id
            handledCommandIds.add(id)
            snapshot = handledCommandIds.toList()
        }
        val file = commandStateFile ?: return
        runCatching {
            val payload = JSONObject().apply {
                put("lastId", id)
                put("recentIds", JSONArray(snapshot))
            }.toString()
            BackupManager.writeAtomic(file, payload.toByteArray(Charsets.UTF_8))
        }
    }

    private fun loadPersistedCommandIds() {
        val file = commandStateFile ?: return
        if (!file.exists()) return
        runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val last = obj.optString("lastId", "").trim()
            val arr = obj.optJSONArray("recentIds")
            synchronized(handledIdsLock) {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optString(i, "").trim()
                        if (item.isNotEmpty()) handledCommandIds.add(item)
                    }
                }
                if (last.isNotEmpty()) {
                    lastHandledCommandId = last
                    handledCommandIds.add(last)
                }
            }
        }
    }

    fun buildPairingUri(directBaseUrl: String): String {
        val cloudUrl = prefs.cloudSyncUrl.trim()
        val token = prefs.remoteApiToken.trim()
        val name = prefs.vehicleDisplayName.trim()
        val mode = when {
            prefs.cloudSyncEnabled && cloudUrl.isNotBlank() -> "CLOUD_RELAY"
            directBaseUrl.isNotBlank() -> "DIRECT_HTTP"
            else -> "DIRECT_HTTP"
        }
        fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")
        return buildString {
            append("songplus://pair?")
            append("mode=").append(enc(mode))
            if (directBaseUrl.isNotBlank()) append("&directUrl=").append(enc(directBaseUrl.trim()))
            if (cloudUrl.isNotBlank()) append("&cloudUrl=").append(enc(cloudUrl))
            if (token.isNotBlank()) append("&token=").append(enc(token))
            if (name.isNotBlank()) append("&name=").append(enc(name))
        }
    }

    private fun executeHttp(
        method: String,
        urlStr: String,
        token: String,
        jsonBody: String?
    ): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 6000
            readTimeout = 8000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-SongPlus-Token", token)
            }
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
        }
        return try {
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = readCappedUtf8(stream, MAX_RESPONSE_BYTES)
            code to body
        } finally {
            conn.disconnect()
        }
    }

    private fun readCappedUtf8(stream: java.io.InputStream?, maxBytes: Int): String {
        if (stream == null) return ""
        return stream.use { input ->
            val buf = ByteArray(4096)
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

    private fun sanitizeToken(raw: String, token: String): String =
        if (token.isNotBlank()) raw.replace(token, "[REDACTED]") else raw

    private fun isFailureMessage(msg: String): Boolean {
        val lower = msg.trim().lowercase()
        return lower.startsWith("abortado") ||
            lower.startsWith("bloqueado") ||
            lower.startsWith("erro") ||
            lower.startsWith("falha") ||
            lower.startsWith("comando desconhecido") ||
            lower.startsWith("recusado")
    }

    companion object {
        const val MAX_COMMAND_AGE_MS = 60_000L
        private const val MAX_TRACKED_COMMAND_IDS = 50
        private const val MAX_RESPONSE_BYTES = 512 * 1024 // 512 KB
        private const val BASE_BACKOFF_MS = 10_000L
        private const val MAX_BACKOFF_MS = 5 * 60_000L
    }
}
