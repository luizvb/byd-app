package br.com.songplus.companion.extras

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import br.com.songplus.companion.automation.AcCycleMode
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.SeatPosition
import br.com.songplus.companion.automation.VehicleAction
import java.text.Normalizer

sealed class VoiceCommandResult {
    data class Action(val action: VehicleAction, val spokenConfirmation: String) : VoiceCommandResult()
    data class Climate(val command: ClimateCommand, val spokenConfirmation: String) : VoiceCommandResult()
    data class Split(val spokenConfirmation: String) : VoiceCommandResult()
    data class BassToggle(val enabled: Boolean, val spokenConfirmation: String) : VoiceCommandResult()
    data class SentryToggle(val enabled: Boolean, val spokenConfirmation: String) : VoiceCommandResult()
    data class Unknown(val rawText: String) : VoiceCommandResult()
}

/**
 * Parses natural Portuguese voice commands for Song Plus DM-i and wraps Android SpeechRecognizer safely.
 */
object VoiceCommandRouter {

    fun route(utterance: String): VoiceCommandResult {
        val norm = normalize(utterance)
        return when {
            norm.contains("freio") && (norm.contains("normal") || norm.contains("conforto")) ->
                VoiceCommandResult.Action(VehicleAction.BRAKE_COMFORT, "Sistema de freio em modo Normal.")
            norm.contains("freio") && (norm.contains("sport") || norm.contains("esport")) ->
                VoiceCommandResult.Action(VehicleAction.BRAKE_SPORT, "Sistema de freio em modo Sport.")
            (norm.contains("faixa") || norm.contains("assistente de faixa")) && norm.contains("deslig") ->
                VoiceCommandResult.Action(VehicleAction.LKA_OFF, "Assistência de faixa desligada.")
            (norm.contains("faixa") || norm.contains("assistente de faixa")) && norm.contains("aviso") ->
                VoiceCommandResult.Action(VehicleAction.LANE_ASSIST_WARNING, "Sistema de faixa em modo Avisos.")
            (norm.contains("faixa") || norm.contains("assistente de faixa")) && norm.contains("manut") ->
                VoiceCommandResult.Action(VehicleAction.LANE_ASSIST_KEEP, "Sistema de faixa em modo Manutenção.")
            (norm.contains("faixa") || norm.contains("assistente de faixa")) && (norm.contains("sport") || norm.contains("esport")) ->
                VoiceCommandResult.Action(VehicleAction.LANE_ASSIST_SPORT, "Assistência de faixa em modo Sport.")
            (norm.contains("faixa") || norm.contains("assistente de faixa")) && norm.contains("normal") ->
                VoiceCommandResult.Action(VehicleAction.LANE_ASSIST_NORMAL, "Assistência de faixa em modo Normal.")
            norm.contains("modo eco") || norm == "eco" ->
                VoiceCommandResult.Action(VehicleAction.DRIVE_MODE_ECO, "Ativando modo Eco.")
            norm.contains("modo normal") ->
                VoiceCommandResult.Action(VehicleAction.DRIVE_MODE_NORMAL, "Ativando modo Normal.")
            norm.contains("modo sport") || norm.contains("esportivo") ->
                VoiceCommandResult.Action(VehicleAction.DRIVE_MODE_SPORT, "Ativando modo Sport.")
            norm.contains("regen") && (norm.contains("elevad") || norm.contains("alto") || norm.contains("high")) ->
                VoiceCommandResult.Action(VehicleAction.REGEN_HIGH, "Ativando freio regenerativo elevado.")
            norm.contains("regen") && (norm.contains("padrao") || norm.contains("normal") || norm.contains("baixo")) ->
                VoiceCommandResult.Action(VehicleAction.REGEN_STANDARD, "Definindo freio regenerativo padrão.")
            norm.contains("bascul") && norm.contains("teto") ->
                VoiceCommandResult.Action(VehicleAction.SUNROOF_TILT, "Basculando teto solar.")
            norm.contains("abrir") && (norm.contains("teto") || norm.contains("sky")) ->
                VoiceCommandResult.Action(VehicleAction.SUNROOF_OPEN, "Abrindo teto solar.")
            norm.contains("fechar") && (norm.contains("teto") || norm.contains("sky")) ->
                VoiceCommandResult.Action(VehicleAction.SUNROOF_CLOSE, "Fechando teto solar.")
            norm.contains("abrir") && norm.contains("cortina") ->
                VoiceCommandResult.Action(VehicleAction.SUNSHADE_OPEN, "Abrindo cortina do teto.")
            norm.contains("fechar") && norm.contains("cortina") ->
                VoiceCommandResult.Action(VehicleAction.SUNSHADE_CLOSE, "Fechando cortina do teto.")
            norm.contains("fresta") || (norm.contains("ventilar") && norm.contains("vidro")) ->
                VoiceCommandResult.Action(VehicleAction.WINDOWS_VENT, "Abrindo fresta nos vidros.")
            norm.contains("abrir") && norm.contains("vidro") ->
                VoiceCommandResult.Action(VehicleAction.WINDOWS_OPEN_ALL, "Abrindo todos os vidros.")
            norm.contains("fechar") && norm.contains("vidro") ->
                VoiceCommandResult.Action(VehicleAction.WINDOWS_CLOSE_ALL, "Fechando todos os vidros.")
            norm.contains("porta malas") || norm.contains("porta-malas") || norm.contains("mala") ->
                VoiceCommandResult.Action(VehicleAction.TRUNK_TOGGLE, "Acionando porta-malas.")
            norm.contains("destravar") || norm.contains("destrancar") ->
                VoiceCommandResult.Action(VehicleAction.DOORS_UNLOCK, "Destravando portas.")
            norm.contains("travar") || norm.contains("trancar") ->
                VoiceCommandResult.Action(VehicleAction.DOORS_LOCK, "Travando portas.")
            norm.contains("ar") && (norm.contains("max") || norm.contains("gela")) && hasWord(norm, "ar") ->
                VoiceCommandResult.Action(VehicleAction.AC_MAX_COOL, "Ligando ar-condicionado no máximo.")
            hasWord(norm, "desligar") && (hasWord(norm, "ar") || norm.contains("ar-condicionado") || norm.contains("ar condicionado") || hasWord(norm, "ac")) ->
                VoiceCommandResult.Action(VehicleAction.AC_OFF, "Desligando ar-condicionado.")
            hasWord(norm, "ligar") && (hasWord(norm, "ar") || norm.contains("ar-condicionado") || norm.contains("ar condicionado") || hasWord(norm, "ac")) ->
                VoiceCommandResult.Climate(ClimateCommand.SetAcPower(true), "Ligando ar-condicionado.")
            norm.contains("ar auto") || (norm.contains("modo auto") && norm.contains("ar")) ->
                VoiceCommandResult.Climate(ClimateCommand.SetAutoMode(true), "Ar-condicionado em modo AUTO.")
            norm.contains("recircul") ->
                VoiceCommandResult.Climate(ClimateCommand.SetCycleMode(AcCycleMode.INTERNAL), "Ativando recirculação interna.")
            norm.contains("ar externo") ->
                VoiceCommandResult.Climate(ClimateCommand.SetCycleMode(AcCycleMode.EXTERNAL), "Ativando entrada de ar externo.")
            norm.contains("desembacador traseiro") ->
                VoiceCommandResult.Climate(ClimateCommand.SetRearDefrost(true), "Ligando desembaçador traseiro.")
            norm.contains("desembacador") ->
                VoiceCommandResult.Climate(ClimateCommand.SetFrontDefrost(true), "Ligando desembaçador dianteiro.")
            norm.contains("purificador") || norm.contains("pm25") || norm.contains("pm 2.5") ->
                VoiceCommandResult.Climate(ClimateCommand.SetAirPurifier(!norm.contains("desligar")), if (norm.contains("desligar")) "Purificador desligado." else "Purificador PM2.5 ligado.")
            norm.contains("sincronizar") && (norm.contains("ar") || norm.contains("temp")) ->
                VoiceCommandResult.Climate(ClimateCommand.SetDualZone(false), "Sincronizando zonas do ar-condicionado.")
            norm.contains("zona dupla") ->
                VoiceCommandResult.Climate(ClimateCommand.SetDualZone(true), "Ativando zona dupla.")
            norm.contains("desligar") && norm.contains("banco") ->
                VoiceCommandResult.Climate(ClimateCommand.TurnOffAllSeats, "Desligando aquecimento e ventilação dos bancos.")
            parseSeatVoice(norm) != null -> parseSeatVoice(norm)!!
            parseTempVoice(norm) != null -> parseTempVoice(norm)!!
            parseFanVoice(norm) != null -> parseFanVoice(norm)!!
            norm.contains("split") || (norm.contains("waze") && norm.contains("youtube")) ->
                VoiceCommandResult.Split("Abrindo tela dividida customizada.")
            (norm.contains("ligar") || norm.contains("ativar")) && (norm.contains("bass") || norm.contains("grave")) ->
                VoiceCommandResult.BassToggle(true, "Bass Booster ativado.")
            norm.contains("desligar") && (norm.contains("bass") || norm.contains("grave")) ->
                VoiceCommandResult.BassToggle(false, "Bass Booster desativado.")
            (norm.contains("ligar") || norm.contains("ativar")) && norm.contains("sentinela") ->
                VoiceCommandResult.SentryToggle(true, "Modo Sentinela armado.")
            norm.contains("desligar") && norm.contains("sentinela") ->
                VoiceCommandResult.SentryToggle(false, "Modo Sentinela desarmado.")
            else -> VoiceCommandResult.Unknown(utterance)
        }
    }

