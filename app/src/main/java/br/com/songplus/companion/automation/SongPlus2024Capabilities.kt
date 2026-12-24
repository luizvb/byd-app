package br.com.songplus.companion.automation

enum class CapabilityCategory(val labelPt: String) {
    TELEMETRY("Telemetria Real"),
    DRIVING_ENERGY("Condução & Energia DM-i"),
    BODY_COMFORT("Carroceria & Conforto"),
    CLIMATE("Clima (A/C Dual Zone)"),
    SEATS("Bancos Dianteiros"),
    ADAS("Assistências ADAS"),
    CHARGING("Recarga"),
    HEAD_UNIT("Central DiLink 3.0")
}

enum class VerificationStatus(val labelPt: String) {
    HARDWARE_VERIFIED("Validado em hardware (13.1.32.2608)"),
    VEHICLE_SPEC_REFLECTED("Equipamento de série (reflexão SDK)"),
    HEAD_UNIT_NATIVE("Nativo Android 10 / DiLink 3.0")
}

data class VehicleCapability(
    val id: String,
    val namePt: String,
    val category: CapabilityCategory,
    val status: VerificationStatus,
    val actions: Set<VehicleAction> = emptySet(),
    val notes: String = ""
)

data class UnsupportedFeature(
    val namePt: String,
    val reason: String
)

/**
 * Single source of truth for features actually supported by the
 * BYD Song Plus DM-i 2024 (Brasil · 18.3 kWh Blade · DiLink 3.0 `13.1.32.2608` · single-OS).
 *
 * Every [VehicleAction] in the app must be registered here.
 */
object SongPlus2024Capabilities {
    const val VEHICLE_MODEL =
        "BYD Song Plus DM-i 2024 (Brasil · 18.3 kWh · DiLink 3.0 13.1.32.2608 · single-OS)"

