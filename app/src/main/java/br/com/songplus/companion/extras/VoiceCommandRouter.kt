package br.com.songplus.companion.extras

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import br.com.songplus.companion.automation.VehicleAction
import java.text.Normalizer

sealed class VoiceCommandResult {
    data class Action(val action: VehicleAction, val spokenConfirmation: String) : VoiceCommandResult()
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
            norm.contains("ar") && (norm.contains("max") || norm.contains("gela")) ->
                VoiceCommandResult.Action(VehicleAction.AC_MAX_COOL, "Ligando ar-condicionado no máximo.")
            norm.contains("desligar") && norm.contains("ar") ->
                VoiceCommandResult.Action(VehicleAction.AC_OFF, "Desligando ar-condicionado.")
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
