package br.com.songplus.companion.extras

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
    data class Action(
        val action: VehicleAction,
        val spokenConfirmation: String,
        val requiresConfirmation: Boolean = false
    ) : VoiceCommandResult()
    data class Climate(val command: ClimateCommand, val spokenConfirmation: String) : VoiceCommandResult()
    data class Split(val spokenConfirmation: String) : VoiceCommandResult()
    data class BassToggle(val enabled: Boolean, val spokenConfirmation: String) : VoiceCommandResult()
    data class SentryToggle(val enabled: Boolean, val spokenConfirmation: String) : VoiceCommandResult()
    data class Unknown(val rawText: String) : VoiceCommandResult()
}

/**
 * Extended navigation and quick-query voice intents exposed separately so existing
 * exhaustive `when (VoiceCommandResult)` callers keep compiling without changes.
 */
sealed class ExtendedVoiceIntent {
    data class NavigateWaze(val query: String?) : ExtendedVoiceIntent()
    data object QueryAutonomy : ExtendedVoiceIntent()
    data object QueryBattery : ExtendedVoiceIntent()
    data object QueryTpms : ExtendedVoiceIntent()
    data object QueryStatus : ExtendedVoiceIntent()
}

/**
 * Parses natural Brazilian Portuguese voice commands for Song Plus DM-i 2024
 * (strictly within supported capabilities) and wraps Android SpeechRecognizer safely.
 */
object VoiceCommandRouter {

    private val OPEN_VERB = Regex("""\b(?:abr(?:ir|e|a)|abaix(?:ar|a|e)|desc(?:er|e|a))\b""")
    private val CLOSE_VERB = Regex("""\b(?:fech(?:ar|a|e)|sub(?:ir|a)|sobe)\b""")
    private val ON_VERB = Regex("""\b(?:lig(?:ar|a|ue|o)|ativ(?:ar|a|e)|acion(?:ar|a|e)|poe|bota|coloc(?:ar|a|e))\b""")
    private val OFF_VERB = Regex("""\b(?:deslig(?:ar|a|ue)|desativ(?:ar|a|e)|par(?:ar|a|e)|apag(?:ar|a|ue)|cancela(?:r)?)\b""")
    private val LOCK_VERB = Regex("""\b(?:trav(?:ar|a|e)|tranc(?:ar|a|e))\b""")
    private val UNLOCK_VERB = Regex("""\b(?:destrav(?:ar|a|e)|destranc(?:ar|a|e))\b""")

    private val WAZE_DEST_REGEX = Regex(
        """\b(?:waze|naveg(?:ar|a|ue)|ir\s+para|rota\s+para|leva(?:r)?\s+(?:para|ao|a|ate))\b(?:\s+(?:para|ao|a|ate|pro|pra))?\s*(.*)$"""
    )

    fun requiresConfirmation(action: VehicleAction): Boolean =
        action == VehicleAction.DOORS_UNLOCK || action == VehicleAction.TRUNK_TOGGLE

    fun parseExtended(utterance: String): ExtendedVoiceIntent? {
        val norm = normalize(utterance)
        return when {
            norm.contains("autonomia") || norm.contains("quanto roda") || norm.contains("quantos quilometros") ->
                ExtendedVoiceIntent.QueryAutonomy
            norm.contains("pneu") || norm.contains("tpms") || norm.contains("calibragem") || norm.contains("pressao dos pneus") ->
                ExtendedVoiceIntent.QueryTpms
            (norm.contains("bateria") || norm.contains("carga") || norm.contains("soc")) &&
                !norm.contains("meta") && !norm.contains("save") && !norm.contains("segur") ->
                ExtendedVoiceIntent.QueryBattery
            norm.contains("status do carro") || norm.contains("como esta o carro") || norm.contains("resumo do carro") ->
                ExtendedVoiceIntent.QueryStatus
            norm.contains("waze") || norm.startsWith("navegar") || norm.startsWith("navega") ||
                norm.startsWith("rota para") || norm.startsWith("ir para") || norm.startsWith("leva para") ||
                norm.startsWith("leva pro") || norm.startsWith("leva pra") -> {
                val dest = WAZE_DEST_REGEX.find(norm)?.groupValues?.get(1)
                    ?.replace(Regex("""^(?:no\s+waze|pelo\s+waze|o\s+waze)\s*"""), "")
                    ?.trim()
                    ?.ifEmpty { null }
                ExtendedVoiceIntent.NavigateWaze(dest)
            }
            else -> null
        }
    }

