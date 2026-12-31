package br.com.songplus.companion.tts

import br.com.songplus.companion.automation.AcCycleMode
import br.com.songplus.companion.automation.AutomationReport
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.SeatPosition
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.VehicleSnapshot

/**
 * Maps every BYD Song Plus DM-i vehicle action and climate command into concise,
 * natural Brazilian Portuguese phrases suitable for Gemini Text-to-Speech.
 */
object VehicleActionSpeechMapper {

    /** Short, high-frequency phrases recommended for offline cache pre-warming. */
    val COMMON_PREWARM_PHRASES: List<String> = listOf(
        "Abrindo vidros",
        "Abrindo fresta nos vidros",
        "Fechando vidros",
        "Abrindo teto solar",
        "Basculando teto solar",
        "Fechando teto solar",
        "Abrindo cortina do teto",
        "Fechando cortina do teto",
        "Abrindo porta-malas",
        "Fechando porta-malas",
        "Travando portas",
        "Destravando portas",
        "Ligando ar-condicionado",
        "Desligando ar-condicionado",
        "Ligando ar no máximo e ventilação dos bancos dianteiros",
        "Ar-condicionado em modo automático",
        "Ativando modo Eco",
        "Ativando modo Normal",
        "Ativando modo Sport",
        "Ativando modo Neve",
        "Ativando modo elétrico",
        "Ativando modo híbrido",
        "Freio regenerativo elevado",
        "Freio regenerativo padrão"
    )

