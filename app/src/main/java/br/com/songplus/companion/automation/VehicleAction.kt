package br.com.songplus.companion.automation

enum class VehicleAction(
    val key: String,
    val label: String,
    val requiresPark: Boolean = false
) {
    // --- Carroceria: Vidros ---
    WINDOWS_OPEN_ALL("WINDOWS_OPEN_ALL", "Abrir todos os vidros", requiresPark = true),
    WINDOWS_VENT("WINDOWS_VENT", "Fresta nos vidros (15%)", requiresPark = true),
    WINDOWS_CLOSE_ALL("WINDOWS_CLOSE_ALL", "Fechar todos os vidros", requiresPark = false),
    WINDOW_FL_TOGGLE("WINDOW_FL_TOGGLE", "Alternar vidro Diant. Esq.", requiresPark = false),
    WINDOW_FR_TOGGLE("WINDOW_FR_TOGGLE", "Alternar vidro Diant. Dir.", requiresPark = false),
    WINDOW_RL_TOGGLE("WINDOW_RL_TOGGLE", "Alternar vidro Tras. Esq.", requiresPark = false),
    WINDOW_RR_TOGGLE("WINDOW_RR_TOGGLE", "Alternar vidro Tras. Dir.", requiresPark = false),

    // --- Teto Solar Panorâmico & Cortina ---
    SUNROOF_OPEN("SUNROOF_OPEN", "Abrir teto solar (Sky Window)", requiresPark = true),
    SUNROOF_TILT("SUNROOF_TILT", "Bascular teto solar", requiresPark = false),
    SUNROOF_CLOSE("SUNROOF_CLOSE", "Fechar teto solar", requiresPark = false),
    SUNSHADE_OPEN("SUNSHADE_OPEN", "Abrir cortina do teto", requiresPark = false),
    SUNSHADE_CLOSE("SUNSHADE_CLOSE", "Fechar cortina do teto", requiresPark = false),

    // --- Porta-Malas, Travas & Luzes ---
    TRUNK_TOGGLE("TRUNK_TOGGLE", "Abrir/Fechar porta-malas", requiresPark = true),
    DOORS_LOCK("DOORS_LOCK", "Travar portas", requiresPark = false),
    DOORS_UNLOCK("DOORS_UNLOCK", "Destravar portas", requiresPark = true),
    LIGHTS_FLASH_HORN("LIGHTS_FLASH_HORN", "Piscar faróis e buzina", requiresPark = true),

    // --- Clima & Bancos ---
    AC_MAX_COOL("AC_MAX_COOL", "A/C Máximo (Max Cool)", requiresPark = false),
    AC_OFF("AC_OFF", "Desligar A/C", requiresPark = false),
    AC_DEFROST("AC_DEFROST", "Desembaçador", requiresPark = false),
    SEAT_VENT_DRIVER("SEAT_VENT_DRIVER", "Ventilação banco motorista", requiresPark = false),
    SEAT_HEAT_DRIVER("SEAT_HEAT_DRIVER", "Aquecimento banco motorista", requiresPark = false),
    SEAT_MEMORY_1("SEAT_MEMORY_1", "Memória banco 1", requiresPark = true),
    SEAT_MEMORY_2("SEAT_MEMORY_2", "Memória banco 2", requiresPark = true),

    // --- Condução & Energia DM-i ---
    DRIVE_MODE_ECO("DRIVE_MODE_ECO", "Modo Eco", requiresPark = false),
    DRIVE_MODE_NORMAL("DRIVE_MODE_NORMAL", "Modo Normal", requiresPark = false),
    DRIVE_MODE_SPORT("DRIVE_MODE_SPORT", "Modo Sport", requiresPark = false),
    DRIVE_MODE_SNOW("DRIVE_MODE_SNOW", "Modo Neve", requiresPark = false),
    REGEN_HIGH("REGEN_HIGH", "Freio Regenerativo Elevado", requiresPark = false),
    REGEN_STANDARD("REGEN_STANDARD", "Freio Regenerativo Padrão", requiresPark = false),
    STEERING_COMFORT("STEERING_COMFORT", "Direção Conforto", requiresPark = false),
    STEERING_SPORT("STEERING_SPORT", "Direção Desportivo", requiresPark = false),
    BRAKE_COMFORT("BRAKE_COMFORT", "Freio Conforto", requiresPark = false),
    BRAKE_SPORT("BRAKE_SPORT", "Freio Desportivo", requiresPark = false),
    EV_MODE("EV_MODE", "Modo EV (Elétrico)", requiresPark = false),
    HEV_MODE("HEV_MODE", "Modo HEV (Híbrido)", requiresPark = false),
    SOC_TARGET_OFF("SOC_TARGET_OFF", "Meta SOC Desligada (Auto)", requiresPark = false),
    SOC_TARGET_30("SOC_TARGET_30", "Meta SOC 30% (Save)", requiresPark = false),
    SOC_TARGET_50("SOC_TARGET_50", "Meta SOC 50% (Save)", requiresPark = false),
    SOC_TARGET_70("SOC_TARGET_70", "Meta SOC 70% (Save)", requiresPark = false),

    // --- ADAS & Alertas ---
    LKA_OFF("LKA_OFF", "Desligar Assist. de Faixa (LKA)", requiresPark = true),
    SPEED_LIMIT_OFF("SPEED_LIMIT_OFF", "Desligar Alerta de Velocidade", requiresPark = true),
    FATIGUE_ALERT_OFF("FATIGUE_ALERT_OFF", "Desligar Alerta de Fadiga", requiresPark = true),
    CHILD_PRESENCE_OFF("CHILD_PRESENCE_OFF", "Desligar Alerta Presença Infantil", requiresPark = true);

    companion object {
        fun fromKey(key: String?): VehicleAction? {
            if (key.isNullOrBlank()) return null
            return entries.firstOrNull { it.key.equals(key, ignoreCase = true) || it.name.equals(key, ignoreCase = true) }
        }
    }
}
