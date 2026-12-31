package br.com.songplus.companion.connected

import br.com.songplus.companion.camera.DashcamCaptureEngine
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.AutonomyHistoryRepository
import br.com.songplus.companion.data.RouteGeometry
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.VehicleStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Embedded HTTP/1.1 companion server for phone control over LAN, Tailscale, WireGuard, or Cloudflare Tunnel.
 * Endpoints:
 *   GET  /                     -> Mobile dark HTML5/PWA companion app (SSE + fallback polling)
 *   GET  /api/status           -> Live VehicleSnapshot JSON + clip count
 *   GET  /api/events           -> Server-Sent Events (SSE) live status stream
 *   GET  /api/cameras/snapshot -> Latest JPEG camera frame
 *   GET  /api/cameras/mjpeg    -> Live MJPEG camera stream (multipart/x-mixed-replace)
 *   POST /api/action?cmd=<KEY> -> Dispatches a VehicleAction key (reports real ok: true/false)
 *   GET  /api/clips            -> JSON array of saved dashcam clips
 *   GET  /api/config/gemini-key -> Masked status of configured Gemini API key (never returns raw secret)
 *   POST /api/config/gemini-key -> Updates or clears the vehicle's Gemini API key over authenticated LAN
 *   POST /mcp                  -> MCP Streamable HTTP (JSON-RPC 2.0) endpoint
 */
