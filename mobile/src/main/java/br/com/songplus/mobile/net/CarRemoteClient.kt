package br.com.songplus.mobile.net

import br.com.songplus.mobile.data.CarSyncBundle
import br.com.songplus.mobile.data.ClipItem
import br.com.songplus.mobile.data.ConnectionMode
import br.com.songplus.mobile.data.ConsumptionHistoryBundle
import br.com.songplus.mobile.data.DemoDataFactory
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.data.RoutePointItem
import br.com.songplus.mobile.data.RouteSessionItem
import br.com.songplus.mobile.data.VehicleStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class GeminiKeyStatus(
    val configured: Boolean,
    val masked: String,
    val savedInDevice: Boolean = configured
)

/**
 * Unified remote client used by the Android mobile app to talk to the BYD Song Plus DM-i:
 *   - DIRECT_HTTP: connects to the car's embedded WebDashboardServer (LAN, Tailscale, Cloudflare Tunnel)
 *   - CLOUD_RELAY: reads telemetry and queues commands through Firebase RTDB or generic REST relay
 *   - DEMO: mutates an in-memory demo vehicle bundle so every screen and button works offline
 */
class CarRemoteClient(private val prefs: MobilePrefs) {

    @Volatile
    private var demoBundle: CarSyncBundle = DemoDataFactory.buildInitialBundle()

    @Volatile
    private var demoGeminiKeyStatus: GeminiKeyStatus = GeminiKeyStatus(
        configured = true,
        masked = "AIza••••DEMO",
        savedInDevice = true
    )