    val supportedCapabilities: List<VehicleCapability> = listOf(
        // --- Telemetria Real ---
        VehicleCapability(
            id = "telemetry_core",
            namePt = "Telemetria DM-i ao vivo",
            category = CapabilityCategory.TELEMETRY,
            status = VerificationStatus.HARDWARE_VERIFIED,
            notes = "SoC %, autonomia EV/Combustível/Total, tanque %, potência (kW), bateria 12V, TPMS 4 rodas (bar/PSI), temperatura externa, marcha (P/R/N/D), velocidade, consumo (L/100km, km/L, kWh/100km), odômetro e status de recarga AC."
        ),

        // --- Condução & Energia DM-i ---
        VehicleCapability(
            id = "drive_modes",
            namePt = "Modos de condução (Eco / Normal / Sport / Neve)",
            category = CapabilityCategory.DRIVING_ENERGY,
            status = VerificationStatus.HARDWARE_VERIFIED,
            actions = setOf(
                VehicleAction.DRIVE_MODE_ECO,
                VehicleAction.DRIVE_MODE_NORMAL,
                VehicleAction.DRIVE_MODE_SPORT,
                VehicleAction.DRIVE_MODE_SNOW
            ),
            notes = "dev 1006, fid 734003229 (escrita: 1=Normal, 2=Eco, 3=Sport, 4=Neve; leitura fid 555745294: 1=Eco, 2=Sport, 3=Normal, 4=Neve)."
        ),
        VehicleCapability(
            id = "energy_mode",
            namePt = "Modo Híbrido (EV / HEV)",
            category = CapabilityCategory.DRIVING_ENERGY,
            status = VerificationStatus.HARDWARE_VERIFIED,
            actions = setOf(
                VehicleAction.EV_MODE,
                VehicleAction.HEV_MODE
            ),
            notes = "dev 1006, fid 734003254 (1=EV, 3=HEV)."
        ),
        VehicleCapability(
            id = "soc_target",
            namePt = "Meta de SoC (Save Battery: Auto / 30% / 50% / 70%)",
            category = CapabilityCategory.DRIVING_ENERGY,
            status = VerificationStatus.HARDWARE_VERIFIED,
            actions = setOf(
                VehicleAction.SOC_TARGET_OFF,
                VehicleAction.SOC_TARGET_30,
                VehicleAction.SOC_TARGET_50,
                VehicleAction.SOC_TARGET_70
            ),
            notes = "dev 1023, fid 1311768632."
        ),
        VehicleCapability(
            id = "regen_braking",
            namePt = "Freio Regenerativo (Padrão / Elevado)",
            category = CapabilityCategory.DRIVING_ENERGY,
            status = VerificationStatus.VEHICLE_SPEC_REFLECTED,
            actions = setOf(
                VehicleAction.REGEN_STANDARD,
                VehicleAction.REGEN_HIGH
            ),
            notes = "dev 1023, SET_DR_ENERGY_FB_SET (fid 1311768613)."
        ),
        VehicleCapability(
            id = "steering_feel",
            namePt = "Direção elétrica C-EPS (Conforto / Desportivo)",
            category = CapabilityCategory.DRIVING_ENERGY,
            status = VerificationStatus.VEHICLE_SPEC_REFLECTED,
            actions = setOf(
                VehicleAction.STEERING_COMFORT,
                VehicleAction.STEERING_SPORT
            ),
            notes = "dev 1023, SET_DR_ST_ASSIS_SET (fid 1311768610; 1=Conforto, 2=Desportivo)."
        ),
        VehicleCapability(
            id = "brake_feel",
            namePt = "Sensação do freio IPB (Normal / Sport)",
            category = CapabilityCategory.DRIVING_ENERGY,
            status = VerificationStatus.VEHICLE_SPEC_REFLECTED,
            actions = setOf(
                VehicleAction.BRAKE_COMFORT,
                VehicleAction.BRAKE_SPORT
            ),
            notes = "dev 1038 (ADAS), ADAS_CMD_BRAKE_FOOT_SENSE_SET (fid 944766988; 2=Normal, 1=Sport)."
        ),

        // --- Carroceria & Conforto ---
        VehicleCapability(
            id = "windows",
            namePt = "4 vidros elétricos anti-esmagamento",
            category = CapabilityCategory.BODY_COMFORT,
            status = VerificationStatus.HARDWARE_VERIFIED,
            actions = setOf(
                VehicleAction.WINDOWS_OPEN_ALL,
                VehicleAction.WINDOWS_VENT,
                VehicleAction.WINDOWS_CLOSE_ALL,
                VehicleAction.WINDOW_FL_TOGGLE,
                VehicleAction.WINDOW_FR_TOGGLE,
                VehicleAction.WINDOW_RL_TOGGLE,
                VehicleAction.WINDOW_RR_TOGGLE
            ),
            notes = "Abrir, fresta 15%, fechar todos e toggle individual FL/FR/RL/RR."
        ),
        VehicleCapability(
            id = "sunroof_sunshade",
            namePt = "Teto solar panorâmico e cortina elétrica",
            category = CapabilityCategory.BODY_COMFORT,
            status = VerificationStatus.HARDWARE_VERIFIED,
            actions = setOf(
                VehicleAction.SUNROOF_OPEN,
                VehicleAction.SUNROOF_TILT,
                VehicleAction.SUNROOF_CLOSE,
                VehicleAction.SUNSHADE_OPEN,
                VehicleAction.SUNSHADE_CLOSE
            )
        ),
        VehicleCapability(
            id = "trunk",
            namePt = "Porta-malas elétrico",
            category = CapabilityCategory.BODY_COMFORT,
            status = VerificationStatus.VEHICLE_SPEC_REFLECTED,
            actions = setOf(VehicleAction.TRUNK_TOGGLE),
            notes = "dev 1023, SET_VOICE_CTRL_BACK_DOOR_SET (fid 1125122080)."
        ),
        VehicleCapability(
            id = "door_locks",
            namePt = "Travas elétricas das portas",
            category = CapabilityCategory.BODY_COMFORT,
            status = VerificationStatus.VEHICLE_SPEC_REFLECTED,
            actions = setOf(
                VehicleAction.DOORS_LOCK,
                VehicleAction.DOORS_UNLOCK
            ),
            notes = "dev 1023, SET_CAR_DOOR_LOCK_SET (fid 515647; 1=travar, 0=destravar)."
        ),
        VehicleCapability(
            id = "lights_find",
            namePt = "Faróis / localizar veículo",
            category = CapabilityCategory.BODY_COMFORT,
            status = VerificationStatus.VEHICLE_SPEC_REFLECTED,
            actions = setOf(VehicleAction.LIGHTS_FLASH_HORN),
            notes = "dev 1004, LIGHT_CMD_DOUBLE_FLASH_STATE (fid 960495667)."
        ),

        // --- Clima (Ar-Condicionado Digital Dual Zone) ---
        VehicleCapability(
            id = "climate_core",
            namePt = "Ar-condicionado digital Dual Zone",
            category = CapabilityCategory.CLIMATE,
            status = VerificationStatus.HARDWARE_VERIFIED,
            actions = setOf(
                VehicleAction.AC_ON,
                VehicleAction.AC_OFF,
                VehicleAction.AC_AUTO_ON,
                VehicleAction.AC_MAX_COOL,
                VehicleAction.AC_DEFROST
            ),
            notes = "Ligar/desligar, AUTO, Max Cool, temperatura motorista (17–33°C), ventilador (0–7), desembaçador dianteiro e Hot Day Start."
        ),
        VehicleCapability(
            id = "climate_extended",
            namePt = "Zona dupla, compressor, recirculação, desembaçador traseiro e PM2.5",
            category = CapabilityCategory.CLIMATE,
            status = VerificationStatus.VEHICLE_SPEC_REFLECTED,
            actions = setOf(
                VehicleAction.AC_DUAL_TOGGLE,
                VehicleAction.AC_RECIRC_TOGGLE,
                VehicleAction.AC_DEFROST_REAR,
                VehicleAction.AC_PURIFIER_TOGGLE
            ),
            notes = "Temperatura passageiro (17–33°C) com SYNC/DUAL (fid 501219346), compressor (501219344), recirculação (501219355), desembaçador traseiro (501219357) e purificador PM2.5 (1330642960)."
        ),

        // --- Bancos Dianteiros ---
        VehicleCapability(
            id = "front_seats",
            namePt = "Ventilação e aquecimento dos bancos dianteiros (níveis 0–2)",
            category = CapabilityCategory.SEATS,
            status = VerificationStatus.HARDWARE_VERIFIED,
            actions = setOf(
                VehicleAction.SEAT_VENT_DRIVER,
                VehicleAction.SEAT_HEAT_DRIVER,
                VehicleAction.SEAT_VENT_PASSENGER,
                VehicleAction.SEAT_HEAT_PASSENGER,
                VehicleAction.SEAT_ALL_OFF
            ),
            notes = "Motorista (1125122064/1125122068) e passageiro (1125122072/1125122076) em dev 1023. Sem memória de posição e sem bancos traseiros aquecidos."
        ),

        // --- ADAS ---
        VehicleCapability(
            id = "lane_assist",
            namePt = "Assistente de faixa (LDW / LKA)",
            category = CapabilityCategory.ADAS,
            status = VerificationStatus.VEHICLE_SPEC_REFLECTED,
            actions = setOf(
                VehicleAction.LKA_OFF,
                VehicleAction.LANE_ASSIST_WARNING,
                VehicleAction.LANE_ASSIST_KEEP,
                VehicleAction.LANE_ASSIST_BOTH,
                VehicleAction.LANE_ASSIST_NORMAL,
                VehicleAction.LANE_ASSIST_SPORT
            ),
            notes = "dev 1038, ADAS_LKS_MODE_SET (944767016: 0=Off, 1=LDW, 2=LKA, 3=Ambos) e ADAS_LKS_SENSITIVITY_SET (944767012; 0=Normal, 1=Sport)."
        ),
        VehicleCapability(
            id = "speed_limit_alert",
            namePt = "Alerta de limite de velocidade (SLW / TSR)",
            category = CapabilityCategory.ADAS,
            status = VerificationStatus.VEHICLE_SPEC_REFLECTED,
            actions = setOf(VehicleAction.SPEED_LIMIT_OFF),
            notes = "dev 1038, ADAS_SLW_FUNC_SWITCH_STATE_SET (850452531; 1=Off, 2=On)."
        ),
        VehicleCapability(
            id = "bsd_parking_prefs",
            namePt = "Ponto cego (BSD) e sensores de estacionamento (preferências)",
            category = CapabilityCategory.ADAS,
            status = VerificationStatus.VEHICLE_SPEC_REFLECTED
        ),

        // --- Recarga ---
        VehicleCapability(
            id = "ac_charging",
            namePt = "Recarga AC Tipo 2 (até 6,6 kW) + SOH 18.3 kWh Blade",
            category = CapabilityCategory.CHARGING,
            status = VerificationStatus.HARDWARE_VERIFIED,
            notes = "Song Plus DM-i 2024 Brasil suporta apenas carregamento AC."
        ),

        // --- Central DiLink 3.0 ---
        VehicleCapability(
            id = "head_unit_suite",
            namePt = "Recursos nativos Android 10 / DiLink 3.0",
            category = CapabilityCategory.HEAD_UNIT,
            status = VerificationStatus.HEAD_UNIT_NATIVE,
            notes = "Tela dividida livre (Freeform Mode 5), Bass Booster & EQ, botão Home via Acessibilidade, perfis de software do motorista, overlays flutuantes, viagens automáticas D→P, mapa de rotas GPS, dashcam/sentinela (Camera2/USB externa), CarPlay/Android Auto (tela principal), Web App local, MQTT/HA, Telegram, backup JSON, OTA, voz PT-BR e Gemini Live (incluindo navegação Waze e busca no YouTube ReVanced)."
        )
    )

