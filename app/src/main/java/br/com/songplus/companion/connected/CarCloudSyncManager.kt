package br.com.songplus.companion.connected

import br.com.songplus.companion.camera.DashcamCaptureEngine
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.AutonomyHistoryRepository
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.VehicleStateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64

data class CloudSyncStatus(
    val state: String = "Inativo",
    val lastSyncMs: Long = 0L,
    val syncCount: Int = 0,
    val lastError: String? = null,
    val lastCommandAck: String? = null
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
            put("sentryArmed", dashcamEngine?.isSentryMonitoring?.value ?: snap.sentryArmed)
            put("cameraStatus", dashcamEngine?.status?.value ?: "Câmera parada")
            put("clipsCount", dashcamManager.listClips().size)
            put("storageUsedBytes", dashcamManager.totalStorageBytes())
            put("hasLiveSnapshot", snapshot != null)
            put("snapshotTimestampMs", snapshot?.second ?: 0L)
            put("snapshotCameraId", snapshot?.third ?: "")
        }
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
 * Sends full vehicle telemetry (battery, autonomy history, trips, routes, cameras & clips)
 * from the car to an internet HTTP/REST or Firebase Realtime Database relay endpoint, and
 * polls pending remote commands issued by the Android mobile companion app.
 */
class CarCloudSyncManager(
    private val prefs: AppPrefs,
    private val stateStore: VehicleStateStore,
    private val dashcamManager: DashcamSentryManager,
    private val dashcamEngine: DashcamCaptureEngine?,
    private val tripRepo: TripAndBatteryRepository?,
    private val routeRepo: RouteRepository?,
    private val autonomyRepo: AutonomyHistoryRepository?
) {
    private val _syncStatus = MutableStateFlow(CloudSyncStatus())
    val syncStatus: StateFlow<CloudSyncStatus> = _syncStatus.asStateFlow()

    @Volatile
    private var lastHandledCommandId: String? = null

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

    suspend fun pushTelemetryNow(): Result<String> = withContext(Dispatchers.IO) {
        val baseUrl = prefs.cloudSyncUrl.trim()
        if (baseUrl.isBlank()) {
            _syncStatus.value = _syncStatus.value.copy(
                state = "URL não configurada",
                lastError = "Configure a URL de sincronização nas credenciais."
            )
            return@withContext Result.failure(IllegalStateException("URL de nuvem não configurada"))
        }

        runCatching {
            val token = prefs.remoteApiToken.trim()
            val payload = CarSyncPayloadBuilder.buildSyncBundleJson(
                vehicleName = prefs.vehicleDisplayName,
                stateStore = stateStore,
                dashcamManager = dashcamManager,
                dashcamEngine = dashcamEngine,
                tripRepo = tripRepo,
                routeRepo = routeRepo,
                autonomyRepo = autonomyRepo,
                includeSnapshot = prefs.cloudSyncIncludeSnapshot
            ).toString()

            val targetUrl = buildEndpointUrl(baseUrl, "telemetry", token)
            val (code, body) = executeHttp(
                method = "PUT",
                urlStr = targetUrl,
                token = token,
                jsonBody = payload
            )
            if (code !in 200..299) {
                error("HTTP $code ao enviar telemetria${if (body.isNotBlank()) ": ${body.take(120)}" else ""}")
            }
            val now = System.currentTimeMillis()
            val count = _syncStatus.value.syncCount + 1
            _syncStatus.value = _syncStatus.value.copy(
                state = "Online",
                lastSyncMs = now,
                syncCount = count,
                lastError = null
            )
            "Sincronizado (#$count) · HTTP $code"
        }.onFailure { err ->
            _syncStatus.value = _syncStatus.value.copy(
                state = "Erro",
                lastError = err.message ?: "Falha de rede"
            )
        }
    }

    suspend fun pollAndExecuteRemoteCommand(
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
            if (cmd.isEmpty() || (id.isNotEmpty() && id == lastHandledCommandId)) {
                return@runCatching null
            }

            val message = onCommand(cmd)
            if (id.isNotEmpty()) lastHandledCommandId = id

            val ack = JSONObject().apply {
                put("id", id)
                put("cmd", cmd)
                put("ok", true)
                put("message", message)
                put("executedAtMs", System.currentTimeMillis())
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
            runCatching {
                executeHttp(
                    method = "DELETE",
                    urlStr = cmdUrl,
                    token = token,
                    jsonBody = null
                )
            }

            _syncStatus.value = _syncStatus.value.copy(
                lastCommandAck = "$cmd: $message"
            )
            message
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
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }
}