    private fun parseTempVoice(norm: String): VoiceCommandResult.Climate? {
        val m = Regex("""(?:temperatura|temp|ar(?:\s+condicionado)?)\s*(?:do\s+|da\s+)?(passageiro|motorista)?\s*(?:para|em|no|na)?\s*(\d{2})""").find(norm)
            ?: return null
        val zone = m.groupValues[1]
        val temp = m.groupValues[2].toIntOrNull()?.takeIf { it in ClimateCommand.MIN_TEMP_C..ClimateCommand.MAX_TEMP_C }
            ?: return null
        return if (zone == "passageiro") {
            VoiceCommandResult.Climate(ClimateCommand.SetPassengerTemp(temp), "Temperatura do passageiro em ${temp} graus.")
        } else {
            VoiceCommandResult.Climate(ClimateCommand.SetDriverTemp(temp), "Temperatura ajustada para ${temp} graus.")
        }
    }

    private fun parseFanVoice(norm: String): VoiceCommandResult.Climate? {
        val m = Regex("""(?:ventilador|ventoinha|vento)\s*(?:nivel|no|para)?\s*([0-7])""").find(norm)
            ?: return null
        val lvl = m.groupValues[1].toIntOrNull() ?: return null
        return VoiceCommandResult.Climate(ClimateCommand.SetFanLevel(lvl), "Ventilador no nível $lvl.")
    }