    fun isFirebaseRtdbUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("firebaseio.com") || lower.contains("firebasedatabase.app")
    }

    fun buildCloudEndpointUrl(baseUrl: String, path: String, token: String): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val cleanPath = path.trim().trimStart('/')
        return if (isFirebaseRtdbUrl(cleanBase)) {
            val suffix = if (token.isNotBlank()) "?auth=${URLEncoder.encode(token.trim(), "UTF-8")}" else ""
            "$cleanBase/$cleanPath.json$suffix"
        } else {
            "$cleanBase/$cleanPath"
        }
    }

    suspend fun fetchSyncBundle(includeSnapshot: Boolean = true): Result<CarSyncBundle> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> {
                val now = System.currentTimeMillis()
                val snap = if (includeSnapshot) DemoDataFactory.generateDemoCameraSnapshot(now) else demoBundle.latestSnapshotJpeg
                val updated = demoBundle.copy(
                    syncedAtMs = now,
                    cameras = demoBundle.cameras.copy(snapshotTimestampMs = now),
                    latestSnapshotJpeg = snap
                )
                demoBundle = updated
                Result.success(updated)
            }

            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val url = "$base/api/sync/bundle?includeSnapshot=$includeSnapshot"
                val (code, body) = executeHttp("GET", url, token, null)
                if (code == 404) {
                    // Fallback for older car app builds without /api/sync/bundle
                    fetchLegacyDirectBundle(base, token)
                } else if (code in 200..299) {
                    val obj = JSONObject(body)
                    captureClipExtraMeta(obj.optJSONArray("clips"))
                    CarSyncBundle.fromJson(obj)
                } else {
                    error("HTTP $code ao buscar telemetria do carro")
                }
            }

            ConnectionMode.CLOUD_RELAY -> runCatching {
                val base = requireCloudUrl()
                val token = prefs.apiToken.trim()
                val url = buildCloudEndpointUrl(base, "telemetry", token)
                val (code, body) = executeHttp("GET", url, token, null)
                if (code !in 200..299) error("HTTP $code ao ler nuvem")
                val trimmed = body.trim()
                if (trimmed.isEmpty() || trimmed == "null") {
                    error("Nenhum dado publicado pelo carro ainda neste endpoint.")
                }
                val obj = JSONObject(trimmed)
                captureClipExtraMeta(obj.optJSONArray("clips"))
                CarSyncBundle.fromJson(obj)
            }
        }
    }

    private fun fetchLegacyDirectBundle(base: String, token: String): CarSyncBundle {
        val (sCode, sBody) = executeHttp("GET", "$base/api/status", token, null)
        if (sCode !in 200..299) error("HTTP $sCode em /api/status")
        val status = VehicleStatus.fromJson(JSONObject(sBody))

        val history = runCatching {
            val (hCode, hBody) = executeHttp("GET", "$base/api/history", token, null)
            if (hCode in 200..299) ConsumptionHistoryBundle.fromJson(JSONObject(hBody)) else ConsumptionHistoryBundle()
        }.getOrDefault(ConsumptionHistoryBundle())

        val routes = runCatching {
            val (rCode, rBody) = executeHttp("GET", "$base/api/routes", token, null)
            if (rCode in 200..299) {
                val arr = JSONArray(rBody)
                List(arr.length()) { RouteSessionItem.fromJson(arr.getJSONObject(it)) }
            } else emptyList()
        }.getOrDefault(emptyList())

        val clips = runCatching {
            val (cCode, cBody) = executeHttp("GET", "$base/api/clips", token, null)
            if (cCode in 200..299) {
                val arr = JSONArray(cBody)
                captureClipExtraMeta(arr)
                List(arr.length()) { ClipItem.fromJson(arr.getJSONObject(it)) }
            } else emptyList()
        }.getOrDefault(emptyList())

        return CarSyncBundle(
            syncedAtMs = System.currentTimeMillis(),
            status = status,
            history = history,
            routes = routes,
            clips = clips
        )
    }

    suspend fun fetchLiveCameraSnapshot(): Result<ByteArray> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> {
                val jpeg = DemoDataFactory.generateDemoCameraSnapshot(System.currentTimeMillis(), "Câm 0 · Externa / AVM")
                if (jpeg != null) {
                    demoBundle = demoBundle.copy(latestSnapshotJpeg = jpeg)
                    Result.success(jpeg)
                } else {
                    Result.failure(IllegalStateException("Falha ao gerar frame demo"))
                }
            }

            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val (code, bytes) = executeHttpBytes("$base/api/cameras/snapshot", token)
                if (code !in 200..299 || bytes.isEmpty()) error("HTTP $code — snapshot indisponível (ative Dashcam/Sentinela no carro)")
                bytes
            }

            ConnectionMode.CLOUD_RELAY -> runCatching {
                val bundle = fetchSyncBundle(includeSnapshot = true).getOrThrow()
                bundle.latestSnapshotJpeg?.takeIf { it.isNotEmpty() }
                    ?: error("Nenhum frame de câmera publicado na nuvem ainda.")
            }
        }
    }

    suspend fun sendVehicleCommand(cmd: String): Result<String> = withContext(Dispatchers.IO) {
        val cleanCmd = cmd.trim()
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> Result.success(applyDemoCommand(cleanCmd))

            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val encoded = URLEncoder.encode(cleanCmd, "UTF-8")
                val (code, body) = executeHttp("POST", "$base/api/action?cmd=$encoded", token, "{}")
                val obj = runCatching { JSONObject(body) }.getOrNull()
                if (code !in 200..299 || obj?.optBoolean("ok", true) == false) {
                    val err = obj?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: obj?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: "HTTP $code ao executar $cleanCmd"
                    error(sanitizeToken(err, token))
                }
                obj?.optString("message")?.takeIf { it.isNotBlank() } ?: "Comando enviado: $cleanCmd"
            }

            ConnectionMode.CLOUD_RELAY -> runCatching {
                val base = requireCloudUrl()
                val token = prefs.apiToken.trim()
                val cmdId = UUID.randomUUID().toString()
                val payload = JSONObject().apply {
                    put("id", cmdId)
                    put("cmd", cleanCmd)
                    put("createdAtMs", System.currentTimeMillis())
                }.toString()

                val cmdUrl = buildCloudEndpointUrl(base, "command", token)
                val (code, _) = executeHttp(
                    method = if (isFirebaseRtdbUrl(base)) "PUT" else "POST",
                    urlStr = cmdUrl,
                    token = token,
                    jsonBody = payload
                )
                if (code !in 200..299) error("HTTP $code ao enfileirar comando na nuvem")

                // Poll briefly for car acknowledgment
                val ackUrl = buildCloudEndpointUrl(base, "command_ack", token)
                repeat(4) {
                    delay(800L)
                    val ackRes = runCatching { executeHttp("GET", ackUrl, token, null) }.getOrNull()
                    if (ackRes != null && ackRes.first in 200..299) {
                        val trimmed = ackRes.second.trim()
                        if (trimmed.isNotEmpty() && trimmed != "null") {
                            val ackObj = runCatching { JSONObject(trimmed) }.getOrNull()
                            if (ackObj?.optString("id") == cmdId) {
                                val msg = ackObj.optString("message", "Executado pelo carro: $cleanCmd")
                                if (ackObj.has("ok") && !ackObj.optBoolean("ok", true)) {
                                    error(msg)
                                }
                                return@runCatching msg
                            }
                        }
                    }
                }
                "Comando enviado à fila da nuvem ($cleanCmd) — o carro executará na próxima sincronização."
            }
        }
    }

    suspend fun controlCamera(mode: String, enabled: Boolean): Result<String> = withContext(Dispatchers.IO) {
        val normMode = mode.trim().lowercase()
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> {
                val key = "CAMERA_${normMode.uppercase()}_${if (enabled) "ON" else "OFF"}"
                Result.success(applyDemoCommand(key))
            }

            ConnectionMode.DIRECT_HTTP -> runCatching {
                if (normMode == "sentry" && enabled) {
                    error("Modo Sentinela não é suportado no Song Plus DM-i 2024 (DiLink 3.0). Use a gravação Dashcam em loop.")
                }
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val (code, body) = executeHttp(
                    "POST",
                    "$base/api/cameras/control?mode=${URLEncoder.encode(normMode, "UTF-8")}&enabled=$enabled",
                    token,
                    "{}"
                )
                val obj = runCatching { JSONObject(body) }.getOrNull()
                if (code !in 200..299 || obj?.optBoolean("ok", true) == false) {
                    val err = obj?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: obj?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: "HTTP $code ao controlar câmera"
                    error(sanitizeToken(err, token))
                }
                obj?.optString("message", "OK") ?: "OK"
            }

            ConnectionMode.CLOUD_RELAY -> {
                if (normMode == "sentry" && enabled) {
                    return@withContext Result.failure(
                        UnsupportedOperationException("Modo Sentinela não é suportado no Song Plus DM-i 2024 (DiLink 3.0).")
                    )
                }
                val key = "CAMERA_${normMode.uppercase()}_${if (enabled) "ON" else "OFF"}"
                sendVehicleCommand(key)
            }
        }
    }

    suspend fun saveCameraEvent(): Result<String> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> Result.success(applyDemoCommand("CAMERA_SAVE_EVENT"))

            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val (code, body) = executeHttp("POST", "$base/api/cameras/save-event", token, "{}")
                if (code !in 200..299) error("HTTP $code ao salvar evento")
                JSONObject(body).optString("message", "Evento salvo")
            }

            ConnectionMode.CLOUD_RELAY -> sendVehicleCommand("CAMERA_SAVE_EVENT")
        }
    }

    suspend fun protectClip(name: String): Result<String> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> {
                val clips = demoBundle.clips.map { if (it.name == name) it.copy(isSentry = true) else it }
                demoBundle = demoBundle.copy(clips = clips)
                Result.success("Clipe protegido (Demo): $name")
            }
            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val (code, body) = executeHttp("POST", "$base/api/clips/protect?name=${URLEncoder.encode(name, "UTF-8")}", token, "{}")
                if (code !in 200..299) error("HTTP $code ao proteger clipe")
                JSONObject(body).optString("message", "Protegido")
            }
            ConnectionMode.CLOUD_RELAY -> Result.failure(UnsupportedOperationException("Proteção remota disponível em modo Direto/Túnel."))
        }
    }

    suspend fun deleteClip(name: String): Result<String> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> {
                val clips = demoBundle.clips.filterNot { it.name == name }
                demoBundle = demoBundle.copy(clips = clips, cameras = demoBundle.cameras.copy(clipsCount = clips.size))
                Result.success("Clipe removido (Demo): $name")
            }
            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val (code, body) = executeHttp("POST", "$base/api/clips/delete?name=${URLEncoder.encode(name, "UTF-8")}", token, "{}")
                if (code !in 200..299) error("HTTP $code ao excluir clipe")
                JSONObject(body).optString("message", "Excluído")
            }
            ConnectionMode.CLOUD_RELAY -> Result.failure(UnsupportedOperationException("Exclusão remota disponível em modo Direto/Túnel."))
        }
    }

    fun buildClipStreamUrl(name: String): String? {
        if (prefs.connectionMode != ConnectionMode.DIRECT_HTTP) return null
        val base = runCatching { requireDirectUrl() }.getOrNull() ?: return null
        val token = prefs.apiToken.trim()
        val encodedName = URLEncoder.encode(name, "UTF-8")
        val tokenParam = if (token.isNotBlank()) "&token=${URLEncoder.encode(token, "UTF-8")}" else ""
        return "$base/api/clips/download?name=$encodedName&inline=1$tokenParam"
    }

    suspend fun downloadClip(name: String, destFile: File): Result<File> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> Result.failure(UnsupportedOperationException("Modo Demo não possui arquivo MP4 real para download."))
            ConnectionMode.CLOUD_RELAY -> Result.failure(UnsupportedOperationException("Download de MP4 requer conexão Direta/Túnel com o carro."))
            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val url = "$base/api/clips/download?name=${URLEncoder.encode(name, "UTF-8")}"
                destFile.parentFile?.mkdirs()
                val tempFile = File(destFile.parentFile, "${destFile.name}.part")
                if (tempFile.exists()) tempFile.delete()

                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 60000
                    instanceFollowRedirects = false
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("Accept", "video/mp4,application/octet-stream,*/*")
                    if (token.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $token")
                        setRequestProperty("X-SongPlus-Token", token)
                    }
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        val errMsg = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                            ?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }
                            ?.takeIf { it.isNotBlank() }
                        error(errMsg ?: "HTTP $code ao baixar clipe")
                    }
                    val contentType = conn.contentType.orEmpty().lowercase()
                    if (contentType.startsWith("text/") || contentType.contains("json") || contentType.contains("html")) {
                        error("Resposta inválida do servidor ($contentType) em vez de vídeo MP4.")
                    }
                    val expectedLength = conn.contentLengthLong
                    var bytesWritten = 0L
                    conn.inputStream.use { input ->
                        tempFile.outputStream().use { out ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                out.write(buf, 0, read)
                                bytesWritten += read
                            }
                            out.flush()
                        }
                    }
                    if (bytesWritten <= 0L) {
                        tempFile.delete()
                        error("Clipe vazio recebido do carro (0 bytes).")
                    }
                    if (expectedLength > 0L && bytesWritten != expectedLength) {
                        tempFile.delete()
                        error("Download incompleto ($bytesWritten de $expectedLength bytes). Tente novamente.")
                    }
                    val check = validateMp4File(tempFile, requireMoovIfMdatPresent = true)
                    if (!check.isValidHeader) {
                        tempFile.delete()
                        error("Arquivo recebido não é um MP4 válido: ${check.reason}")
                    }
                    if (destFile.exists() && !destFile.delete()) {
                        tempFile.delete()
                        error("Não foi possível atualizar o cache local do clipe.")
                    }
                    if (!tempFile.renameTo(destFile)) {
                        tempFile.copyTo(destFile, overwrite = true)
                        tempFile.delete()
                    }
                    destFile
                } catch (e: Throwable) {
                    if (tempFile.exists()) tempFile.delete()
                    throw e
                } finally {
                    conn.disconnect()
                }
            }
        }
    }

    suspend fun fetchRouteDetail(routeId: String): Result<Pair<RouteSessionItem, List<RoutePointItem>>> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> {
                val session = demoBundle.routes.firstOrNull { it.id == routeId }
                    ?: demoBundle.routes.first()
                Result.success(session to DemoDataFactory.demoRoutePoints(session.id))
            }

            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val (code, body) = executeHttp(
                    "GET",
                    "$base/api/routes/detail?id=${URLEncoder.encode(routeId, "UTF-8")}",
                    token,
                    null
                )
                if (code !in 200..299) error("HTTP $code ao carregar rota")
                parseRouteDetailJson(body)
            }

            ConnectionMode.CLOUD_RELAY -> Result.failure(
                UnsupportedOperationException("Pontos detalhados da rota estão disponíveis em conexão Direta/Túnel.")
            )
        }
    }

    suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> Result.success("Modo Demo pronto · Bateria ${demoBundle.status.socPercent}%")

            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val (code, body) = executeHttp("GET", "$base/api/status", token, null)
                val latency = System.currentTimeMillis() - start
                if (code == 401) error("Token inválido ou ausente (HTTP 401)")
                if (code !in 200..299) error("HTTP $code ao conectar em $base")
                val obj = JSONObject(body)
                "Online (${latency} ms) · SoC ${obj.optInt("socPercent")}% · EV ${obj.optInt("evRangeKm")} km"
            }

            ConnectionMode.CLOUD_RELAY -> runCatching {
                val base = requireCloudUrl()
                val token = prefs.apiToken.trim()
                val url = buildCloudEndpointUrl(base, "telemetry", token)
                val (code, body) = executeHttp("GET", url, token, null)
                val latency = System.currentTimeMillis() - start
                if (code == 401 || code == 403) error("Acesso negado (HTTP $code) — verifique o token")
                if (code !in 200..299) error("HTTP $code no endpoint de nuvem")
                val trimmed = body.trim()
                if (trimmed.isEmpty() || trimmed == "null") {
                    "Conectado (${latency} ms), aguardando primeiro envio do carro."
                } else {
                    val bundle = CarSyncBundle.fromJson(JSONObject(trimmed))
                    val ageSec = ((System.currentTimeMillis() - bundle.syncedAtMs) / 1000L).coerceAtLeast(0L)
                    "Online (${latency} ms) · SoC ${bundle.status.socPercent}% · dados há ${ageSec}s"
                }
            }
        }
    }

    suspend fun fetchGeminiKeyStatus(): Result<GeminiKeyStatus> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> Result.success(demoGeminiKeyStatus)

            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val (code, body) = executeHttp("GET", "$base/api/config/gemini-key", token, null)
                val obj = runCatching { JSONObject(body) }.getOrNull()
                if (code == 401 || code == 403) error("Token inválido ou ausente (HTTP $code)")
                if (code !in 200..299 || obj?.optBoolean("ok", true) == false) {
                    val err = obj?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: "HTTP $code ao consultar chave Gemini do carro"
                    error(sanitizeToken(err, token))
                }
                val configured = obj?.optBoolean("configured", false) == true
                val masked = obj?.optString("masked", "")?.takeIf { it.isNotBlank() }
                    ?: if (configured) "Configurada" else "Não configurada"
                val savedInDevice = obj?.optBoolean("savedInDevice", configured) == true
                GeminiKeyStatus(configured = configured, masked = masked, savedInDevice = savedInDevice)
            }

            ConnectionMode.CLOUD_RELAY -> Result.failure(
                UnsupportedOperationException("Gerenciamento da chave Gemini requer conexão Direta/Wi-Fi com o carro.")
            )
        }
    }

    suspend fun updateGeminiApiKey(apiKey: String): Result<String> = withContext(Dispatchers.IO) {
        val clean = apiKey.trim()
        if (clean.length < 10) {
            return@withContext Result.failure(IllegalArgumentException("Chave Gemini inválida (mínimo 10 caracteres)."))
        }
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> {
                val masked = "${clean.take(4)}••••${clean.takeLast(4)}"
                demoGeminiKeyStatus = GeminiKeyStatus(configured = true, masked = masked, savedInDevice = true)
                Result.success("Chave Gemini atualizada (Demo): $masked")
            }

            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val payload = JSONObject().put("apiKey", clean).toString()
                val (code, body) = executeHttp("POST", "$base/api/config/gemini-key", token, payload)
                val obj = runCatching { JSONObject(body) }.getOrNull()
                if (code == 401 || code == 403) error("Token inválido ou ausente (HTTP $code)")
                if (code !in 200..299 || obj?.optBoolean("ok", true) == false) {
                    val err = obj?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: obj?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: "HTTP $code ao atualizar chave Gemini"
                    error(sanitizeToken(err, token).replace(clean, "[REDACTED]"))
                }
                val msg = obj?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: "Chave Gemini atualizada no carro com sucesso."
                sanitizeToken(msg, token).replace(clean, "[REDACTED]")
            }

            ConnectionMode.CLOUD_RELAY -> Result.failure(
                UnsupportedOperationException("Atualização da chave Gemini requer conexão Direta/Wi-Fi com o carro.")
            )
        }
    }

    suspend fun clearGeminiApiKey(): Result<String> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> {
                demoGeminiKeyStatus = GeminiKeyStatus(
                    configured = false,
                    masked = "Não configurada",
                    savedInDevice = false
                )
                Result.success("Chave Gemini removida (Demo).")
            }

            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val payload = JSONObject().put("clear", true).toString()
                val (code, body) = executeHttp("POST", "$base/api/config/gemini-key", token, payload)
                val obj = runCatching { JSONObject(body) }.getOrNull()
                if (code == 401 || code == 403) error("Token inválido ou ausente (HTTP $code)")
                if (code !in 200..299 || obj?.optBoolean("ok", true) == false) {
                    val err = obj?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: obj?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: "HTTP $code ao remover chave Gemini"
                    error(sanitizeToken(err, token))
                }
                obj?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: "Chave Gemini removida do carro."
            }

            ConnectionMode.CLOUD_RELAY -> Result.failure(
                UnsupportedOperationException("Remoção da chave Gemini requer conexão Direta/Wi-Fi com o carro.")
            )
        }
    }

    private fun applyDemoCommand(cmd: String): String {
        val s = demoBundle.status
        val upper = cmd.uppercase()
        val updatedStatus: VehicleStatus
        val msg: String
        when {
            upper == "DOORS_LOCK" -> { updatedStatus = s.copy(doorsLocked = true); msg = "Portas travadas (Demo)" }
            upper == "DOORS_UNLOCK" -> { updatedStatus = s.copy(doorsLocked = false); msg = "Portas destravadas (Demo)" }
            upper == "WINDOWS_CLOSE_ALL" -> { updatedStatus = s.copy(windowsState = "CLOSED", windowLevels = mapOf("FL" to 0, "FR" to 0, "RL" to 0, "RR" to 0)); msg = "Todos os vidros fechados (Demo)" }
            upper == "WINDOWS_VENT" -> { updatedStatus = s.copy(windowsState = "VENTED", windowLevels = mapOf("FL" to 15, "FR" to 15, "RL" to 15, "RR" to 15)); msg = "Fresta de 15% aplicada nos vidros (Demo)" }
            upper == "WINDOWS_OPEN_ALL" -> { updatedStatus = s.copy(windowsState = "OPEN", windowLevels = mapOf("FL" to 100, "FR" to 100, "RL" to 100, "RR" to 100)); msg = "Vidros abertos (Demo)" }
            upper == "WINDOW_FL_TOGGLE" -> { val v = if ((s.windowLevels["FL"] ?: 0) > 0) 0 else 100; updatedStatus = s.copy(windowLevels = s.windowLevels + ("FL" to v)); msg = "Vidro DE ${if (v > 0) "aberto" else "fechado"} (Demo)" }
            upper == "WINDOW_FR_TOGGLE" -> { val v = if ((s.windowLevels["FR"] ?: 0) > 0) 0 else 100; updatedStatus = s.copy(windowLevels = s.windowLevels + ("FR" to v)); msg = "Vidro DD ${if (v > 0) "aberto" else "fechado"} (Demo)" }
            upper == "WINDOW_RL_TOGGLE" -> { val v = if ((s.windowLevels["RL"] ?: 0) > 0) 0 else 100; updatedStatus = s.copy(windowLevels = s.windowLevels + ("RL" to v)); msg = "Vidro TE ${if (v > 0) "aberto" else "fechado"} (Demo)" }
            upper == "WINDOW_RR_TOGGLE" -> { val v = if ((s.windowLevels["RR"] ?: 0) > 0) 0 else 100; updatedStatus = s.copy(windowLevels = s.windowLevels + ("RR" to v)); msg = "Vidro TD ${if (v > 0) "aberto" else "fechado"} (Demo)" }
            upper == "SUNROOF_OPEN" -> { updatedStatus = s.copy(sunroofState = "OPEN"); msg = "Teto solar aberto (Demo)" }
            upper == "SUNROOF_TILT" -> { updatedStatus = s.copy(sunroofState = "TILTED"); msg = "Teto solar basculado (Demo)" }
            upper == "SUNROOF_CLOSE" -> { updatedStatus = s.copy(sunroofState = "CLOSED"); msg = "Teto solar fechado (Demo)" }
            upper == "SUNSHADE_OPEN" -> { updatedStatus = s.copy(sunshadeOpen = true); msg = "Cortina aberta (Demo)" }
            upper == "SUNSHADE_CLOSE" -> { updatedStatus = s.copy(sunshadeOpen = false); msg = "Cortina fechada (Demo)" }
            upper == "TRUNK_TOGGLE" -> { val next = !s.trunkOpen; updatedStatus = s.copy(trunkOpen = next); msg = "Porta-malas ${if (next) "aberto" else "fechado"} (Demo)" }
            upper == "LIGHTS_FLASH_HORN" -> { updatedStatus = s; msg = "Faróis piscados e buzina acionada (Demo)" }
            upper == "AC_ON" -> { updatedStatus = s.copy(acOn = true, acMaxCool = false); msg = "A/C ligado (Demo)" }
            upper == "AC_OFF" -> { updatedStatus = s.copy(acOn = false, acMaxCool = false); msg = "A/C desligado (Demo)" }
            upper == "AC_AUTO_ON" -> { updatedStatus = s.copy(acOn = true, acAutoMode = true); msg = "A/C modo AUTO ativo (Demo)" }
            upper == "AC_MAX_COOL" -> {
                updatedStatus = s.copy(
                    acOn = true,
                    acMaxCool = true,
                    acTargetTempC = 17,
                    acFanLevel = 7,
                    seatVentLevel = 2,
                    seatPassVentLevel = 2,
                    seatHeatLevel = 0,
                    seatPassHeatLevel = 0
                )
                msg = "A/C MAX COOL 17°C + Bancos Vent. 2 (Demo)"
            }
            upper == "AC_CYCLE_INTERNAL" -> { updatedStatus = s.copy(acCycleMode = "INTERNAL"); msg = "Recirculação interna (Demo)" }
            upper == "AC_CYCLE_EXTERNAL" -> { updatedStatus = s.copy(acCycleMode = "EXTERNAL"); msg = "Ar externo (Demo)" }
            upper == "AC_DEFROST_ON" -> { updatedStatus = s.copy(acFrontDefrost = true); msg = "Desembaçador dianteiro ON (Demo)" }
            upper == "AC_DEFROST_OFF" -> { updatedStatus = s.copy(acFrontDefrost = false); msg = "Desembaçador dianteiro OFF (Demo)" }
            upper == "AC_DEFROST_REAR_ON" -> { updatedStatus = s.copy(acRearDefrost = true); msg = "Desembaçador traseiro ON (Demo)" }
            upper == "AC_DEFROST_REAR_OFF" -> { updatedStatus = s.copy(acRearDefrost = false); msg = "Desembaçador traseiro OFF (Demo)" }
            upper == "AC_PURIFIER_ON" -> { updatedStatus = s.copy(acAirPurifier = true); msg = "Purificador PM2.5 ON (Demo)" }
            upper == "AC_PURIFIER_OFF" -> { updatedStatus = s.copy(acAirPurifier = false); msg = "Purificador PM2.5 OFF (Demo)" }
            upper == "AC_SYNC_ON" -> { updatedStatus = s.copy(acDualZone = false, acPassengerTempC = s.acTargetTempC); msg = "Zonas sincronizadas (Demo)" }
            upper.startsWith("AC_TEMP_DRIVER_") -> {
                val t = upper.removePrefix("AC_TEMP_DRIVER_").toIntOrNull()?.coerceIn(17, 33) ?: s.acTargetTempC
                updatedStatus = s.copy(acOn = true, acMaxCool = false, acTargetTempC = t, acPassengerTempC = if (!s.acDualZone) t else s.acPassengerTempC)
                msg = "Temp. Motorista ${if (t <= 17) "LO" else if (t >= 33) "HI" else "${t}°C"} (Demo)"
            }
            upper.startsWith("AC_TEMP_PASSENGER_") -> {
                val t = upper.removePrefix("AC_TEMP_PASSENGER_").toIntOrNull()?.coerceIn(17, 33) ?: s.acPassengerTempC
                updatedStatus = s.copy(acOn = true, acDualZone = true, acPassengerTempC = t)
                msg = "Temp. Passageiro ${if (t <= 17) "LO" else if (t >= 33) "HI" else "${t}°C"} (Demo)"
            }
            upper.startsWith("AC_FAN_") -> {
                val f = upper.removePrefix("AC_FAN_").toIntOrNull()?.coerceIn(0, 7) ?: s.acFanLevel
                updatedStatus = s.copy(acOn = f > 0, acAutoMode = if (f > 0) false else s.acAutoMode, acFanLevel = f)
                msg = if (f == 0) "Ventilador desligado (Demo)" else "Ventilador nível $f (Demo)"
            }
            upper.startsWith("SEAT_VENT_DRIVER_") -> {
                val lvl = upper.removePrefix("SEAT_VENT_DRIVER_").toIntOrNull()?.coerceIn(0, 2) ?: 0
                updatedStatus = s.copy(seatVentLevel = lvl, seatHeatLevel = if (lvl > 0) 0 else s.seatHeatLevel)
                msg = "Ventilação motorista: $lvl (Demo)"
            }
            upper.startsWith("SEAT_HEAT_DRIVER_") -> {
                val lvl = upper.removePrefix("SEAT_HEAT_DRIVER_").toIntOrNull()?.coerceIn(0, 2) ?: 0
                updatedStatus = s.copy(seatHeatLevel = lvl, seatVentLevel = if (lvl > 0) 0 else s.seatVentLevel)
                msg = "Aquecimento motorista: $lvl (Demo)"
            }
            upper.startsWith("SEAT_VENT_PASSENGER_") -> {
                val lvl = upper.removePrefix("SEAT_VENT_PASSENGER_").toIntOrNull()?.coerceIn(0, 2) ?: 0
                updatedStatus = s.copy(seatPassVentLevel = lvl, seatPassHeatLevel = if (lvl > 0) 0 else s.seatPassHeatLevel)
                msg = "Ventilação passageiro: $lvl (Demo)"
            }
            upper.startsWith("SEAT_HEAT_PASSENGER_") -> {
                val lvl = upper.removePrefix("SEAT_HEAT_PASSENGER_").toIntOrNull()?.coerceIn(0, 2) ?: 0
                updatedStatus = s.copy(seatPassHeatLevel = lvl, seatPassVentLevel = if (lvl > 0) 0 else s.seatPassVentLevel)
                msg = "Aquecimento passageiro: $lvl (Demo)"
            }
            upper == "SEAT_ALL_OFF" -> { updatedStatus = s.copy(seatVentLevel = 0, seatHeatLevel = 0, seatPassVentLevel = 0, seatPassHeatLevel = 0); msg = "Bancos desligados (Demo)" }
            upper == "DRIVE_MODE_ECO" -> { updatedStatus = s.copy(driveMode = "Eco"); msg = "Modo Eco ativo (Demo)" }
            upper == "DRIVE_MODE_NORMAL" -> { updatedStatus = s.copy(driveMode = "Normal"); msg = "Modo Normal ativo (Demo)" }
            upper == "DRIVE_MODE_SPORT" -> { updatedStatus = s.copy(driveMode = "Sport"); msg = "Modo Sport ativo (Demo)" }
            upper == "DRIVE_MODE_SNOW" -> { updatedStatus = s.copy(driveMode = "Neve"); msg = "Modo Neve ativo (Demo)" }
            upper == "EV_MODE" -> { updatedStatus = s.copy(evHevMode = "EV"); msg = "Modo EV ativo (Demo)" }
            upper == "HEV_MODE" -> { updatedStatus = s.copy(evHevMode = "HEV"); msg = "Modo HEV ativo (Demo)" }
            upper == "SOC_TARGET_OFF" -> { updatedStatus = s.copy(socTargetPercent = 0); msg = "Meta SoC automática (Demo)" }
            upper == "SOC_TARGET_30" -> { updatedStatus = s.copy(socTargetPercent = 30); msg = "Meta SoC 30% (Demo)" }
            upper == "SOC_TARGET_50" -> { updatedStatus = s.copy(socTargetPercent = 50); msg = "Meta SoC 50% (Demo)" }
            upper == "SOC_TARGET_70" -> { updatedStatus = s.copy(socTargetPercent = 70); msg = "Meta SoC 70% (Demo)" }
            upper == "REGEN_HIGH" -> { updatedStatus = s.copy(highRegen = true); msg = "Regeneração elevada (Demo)" }
            upper == "REGEN_STANDARD" -> { updatedStatus = s.copy(highRegen = false); msg = "Regeneração padrão (Demo)" }
            upper == "STEERING_COMFORT" -> { updatedStatus = s.copy(steeringFeel = "Comfort"); msg = "Direção Conforto (Demo)" }
            upper == "STEERING_SPORT" -> { updatedStatus = s.copy(steeringFeel = "Sport"); msg = "Direção Sport (Demo)" }
            upper == "BRAKE_COMFORT" || upper == "BRAKE_NORMAL" -> { updatedStatus = s.copy(brakeFeel = "Comfort"); msg = "Freio Normal (Demo)" }
            upper == "BRAKE_SPORT" -> { updatedStatus = s.copy(brakeFeel = "Sport"); msg = "Freio Sport (Demo)" }
            upper == "LKA_OFF" -> { updatedStatus = s.copy(laneAssistMode = "Off"); msg = "Assistente de faixa desligado (Demo)" }
            upper == "LANE_ASSIST_WARNING" -> { updatedStatus = s.copy(laneAssistMode = "Avisos"); msg = "Faixa: Avisos LDW (Demo)" }
            upper == "LANE_ASSIST_KEEP" -> { updatedStatus = s.copy(laneAssistMode = "Manutencao"); msg = "Faixa: Manutenção LKA (Demo)" }
            upper == "LANE_ASSIST_NORMAL" -> { updatedStatus = s.copy(laneAssistFeel = "Normal"); msg = "Assistência: Normal (Demo)" }
            upper == "LANE_ASSIST_SPORT" -> { updatedStatus = s.copy(laneAssistFeel = "Sport"); msg = "Assistência: Sport (Demo)" }
            upper == "CAMERA_DASHCAM_ON" -> {
                updatedStatus = s.copy(dashcamRecording = true)
                demoBundle = demoBundle.copy(cameras = demoBundle.cameras.copy(dashcamRecording = true, cameraStatus = "Gravando (Demo)"))
                msg = "Dashcam iniciada (Demo)"
            }
            upper == "CAMERA_DASHCAM_OFF" -> {
                updatedStatus = s.copy(dashcamRecording = false)
                demoBundle = demoBundle.copy(cameras = demoBundle.cameras.copy(dashcamRecording = false, cameraStatus = if (s.sentryArmed) "Sentinela vigiando (Demo)" else "Câmera parada (Demo)"))
                msg = "Dashcam parada (Demo)"
            }
            upper == "CAMERA_SENTRY_ON" -> {
                updatedStatus = s.copy(sentryArmed = true)
                demoBundle = demoBundle.copy(cameras = demoBundle.cameras.copy(sentryArmed = true))
                msg = "Sentinela armado (Demo)"
            }
            upper == "CAMERA_SENTRY_OFF" -> {
                updatedStatus = s.copy(sentryArmed = false)
                demoBundle = demoBundle.copy(cameras = demoBundle.cameras.copy(sentryArmed = false))
                msg = "Sentinela desarmado (Demo)"
            }
            upper == "CAMERA_SAVE_EVENT" -> {
                val newClip = ClipItem("SENTRY_DEMO_${System.currentTimeMillis() % 100000}.mp4", "", 11_200_000L, System.currentTimeMillis(), true)
                val clips = listOf(newClip) + demoBundle.clips
                updatedStatus = s.copy(clipsCount = clips.size)
                demoBundle = demoBundle.copy(clips = clips, cameras = demoBundle.cameras.copy(clipsCount = clips.size))
                msg = "Evento salvo em Sentinela (Demo): ${newClip.name}"
            }
            else -> {
                updatedStatus = s
                msg = "Comando recebido (Demo): $cmd"
            }
        }
        demoBundle = demoBundle.copy(status = updatedStatus.copy(lastActionStatus = msg), syncedAtMs = System.currentTimeMillis())
        return msg
    }

    private fun requireDirectUrl(): String {
        val url = prefs.directCarUrl.trim().trimEnd('/')
        require(url.startsWith("http://", true) || url.startsWith("https://", true)) {
            "Configure a URL direta do carro (ex: http://192.168.0.10:8787 ou https://...)."
        }
        return url
    }

    private fun requireCloudUrl(): String {
        val url = prefs.cloudRelayUrl.trim().trimEnd('/')
        require(url.startsWith("http://", true) || url.startsWith("https://", true)) {
            "Configure a URL da nuvem (Firebase RTDB ou endpoint REST)."
        }
        return url
    }

    private fun executeHttp(method: String, urlStr: String, token: String, jsonBody: String?): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 6000
            readTimeout = 10000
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
            val body = readCappedBytes(stream, MAX_JSON_RESPONSE_BYTES).toString(Charsets.UTF_8)
            code to body
        } finally {
            conn.disconnect()
        }
    }

    private fun executeHttpBytes(urlStr: String, token: String): Pair<Int, ByteArray> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6000
            readTimeout = 10000
            instanceFollowRedirects = false
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-SongPlus-Token", token)
            }
        }
        return try {
            val code = conn.responseCode
            val bytes = if (code in 200..299) {
                readCappedBytes(conn.inputStream, MAX_SNAPSHOT_BYTES)
            } else {
                ByteArray(0)
            }
            code to bytes
        } finally {
            conn.disconnect()
        }
    }

    private fun readCappedBytes(stream: java.io.InputStream?, maxBytes: Int): ByteArray {
        if (stream == null) return ByteArray(0)
        return stream.use { input ->
            val buf = ByteArray(8 * 1024)
            val out = java.io.ByteArrayOutputStream()
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) error("Resposta excedeu limite de segurança ($maxBytes bytes).")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    private fun sanitizeToken(raw: String, token: String): String =
        if (token.isNotBlank()) raw.replace(token, "[REDACTED]") else raw

    /** Fetches an on-demand JPEG frame published separately by the car at `/snapshot` in CLOUD_RELAY mode. */
    suspend fun fetchCloudSnapshotOnly(): Result<ByteArray> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.CLOUD_RELAY -> runCatching {
                val base = requireCloudUrl()
                val token = prefs.apiToken.trim()
                val url = buildCloudEndpointUrl(base, "snapshot", token)
                val (code, body) = executeHttp("GET", url, token, null)
                if (code !in 200..299) error("HTTP $code ao buscar snapshot na nuvem")
                val b64 = JSONObject(body).optString("latestSnapshotBase64", "")
                if (b64.isBlank()) error("Nenhum snapshot publicado ainda em /snapshot.")
                java.util.Base64.getDecoder().decode(b64)
            }
            else -> fetchLiveCameraSnapshot()
        }
    }

    data class ClipExtraMeta(
        val isValidMp4: Boolean = true,
        val hasAudio: Boolean = false,
        val durationMs: Long = 0L
    )

    data class Mp4CheckResult(
        val isValidHeader: Boolean,
        val isPlayable: Boolean,
        val hasFtyp: Boolean,
        val hasMoov: Boolean,
        val hasMdat: Boolean,
        val hasVideo: Boolean = false,
        val hasAudio: Boolean = false,
        val durationMs: Long = 0L,
        val reason: String = ""
    )

    companion object {
        private const val MAX_JSON_RESPONSE_BYTES = 4 * 1024 * 1024 // 4 MB
        private const val MAX_SNAPSHOT_BYTES = 2 * 1024 * 1024 // 2 MB
        private val clipMetaCache = ConcurrentHashMap<String, ClipExtraMeta>()

        fun captureClipExtraMeta(clipsArray: JSONArray?) {
            if (clipsArray == null) return
            for (i in 0 until clipsArray.length()) {
                val obj = clipsArray.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                if (obj.has("isValidMp4") || obj.has("hasAudio") || obj.has("durationMs")) {
                    clipMetaCache[name] = ClipExtraMeta(
                        isValidMp4 = obj.optBoolean("isValidMp4", true),
                        hasAudio = obj.optBoolean("hasAudio", false),
                        durationMs = obj.optLong("durationMs", 0L).coerceAtLeast(0L)
                    )
                }
            }
        }

        fun getClipExtraMeta(name: String): ClipExtraMeta? = clipMetaCache[name.trim()]

        fun isTempOrIncompleteClipName(name: String): Boolean {
            val lower = name.trim().lowercase()
            return lower.isEmpty() || lower.endsWith(".tmp") || lower.endsWith(".part") || !lower.endsWith(".mp4")
        }

        fun formatDurationMs(durationMs: Long): String {
            if (durationMs <= 0L) return ""
            val totalSec = durationMs / 1000L
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
        }

        fun validateMp4File(file: File, requireMoovIfMdatPresent: Boolean = true): Mp4CheckResult {
            if (!file.exists() || !file.isFile) {
                return Mp4CheckResult(false, false, false, false, false, reason = "Arquivo não encontrado")
            }
            val fileLen = file.length()
            if (fileLen < 8L) {
                return Mp4CheckResult(false, false, false, false, false, reason = "Arquivo vazio ou menor que 8 bytes")
            }

            var hasFtyp = false
            var hasMoov = false
            var hasMdat = false
            var hasVideo = false
            var hasAudio = false
            var durationMs = 0L

            runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val hdr = ByteArray(8)
                    val ext = ByteArray(8)
                    var pos = 0L
                    var boxCount = 0
                    while (pos + 8L <= fileLen && boxCount < 512) {
                        boxCount++
                        raf.seek(pos)
                        if (raf.read(hdr) != 8) break
                        val size32 = readUInt32Be(hdr, 0)
                        val type = String(hdr, 4, 4, Charsets.US_ASCII)
                        val headerSize: Long
                        val boxSize: Long
                        when (size32) {
                            1L -> {
                                if (pos + 16L > fileLen || raf.read(ext) != 8) break
                                headerSize = 16L
                                boxSize = readInt64Be(ext, 0)
                            }
                            0L -> {
                                headerSize = 8L
                                boxSize = fileLen - pos
                            }
                            else -> {
                                headerSize = 8L
                                boxSize = size32
                            }
                        }
                        if (type == "ftyp") hasFtyp = true
                        if (type == "mdat") hasMdat = true
                        if (type == "moov") {
                            hasMoov = true
                            val payloadLen = (boxSize - headerSize).coerceAtLeast(0L)
                            if (boxSize >= headerSize && pos + boxSize <= fileLen && payloadLen <= 2L * 1024L * 1024L) {
                                val moovBytes = ByteArray(payloadLen.toInt())
                                raf.seek(pos + headerSize)
                                raf.readFully(moovBytes)
                                val parsed = parseMoovMetadata(moovBytes, 0, moovBytes.size)
                                if (parsed.durationMs > 0L) durationMs = parsed.durationMs
                                if (parsed.hasVideo) hasVideo = true
                                if (parsed.hasAudio) hasAudio = true
                            }
                        }
                        if (boxSize < headerSize || pos + boxSize > fileLen) break
                        pos += boxSize
                    }
                }
            }

            if (!hasFtyp) {
                return Mp4CheckResult(
                    isValidHeader = false,
                    isPlayable = false,
                    hasFtyp = false,
                    hasMoov = hasMoov,
                    hasMdat = hasMdat,
                    reason = "Cabeçalho MP4 (ftyp) ausente"
                )
            }
            if (requireMoovIfMdatPresent && hasMdat && !hasMoov) {
                return Mp4CheckResult(
                    isValidHeader = false,
                    isPlayable = false,
                    hasFtyp = true,
                    hasMoov = false,
                    hasMdat = true,
                    reason = "Índice de vídeo (moov) ausente — gravação incompleta ou interrompida"
                )
            }
            val isPlayable = hasFtyp && hasMoov && hasMdat
            val reason = when {
                isPlayable -> ""
                !hasMoov -> "Índice MP4 (moov) ausente"
                !hasMdat -> "Dados de vídeo (mdat) ausentes"
                else -> "Estrutura MP4 inválida"
            }
            return Mp4CheckResult(
                isValidHeader = true,
                isPlayable = isPlayable,
                hasFtyp = true,
                hasMoov = hasMoov,
                hasMdat = hasMdat,
                hasVideo = hasVideo,
                hasAudio = hasAudio,
                durationMs = durationMs,
                reason = reason
            )
        }

        private data class MoovMeta(
            var durationMs: Long = 0L,
            var hasVideo: Boolean = false,
            var hasAudio: Boolean = false
        )

        private fun parseMoovMetadata(data: ByteArray, start: Int, end: Int): MoovMeta {
            val meta = MoovMeta()
            scanContainer(data, start, end, meta, depth = 0)
            return meta
        }

        private fun scanContainer(data: ByteArray, start: Int, end: Int, meta: MoovMeta, depth: Int) {
            if (depth > 4) return
            var pos = start
            while (pos + 8 <= end) {
                val size32 = readUInt32Be(data, pos)
                val type = String(data, pos + 4, 4, Charsets.US_ASCII)
                val headerSize: Int
                val boxSize: Long
                if (size32 == 1L) {
                    if (pos + 16 > end) break
                    headerSize = 16
                    boxSize = readInt64Be(data, pos + 8)
                } else if (size32 == 0L) {
                    headerSize = 8
                    boxSize = (end - pos).toLong()
                } else {
                    headerSize = 8
                    boxSize = size32
                }
                if (boxSize < headerSize || pos + boxSize > end) break
                val boxEnd = (pos + boxSize).toInt()
                val payloadStart = pos + headerSize
                when (type) {
                    "mvhd" -> {
                        if (payloadStart + 20 <= boxEnd) {
                            val version = data[payloadStart].toInt() and 0xFF
                            if (version == 0 && payloadStart + 20 <= boxEnd) {
                                val timescale = readUInt32Be(data, payloadStart + 12)
                                val duration = readUInt32Be(data, payloadStart + 16)
                                if (timescale > 0L) meta.durationMs = (duration * 1000L) / timescale
                            } else if (version == 1 && payloadStart + 32 <= boxEnd) {
                                val timescale = readUInt32Be(data, payloadStart + 20)
                                val duration = readInt64Be(data, payloadStart + 24)
                                if (timescale > 0L && duration >= 0L) meta.durationMs = (duration * 1000L) / timescale
                            }
                        }
                    }
                    "hdlr" -> {
                        if (payloadStart + 12 <= boxEnd) {
                            val handler = String(data, payloadStart + 8, 4, Charsets.US_ASCII)
                            if (handler == "vide") meta.hasVideo = true
                            if (handler == "soun") meta.hasAudio = true
                        }
                    }
                    "trak", "mdia" -> scanContainer(data, payloadStart, boxEnd, meta, depth + 1)
                }
                pos = boxEnd
            }
        }

        private fun readUInt32Be(bytes: ByteArray, offset: Int): Long =
            ((bytes[offset].toLong() and 0xFFL) shl 24) or
                ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
                ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
                (bytes[offset + 3].toLong() and 0xFFL)

        private fun readInt64Be(bytes: ByteArray, offset: Int): Long {
            var v = 0L
            for (i in 0 until 8) {
                v = (v shl 8) or (bytes[offset + i].toLong() and 0xFFL)
            }
            return v
        }

        fun parseRouteDetailJson(rawJson: String): Pair<RouteSessionItem, List<RoutePointItem>> {
            val obj = JSONObject(rawJson)
            val session = RouteSessionItem.fromJson(obj.getJSONObject("session"))
            val ptsArr = obj.optJSONArray("points") ?: JSONArray()
            val pts = List(ptsArr.length()) { RoutePointItem.fromJson(ptsArr.getJSONObject(it)) }
            return session to pts
        }
    }
}
