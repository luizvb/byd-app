package br.com.songplus.companion.automation

enum class VehicleAction(
    val key: String,
    val label: String,
    val requiresPark: Boolean = false,
    val requiresParkRemotely: Boolean = requiresPark
) {
    // --- Carroceria: Vidros ---
    WINDOWS_OPEN_ALL("WINDOWS_OPEN_ALL", "Abrir todos os vidros", requiresPark = true),
    WINDOWS_VENT("WINDOWS_VENT", "Fresta nos vidros (15%)", requiresPark = true),
    WINDOWS_CLOSE_ALL("WINDOWS_CLOSE_ALL", "Fechar todos os vidros", requiresPark = false),
    WINDOW_FL_TOGGLE("WINDOW_FL_TOGGLE", "Alternar vidro Diant. Esq.", requiresPark = false, requiresParkRemotely = true),
    WINDOW_FR_TOGGLE("WINDOW_FR_TOGGLE", "Alternar vidro Diant. Dir.", requiresPark = false, requiresParkRemotely = true),
    WINDOW_RL_TOGGLE("WINDOW_RL_TOGGLE", "Alternar vidro Tras. Esq.", requiresPark = false, requiresParkRemotely = true),
    WINDOW_RR_TOGGLE("WINDOW_RR_TOGGLE", "Alternar vidro Tras. Dir.", requiresPark = false, requiresParkRemotely = true),

    // --- Teto Solar Panorâmico & Cortina ---
    SUNROOF_OPEN("SUNROOF_OPEN", "Abrir teto solar (Sky Window)", requiresPark = true),
    SUNROOF_TILT("SUNROOF_TILT", "Bascular teto solar", requiresPark = false, requiresParkRemotely = true),
    SUNROOF_CLOSE("SUNROOF_CLOSE", "Fechar teto solar", requiresPark = false),
    SUNSHADE_OPEN("SUNSHADE_OPEN", "Abrir cortina do teto", requiresPark = false),
    SUNSHADE_CLOSE("SUNSHADE_CLOSE", "Fechar cortina do teto", requiresPark = false),

    // --- Porta-Malas, Travas & Luzes ---
    TRUNK_TOGGLE("TRUNK_TOGGLE", "Abrir/Fechar porta-malas", requiresPark = true),
    DOORS_LOCK("DOORS_LOCK", "Travar portas", requiresPark = false),
    DOORS_UNLOCK("DOORS_UNLOCK", "Destravar portas", requiresPark = true),
    LIGHTS_FLASH_HORN("LIGHTS_FLASH_HORN", "Piscar faróis e buzina", requiresPark = true),

    // --- Clima & Bancos ---
    AC_ON("AC_ON", "Ligar A/C", requiresPark = false),
    AC_MAX_COOL("AC_MAX_COOL", "A/C Máximo (Max Cool)", requiresPark = false),
    AC_OFF("AC_OFF", "Desligar A/C", requiresPark = false),
    AC_AUTO_ON("AC_AUTO_ON", "A/C Modo AUTO", requiresPark = false),
    AC_DEFROST("AC_DEFROST", "Desembaçador Dianteiro", requiresPark = false),
    AC_DEFROST_REAR("AC_DEFROST_REAR", "Desembaçador Traseiro", requiresPark = false),
    AC_RECIRC_TOGGLE("AC_RECIRC_TOGGLE", "Alternar Recirculação", requiresPark = false),
    AC_DUAL_TOGGLE("AC_DUAL_TOGGLE", "Alternar Zona Dupla (SYNC/DUAL)", requiresPark = false),
    AC_PURIFIER_TOGGLE("AC_PURIFIER_TOGGLE", "Alternar Purificador PM2.5", requiresPark = false),
    SEAT_VENT_DRIVER("SEAT_VENT_DRIVER", "Ventilação banco motorista", requiresPark = false),
    SEAT_HEAT_DRIVER("SEAT_HEAT_DRIVER", "Aquecimento banco motorista", requiresPark = false),
    SEAT_VENT_PASSENGER("SEAT_VENT_PASSENGER", "Ventilação banco passageiro", requiresPark = false),
    SEAT_HEAT_PASSENGER("SEAT_HEAT_PASSENGER", "Aquecimento banco passageiro", requiresPark = false),
    SEAT_ALL_OFF("SEAT_ALL_OFF", "Desligar todos os bancos", requiresPark = false),

    // --- Condução & Energia DM-i ---
    DRIVE_MODE_ECO("DRIVE_MODE_ECO", "Modo Eco", requiresPark = false),
    DRIVE_MODE_NORMAL("DRIVE_MODE_NORMAL", "Modo Normal", requiresPark = false),
    DRIVE_MODE_SPORT("DRIVE_MODE_SPORT", "Modo Sport", requiresPark = false),
    DRIVE_MODE_SNOW("DRIVE_MODE_SNOW", "Modo Neve", requiresPark = false),
    REGEN_HIGH("REGEN_HIGH", "Freio Regenerativo Elevado", requiresPark = false),
    REGEN_STANDARD("REGEN_STANDARD", "Freio Regenerativo Padrão", requiresPark = false),
    STEERING_COMFORT("STEERING_COMFORT", "Direção Conforto", requiresPark = false),
    STEERING_SPORT("STEERING_SPORT", "Direção Desportivo", requiresPark = false),
    BRAKE_COMFORT("BRAKE_COMFORT", "Freio Normal", requiresPark = false),
    BRAKE_SPORT("BRAKE_SPORT", "Freio Sport", requiresPark = false),
    EV_MODE("EV_MODE", "Modo EV (Elétrico)", requiresPark = false),
    HEV_MODE("HEV_MODE", "Modo HEV (Híbrido)", requiresPark = false),
    SOC_TARGET_OFF("SOC_TARGET_OFF", "Meta SOC Desligada (Auto)", requiresPark = false),
    SOC_TARGET_30("SOC_TARGET_30", "Meta SOC 30% (Save)", requiresPark = false),
    SOC_TARGET_50("SOC_TARGET_50", "Meta SOC 50% (Save)", requiresPark = false),
    SOC_TARGET_70("SOC_TARGET_70", "Meta SOC 70% (Save)", requiresPark = false),

    // --- ADAS & Alertas ---
    LKA_OFF("LKA_OFF", "Desligar Assist. de Faixa (LKA)", requiresPark = true),
    LANE_ASSIST_WARNING("LANE_ASSIST_WARNING", "Faixa: Avisos (LDW)", requiresPark = false),
    LANE_ASSIST_KEEP("LANE_ASSIST_KEEP", "Faixa: Manutenção (LKA)", requiresPark = false),
    LANE_ASSIST_BOTH("LANE_ASSIST_BOTH", "Faixa: Ambos (LDW+LKA)", requiresPark = false),
    LANE_ASSIST_NORMAL("LANE_ASSIST_NORMAL", "Faixa: Normal", requiresPark = false),
    LANE_ASSIST_SPORT("LANE_ASSIST_SPORT", "Faixa: Sport", requiresPark = false),
    SPEED_LIMIT_OFF("SPEED_LIMIT_OFF", "Desligar Alerta de Velocidade", requiresPark = true);

    companion object {
        fun fromKey(key: String?): VehicleAction? {
            if (key.isNullOrBlank()) return null
            val normalized = key.trim().uppercase()
            return when (normalized) {
                "BRAKE_NORMAL" -> BRAKE_COMFORT
                "LANE_ASSIST_OFF" -> LKA_OFF
                else -> entries.firstOrNull {
                    it.key.equals(normalized, ignoreCase = true) || it.name.equals(normalized, ignoreCase = true)
                }
            }
        }
    }
}
