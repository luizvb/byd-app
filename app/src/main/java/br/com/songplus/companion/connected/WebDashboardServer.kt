package br.com.songplus.companion.connected

import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.data.VehicleStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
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
 */
class WebDashboardServer(
    private val stateStore: VehicleStateStore,
    private val dashcamManager: DashcamSentryManager,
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
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]

            // Drain headers and optional content length
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
            if (contentLength > 0) {
                val buf = CharArray(minOf(contentLength, 4096))
                reader.read(buf)
            }

            val path = rawTarget.substringBefore("?")
            val query = rawTarget.substringAfter("?", "")
            val params = parseQuery(query)

            val (status, contentType, body) = when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    Triple("200 OK", "text/html; charset=utf-8", buildMobileHtml())
                }
                method == "GET" && path == "/api/status" -> {
                    val json = stateStore.toJson().apply {
                        put("clipsCount", dashcamManager.listClips().size)
                    }
                    Triple("200 OK", "application/json; charset=utf-8", json.toString())
                }
                method == "GET" && path == "/api/clips" -> {
                    Triple("200 OK", "application/json; charset=utf-8", dashcamManager.listClipsJson().toString())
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
            val headers = buildString {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: $contentType\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = s.getOutputStream()
            out.write(headers.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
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
  body { margin:0; font-family:system-ui,-apple-system,sans-serif; background:#070B12; color:#F8FAFC; padding:16px; }
  .card { background:#121C2B; border:1px solid #24344D; border-radius:16px; padding:16px; margin-bottom:14px; }
  h1 { font-size:20px; margin:0 0 6px; color:#00D4FF; }
  .sub { color:#94A3B8; font-size:13px; margin:0; }
  .grid { display:grid; grid-template-columns:1fr 1fr; gap:10px; }
  button { background:#162235; border:1px solid #2E4A6D; color:#F8FAFC; border-radius:12px; padding:14px 10px; font-size:14px; font-weight:600; cursor:pointer; }
  button.primary { background:#00D4FF; color:#041019; border:none; }
  #log { font-size:12px; color:#94A3B8; min-height:20px; }
</style>
</head>
<body>
  <div class="card">
    <h1>BYD Song Plus DM-i · 2024</h1>
    <p class="sub" id="status">Carregando telemetria...</p>
  </div>
  <div class="card">
    <div class="grid">
      <button class="primary" onclick="act('DOORS_LOCK')">Travar Portas</button>
      <button onclick="act('DOORS_UNLOCK')">Destravar Portas</button>
      <button onclick="act('WINDOWS_VENT')">Fresta Vidros</button>
      <button onclick="act('WINDOWS_CLOSE_ALL')">Fechar Vidros</button>
      <button onclick="act('SUNROOF_OPEN')">Abrir Teto Solar</button>
      <button onclick="act('SUNROOF_CLOSE')">Fechar Teto Solar</button>
      <button onclick="act('TRUNK_TOGGLE')">Porta-Malas</button>
      <button onclick="act('AC_MAX_COOL')">A/C Máximo</button>
      <button onclick="act('DRIVE_MODE_ECO')">Modo Eco</button>
      <button onclick="act('REGEN_HIGH')">Regen Elevado</button>
    </div>
  </div>
  <div class="card"><div id="log">Pronto</div></div>
<script>
async function refresh() {
  try {
    const r = await fetch('/api/status');
    const d = await r.json();
    document.getElementById('status').textContent =
      'Bateria ' + d.socPercent + '% · EV ' + d.evRangeKm + ' km · ' + d.gear + ' · ' + d.outsideTempC + '°C · ' +
      (d.doorsLocked ? 'Travado' : 'Destravado') + ' · Clipes: ' + d.clipsCount;
  } catch (e) { document.getElementById('status').textContent = 'Offline'; }
}
async function act(cmd) {
  const r = await fetch('/api/action?cmd=' + encodeURIComponent(cmd), { method: 'POST' });
  const d = await r.json();
  document.getElementById('log').textContent = d.message || d.error || 'OK';
  refresh();
}
refresh(); setInterval(refresh, 4000);
</script>
</body>
</html>
    """.trimIndent()
}