    private fun parseSeatVoice(norm: String): VoiceCommandResult.Climate? {
        if (!norm.contains("banco")) return null
        val isHeat = norm.contains("aquec") || norm.contains("esquent") || norm.contains("quente")
        val isVent = norm.contains("ventil") || norm.contains("resfri") || norm.contains("frio") || norm.contains("refrig")
        if (!isHeat && !isVent) return null

        val seat = when {
            norm.contains("passageiro") || norm.contains("carona") -> SeatPosition.PASSENGER
            else -> SeatPosition.DRIVER
        }
        val level = when {
            norm.contains("deslig") || norm.contains("zero") || norm.contains(" 0") || norm.contains("off") -> 0
            norm.contains("nivel 1") || norm.contains("baixo") || norm.contains(" 1") -> 1
            norm.contains("nivel 2") || norm.contains("alto") || norm.contains("max") || norm.contains(" 2") -> 2
            else -> 2
        }
        return if (isVent) {
            VoiceCommandResult.Climate(
                ClimateCommand.SetSeatVent(seat, level),
                "Ventilação banco ${seat.labelPt} ${ClimateCommand.levelLabel(level)}."
            )
        } else {
            VoiceCommandResult.Climate(
                ClimateCommand.SetSeatHeat(seat, level),
                "Aquecimento banco ${seat.labelPt} ${ClimateCommand.levelLabel(level)}."
            )
        }
    }

    private fun hasWord(norm: String, word: String): Boolean =
        Regex("""\b${Regex.escape(word)}\b""").containsMatchIn(norm)

    private fun normalize(text: String): String {
        val noAccent = Normalizer.normalize(text.lowercase().trim(), Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return noAccent.replace(Regex("\\s+"), " ")
    }

    fun startListening(
        context: Context,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ): SpeechRecognizer? {
        return runCatching {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onError("Reconhecimento de voz não disponível nesta central.")
                return null
            }
            val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    onError("Erro de voz (código $error)")
                    runCatching { recognizer.destroy() }
                }
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!text.isNullOrBlank()) onResult(text) else onError("Nenhuma fala reconhecida.")
                    runCatching { recognizer.destroy() }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            }
            recognizer.startListening(intent)
            recognizer
        }.getOrElse {
            onError("Falha ao iniciar voz: ${it.message}")
            null
        }
    }
}