    fun phraseForAction(
        action: VehicleAction,
        snapshot: VehicleSnapshot? = null
    ): String = when (action) {
        // --- Vidros ---
        VehicleAction.WINDOWS_OPEN_ALL -> "Abrindo vidros"
        VehicleAction.WINDOWS_VENT -> "Abrindo fresta nos vidros"
        VehicleAction.WINDOWS_CLOSE_ALL -> "Fechando vidros"
        VehicleAction.WINDOW_FL_TOGGLE -> singleWindowPhrase("dianteiro esquerdo", snapshot?.windowLevels?.get("FL"))
        VehicleAction.WINDOW_FR_TOGGLE -> singleWindowPhrase("dianteiro direito", snapshot?.windowLevels?.get("FR"))
        VehicleAction.WINDOW_RL_TOGGLE -> singleWindowPhrase("traseiro esquerdo", snapshot?.windowLevels?.get("RL"))
        VehicleAction.WINDOW_RR_TOGGLE -> singleWindowPhrase("traseiro direito", snapshot?.windowLevels?.get("RR"))

        // --- Teto Solar & Cortina ---
        VehicleAction.SUNROOF_OPEN -> "Abrindo teto solar"
        VehicleAction.SUNROOF_TILT -> "Basculando teto solar"
        VehicleAction.SUNROOF_CLOSE -> "Fechando teto solar"
        VehicleAction.SUNSHADE_OPEN -> "Abrindo cortina do teto"
        VehicleAction.SUNSHADE_CLOSE -> "Fechando cortina do teto"

        // --- Porta-Malas, Travas & Luzes ---
        VehicleAction.TRUNK_TOGGLE -> when (snapshot?.trunkOpen) {
            true -> "Abrindo porta-malas"
            false -> "Fechando porta-malas"
            null -> "Acionando porta-malas"
        }
        VehicleAction.DOORS_LOCK -> "Travando portas"
        VehicleAction.DOORS_UNLOCK -> "Destravando portas"
        VehicleAction.LIGHTS_FLASH_HORN -> "Piscando faróis e acionando buzina"

        // --- Clima & Bancos ---
        VehicleAction.AC_ON -> "Ligando ar-condicionado"
        VehicleAction.AC_MAX_COOL -> "Ligando ar no máximo e ventilação dos bancos dianteiros"
        VehicleAction.AC_OFF -> "Desligando ar-condicionado"
        VehicleAction.AC_AUTO_ON -> "Ar-condicionado em modo automático"
        VehicleAction.AC_DEFROST -> "Ligando desembaçador dianteiro"
        VehicleAction.AC_DEFROST_REAR -> "Ligando desembaçador traseiro"
        VehicleAction.AC_RECIRC_TOGGLE -> when (snapshot?.acCycleMode) {
            AcCycleMode.INTERNAL -> "Ativando recirculação interna"
            AcCycleMode.EXTERNAL -> "Ativando entrada de ar externo"
            null -> "Alternando recirculação do ar"
        }
        VehicleAction.AC_DUAL_TOGGLE -> when (snapshot?.acDualZone) {
            true -> "Ativando zona dupla"
            false -> "Sincronizando zonas do ar-condicionado"
            null -> "Alternando zona dupla do ar-condicionado"
        }
        VehicleAction.AC_PURIFIER_TOGGLE -> when (snapshot?.acAirPurifier) {
            true -> "Ligando purificador de ar"
            false -> "Desligando purificador de ar"
            null -> "Alternando purificador de ar"
        }
        VehicleAction.SEAT_VENT_DRIVER -> seatLevelPhrase("Ventilação", SeatPosition.DRIVER, snapshot?.seatVentLevel)
        VehicleAction.SEAT_HEAT_DRIVER -> seatLevelPhrase("Aquecimento", SeatPosition.DRIVER, snapshot?.seatHeatLevel)
        VehicleAction.SEAT_VENT_PASSENGER -> seatLevelPhrase("Ventilação", SeatPosition.PASSENGER, snapshot?.seatPassVentLevel)
        VehicleAction.SEAT_HEAT_PASSENGER -> seatLevelPhrase("Aquecimento", SeatPosition.PASSENGER, snapshot?.seatPassHeatLevel)
        VehicleAction.SEAT_ALL_OFF -> "Desligando bancos"

        // --- Condução & Energia DM-i ---
        VehicleAction.DRIVE_MODE_ECO -> "Ativando modo Eco"
        VehicleAction.DRIVE_MODE_NORMAL -> "Ativando modo Normal"
        VehicleAction.DRIVE_MODE_SPORT -> "Ativando modo Sport"
        VehicleAction.DRIVE_MODE_SNOW -> "Ativando modo Neve"
        VehicleAction.REGEN_HIGH -> "Freio regenerativo elevado"
        VehicleAction.REGEN_STANDARD -> "Freio regenerativo padrão"
        VehicleAction.STEERING_COMFORT -> "Direção em modo conforto"
        VehicleAction.STEERING_SPORT -> "Direção em modo esportivo"
        VehicleAction.BRAKE_COMFORT -> "Freio em modo normal"
        VehicleAction.BRAKE_SPORT -> "Freio em modo esportivo"
        VehicleAction.EV_MODE -> "Ativando modo elétrico"
        VehicleAction.HEV_MODE -> "Ativando modo híbrido"
        VehicleAction.SOC_TARGET_OFF -> "Meta de bateria desligada"
        VehicleAction.SOC_TARGET_30 -> "Meta de bateria em 30 por cento"
        VehicleAction.SOC_TARGET_50 -> "Meta de bateria em 50 por cento"
        VehicleAction.SOC_TARGET_70 -> "Meta de bateria em 70 por cento"

        // --- ADAS & Alertas ---
        VehicleAction.LKA_OFF -> "Assistente de faixa desligado"
        VehicleAction.LANE_ASSIST_WARNING -> "Assistente de faixa em avisos"
        VehicleAction.LANE_ASSIST_KEEP -> "Assistente de faixa em manutenção"
        VehicleAction.LANE_ASSIST_BOTH -> "Assistente de faixa em aviso e manutenção"
        VehicleAction.LANE_ASSIST_NORMAL -> "Assistente de faixa em modo normal"
        VehicleAction.LANE_ASSIST_SPORT -> "Assistente de faixa em modo esportivo"
        VehicleAction.SPEED_LIMIT_OFF -> "Alerta de velocidade desligado"
    }