    fun route(utterance: String): VoiceCommandResult {
        val norm = normalize(utterance)
        val hasOff = OFF_VERB.containsMatchIn(norm)
        val hasOn = ON_VERB.containsMatchIn(norm) && !hasOff
        val hasOpen = OPEN_VERB.containsMatchIn(norm)
        val hasClose = CLOSE_VERB.containsMatchIn(norm)

        return when {
            // --- Freio & Direção ---
            norm.contains("freio") && (norm.contains("normal") || norm.contains("conforto")) ->
                VoiceCommandResult.Action(VehicleAction.BRAKE_COMFORT, "Sistema de freio em modo Normal.")
            norm.contains("freio") && (norm.contains("sport") || norm.contains("esport")) ->
                VoiceCommandResult.Action(VehicleAction.BRAKE_SPORT, "Sistema de freio em modo Sport.")
            norm.contains("direcao") && (norm.contains("sport") || norm.contains("esport") || norm.contains("firme")) ->
                VoiceCommandResult.Action(VehicleAction.STEERING_SPORT, "Direção em modo esportivo.")
            norm.contains("direcao") && (norm.contains("conforto") || norm.contains("normal") || norm.contains("leve")) ->
                VoiceCommandResult.Action(VehicleAction.STEERING_COMFORT, "Direção em modo conforto.")

            // --- ADAS ---
            (norm.contains("alerta de velocidade") || norm.contains("limite de velocidade") || hasWord(norm, "slw")) && (hasOff || norm.contains("tirar")) ->
                VoiceCommandResult.Action(VehicleAction.SPEED_LIMIT_OFF, "Alerta de limite de velocidade desligado.")
            (norm.contains("faixa") || norm.contains("assistente de faixa") || hasWord(norm, "lka")) && hasOff ->
                VoiceCommandResult.Action(VehicleAction.LKA_OFF, "Assistência de faixa desligada.")
            (norm.contains("faixa") || norm.contains("assistente de faixa")) && norm.contains("aviso") ->
                VoiceCommandResult.Action(VehicleAction.LANE_ASSIST_WARNING, "Sistema de faixa em modo Avisos.")
            (norm.contains("faixa") || norm.contains("assistente de faixa")) && norm.contains("manut") ->
                VoiceCommandResult.Action(VehicleAction.LANE_ASSIST_KEEP, "Sistema de faixa em modo Manutenção.")
            (norm.contains("faixa") || norm.contains("assistente de faixa")) && (norm.contains("sport") || norm.contains("esport")) ->
                VoiceCommandResult.Action(VehicleAction.LANE_ASSIST_SPORT, "Assistência de faixa em modo Sport.")
            (norm.contains("faixa") || norm.contains("assistente de faixa")) && norm.contains("normal") ->
                VoiceCommandResult.Action(VehicleAction.LANE_ASSIST_NORMAL, "Assistência de faixa em modo Normal.")

            // --- Modos de condução & Propulsão DM-i ---
            norm.contains("modo neve") || norm.contains("neve") || norm.contains("snow") ->
                VoiceCommandResult.Action(VehicleAction.DRIVE_MODE_SNOW, "Ativando modo Neve.")
            norm.contains("modo eco") || norm == "eco" || (norm.contains("coloca") && hasWord(norm, "eco")) ->
                VoiceCommandResult.Action(VehicleAction.DRIVE_MODE_ECO, "Ativando modo Eco.")
            norm.contains("modo normal") ->
                VoiceCommandResult.Action(VehicleAction.DRIVE_MODE_NORMAL, "Ativando modo Normal.")
            norm.contains("modo sport") || norm.contains("esportivo") ->
                VoiceCommandResult.Action(VehicleAction.DRIVE_MODE_SPORT, "Ativando modo Sport.")
            norm.contains("modo hibrido") || hasWord(norm, "hev") || (norm.contains("usar") && norm.contains("hibrido")) ->
                VoiceCommandResult.Action(VehicleAction.HEV_MODE, "Ativando modo híbrido.")
            norm.contains("modo eletrico") || hasWord(norm, "ev") || (norm.contains("so") && norm.contains("eletrico")) ->
                VoiceCommandResult.Action(VehicleAction.EV_MODE, "Ativando modo elétrico.")
            parseSocTargetVoice(norm) != null -> parseSocTargetVoice(norm)!!
            norm.contains("regen") && (norm.contains("elevad") || norm.contains("alto") || norm.contains("high") || norm.contains("forte")) ->
                VoiceCommandResult.Action(VehicleAction.REGEN_HIGH, "Ativando freio regenerativo elevado.")
            norm.contains("regen") && (norm.contains("padrao") || norm.contains("normal") || norm.contains("baixo") || norm.contains("leve")) ->
                VoiceCommandResult.Action(VehicleAction.REGEN_STANDARD, "Definindo freio regenerativo padrão.")

            // --- Teto Solar, Cortina & Vidros ---
            norm.contains("bascul") && norm.contains("teto") ->
                VoiceCommandResult.Action(VehicleAction.SUNROOF_TILT, "Basculando teto solar.")
            hasOpen && (norm.contains("teto") || norm.contains("sky")) ->
                VoiceCommandResult.Action(VehicleAction.SUNROOF_OPEN, "Abrindo teto solar.")
            hasClose && (norm.contains("teto") || norm.contains("sky")) ->
                VoiceCommandResult.Action(VehicleAction.SUNROOF_CLOSE, "Fechando teto solar.")
            hasOpen && norm.contains("cortina") ->
                VoiceCommandResult.Action(VehicleAction.SUNSHADE_OPEN, "Abrindo cortina do teto.")
            hasClose && norm.contains("cortina") ->
                VoiceCommandResult.Action(VehicleAction.SUNSHADE_CLOSE, "Fechando cortina do teto.")
            norm.contains("fresta") || (norm.contains("ventil") && norm.contains("vidro")) ->
                VoiceCommandResult.Action(VehicleAction.WINDOWS_VENT, "Abrindo fresta nos vidros.")
            hasOpen && norm.contains("vidro") ->
                parseSingleWindowVoice(norm) ?: VoiceCommandResult.Action(VehicleAction.WINDOWS_OPEN_ALL, "Abrindo todos os vidros.")
            hasClose && norm.contains("vidro") ->
                parseSingleWindowVoice(norm) ?: VoiceCommandResult.Action(VehicleAction.WINDOWS_CLOSE_ALL, "Fechando todos os vidros.")

            // --- Porta-malas, Travas & Localizador (sensíveis exigem confirmação) ---
            norm.contains("porta malas") || norm.contains("porta-malas") || norm.contains("mala") ->
                VoiceCommandResult.Action(
                    action = VehicleAction.TRUNK_TOGGLE,
                    spokenConfirmation = "Confirma abrir ou fechar o porta-malas?",
                    requiresConfirmation = true
                )
            UNLOCK_VERB.containsMatchIn(norm) ->
                VoiceCommandResult.Action(
                    action = VehicleAction.DOORS_UNLOCK,
                    spokenConfirmation = "Confirma destravar todas as portas?",
                    requiresConfirmation = true
                )
            LOCK_VERB.containsMatchIn(norm) ->
                VoiceCommandResult.Action(VehicleAction.DOORS_LOCK, "Travando portas.")
            norm.contains("farol") || norm.contains("farois") || norm.contains("buzina") || norm.contains("localizar carro") || norm.contains("achar o carro") ->
                VoiceCommandResult.Action(VehicleAction.LIGHTS_FLASH_HORN, "Piscando faróis e acionando buzina.")

            // --- Clima (Dual Zone, sem fluxo de ar/ionizador/A/C Eco) ---
            hasOff && (norm.contains("max cool") || norm.contains("hot day") || norm.contains("modo calor") ||
                (hasWord(norm, "ar") && norm.contains("max"))) ->
                VoiceCommandResult.Climate(ClimateCommand.SetMaxCool(false), "Desativando modo máximo do ar-condicionado.")
            isMaxCoolHotPhrase(norm) ->
                VoiceCommandResult.Action(
                    VehicleAction.AC_MAX_COOL,
                    "Ligando ar no máximo e ventilação dos bancos dianteiros."
                )
            hasOff && norm.contains("desembacador traseiro") ->
                VoiceCommandResult.Climate(ClimateCommand.SetRearDefrost(false), "Desligando desembaçador traseiro.")
            norm.contains("desembacador traseiro") ->
                VoiceCommandResult.Climate(ClimateCommand.SetRearDefrost(true), "Ligando desembaçador traseiro.")
            hasOff && norm.contains("desembacador") ->
                VoiceCommandResult.Climate(ClimateCommand.SetFrontDefrost(false), "Desligando desembaçador dianteiro.")
            norm.contains("desembacador") ->
                VoiceCommandResult.Climate(ClimateCommand.SetFrontDefrost(true), "Ligando desembaçador dianteiro.")
            hasOff && (hasWord(norm, "ar") || norm.contains("ar-condicionado") || norm.contains("ar condicionado") || hasWord(norm, "ac")) ->
                VoiceCommandResult.Action(VehicleAction.AC_OFF, "Desligando ar-condicionado.")
            hasOn && (hasWord(norm, "ar") || norm.contains("ar-condicionado") || norm.contains("ar condicionado") || hasWord(norm, "ac")) &&
                Regex("""\d{2}""").find(norm) == null ->
                VoiceCommandResult.Climate(ClimateCommand.SetAcPower(true), "Ligando ar-condicionado.")
            norm.contains("ar auto") || (norm.contains("modo auto") && hasWord(norm, "ar")) ->
                VoiceCommandResult.Climate(ClimateCommand.SetAutoMode(!hasOff), if (hasOff) "Ar-condicionado em modo manual." else "Ar-condicionado em modo AUTO.")
            norm.contains("recircul") ->
                VoiceCommandResult.Climate(ClimateCommand.SetCycleMode(if (hasOff) AcCycleMode.EXTERNAL else AcCycleMode.INTERNAL), if (hasOff) "Ativando entrada de ar externo." else "Ativando recirculação interna.")
            norm.contains("ar externo") ->
                VoiceCommandResult.Climate(ClimateCommand.SetCycleMode(AcCycleMode.EXTERNAL), "Ativando entrada de ar externo.")
            norm.contains("purificador") || norm.contains("pm25") || norm.contains("pm 2.5") ->
                VoiceCommandResult.Climate(ClimateCommand.SetAirPurifier(!hasOff), if (hasOff) "Purificador desligado." else "Purificador PM2.5 ligado.")
            norm.contains("sincronizar") && (hasWord(norm, "ar") || norm.contains("temp")) ->
                VoiceCommandResult.Climate(ClimateCommand.SetDualZone(false), "Sincronizando zonas do ar-condicionado.")
            norm.contains("zona dupla") ->
                VoiceCommandResult.Climate(ClimateCommand.SetDualZone(!hasOff), if (hasOff) "Sincronizando zonas do ar-condicionado." else "Ativando zona dupla.")

            // --- Bancos Dianteiros (únicos climatizados no 2024 BR) ---
            hasOff && norm.contains("banco") && !norm.contains("aquec") && !norm.contains("ventil") ->
                VoiceCommandResult.Climate(ClimateCommand.TurnOffAllSeats, "Desligando aquecimento e ventilação dos bancos.")
            parseSeatVoice(norm) != null -> parseSeatVoice(norm)!!
            parseTempVoice(norm) != null -> parseTempVoice(norm)!!
            parseFanVoice(norm) != null -> parseFanVoice(norm)!!

            // --- Multimídia & Overlays ---
            norm.contains("split") || (norm.contains("waze") && norm.contains("youtube")) ->
                VoiceCommandResult.Split("Abrindo tela dividida customizada.")
            hasOn && (norm.contains("bass") || norm.contains("grave")) ->
                VoiceCommandResult.BassToggle(true, "Bass Booster ativado.")
            hasOff && (norm.contains("bass") || norm.contains("grave")) ->
                VoiceCommandResult.BassToggle(false, "Bass Booster desativado.")
            hasOn && norm.contains("sentinela") ->
                VoiceCommandResult.SentryToggle(true, "Modo Sentinela armado.")
            hasOff && norm.contains("sentinela") ->
                VoiceCommandResult.SentryToggle(false, "Modo Sentinela desarmado.")
            else -> VoiceCommandResult.Unknown(utterance)
        }
    }