    val unsupportedFeatures: List<UnsupportedFeature> = listOf(
        UnsupportedFeature(
            namePt = "Direção do fluxo de ar",
            reason = "Não suportado/exposto para controle direto nesta versão do Song Plus DM-i 2024 (DiLink 3.0 13.1.32.2608)."
        ),
        UnsupportedFeature(
            namePt = "Memórias de posição dos bancos (M1 / M2)",
            reason = "Bancos dianteiros têm ajuste elétrico (8 vias motorista / 4 vias passageiro), sem módulo de memória física."
        ),
        UnsupportedFeature(
            namePt = "Aquecimento / ventilação dos bancos traseiros",
            reason = "No Brasil, o Song Plus DM-i 2024 oferece aquecimento e ventilação apenas nos bancos dianteiros."
        ),
        UnsupportedFeature(
            namePt = "Ionizador / gerador de íons negativos (Anion)",
            reason = "O modelo Brasil traz filtro/purificador PM2.5, sem módulo independente de ionizador."
        ),
        UnsupportedFeature(
            namePt = "Botão A/C Eco dedicado",
            reason = "Não há controle independente de A/C Eco no painel DiLink 3.0 2024; a eficiência é controlada pelo modo ECO do veículo."
        ),
        UnsupportedFeature(
            namePt = "Alerta de fadiga / distração por câmera (DMS)",
            reason = "O Song Plus DM-i 2024 Brasil não possui câmera de monitoramento do motorista na coluna A."
        ),
        UnsupportedFeature(
            namePt = "Alerta de presença infantil por radar/sensor interno (CPD)",
            reason = "O modelo conta com ISOFIX e alerta de cinto, sem sensor/radar autônomo de presença infantil no banco traseiro."
        ),
        UnsupportedFeature(
            namePt = "Projeção em cluster secundário (Dual-OS)",
            reason = "Unidade DiLink 3.0 13.1.32.2608 é single-OS (apenas 1 display Android); o painel de 12,3\" roda RTOS isolado."
        ),
        UnsupportedFeature(
            namePt = "Recarga rápida DC (CCS2)",
            reason = "O Song Plus DM-i 2024 (18.3 kWh) vendido no Brasil suporta apenas recarga AC (Tipo 2, até 6,6 kW)."
        )
    )

    val supportedActions: Set<VehicleAction> by lazy {
        supportedCapabilities.flatMap { it.actions }.toSet()
    }

    fun isSupported(action: VehicleAction): Boolean = action in supportedActions

    fun formatReport(): String = buildString {
        appendLine("Veículo: $VEHICLE_MODEL")
        appendLine("Capacidades suportadas (${supportedCapabilities.size} grupos · ${supportedActions.size} ações):")
        supportedCapabilities.forEach { cap ->
            appendLine("  ✓ [${cap.category.labelPt}] ${cap.namePt} — ${cap.status.labelPt}")
        }
        appendLine()
        appendLine("Funcionalidades removidas / não suportadas (${unsupportedFeatures.size}):")
        unsupportedFeatures.forEach { uf ->
            appendLine("  ✗ ${uf.namePt}: ${uf.reason}")
        }
    }.trim()
}