    fun phraseForClimate(cmd: ClimateCommand): String = when (cmd) {
        is ClimateCommand.SetAcPower ->
            if (cmd.on) "Ligando ar-condicionado" else "Desligando ar-condicionado"
        is ClimateCommand.SetAutoMode ->
            if (cmd.auto) "Ar-condicionado em modo automático" else "Ar-condicionado em modo manual"
        is ClimateCommand.SetCompressor ->
            if (cmd.on) "Compressor ligado" else "Compressor desligado"
        is ClimateCommand.SetMaxCool ->
            if (cmd.on) "Ligando ar no máximo e ventilação dos bancos dianteiros" else "Desativando modo máximo do ar-condicionado"
        is ClimateCommand.SetDualZone ->
            if (cmd.dual) "Ativando zona dupla" else "Sincronizando zonas do ar-condicionado"
        is ClimateCommand.SetDriverTemp -> {
            val t = cmd.tempC.coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
            "Temperatura ajustada para $t graus"
        }
        is ClimateCommand.SetPassengerTemp -> {
            val t = cmd.tempC.coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
            "Temperatura do passageiro em $t graus"
        }
        is ClimateCommand.SetFanLevel -> {
            val lvl = cmd.level.coerceIn(0, ClimateCommand.MAX_FAN_LEVEL)
            if (lvl == 0) "Ventilador desligado" else "Ventilador no nível $lvl"
        }
        is ClimateCommand.SetCycleMode -> when (cmd.mode) {
            AcCycleMode.INTERNAL -> "Ativando recirculação interna"
            AcCycleMode.EXTERNAL -> "Ativando entrada de ar externo"
        }
        is ClimateCommand.SetFrontDefrost ->
            if (cmd.on) "Ligando desembaçador dianteiro" else "Desligando desembaçador dianteiro"
        is ClimateCommand.SetRearDefrost ->
            if (cmd.on) "Ligando desembaçador traseiro" else "Desligando desembaçador traseiro"
        is ClimateCommand.SetAirPurifier ->
            if (cmd.on) "Ligando purificador de ar" else "Desligando purificador de ar"
        is ClimateCommand.SetSeatVent ->
            seatLevelPhrase("Ventilação", cmd.seat, cmd.level.coerceIn(0, 2))
        is ClimateCommand.SetSeatHeat ->
            seatLevelPhrase("Aquecimento", cmd.seat, cmd.level.coerceIn(0, 2))
        ClimateCommand.TurnOffAllSeats -> "Desligando bancos"
    }

    fun phraseForActionResult(
        action: VehicleAction,
        report: AutomationReport,
        snapshot: VehicleSnapshot? = null,
        onlyOnSuccess: Boolean = false
    ): String? {
        if (report.success) {
            return phraseForAction(action, snapshot)
        }
        if (onlyOnSuccess) return null
        return failurePhrase(action.label, report.summary)
    }

    fun phraseForClimateResult(
        cmd: ClimateCommand,
        report: AutomationReport,
        onlyOnSuccess: Boolean = false
    ): String? {
        if (report.success) {
            return phraseForClimate(cmd)
        }
        if (onlyOnSuccess) return null
        return failurePhrase(cmd.label, report.summary)
    }

    fun failurePhrase(actionLabel: String, summary: String): String {
        val lower = summary.lowercase()
        return if (lower.contains("park") || lower.contains("não está em p")) {
            "Coloque o carro em P para executar essa ação"
        } else {
            "Não foi possível executar: ${actionLabel.lowercase()}"
        }
    }

    private fun singleWindowPhrase(positionPt: String, level: Int?): String = when {
        level == null -> "Alternando vidro $positionPt"
        level > 5 -> "Abrindo vidro $positionPt"
        else -> "Fechando vidro $positionPt"
    }

    private fun seatLevelPhrase(prefix: String, seat: SeatPosition, level: Int?): String {
        val who = if (seat == SeatPosition.DRIVER) "do motorista" else "do passageiro"
        return when (level) {
            null -> "$prefix banco $who"
            0 -> "$prefix banco $who desligado"
            1 -> "$prefix banco $who no nível 1"
            else -> "$prefix banco $who no nível 2"
        }
    }
}
