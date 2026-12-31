package br.com.songplus.companion.mcp

import br.com.songplus.companion.ai.ProactiveTripAdvisor
import br.com.songplus.companion.audio.BassBoostEqualizerManager
import br.com.songplus.companion.automation.AcCycleMode
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.SeatPosition
import br.com.songplus.companion.automation.SongPlus2024Capabilities
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.camera.DashcamCaptureEngine
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.connected.CarSyncPayloadBuilder
import br.com.songplus.companion.data.AutonomyHistoryRepository
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.service.WazeRouteInfo
import br.com.songplus.companion.service.WazeRouteMonitor
import br.com.songplus.companion.split.FreeformSplitManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Registers the 21 canonical MCP tools and 3 read-only MCP resources for
 * BYD Song Plus DM-i 2024 (Brasil · 18.3 kWh Blade · DiLink 3.0 13.1.32.2608).
 *
 * Strictly mirrors [SongPlus2024Capabilities] — unsupported hardware features
 * (wind direction, rear seat heat/vent, seat memory M1/M2, anion/ionizer, A/C Eco,
 * DMS, CPD, dual-OS cluster, DC charging) are intentionally excluded.
 */
object SongPlusMcpTools {

    const val CANONICAL_TOOL_COUNT = 21

    private val DISPLAY_LABELS_PT: Map<String, String> = mapOf(
        "vehicle_get_status" to "Status",
        "vehicle_get_capabilities" to "Capacidades",
        "vehicle_get_autonomy_history" to "Autonomia",
        "vehicle_get_trips_and_charges" to "Viagens/Recargas",
        "vehicle_list_routes" to "Rotas GPS",
        "vehicle_get_camera_status" to "Câmeras",
        "vehicle_get_diagnostics" to "Diagnóstico",
        "climate_control" to "Clima",
        "seats_control" to "Bancos",
        "windows_control" to "Vidros",
        "sunroof_control" to "Teto solar",
        "body_access_control" to "Travas/Malas",
        "driving_settings" to "Condução",
        "adas_control" to "ADAS",
        "camera_sentry_control" to "Dashcam",
        "audio_eq_control" to "Áudio/EQ",
        "split_screen_launch" to "Split",
        "waze_navigate" to "Waze",
        "youtube_search_music" to "YouTube",
        "waze_get_trip_briefing" to "Rota + Autonomia",
        "profile_apply" to "Perfil",
        "proactive_trip_mode" to "Modo proativo",
        "end_conversation" to "Encerrar"
    )

    fun displayLabelFor(toolName: String, registeredTools: List<McpToolDefinition> = emptyList()): String {
        registeredTools.firstOrNull { it.name == toolName }?.displayLabelPt?.takeIf { it.isNotBlank() }?.let { return it }
        DISPLAY_LABELS_PT[toolName]?.let { return it }
        return toolName.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
    }