    private fun isMaxCoolHotPhrase(norm: String): Boolean {
        if (hasWord(norm, "ar") && (norm.contains("max") || norm.contains("gela"))) return true
        return norm.contains("esta calor") ||
            norm.contains("ta calor") ||
            norm.contains("com calor") ||
            norm.contains("muito calor") ||
            norm.contains("muito quente") ||
            norm.contains("calorao") ||
            norm.contains("resfriar cabine") ||
            norm.contains("resfria a cabine") ||
            norm.contains("resfriar a cabine") ||
            norm.contains("resfria cabine") ||
            norm.contains("refrigerar no maximo") ||
            norm.contains("refrigera no maximo") ||
            norm.contains("gela tudo") ||
            norm.contains("max cool") ||
            norm.contains("hot day") ||
            norm.contains("modo calor")
    }

    private fun parseSocTargetVoice(norm: String): VoiceCommandResult.Action? {
        if (!norm.contains("meta") && !norm.contains("save") && !norm.contains("segurar bateria")) return null
        return when {
            norm.contains("70") -> VoiceCommandResult.Action(VehicleAction.SOC_TARGET_70, "Meta de bateria em 70 por cento.")
            norm.contains("50") -> VoiceCommandResult.Action(VehicleAction.SOC_TARGET_50, "Meta de bateria em 50 por cento.")
            norm.contains("30") -> VoiceCommandResult.Action(VehicleAction.SOC_TARGET_30, "Meta de bateria em 30 por cento.")
            OFF_VERB.containsMatchIn(norm) || norm.contains("zero") || norm.contains(" 0") ->
                VoiceCommandResult.Action(VehicleAction.SOC_TARGET_OFF, "Meta de bateria desligada.")
            else -> null
        }
    }