class WebDashboardServer(
    private val stateStore: VehicleStateStore,
    private val dashcamManager: DashcamSentryManager,
    private val tripRepo: TripAndBatteryRepository? = null,
    private val routeRepo: RouteRepository? = null,
    private val autonomyRepo: AutonomyHistoryRepository? = null,
    private val dashcamEngine: DashcamCaptureEngine? = null,
    private val apiTokenProvider: () -> String = { "" },
    private val vehicleNameProvider: () -> String = { "BYD Song Plus DM-i 2024" },
    private val onCameraControl: (suspend (String, Boolean) -> String)? = null,
    private val onSaveCameraEvent: (() -> String)? = null,
    private val mcpEnabledProvider: () -> Boolean = { false },
    private val mcpHandler: (suspend (String) -> String?)? = null,
    private val onAction: suspend (String) -> String,
    private val latestJpegProvider: (() -> Pair<Long, ByteArray>?)? = null,
    private val allowUnauthLoopback: Boolean = true,
    private val allowedOriginsProvider: () -> Set<String> = { emptySet() },
    private val prefs: AppPrefs? = null,
    private val onGeminiKeyChanged: () -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null

    private val connectionSemaphore = Semaphore(MAX_CONCURRENT_CONNECTIONS)
    private val sseSemaphore = Semaphore(MAX_CONCURRENT_SSE)
    private val mjpegSemaphore = Semaphore(MAX_CONCURRENT_MJPEG)
    private val authFailures = ConcurrentHashMap<String, AuthFailureBucket>()

    @Volatile
    private var ephemeralToken: String? = null

    @Volatile
    var listeningPort: Int = -1
        private set

    /**
     * Returns the configured API token, or generates and caches a cryptographically strong
     * ephemeral token if none is configured (useful for non-loopback fail-closed operation).
     */
    fun ensureToken(): String {
        val configured = apiTokenProvider().trim()
        if (configured.isNotEmpty()) return configured
        return ephemeralToken ?: synchronized(this) {
            ephemeralToken ?: generateSecureToken().also { ephemeralToken = it }
        }
    }

    fun start(port: Int = 8787, bindHost: String? = null): Result<Int> = runCatching {
        if (running.get()) return@runCatching listeningPort
        val ss = if (!bindHost.isNullOrBlank()) {
            ServerSocket(port, 32, InetAddress.getByName(bindHost.trim()))
        } else {
            ServerSocket(port, 32)
        }
        serverSocket = ss
        listeningPort = ss.localPort
        running.set(true)

        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope
        serverScope.launch {
            while (running.get()) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                if (!connectionSemaphore.tryAcquire()) {
                    runCatching { writeSimpleError(client, "503 Service Unavailable", "Servidor ocupado. Tente novamente.") }
                    runCatching { client.close() }
                    continue
                }
                serverScope.launch {
                    try {
                        handleClient(client)
                    } finally {
                        connectionSemaphore.release()
                    }
                }
            }
        }
        listeningPort
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        listeningPort = -1
        authFailures.clear()
        scope?.cancel()
        scope = null
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = CONTROL_SOCKET_TIMEOUT_MS
            val clientIp = s.inetAddress?.hostAddress.orEmpty()
            val isLoopback = s.inetAddress?.isLoopbackAddress == true
            val input = BufferedInputStream(s.getInputStream())
            val requestLine = readHttpLine(input, MAX_HEADER_LINE_BYTES) ?: return
            if (requestLine.length >= MAX_HEADER_LINE_BYTES) {
                writeSimpleError(s, "414 URI Too Long", "Linha de requisição excede o limite.")
                return
            }
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]

            // Parse bounded headers
            val headers = mutableMapOf<String, String>()
            var contentLength = 0
            var isChunked = false
            var headerCount = 0
            while (true) {
                val line = readHttpLine(input, MAX_HEADER_LINE_BYTES) ?: break
                if (line.isEmpty()) break
                headerCount++
                if (headerCount > MAX_HEADERS_COUNT || line.length >= MAX_HEADER_LINE_BYTES) {
                    writeSimpleError(s, "431 Request Header Fields Too Large", "Cabeçalhos excedem o limite permitido.")
                    return
                }
                val colonIdx = line.indexOf(':')
                if (colonIdx > 0) {
                    val key = line.substring(0, colonIdx).trim().lowercase()
                    val value = line.substring(colonIdx + 1).trim()
                    headers[key] = value
                    when (key) {
                        "content-length" -> {
                            val parsed = value.toIntOrNull()
                            if (parsed == null || parsed < 0) {
                                writeSimpleError(s, "400 Bad Request", "Content-Length inválido.")
                                return
                            }
                            if (parsed > MAX_REQUEST_BODY_BYTES) {
                                writeSimpleError(s, "413 Payload Too Large", "Corpo da requisição excede 256 KB.")
                                return
                            }
                            contentLength = parsed
                        }
                        "transfer-encoding" -> {
                            if (value.contains("chunked", ignoreCase = true)) {
                                isChunked = true
                            }
                        }
                    }
                }
            }

            val originHeader = headers["origin"].orEmpty().trim()
            val hostHeader = headers["host"].orEmpty().trim()
            val corsOrigin = resolveAllowedCorsOrigin(originHeader, hostHeader)

            if (isChunked) {
                writeSimpleError(
                    s,
                    "411 Length Required",
                    "Transfer-Encoding chunked não suportado; envie Content-Length.",
                    corsOrigin = corsOrigin
                )
                return
            }

            // Read exact UTF-8 byte body (up to 256 KB)
            val requestBody = if (contentLength > 0) {
                val bodyBytes = ByteArray(contentLength)
                var offset = 0
                while (offset < contentLength) {
                    val n = input.read(bodyBytes, offset, contentLength - offset)
                    if (n <= 0) break
                    offset += n
                }
                String(bodyBytes, 0, offset, Charsets.UTF_8)
            } else {
                ""
            }

            val path = rawTarget.substringBefore("?")
            val query = rawTarget.substringAfter("?", "")
            val params = parseQuery(query)
            if (params == null) {
                writeSimpleError(s, "400 Bad Request", "Parâmetros de query malformados.", corsOrigin = corsOrigin)
                return
            }

            // Handle CORS preflight
            if (method == "OPTIONS") {
                if (originHeader.isNotEmpty() && corsOrigin == null) {
                    writeSimpleError(s, "403 Forbidden", "Origem não autorizada.")
                    return
                }
                val out = s.getOutputStream()
                val hdr = buildString {
                    append("HTTP/1.1 204 No Content\r\n")
                    appendCorsHeaders(corsOrigin)
                    appendSecurityHeaders()
                    append("Access-Control-Allow-Methods: GET, HEAD, POST, OPTIONS\r\n")
                    append("Access-Control-Allow-Headers: Authorization, X-SongPlus-Token, Content-Type, Mcp-Session-Id, Range, MCP-Protocol-Version\r\n")
                    append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, Content-Disposition, X-Snapshot-Timestamp, X-Camera-Id\r\n")
                    append("Access-Control-Max-Age: 600\r\n")
                    append("Content-Length: 0\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(hdr.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }

            // CSRF / cross-origin guard for state-changing POST requests
            if (method == "POST" && originHeader.isNotEmpty() && corsOrigin == null) {
                writeSimpleError(s, "403 Forbidden", "Requisição cross-origin bloqueada.", corsOrigin = null)
                return
            }

            // Fail-closed authentication on /api/* and /mcp endpoints
            val requiredToken = apiTokenProvider().trim()
            val isProtectedPath = path.startsWith("/api/") || path == "/mcp"
            if (isProtectedPath) {
                val mustEnforceToken = requiredToken.isNotEmpty() || !(allowUnauthLoopback && isLoopback)
                if (mustEnforceToken) {
                    val nowMs = System.currentTimeMillis()
                    if (isRateLimited(clientIp, nowMs)) {
                        writeSimpleError(
                            s,
                            "429 Too Many Requests",
                            "Muitas tentativas inválidas. Aguarde 60 segundos.",
                            extraHeaders = "Retry-After: 60\r\n",
                            corsOrigin = corsOrigin
                        )
                        return
                    }
                    if (requiredToken.isEmpty()) {
                        writeSimpleError(
                            s,
                            "401 Unauthorized",
                            "Configure um token de API para acesso remoto.",
                            corsOrigin = corsOrigin
                        )
                        return
                    }
                    val xToken = headers["x-songplus-token"].orEmpty()
                    val authHeader = headers["authorization"].orEmpty()
                    val bearerToken = if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
                        authHeader.substring(7).trim()
                    } else ""
                    val queryToken = params["token"].orEmpty()

                    val authorized = constantTimeEquals(xToken, requiredToken) ||
                        constantTimeEquals(bearerToken, requiredToken) ||
                        constantTimeEquals(queryToken, requiredToken)
                    if (!authorized) {
                        recordAuthFailure(clientIp, nowMs)
                        writeSimpleError(
                            s,
                            "401 Unauthorized",
                            "Token inválido ou ausente",
                            corsOrigin = corsOrigin
                        )
                        return
                    } else {
                        authFailures.remove(clientIp)
                    }
                }
            }

            var extraHeaders = ""
            val (status, contentType, body) = when {
                method == "POST" && path == "/mcp" -> {
                    val handler = mcpHandler
                    if (!mcpEnabledProvider() || handler == null) {
                        Triple(
                            "403 Forbidden",
                            "application/json; charset=utf-8",
                            JSONObject().put("ok", false).put("error", "Servidor MCP HTTP desativado nas configurações.").toString()
                        )
                    } else {
                        val rpcResponse = handler(requestBody)
                        if (rpcResponse == null) {
                            val out = s.getOutputStream()
                            val hdr = buildString {
                                append("HTTP/1.1 202 Accepted\r\n")
                                appendCorsHeaders(corsOrigin)
                                appendSecurityHeaders()
                                append("Content-Length: 0\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(hdr.toByteArray(Charsets.UTF_8))
                            out.flush()
                            return
                        } else {
                            Triple("200 OK", "application/json; charset=utf-8", rpcResponse)
                        }
                    }
                }
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    Triple("200 OK", "text/html; charset=utf-8", buildMobileHtml())
                }
                method == "GET" && path == "/api/status" -> {
                    Triple("200 OK", "application/json; charset=utf-8", buildStatusJsonString())
                }
                method == "GET" && path == "/api/events" -> {
                    serveSseEvents(s, corsOrigin)
                    return
                }
                method == "GET" && path == "/api/sync/bundle" -> {
                    val includeSnap = !params["includeSnapshot"].equals("false", ignoreCase = true)
                    val bundle = CarSyncPayloadBuilder.buildSyncBundleJson(
                        vehicleName = vehicleNameProvider(),
                        stateStore = stateStore,
                        dashcamManager = dashcamManager,
                        dashcamEngine = dashcamEngine,
                        tripRepo = tripRepo,
                        routeRepo = routeRepo,
                        autonomyRepo = autonomyRepo,
                        includeSnapshot = includeSnap
                    )
                    Triple("200 OK", "application/json; charset=utf-8", bundle.toString())
                }
                method == "GET" && path == "/api/autonomy/history" -> {
                    val repo = autonomyRepo
                    if (repo == null) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "Autonomy history unavailable").toString())
                    } else {
                        val limit = params["limit"]?.toIntOrNull() ?: AutonomyHistoryRepository.MAX_SAMPLES
                        val sinceMs = params["sinceMs"]?.toLongOrNull()
                        Triple("200 OK", "application/json; charset=utf-8", repo.exportJson(limit = limit, sinceMs = sinceMs))
                    }
                }
                method == "GET" && path == "/api/autonomy/export" -> {
                    val repo = autonomyRepo
                    if (repo == null) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "Autonomy history unavailable").toString())
                    } else {
                        val fmt = params["format"].orEmpty().lowercase()
                        if (fmt == "json") {
                            extraHeaders = "Content-Disposition: attachment; filename=\"song_plus_autonomia.json\"\r\n"
                            Triple("200 OK", "application/json; charset=utf-8", repo.exportJson())
                        } else {
                            extraHeaders = "Content-Disposition: attachment; filename=\"song_plus_autonomia.csv\"\r\n"
                            Triple("200 OK", "text/csv; charset=utf-8", repo.exportCsv())
                        }
                    }
                }
                method == "GET" && path == "/api/cameras" -> {
                    val info = CarSyncPayloadBuilder.buildCameraOverviewJson(dashcamManager, dashcamEngine, stateStore)
                    Triple("200 OK", "application/json; charset=utf-8", info.toString())
                }
                method == "GET" && path == "/api/cameras/snapshot" -> {
                    val snap = resolveLatestJpeg()
                    if (snap == null) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "Snapshot indisponível").toString())
                    } else {
                        val (ts, jpeg, camId) = snap
                        val out = s.getOutputStream()
                        val hdr = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: image/jpeg\r\n")
                            append("Content-Length: ${jpeg.size}\r\n")
                            append("X-Snapshot-Timestamp: $ts\r\n")
                            if (!camId.isNullOrBlank()) append("X-Camera-Id: $camId\r\n")
                            append("Cache-Control: no-store\r\n")
                            appendCorsHeaders(corsOrigin)
                            if (!corsOrigin.isNullOrBlank()) {
                                append("Access-Control-Expose-Headers: X-Snapshot-Timestamp, X-Camera-Id\r\n")
                            }
                            appendSecurityHeaders()
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(hdr.toByteArray(Charsets.UTF_8))
                        out.write(jpeg)
                        out.flush()
                        return
                    }
                }
                method == "GET" && path == "/api/cameras/mjpeg" -> {
                    serveMjpegStream(s, corsOrigin)
                    return
                }
                method == "POST" && path == "/api/cameras/control" -> {
                    val mode = params["mode"].orEmpty().lowercase()
                    val enabled = params["enabled"].equals("true", ignoreCase = true) || params["enabled"] == "1"
                    val handler = onCameraControl
                    when {
                        mode == "sentry" -> Triple(
                            "400 Bad Request",
                            "application/json; charset=utf-8",
                            JSONObject()
                                .put("ok", false)
                                .put("error", "Modo Sentinela não é suportado no Song Plus DM-i 2024 (DiLink 3.0). Use a gravação Dashcam em loop.")
                                .toString()
                        )
                        mode != "dashcam" -> Triple(
                            "400 Bad Request",
                            "application/json; charset=utf-8",
                            JSONObject().put("ok", false).put("error", "Modo inválido").toString()
                        )
                        handler == null -> Triple(
                            "501 Not Implemented",
                            "application/json; charset=utf-8",
                            JSONObject().put("ok", false).put("error", "Controle de câmera indisponível").toString()
                        )
                        else -> {
                            val msg = handler(mode, enabled)
                            val ok = !isActionFailureMessage(msg)
                            val resp = JSONObject().put("ok", ok).put("mode", mode).put("enabled", enabled).put("message", msg)
                            Triple(if (ok) "200 OK" else "409 Conflict", "application/json; charset=utf-8", resp.toString())
                        }
                    }
                }
                method == "POST" && path == "/api/cameras/save-event" -> {
                    val handler = onSaveCameraEvent
                    if (handler == null) {
                        Triple("501 Not Implemented", "application/json; charset=utf-8", JSONObject().put("ok", false).put("error", "Indisponível").toString())
                    } else {
                        val msg = handler()
                        Triple("200 OK", "application/json; charset=utf-8", JSONObject().put("ok", true).put("message", msg).toString())
                    }
                }
                method == "GET" && path == "/api/clips" -> {
                    val filtered = org.json.JSONArray()
                    val all = dashcamManager.listClipsJson()
                    for (i in 0 until all.length()) {
                        val obj = all.optJSONObject(i) ?: continue
                        val clipName = obj.optString("name", "")
                        val sizeBytes = obj.optLong("sizeBytes", 0L)
                        if (isServedClipName(clipName) && sizeBytes > 0L) {
                            filtered.put(obj)
                        }
                    }
                    Triple("200 OK", "application/json; charset=utf-8", filtered.toString())
                }
                method == "POST" && path == "/api/clips/protect" -> {
                    val name = params["name"].orEmpty()
                    val file = if (isServedClipName(name)) dashcamManager.findClipFileByName(name) else null
                    if (file == null || !isValidServedClipFile(file)) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("ok", false).put("error", "Clipe não encontrado").toString())
                    } else {
                        val promoted = dashcamManager.promoteClipToSentry(file, label = "remote")
                        if (promoted != null) {
                            Triple("200 OK", "application/json; charset=utf-8", JSONObject().put("ok", true).put("message", "Protegido: ${promoted.name}").put("name", promoted.name).toString())
                        } else {
                            Triple("500 Internal Server Error", "application/json; charset=utf-8", JSONObject().put("ok", false).put("error", "Falha ao proteger clipe").toString())
                        }
                    }
                }
                method == "POST" && path == "/api/clips/delete" -> {
                    val name = params["name"].orEmpty()
                    val file = if (isSafeBareClipName(name)) dashcamManager.findClipFileByName(name) else null
                    if (file == null) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("ok", false).put("error", "Clipe não encontrado").toString())
                    } else {
                        val deleted = dashcamManager.deleteClip(file.absolutePath)
                        Triple(
                            if (deleted) "200 OK" else "500 Internal Server Error",
                            "application/json; charset=utf-8",
                            JSONObject().put("ok", deleted).put("message", if (deleted) "Clipe excluído" else "Falha ao excluir").toString()
                        )
                    }
                }
                (method == "GET" || method == "HEAD") && path == "/api/clips/download" -> {
                    val name = params["name"].orEmpty()
                    if (!isServedClipName(name)) {
                        Triple("400 Bad Request", "application/json; charset=utf-8", JSONObject().put("error", "Nome de clipe inválido").toString())
                    } else {
                        val file = dashcamManager.findClipFileByName(name)
                        if (file == null || !isValidServedClipFile(file)) {
                            Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "Clipe não encontrado ou incompleto").toString())
                        } else {
                            serveMp4Clip(s, file, method == "HEAD", headers["range"], params, corsOrigin)
                            return
                        }
                    }
                }
                method == "GET" && path == "/api/history" -> {
                    val repo = tripRepo
                    if (repo == null) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "History unavailable").toString())
                    } else {
                        Triple("200 OK", "application/json; charset=utf-8", repo.exportHistoryJson())
                    }
                }
                method == "GET" && path == "/api/history/export" -> {
                    val repo = tripRepo
                    if (repo == null) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "History unavailable").toString())
                    } else {
                        val fmt = params["format"].orEmpty().lowercase()
                        if (fmt == "json") {
                            extraHeaders = "Content-Disposition: attachment; filename=\"song_plus_consumo.json\"\r\n"
                            Triple("200 OK", "application/json; charset=utf-8", repo.exportHistoryJson())
                        } else {
                            extraHeaders = "Content-Disposition: attachment; filename=\"song_plus_consumo.csv\"\r\n"
                            Triple("200 OK", "text/csv; charset=utf-8", repo.exportHistoryCsv())
                        }
                    }
                }
                method == "GET" && path == "/api/routes" -> {
                    val repo = routeRepo
                    if (repo == null) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "Routes unavailable").toString())
                    } else {
                        val arr = org.json.JSONArray()
                        repo.listSessions().forEach { arr.put(it.toJson()) }
                        Triple("200 OK", "application/json; charset=utf-8", arr.toString())
                    }
                }
                method == "GET" && path == "/api/routes/detail" -> {
                    val repo = routeRepo
                    val id = params["id"].orEmpty()
                    val session = repo?.getSession(id)
                    if (repo == null || session == null) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "Route not found").toString())
                    } else {
                        val pts = repo.loadPoints(id)
                        Triple("200 OK", "application/json; charset=utf-8", RouteGeometry.exportToJson(session, pts))
                    }
                }
                method == "GET" && path == "/api/routes/gpx" -> {
                    val repo = routeRepo
                    val id = params["id"].orEmpty()
                    val session = repo?.getSession(id)
                    if (repo == null || session == null) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "Route not found").toString())
                    } else {
                        val pts = repo.loadPoints(id)
                        extraHeaders = "Content-Disposition: attachment; filename=\"rota_${sanitizeHeaderFilename(id.take(8))}.gpx\"\r\n"
                        Triple("200 OK", "application/gpx+xml; charset=utf-8", RouteGeometry.exportToGpx(session, pts))
                    }
                }
                method == "POST" && path == "/api/action" -> {
                    val cmd = params["cmd"].orEmpty().trim()
                    if (cmd.isBlank()) {
                        Triple("400 Bad Request", "application/json; charset=utf-8", JSONObject().put("ok", false).put("error", "Missing cmd").toString())
                    } else {
                        val result = onAction(cmd)
                        val ok = !isActionFailureMessage(result)
                        val resp = JSONObject()
                            .put("ok", ok)
                            .put("cmd", cmd)
                            .put("message", result)
                        Triple(if (ok) "200 OK" else "409 Conflict", "application/json; charset=utf-8", resp.toString())
                    }
                }
                method == "GET" && path == "/api/config/gemini-key" -> {
                    val p = prefs
                    if (p == null) {
                        Triple(
                            "501 Not Implemented",
                            "application/json; charset=utf-8",
                            JSONObject().put("ok", false).put("error", "Configuração Gemini indisponível.").toString()
                        )
                    } else {
                        val resp = JSONObject()
                            .put("ok", true)
                            .put("configured", p.geminiApiKey.isNotBlank())
                            .put("savedInDevice", p.hasSavedGeminiApiKey())
                            .put("masked", p.geminiApiKeyMasked())
                        Triple("200 OK", "application/json; charset=utf-8", resp.toString())
                    }
                }
                method == "POST" && path == "/api/config/gemini-key" -> {
                    val p = prefs
                    if (p == null) {
                        Triple(
                            "501 Not Implemented",
                            "application/json; charset=utf-8",
                            JSONObject().put("ok", false).put("error", "Configuração Gemini indisponível.").toString()
                        )
                    } else {
                        val bodyJson = runCatching { JSONObject(requestBody.ifBlank { "{}" }) }.getOrNull()
                        if (bodyJson == null) {
                            Triple(
                                "400 Bad Request",
                                "application/json; charset=utf-8",
                                JSONObject().put("ok", false).put("error", "Corpo JSON inválido.").toString()
                            )
                        } else if (bodyJson.optBoolean("clear", false)) {
                            p.clearGeminiApiKey()
                            onGeminiKeyChanged()
                            val resp = JSONObject()
                                .put("ok", true)
                                .put("configured", p.geminiApiKey.isNotBlank())
                                .put("savedInDevice", p.hasSavedGeminiApiKey())
                                .put("masked", p.geminiApiKeyMasked())
                                .put("message", "Chave Gemini removida do carro.")
                            Triple("200 OK", "application/json; charset=utf-8", resp.toString())
                        } else {
                            val key = bodyJson.optString("apiKey", "").trim()
                            if (key.length < 10) {
                                Triple(
                                    "400 Bad Request",
                                    "application/json; charset=utf-8",
                                    JSONObject().put("ok", false).put("error", "Chave Gemini inválida (muito curta).").toString()
                                )
                            } else {
                                p.geminiApiKey = key
                                onGeminiKeyChanged()
                                val resp = JSONObject()
                                    .put("ok", true)
                                    .put("configured", true)
                                    .put("savedInDevice", p.hasSavedGeminiApiKey())
                                    .put("masked", p.geminiApiKeyMasked())
                                    .put("message", "Chave Gemini atualizada no carro com sucesso.")
                                Triple("200 OK", "application/json; charset=utf-8", resp.toString())
                            }
                        }
                    }
                }
                else -> {
                    Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "Not found").toString())
                }
            }

            val bytes = body.toByteArray(Charsets.UTF_8)
            val responseHeaders = buildString {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: $contentType\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                if (extraHeaders.isNotEmpty()) append(extraHeaders)
                appendCorsHeaders(corsOrigin)
                if (!corsOrigin.isNullOrBlank() && extraHeaders.contains("Content-Disposition:", ignoreCase = true)) {
                    append("Access-Control-Expose-Headers: Content-Disposition\r\n")
                }
                appendSecurityHeaders()
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = s.getOutputStream()
            out.write(responseHeaders.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }

    private fun buildStatusJsonString(): String =
        stateStore.toJson().apply {
            put("clipsCount", dashcamManager.listClips().count { isServedClipName(it.name) && it.sizeBytes > 0L })
            tripRepo?.let { put("tripCount", it.getTotals().tripCount) }
            autonomyRepo?.let { put("autonomySampleCount", it.loadSamples().size) }
            put("vehicleName", vehicleNameProvider())
        }.toString()

    private fun resolveLatestJpeg(): Triple<Long, ByteArray, String?>? {
        val custom = latestJpegProvider?.invoke()
        if (custom != null && custom.second.isNotEmpty()) {
            return Triple(custom.first, custom.second, null)
        }
        val eng = dashcamEngine?.getLatestSnapshot() ?: return null
        return Triple(eng.second, eng.first, eng.third)
    }

    private suspend fun serveSseEvents(socket: Socket, corsOrigin: String?) {
        if (!sseSemaphore.tryAcquire()) {
            writeSimpleError(socket, "503 Service Unavailable", "Limite de streams SSE atingido.", corsOrigin = corsOrigin)
            return
        }
        try {
            runCatching { socket.soTimeout = 0 }
            val out = socket.getOutputStream()
            val hdr = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: text/event-stream; charset=utf-8\r\n")
                append("Cache-Control: no-store\r\n")
                append("X-Accel-Buffering: no\r\n")
                appendCorsHeaders(corsOrigin)
                appendSecurityHeaders()
                append("Connection: close\r\n\r\n")
            }
            out.write(hdr.toByteArray(Charsets.UTF_8))
            out.flush()

            val deadlineMs = System.currentTimeMillis() + SSE_MAX_LIFETIME_MS
            var lastPayload = ""
            var lastPingMs = System.currentTimeMillis()
            while (running.get() && System.currentTimeMillis() < deadlineMs) {
                val payload = buildStatusJsonString()
                val now = System.currentTimeMillis()
                try {
                    if (payload != lastPayload) {
                        val frame = "event: status\ndata: $payload\n\n"
                        out.write(frame.toByteArray(Charsets.UTF_8))
                        out.flush()
                        lastPayload = payload
                        lastPingMs = now
                    } else if (now - lastPingMs >= SSE_HEARTBEAT_MS) {
                        out.write(": ping\n\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                        lastPingMs = now
                    }
                } catch (_: IOException) {
                    break
                }
                delay(SSE_POLL_INTERVAL_MS)
            }
        } finally {
            sseSemaphore.release()
        }
    }

    private suspend fun serveMjpegStream(socket: Socket, corsOrigin: String?) {
        if (!mjpegSemaphore.tryAcquire()) {
            writeSimpleError(socket, "503 Service Unavailable", "Limite de streams MJPEG atingido.", corsOrigin = corsOrigin)
            return
        }
        try {
            runCatching { socket.soTimeout = 10_000 }
            val out = socket.getOutputStream()
            val hdr = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: multipart/x-mixed-replace; boundary=$MJPEG_BOUNDARY\r\n")
                append("Cache-Control: no-store\r\n")
                appendCorsHeaders(corsOrigin)
                appendSecurityHeaders()
                append("Connection: close\r\n\r\n")
            }
            out.write(hdr.toByteArray(Charsets.UTF_8))
            out.flush()

            val deadlineMs = System.currentTimeMillis() + MJPEG_MAX_LIFETIME_MS
            var lastTs = -1L
            while (running.get() && System.currentTimeMillis() < deadlineMs) {
                val snap = resolveLatestJpeg()
                if (snap != null && snap.first != lastTs && snap.second.isNotEmpty()) {
                    lastTs = snap.first
                    val jpeg = snap.second
                    val partHeader = buildString {
                        append("--$MJPEG_BOUNDARY\r\n")
                        append("Content-Type: image/jpeg\r\n")
                        append("Content-Length: ${jpeg.size}\r\n")
                        append("X-Snapshot-Timestamp: $lastTs\r\n\r\n")
                    }
                    try {
                        out.write(partHeader.toByteArray(Charsets.UTF_8))
                        out.write(jpeg)
                        out.write("\r\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                    } catch (_: IOException) {
                        break
                    }
                }
                delay(MJPEG_FRAME_INTERVAL_MS)
            }
        } finally {
            mjpegSemaphore.release()
        }
    }

    private fun serveMp4Clip(
        socket: Socket,
        file: File,
        isHead: Boolean,
        rangeHeader: String?,
        params: Map<String, String>,
        corsOrigin: String?
    ) {
        val totalLength = file.length()
        if (totalLength <= 0L) {
            writeSimpleError(socket, "404 Not Found", "Clipe vazio ou incompleto", corsOrigin = corsOrigin, isHead = isHead)
            return
        }

        val parsed = parseByteRange(rangeHeader, totalLength)
        val out = socket.getOutputStream()
        if (parsed is ByteRangeResult.Unsatisfiable) {
            val hdr = buildString {
                append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                append("Content-Range: bytes */$totalLength\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: 0\r\n")
                appendCorsHeaders(corsOrigin)
                appendSecurityHeaders()
                append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, Content-Disposition\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(hdr.toByteArray(Charsets.UTF_8))
            out.flush()
            return
        }

        val isPartial = parsed is ByteRangeResult.Partial
        val start = if (parsed is ByteRangeResult.Partial) parsed.start else 0L
        val end = if (parsed is ByteRangeResult.Partial) parsed.end else totalLength - 1L
        val contentLength = (end - start + 1L).coerceAtLeast(0L)
        val inline = params["inline"] == "1" ||
            params["inline"].equals("true", ignoreCase = true) ||
            params["stream"] == "1" ||
            isPartial
        val disposition = if (inline) "inline" else "attachment"
        val safeFilename = sanitizeHeaderFilename(file.name)

        runCatching { socket.soTimeout = 30_000 }

        val hdr = buildString {
            append(if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: video/mp4\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (isPartial) {
                append("Content-Range: bytes $start-$end/$totalLength\r\n")
            }
            append("Content-Length: $contentLength\r\n")
            append("Content-Disposition: $disposition; filename=\"$safeFilename\"\r\n")
            append("Cache-Control: private, max-age=60\r\n")
            appendCorsHeaders(corsOrigin)
            appendSecurityHeaders()
            append("Access-Control-Allow-Headers: Authorization, X-SongPlus-Token, Content-Type, Mcp-Session-Id, Range\r\n")
            append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, Content-Disposition\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.flush()

        if (isHead || contentLength == 0L) return

        try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buffer = ByteArray(64 * 1024)
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = raf.read(buffer, 0, toRead)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    remaining -= read
                }
                out.flush()
            }
        } catch (_: IOException) {
            // Client closed socket mid-stream (normal during video seek/scrubbing)
        }
    }

    private fun resolveAllowedCorsOrigin(origin: String, host: String): String? {
        if (origin.isBlank() || origin.any { it == '\r' || it == '\n' }) return null
        val trimmedOrigin = origin.trim()
        val normalizedOrigin = trimmedOrigin.trimEnd('/')
        val expectedHttp = if (host.isNotBlank()) "http://$host" else ""
        val expectedHttps = if (host.isNotBlank()) "https://$host" else ""
        if (normalizedOrigin.equals(expectedHttp, ignoreCase = true) ||
            normalizedOrigin.equals(expectedHttps, ignoreCase = true)
        ) {
            return trimmedOrigin
        }
        val allowlist = allowedOriginsProvider()
        return if (allowlist.any { matchesAllowedOriginPattern(normalizedOrigin, it) }) {
            trimmedOrigin
        } else {
            null
        }
    }

    private fun StringBuilder.appendCorsHeaders(corsOrigin: String?) {
        if (!corsOrigin.isNullOrBlank()) {
            append("Access-Control-Allow-Origin: $corsOrigin\r\n")
            append("Vary: Origin\r\n")
        }
    }

    private fun StringBuilder.appendSecurityHeaders() {
        append("X-Content-Type-Options: nosniff\r\n")
        append("X-Frame-Options: DENY\r\n")
        append("Referrer-Policy: no-referrer\r\n")
        append("Permissions-Policy: geolocation=(), camera=(), microphone=()\r\n")
    }

    private fun writeSimpleError(
        socket: Socket,
        status: String,
        message: String,
        extraHeaders: String = "",
        corsOrigin: String? = null,
        isHead: Boolean = false
    ) {
        val body = JSONObject().put("ok", false).put("error", message).toString().toByteArray(Charsets.UTF_8)
        val hdr = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            if (extraHeaders.isNotEmpty()) append(extraHeaders)
            appendCorsHeaders(corsOrigin)
            appendSecurityHeaders()
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(hdr.toByteArray(Charsets.UTF_8))
        if (!isHead) out.write(body)
        out.flush()
    }

    private fun isRateLimited(ip: String, nowMs: Long): Boolean {
        val bucket = authFailures[ip] ?: return false
        if (nowMs - bucket.windowStartMs > AUTH_WINDOW_MS) {
            authFailures.remove(ip)
            return false
        }
        return bucket.count >= MAX_AUTH_FAILURES_PER_WINDOW
    }

    private fun recordAuthFailure(ip: String, nowMs: Long) {
        if (authFailures.size > 512) authFailures.clear()
        authFailures.compute(ip) { _, existing ->
            if (existing == null || nowMs - existing.windowStartMs > AUTH_WINDOW_MS) {
                AuthFailureBucket(nowMs, 1)
            } else {
                existing.copy(count = existing.count + 1)
            }
        }
    }

    private data class AuthFailureBucket(val windowStartMs: Long, val count: Int)

    private fun readHttpLine(input: BufferedInputStream, maxBytes: Int): String? {
        val baos = ByteArrayOutputStream(128)
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (sawAny) baos.toString("UTF-8") else null
            sawAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (baos.size() >= maxBytes) break
                baos.write(b)
            }
        }
        return baos.toString("UTF-8")
    }

    private fun parseQuery(query: String): Map<String, String>? {
        if (query.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in query.split("&")) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val decoded = runCatching {
                URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                    URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }.getOrNull() ?: return null
            result[decoded.first] = decoded.second
        }
        return result
    }

    private fun buildMobileHtml(): String = """
<!doctype html>
<html lang="pt-BR">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"/>
<meta name="theme-color" content="#0B0E13"/>
<meta name="mobile-web-app-capable" content="yes"/>
<meta name="apple-mobile-web-app-capable" content="yes"/>
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent"/>
<meta name="apple-mobile-web-app-title" content="Song Plus"/>
<title>BYD Song Plus DM-i 2024</title>
<style>
  body { margin:0; font-family:system-ui,-apple-system,sans-serif; background:#0B0E13; color:#E1E2E9; padding:16px; }
  .card { background:#1D2025; border:1px solid #2E3036; border-radius:16px; padding:16px; margin-bottom:14px; }
  h1 { font-size:20px; margin:0 0 6px; color:#38BDF8; }
  .sub { color:#A9ABB2; font-size:13px; margin:0; }
  .row { display:flex; align-items:center; justify-content:space-between; gap:8px; }
  .badge { font-size:11px; font-weight:700; padding:3px 8px; border-radius:999px; background:#272A30; color:#A9ABB2; }
  .badge.live { background:#064E3B; color:#4EDEA3; }
  .badge.warn { background:#451A03; color:#FFB95F; }
  .badge.err { background:#4C0519; color:#FB7185; }
  .grid { display:grid; grid-template-columns:1fr 1fr; gap:10px; }
  button { background:#272A30; border:1px solid #2E3036; color:#E1E2E9; border-radius:12px; padding:14px 10px; font-size:14px; font-weight:600; cursor:pointer; }
  button:disabled { opacity:0.55; cursor:wait; }
  button.primary { background:#4EDEA3; color:#003824; border:none; }
  button.active { background:#38BDF8; color:#082F49; border-color:#38BDF8; }
  input { width:100%; box-sizing:border-box; background:#191C21; border:1px solid #2E3036; color:#E1E2E9; border-radius:10px; padding:10px 12px; font-size:13px; margin-bottom:8px; }
  img.cam { width:100%; border-radius:12px; border:1px solid #2E3036; margin-top:10px; display:none; background:#0F1218; }
  #authBox { display:none; }
  #log { font-size:12px; color:#A9ABB2; min-height:20px; }
  #log.err { color:#FB7185; }
  #log.ok { color:#4EDEA3; }
</style>
</head>
<body>
  <div class="card">
    <div class="row">
      <h1>BYD Song Plus DM-i · 2024</h1>
      <span class="badge" id="connBadge">Conectando</span>
    </div>
    <p class="sub" id="status">Carregando telemetria...</p>
  </div>
  <div class="card" id="authBox">
    <p class="sub" style="margin-bottom:8px;color:#FFB95F;font-weight:700">Autenticação Necessária</p>
    <input id="tokenInput" type="password" placeholder="Token da API (X-SongPlus-Token)" />
    <button class="primary" style="width:100%" onclick="saveToken()">Salvar Token e Conectar</button>
  </div>
  <div class="card">
    <div class="grid">
      <button id="btnLock" class="primary" onclick="act('DOORS_LOCK', this)">Travar Portas</button>
      <button id="btnUnlock" onclick="act('DOORS_UNLOCK', this, true)">Destravar Portas</button>
      <button onclick="act('WINDOWS_VENT', this)">Fresta Vidros</button>
      <button onclick="act('WINDOWS_CLOSE_ALL', this)">Fechar Vidros</button>
      <button onclick="act('SUNROOF_OPEN', this, true)">Abrir Teto Solar</button>
      <button onclick="act('SUNROOF_CLOSE', this)">Fechar Teto Solar</button>
      <button onclick="act('TRUNK_TOGGLE', this, true)">Porta-Malas</button>
      <button onclick="act('AC_MAX_COOL', this)">A/C Máximo</button>
      <button id="btnModeEco" onclick="act('DRIVE_MODE_ECO', this)">Modo Eco</button>
      <button id="btnModeNormal" onclick="act('DRIVE_MODE_NORMAL', this)">Modo Normal</button>
      <button id="btnModeSport" onclick="act('DRIVE_MODE_SPORT', this)">Modo Sport</button>
      <button id="btnModeSnow" onclick="act('DRIVE_MODE_SNOW', this)">Modo Neve</button>
      <button id="btnEvMode" onclick="act('EV_MODE', this)">EV</button>
      <button id="btnHevMode" onclick="act('HEV_MODE', this)">HEV</button>
      <button id="btnRegenHigh" onclick="act('REGEN_HIGH', this)">Regen Alto</button>
      <button id="btnRegenStd" onclick="act('REGEN_STANDARD', this)">Regen Padrão</button>
      <button id="btnBrakeNormal" onclick="act('BRAKE_COMFORT', this)">Freio Normal</button>
      <button id="btnBrakeSport" onclick="act('BRAKE_SPORT', this)">Freio Sport</button>
      <button onclick="window.location=withToken('/api/history/export?format=csv')">Exportar CSV</button>
      <button onclick="window.location=withToken('/api/history/export?format=json')">Exportar JSON</button>
    </div>
  </div>
  <div class="card">
    <div class="row">
      <p class="sub" style="color:#38BDF8;font-weight:700">Câmera 360° (Dashcam)</p>
      <button style="padding:8px 12px;font-size:12px" id="btnToggleCam" onclick="toggleCam()">Abrir Preview</button>
    </div>
    <img id="camPreview" class="cam" alt="Preview da câmera"/>
  </div>
  <div class="card">
    <p class="sub" style="margin-bottom:8px;color:#38BDF8;font-weight:700">Sistema de Faixa &amp; Assistência</p>
    <p class="sub" id="drivingStatus" style="margin-bottom:10px">Faixa -- · Freio -- · Modo --</p>
    <div class="grid">
      <button id="btnLaneOff" onclick="act('LKA_OFF', this)">Faixa Off</button>
      <button id="btnLaneWarn" onclick="act('LANE_ASSIST_WARNING', this)">Faixa: Avisos</button>
      <button id="btnLaneKeep" onclick="act('LANE_ASSIST_KEEP', this)">Faixa: Manutenção</button>
      <button id="btnLaneNormal" onclick="act('LANE_ASSIST_NORMAL', this)">Assist.: Normal</button>
      <button id="btnLaneSport" onclick="act('LANE_ASSIST_SPORT', this)">Assist.: Sport</button>
    </div>
  </div>
  <div class="card">
    <p class="sub" style="margin-bottom:8px;color:#38BDF8;font-weight:700">Clima &amp; Bancos Dianteiros</p>
    <p class="sub" id="climateStatus" style="margin-bottom:10px">A/C --</p>
    <div class="grid" style="margin-bottom:8px">
      <button id="btnAcOn" onclick="act('AC_ON', this)">A/C ON</button>
      <button id="btnAcOff" onclick="act('AC_OFF', this)">A/C OFF</button>
      <button onclick="act('AC_AUTO_ON', this)">AUTO</button>
      <button onclick="act('AC_CYCLE_INTERNAL', this)">Recirc. Interna</button>
      <button onclick="act('AC_CYCLE_EXTERNAL', this)">Ar Externo</button>
      <button onclick="act('AC_DEFROST_ON', this)">Desemb. Diant.</button>
      <button onclick="act('AC_DEFROST_REAR_ON', this)">Desemb. Tras.</button>
      <button onclick="act('AC_PURIFIER_ON', this)">Purificador PM2.5</button>
    </div>
    <div class="grid" style="margin-bottom:8px">
      <button onclick="act('AC_TEMP_DRIVER_18', this)">Mot. 18°C</button>
      <button onclick="act('AC_TEMP_DRIVER_22', this)">Mot. 22°C</button>
      <button onclick="act('AC_FAN_2', this)">Vent. 2</button>
      <button onclick="act('AC_FAN_5', this)">Vent. 5</button>
    </div>
    <div class="grid">
      <button onclick="act('SEAT_VENT_DRIVER_2', this)">Vent. Mot. 2</button>
      <button onclick="act('SEAT_HEAT_DRIVER_2', this)">Aquec. Mot. 2</button>
      <button onclick="act('SEAT_VENT_PASSENGER_2', this)">Vent. Pass. 2</button>
      <button onclick="act('SEAT_HEAT_PASSENGER_2', this)">Aquec. Pass. 2</button>
      <button onclick="act('SEAT_ALL_OFF', this)">Bancos OFF</button>
      <button onclick="act('AC_SYNC_ON', this)">SYNC Zonas</button>
    </div>
  </div>
  <div class="card">
    <div class="row" style="margin-bottom:8px">
      <p class="sub" style="color:#38BDF8;font-weight:700">Chave API Gemini (Voz &amp; IA)</p>
      <span class="badge" id="geminiKeyBadge">--</span>
    </div>
    <p class="sub" id="geminiKeyStatus" style="margin-bottom:10px">Status: verificando...</p>
    <input type="password" id="geminiKeyInput" placeholder="Cole a nova chave AIza..." autocomplete="off"/>
    <div class="grid">
      <button id="btnUpdateGeminiKey" class="primary" onclick="updateGeminiKey(this)">Atualizar Chave</button>
      <button id="btnClearGeminiKey" onclick="clearGeminiKey(this)">Limpar Chave Antiga</button>
    </div>
  </div>
  <div class="card"><div id="log">Pronto</div></div>
<script>
const params = new URLSearchParams(window.location.search);
if (params.get('token')) {
  localStorage.setItem('songplus_token', params.get('token'));
  params.delete('token');
  const cleanUrl = window.location.pathname + (params.toString() ? '?' + params.toString() : '');
  window.history.replaceState({}, '', cleanUrl);
}
let es = null;
let pollTimer = null;
let camOpen = false;
function authHeaders() {
  const t = localStorage.getItem('songplus_token') || '';
  return t ? { 'X-SongPlus-Token': t } : {};
}
function withToken(url) {
  const t = localStorage.getItem('songplus_token') || '';
  return t ? url + (url.includes('?') ? '&' : '?') + 'token=' + encodeURIComponent(t) : url;
}
function setBadge(text, cls) {
  const b = document.getElementById('connBadge');
  b.textContent = text;
  b.className = 'badge ' + (cls || '');
}
function setLog(text, cls) {
  const el = document.getElementById('log');
  el.textContent = text;
  el.className = cls || '';
}
function saveToken() {
  const v = document.getElementById('tokenInput').value.trim();
  localStorage.setItem('songplus_token', v);
  document.getElementById('authBox').style.display = 'none';
  startEvents();
}
function setAct(id, on) {
  const el = document.getElementById(id);
  if (el) el.classList.toggle('active', !!on);
}
function applyStatus(d) {
  document.getElementById('authBox').style.display = 'none';
  document.getElementById('status').textContent =
    'Bateria ' + d.socPercent + '% · EV ' + d.evRangeKm + ' km · ' + d.gear + ' · ' + d.outsideTempC + '°C · ' +
    (d.doorsLocked ? 'Travado' : 'Destravado') + ' · Clipes: ' + d.clipsCount;
  document.getElementById('climateStatus').textContent =
    (d.acOn ? 'ON' : 'OFF') + ' · Mot ' + d.acTargetTempC + '°C · Pass ' + d.acPassengerTempC + '°C · Vent ' +
    d.acFanLevel + ' · ' + d.acCycleMode +
    ' | Mot V' + d.seatVentLevel + '/A' + d.seatHeatLevel + ' Pass V' + d.seatPassVentLevel + '/A' + d.seatPassHeatLevel;
  document.getElementById('drivingStatus').textContent =
    'Faixa ' + d.laneAssistMode + ' (' + d.laneAssistFeel + ') · Freio ' +
    (d.brakeFeel === 'Sport' ? 'Sport' : 'Normal') + ' · Modo ' + d.driveMode + ' · ' + (d.evHevMode || '--');
  setAct('btnLock', d.doorsLocked); setAct('btnUnlock', !d.doorsLocked);
  setAct('btnModeEco', d.driveMode === 'Eco'); setAct('btnModeNormal', d.driveMode === 'Normal');
  setAct('btnModeSport', d.driveMode === 'Sport'); setAct('btnModeSnow', d.driveMode === 'Neve');
  setAct('btnEvMode', d.evHevMode === 'EV'); setAct('btnHevMode', d.evHevMode === 'HEV');
  setAct('btnRegenHigh', d.highRegen); setAct('btnRegenStd', !d.highRegen);
  setAct('btnBrakeSport', d.brakeFeel === 'Sport'); setAct('btnBrakeNormal', d.brakeFeel !== 'Sport');
  setAct('btnLaneOff', d.laneAssistMode === 'Off');
  setAct('btnLaneWarn', d.laneAssistMode === 'Avisos');
  setAct('btnLaneKeep', d.laneAssistMode === 'Manutencao' || d.laneAssistMode === 'Manutenção');
  setAct('btnLaneSport', d.laneAssistFeel === 'Sport'); setAct('btnLaneNormal', d.laneAssistFeel !== 'Sport');
  setAct('btnAcOn', d.acOn); setAct('btnAcOff', !d.acOn);
}
function applyGeminiKeyStatus(d) {
  const masked = (d && d.masked) ? d.masked : 'Não configurada';
  const configured = !!(d && d.configured);
  document.getElementById('geminiKeyStatus').textContent = 'Status: ' + masked;
  const b = document.getElementById('geminiKeyBadge');
  b.textContent = configured ? 'Ativa' : 'Ausente';
  b.className = 'badge ' + (configured ? 'live' : 'warn');
}
async function refreshGeminiKeyStatus() {
  try {
    const r = await fetch('/api/config/gemini-key', { headers: authHeaders() });
    if (r.status === 401) {
      document.getElementById('geminiKeyStatus').textContent = 'Status: informe o token acima';
      const b = document.getElementById('geminiKeyBadge');
      b.textContent = '401';
      b.className = 'badge warn';
      return;
    }
    if (!r.ok) return;
    applyGeminiKeyStatus(await r.json());
  } catch (_) {}
}
async function updateGeminiKey(btn) {
  const input = document.getElementById('geminiKeyInput');
  const apiKey = (input.value || '').trim();
  if (apiKey.length < 10) {
    setLog('Chave Gemini inválida (mínimo 10 caracteres).', 'err');
    return;
  }
  if (btn) btn.disabled = true;
  setLog('Atualizando chave Gemini no carro...', '');
  try {
    const hdrs = Object.assign({ 'Content-Type': 'application/json' }, authHeaders());
    const r = await fetch('/api/config/gemini-key', {
      method: 'POST',
      headers: hdrs,
      body: JSON.stringify({ apiKey: apiKey })
    });
    if (r.status === 401) {
      document.getElementById('authBox').style.display = 'block';
      setLog('Token inválido ou ausente (HTTP 401)', 'err');
      return;
    }
    const d = await r.json().catch(() => ({}));
    if (!r.ok || d.ok === false) {
      setLog(d.error || d.message || ('Falha HTTP ' + r.status), 'err');
    } else {
      input.value = '';
      applyGeminiKeyStatus(d);
      setLog(d.message || 'Chave Gemini atualizada no carro.', 'ok');
    }
  } catch (_) {
    setLog('Falha de conexão ao atualizar chave Gemini', 'err');
  } finally {
    if (btn) btn.disabled = false;
  }
}
async function clearGeminiKey(btn) {
  if (!window.confirm('Remover a chave Gemini salva no carro?')) return;
  if (btn) btn.disabled = true;
  setLog('Removendo chave Gemini salva...', '');
  try {
    const hdrs = Object.assign({ 'Content-Type': 'application/json' }, authHeaders());
    const r = await fetch('/api/config/gemini-key', {
      method: 'POST',
      headers: hdrs,
      body: JSON.stringify({ clear: true })
    });
    if (r.status === 401) {
      document.getElementById('authBox').style.display = 'block';
      setLog('Token inválido ou ausente (HTTP 401)', 'err');
      return;
    }
    const d = await r.json().catch(() => ({}));
    if (!r.ok || d.ok === false) {
      setLog(d.error || d.message || ('Falha HTTP ' + r.status), 'err');
    } else {
      document.getElementById('geminiKeyInput').value = '';
      applyGeminiKeyStatus(d);
      setLog(d.message || 'Chave Gemini removida do carro.', 'ok');
    }
  } catch (_) {
    setLog('Falha de conexão ao limpar chave Gemini', 'err');
  } finally {
    if (btn) btn.disabled = false;
  }
}
async function refresh() {
  try {
    const r = await fetch('/api/status', { headers: authHeaders() });
    if (r.status === 401) {
      setBadge('401', 'warn');
      document.getElementById('status').textContent = 'Token obrigatório (HTTP 401)';
      document.getElementById('authBox').style.display = 'block';
      return;
    }
    if (!r.ok) { setBadge('Erro', 'err'); return; }
    applyStatus(await r.json());
    setBadge('Ao vivo', 'live');
  } catch (e) {
    setBadge('Offline', 'err');
    document.getElementById('status').textContent = 'Offline';
  }
}
function startPollingFallback() {
  if (pollTimer) return;
  refresh();
  pollTimer = setInterval(refresh, 4000);
}
function stopPollingFallback() {
  if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
}
function startEvents() {
  if (es) { es.close(); es = null; }
  refresh();
  refreshGeminiKeyStatus();
  if (typeof EventSource === 'undefined') { startPollingFallback(); return; }
  try {
    es = new EventSource(withToken('/api/events'));
    es.addEventListener('status', (ev) => {
      try {
        applyStatus(JSON.parse(ev.data));
        setBadge('SSE Vivo', 'live');
        stopPollingFallback();
      } catch (_) {}
    });
    es.onerror = () => {
      setBadge('Polling', 'warn');
      if (es) { es.close(); es = null; }
      startPollingFallback();
    };
  } catch (_) {
    startPollingFallback();
  }
}
function toggleCam() {
  const img = document.getElementById('camPreview');
  const btn = document.getElementById('btnToggleCam');
  camOpen = !camOpen;
  if (camOpen) {
    img.src = withToken('/api/cameras/mjpeg');
    img.style.display = 'block';
    btn.textContent = 'Fechar Preview';
  } else {
    img.src = '';
    img.style.display = 'none';
    btn.textContent = 'Abrir Preview';
  }
}
async function act(cmd, btn, needsConfirm) {
  if (needsConfirm && !window.confirm('Confirmar comando remoto: ' + cmd + '?')) return;
  if (btn) btn.disabled = true;
  setLog('Enviando ' + cmd + '...', '');
  try {
    const r = await fetch('/api/action?cmd=' + encodeURIComponent(cmd), { method: 'POST', headers: authHeaders() });
    if (r.status === 401) {
      document.getElementById('authBox').style.display = 'block';
      setLog('Token inválido ou ausente (HTTP 401)', 'err');
      return;
    }
    const d = await r.json().catch(() => ({}));
    if (!r.ok || d.ok === false) {
      setLog(d.message || d.error || ('Falha HTTP ' + r.status), 'err');
    } else {
      setLog(d.message || 'OK', 'ok');
    }
    refresh();
  } catch (e) {
    setLog('Falha de conexão', 'err');
  } finally {
    if (btn) btn.disabled = false;
  }
}
startEvents();
</script>
</body>
</html>
    """.trimIndent()

    sealed class ByteRangeResult {
        data object Full : ByteRangeResult()
        data class Partial(val start: Long, val end: Long) : ByteRangeResult()
        data object Unsatisfiable : ByteRangeResult()
    }

    companion object {
        private const val CONTROL_SOCKET_TIMEOUT_MS = 5_000
        private const val MAX_HEADER_LINE_BYTES = 8 * 1024
        private const val MAX_HEADERS_COUNT = 64
        private const val MAX_REQUEST_BODY_BYTES = 262_144
        private const val MAX_CONCURRENT_CONNECTIONS = 16
        private const val MAX_CONCURRENT_SSE = 4
        private const val MAX_CONCURRENT_MJPEG = 2
        private const val MAX_AUTH_FAILURES_PER_WINDOW = 10
        private const val AUTH_WINDOW_MS = 60_000L
        private const val SSE_POLL_INTERVAL_MS = 2_000L
        private const val SSE_HEARTBEAT_MS = 14_000L
        private const val SSE_MAX_LIFETIME_MS = 10 * 60_000L
        private const val MJPEG_BOUNDARY = "songplusframe"
        private const val MJPEG_FRAME_INTERVAL_MS = 200L
        private const val MJPEG_MAX_LIFETIME_MS = 5 * 60_000L
        private val WILDCARD_DOMAIN_REGEX =
            Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$")
        private val SUBDOMAIN_REGEX =
            Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$")

        internal fun matchesAllowedOriginPattern(normalizedOrigin: String, rawPattern: String): Boolean {
            val pattern = rawPattern.trim().trimEnd('/')
            if (pattern.isEmpty() || pattern == "*") return false
            if (!pattern.contains('*')) {
                return pattern.equals(normalizedOrigin, ignoreCase = true)
            }
            // Only explicit HTTPS wildcard subdomain patterns (https://*.domain.tld) are permitted
            val wildcardPrefix = "https://*."
            if (!pattern.startsWith(wildcardPrefix, ignoreCase = true)) return false
            val baseDomain = pattern.substring(wildcardPrefix.length).lowercase()
            if (!WILDCARD_DOMAIN_REGEX.matches(baseDomain)) return false

            val httpsPrefix = "https://"
            if (!normalizedOrigin.startsWith(httpsPrefix, ignoreCase = true)) return false
            val originHost = normalizedOrigin.substring(httpsPrefix.length).lowercase()
            if (originHost.contains('/') || originHost.contains('@') || originHost.contains("..")) return false
            val suffix = ".$baseDomain"
            if (!originHost.endsWith(suffix) || originHost.length <= suffix.length) return false
            val subdomain = originHost.substring(0, originHost.length - suffix.length)
            if (subdomain.isEmpty() || subdomain.contains('/') || subdomain.contains('@') || subdomain.contains("..")) {
                return false
            }
            return SUBDOMAIN_REGEX.matches(subdomain)
        }

        fun generateSecureToken(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun constantTimeEquals(a: String, b: String): Boolean {
            if (a.isEmpty() || b.isEmpty()) return false
            return MessageDigest.isEqual(
                a.toByteArray(Charsets.UTF_8),
                b.toByteArray(Charsets.UTF_8)
            )
        }

        fun isActionFailureMessage(msg: String): Boolean {
            val lower = msg.trim().lowercase()
            return lower.startsWith("abortado") ||
                lower.startsWith("bloqueado") ||
                lower.startsWith("erro") ||
                lower.startsWith("falha") ||
                lower.startsWith("comando desconhecido") ||
                lower.startsWith("recusado") ||
                lower.startsWith("inválido") ||
                lower.startsWith("indisponível")
        }

        fun isSafeBareClipName(rawName: String): Boolean {
            val name = rawName.trim()
            if (name.isEmpty()) return false
            if (name.contains('/') || name.contains('\\') || name.contains("..")) return false
            if (name.any { it == '\u0000' || it == '\r' || it == '\n' }) return false
            return true
        }

        fun isServedClipName(rawName: String): Boolean {
            if (!isSafeBareClipName(rawName)) return false
            val lower = rawName.trim().lowercase()
            if (lower.endsWith(".tmp") || lower.endsWith(".part")) return false
            return lower.endsWith(".mp4")
        }

        fun isValidServedClipFile(file: File): Boolean =
            file.exists() && file.isFile && isServedClipName(file.name) && file.length() > 0L

        fun sanitizeHeaderFilename(rawName: String): String =
            rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "clip.mp4" }

        fun parseByteRange(rangeHeader: String?, totalLength: Long): ByteRangeResult {
            val raw = rangeHeader?.trim().orEmpty()
            if (raw.isEmpty()) return ByteRangeResult.Full
            if (!raw.startsWith("bytes=", ignoreCase = true)) return ByteRangeResult.Full
            if (totalLength <= 0L) return ByteRangeResult.Unsatisfiable
            val spec = raw.substring(6).trim()
            if (spec.contains(',')) return ByteRangeResult.Full
            val dashIdx = spec.indexOf('-')
            if (dashIdx < 0) return ByteRangeResult.Unsatisfiable
            val startStr = spec.substring(0, dashIdx).trim()
            val endStr = spec.substring(dashIdx + 1).trim()
            if (startStr.isEmpty() && endStr.isEmpty()) return ByteRangeResult.Unsatisfiable

            return if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull() ?: return ByteRangeResult.Unsatisfiable
                if (suffix <= 0L) return ByteRangeResult.Unsatisfiable
                val start = (totalLength - suffix).coerceAtLeast(0L)
                ByteRangeResult.Partial(start, totalLength - 1L)
            } else {
                val start = startStr.toLongOrNull() ?: return ByteRangeResult.Unsatisfiable
                if (start < 0L || start >= totalLength) return ByteRangeResult.Unsatisfiable
                val end = if (endStr.isEmpty()) {
                    totalLength - 1L
                } else {
                    val requestedEnd = endStr.toLongOrNull() ?: return ByteRangeResult.Unsatisfiable
                    if (requestedEnd < start) return ByteRangeResult.Unsatisfiable
                    minOf(requestedEnd, totalLength - 1L)
                }
                ByteRangeResult.Partial(start, end)
            }
        }
    }
}
