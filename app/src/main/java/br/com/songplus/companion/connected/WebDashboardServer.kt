package br.com.songplus.companion.connected

import br.com.songplus.companion.camera.DashcamCaptureEngine
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.data.AutonomyHistoryRepository
import br.com.songplus.companion.data.RouteGeometry
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.VehicleStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Embedded lightweight HTTP/1.1 companion server for phone control over LAN, Zrok, or Cloudflare Tunnel.
 * Endpoints:
 *   GET  /                     -> Mobile dark HTML5 companion app
 *   GET  /api/status           -> Live VehicleSnapshot JSON + clip count
 *   POST /api/action?cmd=<KEY> -> Dispatches a VehicleAction key
 *   GET  /api/clips            -> JSON array of saved dashcam/sentry clips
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
    private val onAction: suspend (String) -> String
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null

    @Volatile
    var listeningPort: Int = -1
        private set

    fun start(port: Int = 8787): Result<Int> = runCatching {
        if (running.get()) return@runCatching listeningPort
        val ss = ServerSocket(port)
        serverSocket = ss
        listeningPort = ss.localPort
        running.set(true)

        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope
        serverScope.launch {
            while (running.get()) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                serverScope.launch { handleClient(client) }
            }
        }
        listeningPort
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        listeningPort = -1
        scope?.cancel()
        scope = null
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 5000
            val input = BufferedInputStream(s.getInputStream())
            val requestLine = readHttpLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]

            // Drain headers and capture lowercase header map + optional content length
            val headers = mutableMapOf<String, String>()
            var contentLength = 0
            while (true) {
                val line = readHttpLine(input) ?: break
                if (line.isEmpty()) break
                val colonIdx = line.indexOf(':')
                if (colonIdx > 0) {
                    val key = line.substring(0, colonIdx).trim().lowercase()
                    val value = line.substring(colonIdx + 1).trim()
                    headers[key] = value
                    if (key == "content-length") {
                        contentLength = value.toIntOrNull() ?: 0
                    }
                }
            }

            // Read exact UTF-8 byte body (up to 256 KB) for JSON-RPC / POST payloads
            val requestBody = if (contentLength > 0) {
                val maxBytes = minOf(contentLength, 262_144)
                val bodyBytes = ByteArray(maxBytes)
                var offset = 0
                while (offset < maxBytes) {
                    val n = input.read(bodyBytes, offset, maxBytes - offset)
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

            // Handle CORS preflight
            if (method == "OPTIONS") {
                val out = s.getOutputStream()
                val hdr = buildString {
                    append("HTTP/1.1 204 No Content\r\n")
                    append("Access-Control-Allow-Origin: *\r\n")
                    append("Access-Control-Allow-Methods: GET, HEAD, POST, OPTIONS\r\n")
                    append("Access-Control-Allow-Headers: Authorization, X-SongPlus-Token, Content-Type, Mcp-Session-Id, Range\r\n")
                    append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, Content-Disposition\r\n")
                    append("Content-Length: 0\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(hdr.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }

            // Optional API token check on /api/* and /mcp endpoints
            val requiredToken = apiTokenProvider().trim()
            if ((path.startsWith("/api/") || path == "/mcp") && requiredToken.isNotEmpty()) {
                val xToken = headers["x-songplus-token"].orEmpty()
                val authHeader = headers["authorization"].orEmpty()
                val queryToken = params["token"].orEmpty()
                val authorized = xToken == requiredToken ||
                    authHeader == "Bearer $requiredToken" ||
                    queryToken == requiredToken
                if (!authorized) {
                    val errBody = JSONObject()
                        .put("ok", false)
                        .put("error", "Token inválido ou ausente")
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    val out = s.getOutputStream()
                    val hdr = buildString {
                        append("HTTP/1.1 401 Unauthorized\r\n")
                        append("Content-Type: application/json; charset=utf-8\r\n")
                        append("Content-Length: ${errBody.size}\r\n")
                        append("Access-Control-Allow-Origin: *\r\n")
                        append("Access-Control-Allow-Headers: Authorization, X-SongPlus-Token, Content-Type, Mcp-Session-Id, Range\r\n")
                        append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, Content-Disposition\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(hdr.toByteArray(Charsets.UTF_8))
                    out.write(errBody)
                    out.flush()
                    return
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
                            val hdr = "HTTP/1.1 202 Accepted\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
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
                    val json = stateStore.toJson().apply {
                        put("clipsCount", dashcamManager.listClips().count { isServedClipName(it.name) && it.sizeBytes > 0L })
                        tripRepo?.let { put("tripCount", it.getTotals().tripCount) }
                        autonomyRepo?.let { put("autonomySampleCount", it.loadSamples().size) }
                        put("vehicleName", vehicleNameProvider())
                    }
                    Triple("200 OK", "application/json; charset=utf-8", json.toString())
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
                    val snap = dashcamEngine?.getLatestSnapshot()
                    if (snap == null) {
                        Triple("404 Not Found", "application/json; charset=utf-8", JSONObject().put("error", "Snapshot indisponível").toString())
                    } else {
                        val (jpeg, ts, camId) = snap
                        val out = s.getOutputStream()
                        val hdr = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: image/jpeg\r\n")
                            append("Content-Length: ${jpeg.size}\r\n")
                            append("X-Snapshot-Timestamp: $ts\r\n")
                            if (!camId.isNullOrBlank()) append("X-Camera-Id: $camId\r\n")
                            append("Cache-Control: no-store\r\n")
                            append("Access-Control-Allow-Origin: *\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(hdr.toByteArray(Charsets.UTF_8))
                        out.write(jpeg)
                        out.flush()
                        return
                    }
                }
                method == "POST" && path == "/api/cameras/control" -> {
                    val mode = params["mode"].orEmpty().lowercase()
                    val enabled = params["enabled"].equals("true", ignoreCase = true) || params["enabled"] == "1"
                    val handler = onCameraControl
                    if (mode !in setOf("dashcam", "sentry")) {
                        Triple("400 Bad Request", "application/json; charset=utf-8", JSONObject().put("ok", false).put("error", "Modo inválido").toString())
                    } else if (handler == null) {
                        Triple("501 Not Implemented", "application/json; charset=utf-8", JSONObject().put("ok", false).put("error", "Controle de câmera indisponível").toString())
                    } else {
                        val msg = handler(mode, enabled)
                        val resp = JSONObject().put("ok", true).put("mode", mode).put("enabled", enabled).put("message", msg)
                        Triple("200 OK", "application/json; charset=utf-8", resp.toString())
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
                            serveMp4Clip(s, file, method == "HEAD", headers["range"], params)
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
                        extraHeaders = "Content-Disposition: attachment; filename=\"rota_${id.take(8)}.gpx\"\r\n"
                        Triple("200 OK", "application/gpx+xml; charset=utf-8", RouteGeometry.exportToGpx(session, pts))
                    }
                }
                method == "POST" && path == "/api/action" -> {
                    val cmd = params["cmd"].orEmpty()
                    if (cmd.isBlank()) {
                        Triple("400 Bad Request", "application/json; charset=utf-8", JSONObject().put("ok", false).put("error", "Missing cmd").toString())
                    } else {
                        val result = onAction(cmd)
                        val resp = JSONObject().put("ok", true).put("cmd", cmd).put("message", result)
                        Triple("200 OK", "application/json; charset=utf-8", resp.toString())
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
                append("Access-Control-Allow-Origin: *\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = s.getOutputStream()
            out.write(responseHeaders.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }

    private fun serveMp4Clip(
        socket: Socket,
        file: File,
        isHead: Boolean,
        rangeHeader: String?,
        params: Map<String, String>
    ) {
        val totalLength = file.length()
        if (totalLength <= 0L) {
            val err = JSONObject().put("error", "Clipe vazio ou incompleto").toString().toByteArray(Charsets.UTF_8)
            val hdr = buildString {
                append("HTTP/1.1 404 Not Found\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${err.size}\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(hdr.toByteArray(Charsets.UTF_8))
            if (!isHead) out.write(err)
            out.flush()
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
                append("Access-Control-Allow-Origin: *\r\n")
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

        // Streaming MP4 over LAN/tunnel can exceed the default 5s control timeout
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
            append("Access-Control-Allow-Origin: *\r\n")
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

    private fun readHttpLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (sawAny) baos.toString("UTF-8") else null
            sawAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("UTF-8")
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null else {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                k to v
            }
        }.toMap()
    }

    private fun buildMobileHtml(): String = """
<!doctype html>
<html lang="pt-BR">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>BYD Song Plus DM-i 2024</title>
<style>
  body { margin:0; font-family:system-ui,-apple-system,sans-serif; background:#0B0E13; color:#E1E2E9; padding:16px; }
  .card { background:#1D2025; border:1px solid #2E3036; border-radius:16px; padding:16px; margin-bottom:14px; }
  h1 { font-size:20px; margin:0 0 6px; color:#38BDF8; }
  .sub { color:#A9ABB2; font-size:13px; margin:0; }
  .grid { display:grid; grid-template-columns:1fr 1fr; gap:10px; }
  button { background:#272A30; border:1px solid #2E3036; color:#E1E2E9; border-radius:12px; padding:14px 10px; font-size:14px; font-weight:600; cursor:pointer; }
  button.primary { background:#4EDEA3; color:#003824; border:none; }
  button.active { background:#38BDF8; color:#082F49; border-color:#38BDF8; }
  input { width:100%; box-sizing:border-box; background:#191C21; border:1px solid #2E3036; color:#E1E2E9; border-radius:10px; padding:10px 12px; font-size:13px; margin-bottom:8px; }
  #authBox { display:none; }
  #log { font-size:12px; color:#A9ABB2; min-height:20px; }
</style>
</head>
<body>
  <div class="card">
    <h1>BYD Song Plus DM-i · 2024</h1>
    <p class="sub" id="status">Carregando telemetria...</p>
  </div>
  <div class="card" id="authBox">
    <p class="sub" style="margin-bottom:8px;color:#FFB95F;font-weight:700">Autenticação Necessária</p>
    <input id="tokenInput" type="password" placeholder="Token da API (X-SongPlus-Token)" />
    <button class="primary" style="width:100%" onclick="saveToken()">Salvar Token e Conectar</button>
  </div>
  <div class="card">
    <div class="grid">
      <button id="btnLock" class="primary" onclick="act('DOORS_LOCK')">Travar Portas</button>
      <button id="btnUnlock" onclick="act('DOORS_UNLOCK')">Destravar Portas</button>
      <button onclick="act('WINDOWS_VENT')">Fresta Vidros</button>
      <button onclick="act('WINDOWS_CLOSE_ALL')">Fechar Vidros</button>
      <button onclick="act('SUNROOF_OPEN')">Abrir Teto Solar</button>
      <button onclick="act('SUNROOF_CLOSE')">Fechar Teto Solar</button>
      <button onclick="act('TRUNK_TOGGLE')">Porta-Malas</button>
      <button onclick="act('AC_MAX_COOL')">A/C Máximo</button>
      <button id="btnModeEco" onclick="act('DRIVE_MODE_ECO')">Modo Eco</button>
      <button id="btnModeNormal" onclick="act('DRIVE_MODE_NORMAL')">Modo Normal</button>
      <button id="btnModeSport" onclick="act('DRIVE_MODE_SPORT')">Modo Sport</button>
      <button id="btnModeSnow" onclick="act('DRIVE_MODE_SNOW')">Modo Neve</button>
      <button id="btnRegenHigh" onclick="act('REGEN_HIGH')">Regen Alto</button>
      <button id="btnRegenStd" onclick="act('REGEN_STANDARD')">Regen Padrão</button>
      <button id="btnBrakeNormal" onclick="act('BRAKE_COMFORT')">Freio Normal</button>
      <button id="btnBrakeSport" onclick="act('BRAKE_SPORT')">Freio Sport</button>
      <button onclick="window.location=withToken('/api/history/export?format=csv')">Exportar CSV</button>
      <button onclick="window.location=withToken('/api/history/export?format=json')">Exportar JSON</button>
    </div>
  </div>
  <div class="card">
    <p class="sub" style="margin-bottom:8px;color:#38BDF8;font-weight:700">Sistema de Faixa &amp; Assistência</p>
    <p class="sub" id="drivingStatus" style="margin-bottom:10px">Faixa -- · Freio -- · Modo --</p>
    <div class="grid">
      <button id="btnLaneOff" onclick="act('LKA_OFF')">Faixa Off</button>
      <button id="btnLaneWarn" onclick="act('LANE_ASSIST_WARNING')">Faixa: Avisos</button>
      <button id="btnLaneKeep" onclick="act('LANE_ASSIST_KEEP')">Faixa: Manutenção</button>
      <button id="btnLaneNormal" onclick="act('LANE_ASSIST_NORMAL')">Assist.: Normal</button>
      <button id="btnLaneSport" onclick="act('LANE_ASSIST_SPORT')">Assist.: Sport</button>
    </div>
  </div>
  <div class="card">
    <p class="sub" style="margin-bottom:8px;color:#38BDF8;font-weight:700">Clima &amp; Bancos (Granular)</p>
    <p class="sub" id="climateStatus" style="margin-bottom:10px">A/C --</p>
    <div class="grid" style="margin-bottom:8px">
      <button id="btnAcOn" onclick="act('AC_ON')">A/C ON</button>
      <button id="btnAcOff" onclick="act('AC_OFF')">A/C OFF</button>
      <button onclick="act('AC_AUTO_ON')">AUTO</button>
      <button onclick="act('AC_CYCLE_INTERNAL')">Recirc. Interna</button>
      <button onclick="act('AC_CYCLE_EXTERNAL')">Ar Externo</button>
      <button onclick="act('AC_DEFROST_ON')">Desemb. Diant.</button>
      <button onclick="act('AC_DEFROST_REAR_ON')">Desemb. Tras.</button>
      <button onclick="act('AC_PURIFIER_ON')">Purificador PM2.5</button>
    </div>
    <div class="grid" style="margin-bottom:8px">
      <button onclick="act('AC_TEMP_DRIVER_18')">Mot. 18°C</button>
      <button onclick="act('AC_TEMP_DRIVER_22')">Mot. 22°C</button>
      <button onclick="act('AC_FAN_2')">Vent. 2</button>
      <button onclick="act('AC_FAN_5')">Vent. 5</button>
    </div>
    <div class="grid">
      <button onclick="act('SEAT_VENT_DRIVER_2')">Vent. Mot. 2</button>
      <button onclick="act('SEAT_HEAT_DRIVER_2')">Aquec. Mot. 2</button>
      <button onclick="act('SEAT_VENT_PASSENGER_2')">Vent. Pass. 2</button>
      <button onclick="act('SEAT_HEAT_PASSENGER_2')">Aquec. Pass. 2</button>
      <button onclick="act('SEAT_ALL_OFF')">Bancos OFF</button>
      <button onclick="act('AC_SYNC_ON')">SYNC Zonas</button>
    </div>
  </div>
  <div class="card"><div id="log">Pronto</div></div>
<script>
const params = new URLSearchParams(window.location.search);
if (params.get('token')) localStorage.setItem('songplus_token', params.get('token'));
function authHeaders() {
  const t = localStorage.getItem('songplus_token') || '';
  return t ? { 'X-SongPlus-Token': t } : {};
}
function withToken(url) {
  const t = localStorage.getItem('songplus_token') || '';
  return t ? url + (url.includes('?') ? '&' : '?') + 'token=' + encodeURIComponent(t) : url;
}
function saveToken() {
  const v = document.getElementById('tokenInput').value.trim();
  localStorage.setItem('songplus_token', v);
  document.getElementById('authBox').style.display = 'none';
  refresh();
}
function setAct(id, on) {
  const el = document.getElementById(id);
  if (el) el.classList.toggle('active', !!on);
}
async function refresh() {
  try {
    const r = await fetch('/api/status', { headers: authHeaders() });
    if (r.status === 401) {
      document.getElementById('status').textContent = 'Token obrigatório (HTTP 401)';
      document.getElementById('authBox').style.display = 'block';
      return;
    }
    const d = await r.json();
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
      (d.brakeFeel === 'Sport' ? 'Sport' : 'Normal') + ' · Modo ' + d.driveMode;
    setAct('btnLock', d.doorsLocked); setAct('btnUnlock', !d.doorsLocked);
    setAct('btnModeEco', d.driveMode === 'Eco'); setAct('btnModeNormal', d.driveMode === 'Normal');
    setAct('btnModeSport', d.driveMode === 'Sport'); setAct('btnModeSnow', d.driveMode === 'Neve');
    setAct('btnRegenHigh', d.highRegen); setAct('btnRegenStd', !d.highRegen);
    setAct('btnBrakeSport', d.brakeFeel === 'Sport'); setAct('btnBrakeNormal', d.brakeFeel !== 'Sport');
    setAct('btnLaneOff', d.laneAssistMode === 'Off');
    setAct('btnLaneWarn', d.laneAssistMode === 'Avisos');
    setAct('btnLaneKeep', d.laneAssistMode === 'Manutencao' || d.laneAssistMode === 'Manutenção');
    setAct('btnLaneSport', d.laneAssistFeel === 'Sport'); setAct('btnLaneNormal', d.laneAssistFeel !== 'Sport');
    setAct('btnAcOn', d.acOn); setAct('btnAcOff', !d.acOn);
  } catch (e) { document.getElementById('status').textContent = 'Offline'; }
}
async function act(cmd) {
  try {
    const r = await fetch('/api/action?cmd=' + encodeURIComponent(cmd), { method: 'POST', headers: authHeaders() });
    if (r.status === 401) {
      document.getElementById('authBox').style.display = 'block';
      document.getElementById('log').textContent = 'Token inválido ou ausente (HTTP 401)';
      return;
    }
    const d = await r.json();
    document.getElementById('log').textContent = d.message || d.error || 'OK';
    refresh();
  } catch (e) { document.getElementById('log').textContent = 'Falha de conexão'; }
}
refresh(); setInterval(refresh, 4000);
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
            // Multi-range requests fall back to full 200 OK for embedded player compatibility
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