    private fun parseSingleWindowVoice(norm: String): VoiceCommandResult.Action? = when {
        norm.contains("traseiro esquerdo") -> VoiceCommandResult.Action(VehicleAction.WINDOW_RL_TOGGLE, "Alternando vidro traseiro esquerdo.")
        norm.contains("traseiro direito") -> VoiceCommandResult.Action(VehicleAction.WINDOW_RR_TOGGLE, "Alternando vidro traseiro direito.")
        norm.contains("passageiro") || norm.contains("dianteiro direito") || norm.contains("carona") ->
            VoiceCommandResult.Action(VehicleAction.WINDOW_FR_TOGGLE, "Alternando vidro dianteiro direito.")
        norm.contains("motorista") || norm.contains("dianteiro esquerdo") ->
            VoiceCommandResult.Action(VehicleAction.WINDOW_FL_TOGGLE, "Alternando vidro dianteiro esquerdo.")
        else -> null
    }

    private fun parseTempVoice(norm: String): VoiceCommandResult.Climate? {
        val m = Regex("""(?:temperatura|temp|ar(?:\s+condicionado)?|poe|coloc(?:ar|a|e)|ajust(?:ar|a|e)|bota)?\s*(?:do\s+|da\s+)?(passageiro|motorista|carona)?\s*(?:para|em|no|na)?\s*(\d{2})\s*(?:graus?)?""").find(norm)
            ?: return null
        val zone = m.groupValues[1]
        val temp = m.groupValues[2].toIntOrNull()?.takeIf { it in ClimateCommand.MIN_TEMP_C..ClimateCommand.MAX_TEMP_C }
            ?: return null
        val hasTempContext = norm.contains("temp") || norm.contains("grau") || hasWord(norm, "ar") || norm.contains("poe") || norm.contains("coloc") || norm.contains("bota") || norm.contains("ajust")
        if (!hasTempContext) return null
        return if (zone == "passageiro" || zone == "carona") {
            VoiceCommandResult.Climate(ClimateCommand.SetPassengerTemp(temp), "Temperatura do passageiro em ${temp} graus.")
        } else {
            VoiceCommandResult.Climate(ClimateCommand.SetDriverTemp(temp), "Temperatura ajustada para ${temp} graus.")
        }
    }

