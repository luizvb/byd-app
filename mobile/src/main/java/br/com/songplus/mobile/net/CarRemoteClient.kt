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
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/**
 * Unified remote client used by the Android mobile app to talk to the BYD Song Plus DM-i:
 *   - DIRECT_HTTP: connects to the car's embedded WebDashboardServer (LAN, Tailscale, Cloudflare Tunnel)
 *   - CLOUD_RELAY: reads telemetry and queues commands through Firebase RTDB or generic REST relay
 *   - DEMO: mutates an in-memory demo vehicle bundle so every screen and button works offline
 */
class CarRemoteClient(private val prefs: MobilePrefs) {

    @Volatile
    private var demoBundle: CarSyncBundle = DemoDataFactory.buildInitialBundle()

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
                    CarSyncBundle.fromJson(JSONObject(body))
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
                CarSyncBundle.fromJson(JSONObject(trimmed))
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
                if (code !in 200..299) error("HTTP $code ao executar $cleanCmd")
                val obj = runCatching { JSONObject(body) }.getOrNull()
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
                                return@runCatching ackObj.optString("message", "Executado pelo carro: $cleanCmd")
                            }
                        }
                    }
                }
                "Comando enviado à fila da nuvem ($cleanCmd) — o carro executará na próxima sincronização."
            }
        }
    }

    suspend fun controlCamera(mode: String, enabled: Boolean): Result<String> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> {
                val key = "CAMERA_${mode.uppercase()}_${if (enabled) "ON" else "OFF"}"
                Result.success(applyDemoCommand(key))
            }

            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val (code, body) = executeHttp(
                    "POST",
                    "$base/api/cameras/control?mode=${URLEncoder.encode(mode, "UTF-8")}&enabled=$enabled",
                    token,
                    "{}"
                )
                if (code !in 200..299) error("HTTP $code ao controlar câmera")
                JSONObject(body).optString("message", "OK")
            }

            ConnectionMode.CLOUD_RELAY -> {
                val key = "CAMERA_${mode.uppercase()}_${if (enabled) "ON" else "OFF"}"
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

    suspend fun downloadClip(name: String, destFile: File): Result<File> = withContext(Dispatchers.IO) {
        when (prefs.connectionMode) {
            ConnectionMode.DEMO -> Result.failure(UnsupportedOperationException("Modo Demo não possui arquivo MP4 real para download."))
            ConnectionMode.CLOUD_RELAY -> Result.failure(UnsupportedOperationException("Download de MP4 requer conexão Direta/Túnel com o carro."))
            ConnectionMode.DIRECT_HTTP -> runCatching {
                val base = requireDirectUrl()
                val token = prefs.apiToken.trim()
                val url = "$base/api/clips/download?name=${URLEncoder.encode(name, "UTF-8")}"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 30000
                    if (token.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $token")
                        setRequestProperty("X-SongPlus-Token", token)
                    }
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) error("HTTP $code ao baixar clipe")
                    destFile.parentFile?.mkdirs()
                    conn.inputStream.use { input ->
                        destFile.outputStream().use { out -> input.copyTo(out) }
                    }
                    destFile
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
            upper == "AC_MAX_COOL" -> { updatedStatus = s.copy(acOn = true, acMaxCool = true, acTargetTempC = 17, acFanLevel = 7); msg = "A/C MAX COOL 17°C (Demo)" }
            upper == "AC_ECO_ON" -> { updatedStatus = s.copy(acOn = true, acEcoMode = true); msg = "A/C modo Eco (Demo)" }
            upper == "AC_ECO_OFF" -> { updatedStatus = s.copy(acEcoMode = false); msg = "A/C Eco desligado (Demo)" }
            upper == "AC_CYCLE_INTERNAL" -> { updatedStatus = s.copy(acCycleMode = "INTERNAL"); msg = "Recirculação interna (Demo)" }
            upper == "AC_CYCLE_EXTERNAL" -> { updatedStatus = s.copy(acCycleMode = "EXTERNAL"); msg = "Ar externo (Demo)" }
            upper == "AC_DEFROST_ON" -> { updatedStatus = s.copy(acFrontDefrost = true); msg = "Desembaçador dianteiro ON (Demo)" }
            upper == "AC_DEFROST_OFF" -> { updatedStatus = s.copy(acFrontDefrost = false); msg = "Desembaçador dianteiro OFF (Demo)" }
            upper == "AC_DEFROST_REAR_ON" -> { updatedStatus = s.copy(acRearDefrost = true); msg = "Desembaçador traseiro ON (Demo)" }
            upper == "AC_DEFROST_REAR_OFF" -> { updatedStatus = s.copy(acRearDefrost = false); msg = "Desembaçador traseiro OFF (Demo)" }
            upper == "AC_PURIFIER_ON" -> { updatedStatus = s.copy(acAirPurifier = true); msg = "Purificador PM2.5 ON (Demo)" }
            upper == "AC_PURIFIER_OFF" -> { updatedStatus = s.copy(acAirPurifier = false); msg = "Purificador PM2.5 OFF (Demo)" }
            upper == "AC_ANION_ON" -> { updatedStatus = s.copy(acAnion = true); msg = "Ionizador ON (Demo)" }
            upper == "AC_ANION_OFF" -> { updatedStatus = s.copy(acAnion = false); msg = "Ionizador OFF (Demo)" }
            upper == "AC_SYNC_ON" -> { updatedStatus = s.copy(acDualZone = false, acPassengerTempC = s.acTargetTempC); msg = "Zonas sincronizadas (Demo)" }
            upper.startsWith("AC_TEMP_DRIVER_") -> {
                val t = upper.removePrefix("AC_TEMP_DRIVER_").toIntOrNull()?.coerceIn(17, 30) ?: s.acTargetTempC
                updatedStatus = s.copy(acOn = true, acMaxCool = false, acTargetTempC = t, acPassengerTempC = if (!s.acDualZone) t else s.acPassengerTempC)
                msg = "Temp. Motorista ${t}°C (Demo)"
            }
            upper.startsWith("AC_TEMP_PASSENGER_") -> {
                val t = upper.removePrefix("AC_TEMP_PASSENGER_").toIntOrNull()?.coerceIn(17, 30) ?: s.acPassengerTempC
                updatedStatus = s.copy(acOn = true, acDualZone = true, acPassengerTempC = t)
                msg = "Temp. Passageiro ${t}°C (Demo)"
            }
            upper.startsWith("AC_FAN_") -> {
                val f = upper.removePrefix("AC_FAN_").toIntOrNull()?.coerceIn(1, 7) ?: s.acFanLevel
                updatedStatus = s.copy(acOn = true, acAutoMode = false, acFanLevel = f)
                msg = "Ventilador nível $f (Demo)"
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

    private fun executeHttpBytes(urlStr: String, token: String): Pair<Int, ByteArray> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6000
            readTimeout = 10000
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-SongPlus-Token", token)
            }
        }
        return try {
            val code = conn.responseCode
            val bytes = if (code in 200..299) conn.inputStream.use { it.readBytes() } else ByteArray(0)
            code to bytes
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        fun parseRouteDetailJson(rawJson: String): Pair<RouteSessionItem, List<RoutePointItem>> {
            val obj = JSONObject(rawJson)
            val session = RouteSessionItem.fromJson(obj.getJSONObject("session"))
            val ptsArr = obj.optJSONArray("points") ?: JSONArray()
            val pts = List(ptsArr.length()) { RoutePointItem.fromJson(ptsArr.getJSONObject(it)) }
            return session to pts
        }
    }
}