    fun registerAll(
        server: VehicleMcpServer,
        stateStore: VehicleStateStore,
        vehicleController: BydVehicleController,
        autonomyRepo: AutonomyHistoryRepository? = null,
        tripRepo: TripAndBatteryRepository? = null,
        routeRepo: RouteRepository? = null,
        dashcamManager: DashcamSentryManager? = null,
        dashcamEngine: DashcamCaptureEngine? = null,
        audioManager: BassBoostEqualizerManager? = null,
        splitManager: FreeformSplitManager? = null,
        splitPresetRepo: SplitPresetRepository? = null,
        onCameraControl: (suspend (String, Boolean) -> String)? = null,
        onSaveCameraEvent: (() -> String)? = null,
        onRefreshTelemetry: (suspend () -> Unit)? = null,
        onNavigateWaze: (suspend (query: String?, lat: Double?, lon: Double?, navigate: Boolean) -> McpToolResult)? = null,
        onSearchYouTubeMusic: (suspend (query: String, app: String, autoplay: Boolean) -> McpToolResult)? = null,
        routeInfoProvider: () -> WazeRouteInfo? = { WazeRouteMonitor.getEffectiveRoute() },
        diagnosticsProvider: (() -> JSONObject)? = null,
        onApplyProfile: (suspend (String) -> McpToolResult)? = null
    ) {
        server.registerTools(
            listOf(
                // --- 1. vehicle_get_status ---
                McpToolDefinition(
                    name = "vehicle_get_status",
                    description = "Retorna a telemetria atual do Song Plus DM-i 2024: SoC %, autonomia EV/combustível/total, tanque %, potência (kW), bateria 12V, TPMS das 4 rodas (bar/PSI), temperaturas, marcha, travas, vidros, teto solar, cortina, porta-malas, clima, bancos dianteiros, modo de condução, ADAS e câmeras.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "refresh" to boolProp("Se true, força leitura rápida via CAN/ADB antes de responder.")
                        )
                    ),
                    annotations = McpToolAnnotations(readOnlyHint = true, idempotentHint = true),
                    handler = { args ->
                        if (args.optBoolean("refresh", false)) {
                            runCatching { onRefreshTelemetry?.invoke() }
                        }
                        val snap = stateStore.current
                        val data = snap.toJson().apply {
                            put("tpmsBar", JSONArray(snap.tpmsBar.map { it.toDouble() }))
                            put("battery12vHealth", snap.battery12vHealthLabel())
                        }
                        val summary = "SoC ${snap.socPercent}% · EV ${snap.evRangeKm} km · Total ${snap.totalRangeKm} km · " +
                            "Marcha ${snap.gear} · ${snap.outsideTempC}°C ext. · A/C ${snap.climateShortLabel()}"
                        McpToolResult.ok(summary, data)
                    }
                ),

                // --- 2. vehicle_get_capabilities ---
                McpToolDefinition(
                    name = "vehicle_get_capabilities",
                    description = "Lista exatamente quais recursos o BYD Song Plus DM-i 2024 (Brasil) suporta e quais NÃO existem nesta versão (ex.: sem bancos traseiros aquecidos, sem memória M1/M2, sem ionizador, sem recarga DC).",
                    inputSchema = objSchema(),
                    annotations = McpToolAnnotations(readOnlyHint = true, idempotentHint = true),
                    handler = {
                        val supported = JSONArray()
                        SongPlus2024Capabilities.supportedCapabilities.forEach { cap ->
                            supported.put(
                                JSONObject().apply {
                                    put("id", cap.id)
                                    put("name", cap.namePt)
                                    put("category", cap.category.labelPt)
                                    put("status", cap.status.labelPt)
                                }
                            )
                        }
                        val unsupported = JSONArray()
                        SongPlus2024Capabilities.unsupportedFeatures.forEach { uf ->
                            unsupported.put(
                                JSONObject().apply {
                                    put("name", uf.namePt)
                                    put("reason", uf.reason)
                                }
                            )
                        }
                        McpToolResult.ok(
                            summary = "${SongPlus2024Capabilities.supportedCapabilities.size} grupos suportados, ${SongPlus2024Capabilities.unsupportedFeatures.size} não suportados.",
                            data = JSONObject().apply {
                                put("model", SongPlus2024Capabilities.VEHICLE_MODEL)
                                put("supported", supported)
                                put("unsupported", unsupported)
                            }
                        )
                    }
                ),

                // --- 3. vehicle_get_autonomy_history ---
                McpToolDefinition(
                    name = "vehicle_get_autonomy_history",
                    description = "Consulta amostras recentes do histórico de autonomia, SoC %, km/L e bateria 12V.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "limit" to intProp("Quantidade máxima de amostras (1 a 50). Padrão: 10.", 1, 50),
                            "sinceHours" to intProp("Filtrar pelas últimas N horas (1 a 720).", 1, 720)
                        )
                    ),
                    annotations = McpToolAnnotations(readOnlyHint = true, idempotentHint = true),
                    handler = { args ->
                        val repo = autonomyRepo
                            ?: return@McpToolDefinition McpToolResult.error("Histórico de autonomia indisponível.", "UNAVAILABLE")
                        val limit = args.optInt("limit", 10).coerceIn(1, 50)
                        val sinceMs = if (args.has("sinceHours")) {
                            System.currentTimeMillis() - (args.optInt("sinceHours", 24).coerceIn(1, 720) * 3_600_000L)
                        } else {
                            null
                        }
                        val json = JSONObject(repo.exportJson(limit = limit, sinceMs = sinceMs))
                        val count = json.optJSONArray("samples")?.length() ?: 0
                        McpToolResult.ok("$count amostra(s) de autonomia retornada(s).", json)
                    }
                ),

                // --- 4. vehicle_get_trips_and_charges ---
                McpToolDefinition(
                    name = "vehicle_get_trips_and_charges",
                    description = "Retorna resumo acumulado e as últimas viagens e recargas AC (até 6,6 kW), incluindo economia estimada em BRL e SOH estimado.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "limit" to intProp("Quantidade de viagens/recargas recentes (1 a 20). Padrão: 5.", 1, 20)
                        )
                    ),
                    annotations = McpToolAnnotations(readOnlyHint = true, idempotentHint = true),
                    handler = { args ->
                        val repo = tripRepo
                            ?: return@McpToolDefinition McpToolResult.error("Histórico de viagens indisponível.", "UNAVAILABLE")
                        val limit = args.optInt("limit", 5).coerceIn(1, 20)
                        val totals = repo.getTotals()
                        val tripsArr = JSONArray()
                        repo.loadTrips().take(limit).forEach { tripsArr.put(it.toJson()) }
                        val chargesArr = JSONArray()
                        repo.loadCharges().take(limit).forEach { chargesArr.put(it.toJson()) }
                        val data = JSONObject().apply {
                            put("totals", totals.toJson())
                            put("recentTrips", tripsArr)
                            put("recentCharges", chargesArr)
                            repo.getLastSohPercent()?.let { put("estimatedSohPercent", it.toDouble()) }
                        }
                        McpToolResult.ok(
                            "${totals.tripCount} viagem(ns), ${totals.chargeCount} recarga(s) AC registradas.",
                            data
                        )
                    }
                ),

                // --- 5. vehicle_list_routes ---
                McpToolDefinition(
                    name = "vehicle_list_routes",
                    description = "Lista as rotas GPS gravadas recentemente (distância, duração e ganho de elevação).",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "limit" to intProp("Quantidade máxima de rotas (1 a 20). Padrão: 5.", 1, 20)
                        )
                    ),
                    annotations = McpToolAnnotations(readOnlyHint = true, idempotentHint = true),
                    handler = { args ->
                        val repo = routeRepo
                            ?: return@McpToolDefinition McpToolResult.error("Repositório de rotas indisponível.", "UNAVAILABLE")
                        val limit = args.optInt("limit", 5).coerceIn(1, 20)
                        val sessions = repo.listSessions().take(limit)
                        val arr = JSONArray()
                        sessions.forEach { arr.put(it.toJson()) }
                        McpToolResult.ok("${sessions.size} rota(s) encontrada(s).", JSONObject().put("routes", arr))
                    }
                ),

                // --- 6. vehicle_get_camera_status ---
                McpToolDefinition(
                    name = "vehicle_get_camera_status",
                    description = "Consulta o status da Dashcam, modo Sentinela, quantidade de clipes salvos e armazenamento ocupado.",
                    inputSchema = objSchema(),
                    annotations = McpToolAnnotations(readOnlyHint = true, idempotentHint = true),
                    handler = {
                        val dm = dashcamManager
                            ?: return@McpToolDefinition McpToolResult.error("Módulo de câmeras indisponível.", "UNAVAILABLE")
                        val info = CarSyncPayloadBuilder.buildCameraOverviewJson(dm, dashcamEngine, stateStore)
                        val summary = "Dashcam: ${if (info.optBoolean("dashcamRecording")) "gravando" else "parada"} · " +
                            "Sentinela: ${if (info.optBoolean("sentryArmed")) "armado" else "desarmado"} · " +
                            "${info.optInt("clipsCount")} clipe(s)."
                        McpToolResult.ok(summary, info)
                    }
                ),

                // --- 7. climate_control ---
                McpToolDefinition(
                    name = "climate_control",
                    description = "Controla o ar-condicionado digital Dual Zone do Song Plus DM-i 2024. Não suporta direção de fluxo de ar, ionizador nem botão A/C Eco.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "power" to boolProp("Ligar (true) ou desligar (false) o A/C."),
                            "autoMode" to boolProp("Ativar (true) ou desativar (false) modo AUTO."),
                            "compressor" to boolProp("Ligar/desligar compressor A/C."),
                            "maxCool" to boolProp("Ativar/desativar Max Cool (gelar rápido)."),
                            "dualZone" to boolProp("true = zonas independentes (DUAL), false = sincronizado (SYNC)."),
                            "driverTempC" to intProp("Temperatura do motorista em °C (17 a 33).", ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C),
                            "passengerTempC" to intProp("Temperatura do passageiro em °C (17 a 33).", ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C),
                            "fanLevel" to intProp("Nível do ventilador (0 a 7).", 0, ClimateCommand.MAX_FAN_LEVEL),
                            "cycleMode" to enumProp("Circulação do ar.", listOf("INTERNAL", "EXTERNAL")),
                            "frontDefrost" to boolProp("Ligar/desligar desembaçador dianteiro."),
                            "rearDefrost" to boolProp("Ligar/desligar desembaçador traseiro."),
                            "airPurifier" to boolProp("Ligar/desligar purificador PM2.5.")
                        )
                    ),
                    annotations = McpToolAnnotations(idempotentHint = true),
                    handler = { args ->
                        val commands = mutableListOf<ClimateCommand>()
                        if (args.has("power")) commands.add(ClimateCommand.SetAcPower(args.getBoolean("power")))
                        if (args.has("autoMode")) commands.add(ClimateCommand.SetAutoMode(args.getBoolean("autoMode")))
                        if (args.has("compressor")) commands.add(ClimateCommand.SetCompressor(args.getBoolean("compressor")))
                        if (args.has("maxCool")) commands.add(ClimateCommand.SetMaxCool(args.getBoolean("maxCool")))
                        if (args.has("dualZone")) commands.add(ClimateCommand.SetDualZone(args.getBoolean("dualZone")))
                        if (args.has("driverTempC")) commands.add(ClimateCommand.SetDriverTemp(args.getInt("driverTempC")))
                        if (args.has("passengerTempC")) commands.add(ClimateCommand.SetPassengerTemp(args.getInt("passengerTempC")))
                        if (args.has("fanLevel")) commands.add(ClimateCommand.SetFanLevel(args.getInt("fanLevel")))
                        if (args.has("cycleMode")) {
                            val raw = args.optString("cycleMode", "").uppercase()
                            val mode = AcCycleMode.entries.firstOrNull { it.name == raw }
                                ?: return@McpToolDefinition McpToolResult.error("cycleMode inválido: '$raw'. Use INTERNAL ou EXTERNAL.", "INVALID_ARGS")
                            commands.add(ClimateCommand.SetCycleMode(mode))
                        }
                        if (args.has("frontDefrost")) commands.add(ClimateCommand.SetFrontDefrost(args.getBoolean("frontDefrost")))
                        if (args.has("rearDefrost")) commands.add(ClimateCommand.SetRearDefrost(args.getBoolean("rearDefrost")))
                        if (args.has("airPurifier")) commands.add(ClimateCommand.SetAirPurifier(args.getBoolean("airPurifier")))

                        if (commands.isEmpty()) {
                            return@McpToolDefinition McpToolResult.error("Informe ao menos um parâmetro de clima.", "INVALID_ARGS")
                        }
                        val reports = commands.map { vehicleController.executeClimateCommand(it) }
                        val allOk = reports.all { it.success }
                        val combined = reports.joinToString("; ") { it.summary }
                        if (allOk) McpToolResult.ok(combined, stateStore.current.toJson())
                        else McpToolResult.error(combined, "CLIMATE_FAILED")
                    }
                ),

                // --- 8. seats_control ---
                McpToolDefinition(
                    name = "seats_control",
                    description = "Controla ventilação e aquecimento dos bancos DIANTEIROS (motorista e passageiro, níveis 0=desligado, 1=baixo, 2=alto). O Song Plus DM-i 2024 Brasil não possui bancos traseiros climatizados nem memória M1/M2.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "driverVent" to intProp("Ventilação motorista (0–2).", 0, 2),
                            "driverHeat" to intProp("Aquecimento motorista (0–2).", 0, 2),
                            "passengerVent" to intProp("Ventilação passageiro (0–2).", 0, 2),
                            "passengerHeat" to intProp("Aquecimento passageiro (0–2).", 0, 2),
                            "allOff" to boolProp("Se true, desliga ventilação e aquecimento de ambos os bancos dianteiros.")
                        )
                    ),
                    annotations = McpToolAnnotations(idempotentHint = true),
                    handler = { args ->
                        val commands = mutableListOf<ClimateCommand>()
                        if (args.optBoolean("allOff", false)) {
                            commands.add(ClimateCommand.TurnOffAllSeats)
                        } else {
                            if (args.has("driverVent")) commands.add(ClimateCommand.SetSeatVent(SeatPosition.DRIVER, args.getInt("driverVent")))
                            if (args.has("driverHeat")) commands.add(ClimateCommand.SetSeatHeat(SeatPosition.DRIVER, args.getInt("driverHeat")))
                            if (args.has("passengerVent")) commands.add(ClimateCommand.SetSeatVent(SeatPosition.PASSENGER, args.getInt("passengerVent")))
                            if (args.has("passengerHeat")) commands.add(ClimateCommand.SetSeatHeat(SeatPosition.PASSENGER, args.getInt("passengerHeat")))
                        }
                        if (commands.isEmpty()) {
                            return@McpToolDefinition McpToolResult.error("Informe ao menos um ajuste de banco dianteiro.", "INVALID_ARGS")
                        }
                        val reports = commands.map { vehicleController.executeClimateCommand(it) }
                        val allOk = reports.all { it.success }
                        val combined = reports.joinToString("; ") { it.summary }
                        if (allOk) McpToolResult.ok(combined)
                        else McpToolResult.error(combined, "SEATS_FAILED")
                    }
                ),

                // --- 9. windows_control ---
                McpToolDefinition(
                    name = "windows_control",
                    description = "Controla os 4 vidros elétricos (abrir todos, fresta 15%, fechar todos ou alternar FL/FR/RL/RR).",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "action" to enumProp(
                                "Ação nos vidros.",
                                listOf("open_all", "vent_15", "close_all", "toggle_fl", "toggle_fr", "toggle_rl", "toggle_rr")
                            )
                        ),
                        required = listOf("action")
                    ),
                    handler = { args ->
                        val act = when (args.optString("action").lowercase()) {
                            "open_all" -> VehicleAction.WINDOWS_OPEN_ALL
                            "vent_15" -> VehicleAction.WINDOWS_VENT
                            "close_all" -> VehicleAction.WINDOWS_CLOSE_ALL
                            "toggle_fl" -> VehicleAction.WINDOW_FL_TOGGLE
                            "toggle_fr" -> VehicleAction.WINDOW_FR_TOGGLE
                            "toggle_rl" -> VehicleAction.WINDOW_RL_TOGGLE
                            "toggle_rr" -> VehicleAction.WINDOW_RR_TOGGLE
                            else -> return@McpToolDefinition McpToolResult.error("Ação de vidro inválida.", "INVALID_ARGS")
                        }
                        val report = vehicleController.executeAction(act)
                        if (report.success) McpToolResult.ok(report.summary) else McpToolResult.error(report.summary, "ACTION_FAILED")
                    }
                ),

                // --- 10. sunroof_control ---
                McpToolDefinition(
                    name = "sunroof_control",
                    description = "Controla o teto solar panorâmico e a cortina elétrica.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "sunroof" to enumProp("Ação do teto solar.", listOf("open", "tilt", "close")),
                            "sunshade" to enumProp("Ação da cortina elétrica.", listOf("open", "close"))
                        )
                    ),
                    handler = { args ->
                        val actions = mutableListOf<VehicleAction>()
                        when (args.optString("sunroof", "").lowercase()) {
                            "open" -> actions.add(VehicleAction.SUNROOF_OPEN)
                            "tilt" -> actions.add(VehicleAction.SUNROOF_TILT)
                            "close" -> actions.add(VehicleAction.SUNROOF_CLOSE)
                            "" -> Unit
                            else -> return@McpToolDefinition McpToolResult.error("Valor inválido para 'sunroof'.", "INVALID_ARGS")
                        }
                        when (args.optString("sunshade", "").lowercase()) {
                            "open" -> actions.add(VehicleAction.SUNSHADE_OPEN)
                            "close" -> actions.add(VehicleAction.SUNSHADE_CLOSE)
                            "" -> Unit
                            else -> return@McpToolDefinition McpToolResult.error("Valor inválido para 'sunshade'.", "INVALID_ARGS")
                        }
                        if (actions.isEmpty()) {
                            return@McpToolDefinition McpToolResult.error("Informe 'sunroof' e/ou 'sunshade'.", "INVALID_ARGS")
                        }
                        val reports = actions.map { vehicleController.executeAction(it) }
                        val combined = reports.joinToString("; ") { it.summary }
                        if (reports.all { it.success }) McpToolResult.ok(combined)
                        else McpToolResult.error(combined, "ACTION_FAILED")
                    }
                ),

                // --- 11. body_access_control ---
                McpToolDefinition(
                    name = "body_access_control",
                    description = "Controla travas das portas, porta-malas elétrico e localizar veículo (faróis/buzina). Destravar portas e abrir/fechar porta-malas exigem veículo em P (Park) e confirmação explícita.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "action" to enumProp(
                                "Ação desejada.",
                                listOf("lock_doors", "unlock_doors", "toggle_trunk", "flash_lights_horn")
                            ),
                            "confirmed" to boolProp("Defina true apenas após o motorista confirmar explicitamente destravar as portas ou acionar o porta-malas.")
                        ),
                        required = listOf("action")
                    ),
                    annotations = McpToolAnnotations(destructiveHint = true),
                    requiresParkForArgs = { args ->
                        when (args.optString("action").lowercase()) {
                            "toggle_trunk" -> "abrir ou fechar o porta-malas elétrico"
                            "unlock_doors" -> "destravar todas as portas"
                            else -> null
                        }
                    },
                    confirmationPromptForArgs = { args ->
                        when (args.optString("action").lowercase()) {
                            "unlock_doors" -> "Confirma destravar todas as portas do veículo?"
                            "toggle_trunk" -> "Confirma abrir ou fechar o porta-malas elétrico?"
                            else -> null
                        }
                    },
                    handler = { args ->
                        val act = when (args.optString("action").lowercase()) {
                            "lock_doors" -> VehicleAction.DOORS_LOCK
                            "unlock_doors" -> VehicleAction.DOORS_UNLOCK
                            "toggle_trunk" -> VehicleAction.TRUNK_TOGGLE
                            "flash_lights_horn" -> VehicleAction.LIGHTS_FLASH_HORN
                            else -> return@McpToolDefinition McpToolResult.error("Ação inválida.", "INVALID_ARGS")
                        }
                        val report = vehicleController.executeAction(act)
                        if (report.success) McpToolResult.ok(report.summary) else McpToolResult.error(report.summary, "ACTION_FAILED")
                    }
                ),

                // --- 12. driving_settings ---
                McpToolDefinition(
                    name = "driving_settings",
                    description = "Ajusta modo de condução, modo híbrido EV/HEV, meta de SoC (Save Battery), freio regenerativo, direção C-EPS e sensação do freio IPB.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "driveMode" to enumProp("Modo de condução.", listOf("Eco", "Normal", "Sport", "Neve")),
                            "energyMode" to enumProp("Modo híbrido.", listOf("EV", "HEV")),
                            "socTargetPercent" to enumProp("Meta de SoC (Save Battery).", listOf("0", "30", "50", "70")),
                            "regen" to enumProp("Intensidade do freio regenerativo.", listOf("Standard", "High")),
                            "steering" to enumProp("Sensação da direção elétrica C-EPS.", listOf("Comfort", "Sport")),
                            "brake" to enumProp("Sensação do freio IPB.", listOf("Normal", "Sport"))
                        )
                    ),
                    annotations = McpToolAnnotations(idempotentHint = true),
                    handler = { args ->
                        val actions = mutableListOf<VehicleAction>()
                        when (args.optString("driveMode", "").lowercase()) {
                            "eco" -> actions.add(VehicleAction.DRIVE_MODE_ECO)
                            "normal" -> actions.add(VehicleAction.DRIVE_MODE_NORMAL)
                            "sport" -> actions.add(VehicleAction.DRIVE_MODE_SPORT)
                            "neve", "snow" -> actions.add(VehicleAction.DRIVE_MODE_SNOW)
                        }
                        when (args.optString("energyMode", "").uppercase()) {
                            "EV" -> actions.add(VehicleAction.EV_MODE)
                            "HEV" -> actions.add(VehicleAction.HEV_MODE)
                        }
                        if (args.has("socTargetPercent")) {
                            when (args.optString("socTargetPercent").trim()) {
                                "0" -> actions.add(VehicleAction.SOC_TARGET_OFF)
                                "30" -> actions.add(VehicleAction.SOC_TARGET_30)
                                "50" -> actions.add(VehicleAction.SOC_TARGET_50)
                                "70" -> actions.add(VehicleAction.SOC_TARGET_70)
                            }
                        }
                        when (args.optString("regen", "").lowercase()) {
                            "standard", "padrao", "padrão" -> actions.add(VehicleAction.REGEN_STANDARD)
                            "high", "elevado", "alto" -> actions.add(VehicleAction.REGEN_HIGH)
                        }
                        when (args.optString("steering", "").lowercase()) {
                            "comfort", "conforto" -> actions.add(VehicleAction.STEERING_COMFORT)
                            "sport", "desportivo" -> actions.add(VehicleAction.STEERING_SPORT)
                        }
                        when (args.optString("brake", "").lowercase()) {
                            "normal", "comfort", "conforto" -> actions.add(VehicleAction.BRAKE_COMFORT)
                            "sport", "esportivo" -> actions.add(VehicleAction.BRAKE_SPORT)
                        }
                        if (actions.isEmpty()) {
                            return@McpToolDefinition McpToolResult.error("Informe ao menos um ajuste de condução.", "INVALID_ARGS")
                        }
                        val reports = actions.map { vehicleController.executeAction(it) }
                        val combined = reports.joinToString("; ") { it.summary }
                        if (reports.all { it.success }) McpToolResult.ok(combined)
                        else McpToolResult.error(combined, "ACTION_FAILED")
                    }
                ),

                // --- 13. adas_control ---
                McpToolDefinition(
                    name = "adas_control",
                    description = "Configura assistente de faixa (Off/Warning/Keep), sensibilidade (Normal/Sport) e desativação de alerta de limite de velocidade (SLW).",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "laneAssistMode" to enumProp("Modo do assistente de faixa.", listOf("Off", "Warning", "Keep")),
                            "laneAssistFeel" to enumProp("Sensibilidade da faixa.", listOf("Normal", "Sport")),
                            "disableSpeedLimitAlert" to boolProp("Se true, desliga o alerta de limite de velocidade (SLW).")
                        )
                    ),
                    handler = { args ->
                        val actions = mutableListOf<VehicleAction>()
                        when (args.optString("laneAssistMode", "").lowercase()) {
                            "off" -> actions.add(VehicleAction.LKA_OFF)
                            "warning", "avisos" -> actions.add(VehicleAction.LANE_ASSIST_WARNING)
                            "keep", "manutencao", "manutenção" -> actions.add(VehicleAction.LANE_ASSIST_KEEP)
                        }
                        when (args.optString("laneAssistFeel", "").lowercase()) {
                            "normal" -> actions.add(VehicleAction.LANE_ASSIST_NORMAL)
                            "sport" -> actions.add(VehicleAction.LANE_ASSIST_SPORT)
                        }
                        if (args.optBoolean("disableSpeedLimitAlert", false)) {
                            actions.add(VehicleAction.SPEED_LIMIT_OFF)
                        }
                        if (actions.isEmpty()) {
                            return@McpToolDefinition McpToolResult.error("Informe ao menos um ajuste ADAS.", "INVALID_ARGS")
                        }
                        val reports = actions.map { vehicleController.executeAction(it) }
                        val combined = reports.joinToString("; ") { it.summary }
                        if (reports.all { it.success }) McpToolResult.ok(combined)
                        else McpToolResult.error(combined, "ACTION_FAILED")
                    }
                ),

                // --- 14. camera_sentry_control ---
                McpToolDefinition(
                    name = "camera_sentry_control",
                    description = "Liga/desliga gravação da Dashcam, arma/desarma o modo Sentinela ou salva/protege imediatamente um clipe de evento.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "dashcamEnabled" to boolProp("Ligar/desligar gravação da dashcam."),
                            "sentryEnabled" to boolProp("Armar/desarmar modo sentinela."),
                            "saveEventClip" to boolProp("Se true, protege imediatamente o clipe atual como evento.")
                        )
                    ),
                    handler = { args ->
                        val msgs = mutableListOf<String>()
                        val camHandler = onCameraControl
                        if (args.has("dashcamEnabled")) {
                            if (camHandler == null) {
                                return@McpToolDefinition McpToolResult.error("Controle de câmera indisponível.", "UNAVAILABLE")
                            }
                            msgs.add(camHandler("dashcam", args.getBoolean("dashcamEnabled")))
                        }
                        if (args.has("sentryEnabled")) {
                            if (camHandler == null) {
                                return@McpToolDefinition McpToolResult.error("Controle de sentinela indisponível.", "UNAVAILABLE")
                            }
                            msgs.add(camHandler("sentry", args.getBoolean("sentryEnabled")))
                        }
                        if (args.optBoolean("saveEventClip", false)) {
                            val saveHandler = onSaveCameraEvent
                                ?: return@McpToolDefinition McpToolResult.error("Proteção de evento indisponível.", "UNAVAILABLE")
                            msgs.add(saveHandler())
                        }
                        if (msgs.isEmpty()) {
                            return@McpToolDefinition McpToolResult.error("Informe ao menos um comando de câmera.", "INVALID_ARGS")
                        }
                        McpToolResult.ok(msgs.joinToString("; "))
                    }
                ),

                // --- 15. audio_eq_control ---
                McpToolDefinition(
                    name = "audio_eq_control",
                    description = "Controla o Bass Booster e Equalizador DSP global de 10 bandas da central multimídia.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "enabled" to boolProp("Ativar/desativar o equalizador e Bass Booster."),
                            "bassStrength" to intProp("Força do Bass Boost (0 a 1000).", 0, 1000),
                            "loudnessGainMb" to intProp("Ganho de loudness em millibels (0 a 1000).", 0, 1000),
                            "preset" to enumProp("Preset de equalização.", listOf("Flat", "Bass", "Vocal", "Rock", "Electronic"))
                        )
                    ),
                    annotations = McpToolAnnotations(idempotentHint = true),
                    handler = { args ->
                        val am = audioManager
                            ?: return@McpToolDefinition McpToolResult.error("Módulo de áudio indisponível.", "UNAVAILABLE")
                        val changes = mutableListOf<String>()
                        if (args.has("enabled")) {
                            val on = args.getBoolean("enabled")
                            am.setEnabled(on)
                            changes.add(if (on) "EQ/Bass ativado" else "EQ/Bass desativado")
                        }
                        if (args.has("bassStrength")) {
                            val s = args.getInt("bassStrength").coerceIn(0, 1000)
                            am.setBassStrength(s)
                            changes.add("Bass em ${s / 10}%")
                        }
                        if (args.has("loudnessGainMb")) {
                            val g = args.getInt("loudnessGainMb").coerceIn(0, 1000)
                            am.setLoudnessGain(g)
                            changes.add("Loudness em ${g / 100f} dB")
                        }
                        if (args.has("preset")) {
                            val p = args.optString("preset")
                            am.applyPreset(p)
                            changes.add("Preset '$p'")
                        }
                        if (changes.isEmpty()) {
                            return@McpToolDefinition McpToolResult.error("Informe ao menos um parâmetro de áudio.", "INVALID_ARGS")
                        }
                        McpToolResult.ok(changes.joinToString("; "))
                    }
                ),

                // --- 16. split_screen_launch ---
                McpToolDefinition(
                    name = "split_screen_launch",
                    description = "Abre tela dividida na central DiLink 3.0 usando um preset salvo (ex.: Waze + YouTube) ou dois pacotes de aplicativos com proporção customizada.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "presetName" to stringProp("Nome parcial de um preset salvo (ex.: 'Waze')."),
                            "app1Package" to stringProp("Pacote Android do app 1 (ex.: com.waze)."),
                            "app2Package" to stringProp("Pacote Android do app 2 (ex.: com.spotify.music)."),
                            "ratioPercent" to intProp("Proporção do app 1 em % (15 a 85).", 15, 85),
                            "orientation" to enumProp("Orientação da divisão.", listOf("HORIZONTAL", "VERTICAL"))
                        )
                    ),
                    handler = { args ->
                        val sm = splitManager
                            ?: return@McpToolDefinition McpToolResult.error("Split screen indisponível.", "UNAVAILABLE")
                        val presetName = args.optString("presetName", "").trim()
                        val result = if (presetName.isNotEmpty() && splitPresetRepo != null) {
                            val preset = splitPresetRepo.loadAll()
                                .firstOrNull { it.name.contains(presetName, ignoreCase = true) }
                            if (preset != null) sm.launchPreset(preset)
                            else sm.launchCustomSplit()
                        } else if (args.has("app1Package") || args.has("app2Package") || args.has("ratioPercent")) {
                            sm.launchCustomSplit(
                                app1Pkg = args.optString("app1Package").takeIf { it.isNotBlank() }
                                    ?: splitPresetRepo?.loadAll()?.firstOrNull()?.app1Pkg ?: "com.waze",
                                app2Pkg = args.optString("app2Package").takeIf { it.isNotBlank() }
                                    ?: splitPresetRepo?.loadAll()?.firstOrNull()?.app2Pkg ?: "com.google.android.youtube",
                                ratioPercent = if (args.has("ratioPercent")) args.getInt("ratioPercent").coerceIn(15, 85) else 65,
                                orientation = if (args.has("orientation")) args.getString("orientation") else "HORIZONTAL"
                            )
                        } else {
                            val first = splitPresetRepo?.loadAll()?.firstOrNull()
                            if (first != null) sm.launchPreset(first) else sm.launchCustomSplit()
                        }
                        if (result.success) McpToolResult.ok(result.message)
                        else McpToolResult.error(result.message, "SPLIT_FAILED")
                    }
                ),

                // --- 17. waze_navigate ---
                McpToolDefinition(
                    name = "waze_navigate",
                    description = "Abre o Waze e inicia navegação para um endereço, nome de local ou coordenadas GPS. Se não houver destino, apenas abre o Waze. Não invente coordenadas nem prometa abrir favoritos como Casa/Trabalho sem endereço.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "query" to stringProp("Endereço ou nome do destino em português (ex.: 'Shopping Iguatemi', 'Aeroporto de Guarulhos')."),
                            "latitude" to numberProp("Latitude decimal (-90 a 90), apenas se explicitamente conhecida.", -90.0, 90.0),
                            "longitude" to numberProp("Longitude decimal (-180 a 180), apenas se explicitamente conhecida.", -180.0, 180.0),
                            "navigate" to boolProp("Se true (padrão), tenta iniciar a rota automaticamente (navigate=yes).")
                        )
                    ),
                    annotations = McpToolAnnotations(openWorldHint = true),
                    handler = { args ->
                        val handler = onNavigateWaze
                            ?: return@McpToolDefinition McpToolResult.error("Navegação Waze indisponível.", "UNAVAILABLE")
                        val query = args.optString("query", "").trim().ifEmpty { null }
                        val hasLat = args.has("latitude") && !args.isNull("latitude")
                        val hasLon = args.has("longitude") && !args.isNull("longitude")
                        if (hasLat != hasLon) {
                            return@McpToolDefinition McpToolResult.error("Informe latitude e longitude juntas.", "INVALID_ARGS")
                        }
                        val lat = if (hasLat) args.optDouble("latitude", Double.NaN) else null
                        val lon = if (hasLon) args.optDouble("longitude", Double.NaN) else null
                        if (lat != null && (lat.isNaN() || lat !in -90.0..90.0)) {
                            return@McpToolDefinition McpToolResult.error("Latitude inválida (use -90 a 90).", "INVALID_ARGS")
                        }
                        if (lon != null && (lon.isNaN() || lon !in -180.0..180.0)) {
                            return@McpToolDefinition McpToolResult.error("Longitude inválida (use -180 a 180).", "INVALID_ARGS")
                        }
                        val navigate = args.optBoolean("navigate", true)
                        handler(query, lat, lon, navigate)
                    }
                ),

                // --- 18. youtube_search_music ---
                McpToolDefinition(
                    name = "youtube_search_music",
                    description = "Busca e reproduz uma música, artista, playlist ou vídeo no YouTube ReVanced/Morphe (padrão). Usa YouTube Music apenas se explicitamente solicitado ('music'). Resolve o primeiro vídeo via InnerTube e abre via ACTION_VIEW (evita descarte do extra 'query' pelo GoodIntentions do YouTube), com fallback para tela de resultados. Se o Split Overlay com YouTube já estiver ativo, recarrega na janela flutuante sem cobrir o Waze. Retorna `launchMode` (`play_video`, `view_results`, `overlay_web` ou `adb_fallback`) e, quando resolvido, `videoId` e `title`.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "query" to stringProp("Música, artista, álbum, playlist ou vídeo para buscar (ex.: 'Legião Urbana Tempo Perdido')."),
                            "app" to enumProp("App alvo: 'auto' e 'youtube' priorizam YouTube ReVanced/Morphe; use 'music' apenas se pedir YouTube Music.", listOf("auto", "youtube", "music")),
                            "autoplay" to boolProp("Se true (padrão), resolve o primeiro vídeo e abre diretamente para reprodução automática; se false, abre os resultados de busca.")
                        ),
                        required = listOf("query")
                    ),
                    annotations = McpToolAnnotations(openWorldHint = true),
                    handler = { args ->
                        val handler = onSearchYouTubeMusic
                            ?: return@McpToolDefinition McpToolResult.error("Busca no YouTube ReVanced indisponível.", "UNAVAILABLE")
                        val query = args.optString("query", "").trim()
                        if (query.isEmpty()) {
                            return@McpToolDefinition McpToolResult.error("Informe o nome da música, artista ou vídeo.", "INVALID_ARGS")
                        }
                        val app = args.optString("app", "auto").trim().lowercase().ifEmpty { "auto" }
                        if (app !in setOf("auto", "youtube", "music")) {
                            return@McpToolDefinition McpToolResult.error("Parâmetro 'app' inválido: use auto, youtube ou music.", "INVALID_ARGS")
                        }
                        val autoplay = args.optBoolean("autoplay", true)
                        handler(query, app, autoplay)
                    }
                ),

                // --- 19. waze_get_trip_briefing ---
                McpToolDefinition(
                    name = "waze_get_trip_briefing",
                    description = "Coleta rota ativa do Waze (destino, distância, ETA) e cruza com a autonomia elétrica e combustível ativa do Song Plus DM-i 2024 para prever horário de chegada e folga energética.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "refresh" to boolProp("Se true, força leitura rápida de telemetria antes do cálculo.")
                        )
                    ),
                    annotations = McpToolAnnotations(readOnlyHint = true, idempotentHint = true),
                    handler = { args ->
                        if (args.optBoolean("refresh", false)) {
                            runCatching { onRefreshTelemetry?.invoke() }
                        }
                        val briefing = ProactiveTripAdvisor.buildBriefing(
                            snapshot = stateStore.current,
                            route = routeInfoProvider()
                        )
                        McpToolResult.ok(briefing.spokenSummaryPt, briefing.toJson())
                    }
                ),

                // --- 20. vehicle_get_diagnostics ---
                McpToolDefinition(
                    name = "vehicle_get_diagnostics",
                    description = "Retorna diagnóstico consolidado do veículo e da central DiLink 3.0: bateria 12V e saúde, TPMS detalhado das 4 rodas (bar/PSI + alerta de assimetria), status da ponte CAN/ADB e último status de ação.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "refresh" to boolProp("Se true, força leitura rápida via CAN/ADB antes de responder.")
                        )
                    ),
                    annotations = McpToolAnnotations(readOnlyHint = true, idempotentHint = true),
                    displayLabelPt = "Diagnóstico",
                    handler = { args ->
                        if (args.optBoolean("refresh", false)) {
                            runCatching { onRefreshTelemetry?.invoke() }
                        }
                        val snap = stateStore.current
                        val psiList = snap.tpmsPsi
                        val psiMin = psiList.minOrNull() ?: 0
                        val psiMax = psiList.maxOrNull() ?: 0
                        val tpmsDelta = (psiMax - psiMin).coerceAtLeast(0)
                        val data = JSONObject().apply {
                            put("model", SongPlus2024Capabilities.VEHICLE_MODEL)
                            put("telemetryLive", snap.telemetryLive)
                            put("battery12vVolts", snap.battery12vVolts.toDouble())
                            put("battery12vHealth", snap.battery12vHealthLabel())
                            put("tpmsPsi", JSONArray(psiList))
                            put("tpmsBar", JSONArray(snap.tpmsBar.map { it.toDouble() }))
                            put("tpmsDeltaPsi", tpmsDelta)
                            put("tpmsAsymmetryAlert", tpmsDelta >= 5)
                            put("outsideTempC", snap.outsideTempC)
                            put("cabinTempC", snap.cabinTempC)
                            put("gear", snap.gear)
                            put("isCharging", snap.isCharging)
                            put("lastActionStatus", snap.lastActionStatus)
                            diagnosticsProvider?.invoke()?.let { extra ->
                                val keys = extra.keys()
                                while (keys.hasNext()) {
                                    val k = keys.next()
                                    put(k, extra.get(k))
                                }
                            }
                        }
                        val alertText = if (tpmsDelta >= 5) " · Alerta TPMS (Δ${tpmsDelta} PSI)" else ""
                        val summary = "12V ${snap.battery12vVolts}V (${snap.battery12vHealthLabel()}) · " +
                            "TPMS ${psiMin}-${psiMax} PSI$alertText · CAN ${if (snap.telemetryLive) "ao vivo" else "offline"}"
                        McpToolResult.ok(summary, data)
                    }
                ),

                // --- 21. profile_apply ---
                McpToolDefinition(
                    name = "profile_apply",
                    description = "Aplica um perfil de software do motorista (modo de condução, regeneração, direção, freio, EV/HEV, ADAS, Split e EQ). Não há memória física de posição dos bancos (M1/M2) no Song Plus DM-i 2024 Brasil.",
                    inputSchema = objSchema(
                        properties = mapOf(
                            "profileName" to stringProp("Nome ou ID do perfil de software (ex.: 'Motorista 1', 'Estrada', 'Cidade').")
                        ),
                        required = listOf("profileName")
                    ),
                    annotations = McpToolAnnotations(idempotentHint = true),
                    displayLabelPt = "Perfil",
                    handler = { args ->
                        val profileName = args.optString("profileName", "").trim()
                        if (profileName.isEmpty()) {
                            return@McpToolDefinition McpToolResult.error("Informe 'profileName'.", "INVALID_ARGS")
                        }
                        val handler = onApplyProfile
                            ?: return@McpToolDefinition McpToolResult.error(
                                "Aplicação de perfil ainda não conectada nesta sessão.",
                                "UNAVAILABLE"
                            )
                        handler(profileName)
                    }
                )
            )
        )

        // --- MCP Resources (read-only context URIs) ---
        server.registerResources(
            listOf(
                McpResourceDefinition(
                    uri = "vehicle://songplus/status",
                    name = "Telemetria ao vivo do Song Plus DM-i",
                    description = "Snapshot JSON completo com bateria, autonomia, TPMS, clima, travas, vidros e condução.",
                    mimeType = "application/json",
                    reader = { stateStore.toJson().toString(2) }
                ),
                McpResourceDefinition(
                    uri = "vehicle://songplus/capabilities",
                    name = "Matriz de capacidades Song Plus DM-i 2024",
                    description = "Lista canônica de recursos suportados e removidos nesta versão do veículo.",
                    mimeType = "text/plain",
                    reader = { SongPlus2024Capabilities.formatReport() }
                ),
                McpResourceDefinition(
                    uri = "vehicle://songplus/clips",
                    name = "Lista de clipes Dashcam/Sentinela",
                    description = "Array JSON dos clipes de vídeo salvos localmente na central.",
                    mimeType = "application/json",
                    reader = { dashcamManager?.listClipsJson()?.toString(2) ?: "[]" }
                )
            )
        )
    }

    private fun objSchema(
        properties: Map<String, JSONObject> = emptyMap(),
        required: List<String> = emptyList()
    ): JSONObject = JSONObject().apply {
        put("type", "object")
        val propsObj = JSONObject()
        properties.forEach { (k, v) -> propsObj.put(k, v) }
        put("properties", propsObj)
        if (required.isNotEmpty()) {
            put("required", JSONArray(required))
        }
        put("additionalProperties", false)
    }

    private fun stringProp(desc: String): JSONObject = JSONObject().apply {
        put("type", "string")
        put("description", desc)
    }

    private fun boolProp(desc: String): JSONObject = JSONObject().apply {
        put("type", "boolean")
        put("description", desc)
    }

    private fun intProp(desc: String, min: Int? = null, max: Int? = null): JSONObject = JSONObject().apply {
        put("type", "integer")
        put("description", desc)
        if (min != null) put("minimum", min)
        if (max != null) put("maximum", max)
    }

    private fun numberProp(desc: String, min: Double? = null, max: Double? = null): JSONObject = JSONObject().apply {
        put("type", "number")
        put("description", desc)
        if (min != null) put("minimum", min)
        if (max != null) put("maximum", max)
    }

    private fun enumProp(desc: String, values: List<String>): JSONObject = JSONObject().apply {
        put("type", "string")
        put("description", desc)
        put("enum", JSONArray(values))
    }
}