    private fun parseFanVoice(norm: String): VoiceCommandResult.Climate? {
        val m = Regex("""(?:ventilador|ventoinha|vento|ar)\s*(?:nivel|no|para|em)?\s*([0-7])\b""").find(norm)
            ?: return null
        val lvl = m.groupValues[1].toIntOrNull() ?: return null
        return VoiceCommandResult.Climate(ClimateCommand.SetFanLevel(lvl), if (lvl == 0) "Ventilador desligado." else "Ventilador no nível $lvl.")
    }

    private fun parseSeatVoice(norm: String): VoiceCommandResult? {
        if (!norm.contains("banco")) return null
        val isHeat = norm.contains("aquec") || norm.contains("esquent") || norm.contains("quente")
        val isVent = norm.contains("ventil") || norm.contains("resfri") || norm.contains("frio") || norm.contains("refrig")
        if (!isHeat && !isVent) return null

        val mentionsDriver = norm.contains("motorista")
        val mentionsPassenger = norm.contains("passageiro") || norm.contains("carona")
        val mentionsBothSeats = (mentionsDriver && mentionsPassenger) ||
            norm.contains("dois bancos") ||
            norm.contains("ambos") ||
            (hasWord(norm, "bancos") && !mentionsDriver && !mentionsPassenger)

        val level = when {
            OFF_VERB.containsMatchIn(norm) || norm.contains("zero") || norm.contains(" 0") || norm.contains("off") -> 0
            norm.contains("nivel 1") || norm.contains("baixo") || norm.contains(" 1") -> 1
            norm.contains("nivel 2") || norm.contains("alto") || norm.contains("max") || norm.contains(" 2") -> 2
            else -> 2
        }

        if (level == 0 && mentionsBothSeats) {
            return VoiceCommandResult.Climate(
                ClimateCommand.TurnOffAllSeats,
                "Desligando aquecimento e ventilação dos bancos."
            )
        }
        if (isVent && level > 0 && mentionsBothSeats) {
            return VoiceCommandResult.Action(
                VehicleAction.AC_MAX_COOL,
                "Ligando ar no máximo e ventilação dos bancos dianteiros."
            )
        }

        val seat = when {
            mentionsPassenger && !mentionsDriver -> SeatPosition.PASSENGER
            else -> SeatPosition.DRIVER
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

    private fun isDeviceOffline(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching false
        val net = cm.activeNetwork ?: return@runCatching true
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching true
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    fun startListening(
        context: Context,
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        preferOffline: Boolean? = null
    ): SpeechRecognizer? {
        return runCatching {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onError("Reconhecimento de voz não disponível nesta central.")
                return null
            }
            val useOffline = preferOffline ?: isDeviceOffline(context)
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
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                if (useOffline) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }
            recognizer.startListening(intent)
            recognizer
        }.getOrElse {
            onError("Falha ao iniciar voz: ${it.message}")
            null
        }
    }
}
