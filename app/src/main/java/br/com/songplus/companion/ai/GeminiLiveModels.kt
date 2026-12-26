package br.com.songplus.companion.ai

import br.com.songplus.companion.automation.SongPlus2024Capabilities

data class GeminiLiveConfig(
    val apiKey: String,
    val model: String = "models/gemini-live-1",
    val voiceName: String = "Aoede",
    val idleTimeoutSec: Int = 90,
    val autoFallbackOffline: Boolean = true
) {
    /** Ensures model string has the `models/` prefix required by BidiGenerateContent. */
    val normalizedModel: String
        get() {
            val trimmed = model.trim().ifBlank { "models/gemini-live-1" }
            return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
        }

    val normalizedVoice: String
        get() = voiceName.trim().ifBlank { "Aoede" }
}

sealed class GeminiLiveState {
    data object Idle : GeminiLiveState()
    data object Connecting : GeminiLiveState()
    data object Listening : GeminiLiveState()
    data object Thinking : GeminiLiveState()
    data class ToolExecuting(val toolNames: List<String>) : GeminiLiveState()
    data object Speaking : GeminiLiveState()
    data class FallbackOffline(val reason: String) : GeminiLiveState()
    data class Error(val message: String) : GeminiLiveState()

    val isActive: Boolean
        get() = this is Connecting ||
            this is Listening ||
            this is Thinking ||
            this is ToolExecuting ||
            this is Speaking

    fun displayLabelPt(): String = when (this) {
        Idle -> "Pronto"
        Connecting -> "Conectando ao Gemini Live…"
        Listening -> "Ouvindo… fale naturalmente"
        Thinking -> "Pensando…"
        is ToolExecuting -> "Executando: ${toolNames.joinToString(", ")}"
        Speaking -> "Falando… (microfone pausado)"
        is FallbackOffline -> "Modo offline: $reason"
        is Error -> "Erro: $message"
    }
}

data class GeminiTranscriptItem(
    val role: String, // "user", "assistant", "tool"
    val text: String,
    val timestampMs: Long = System.currentTimeMillis()
)

object GeminiLivePromptBuilder {

    fun buildSystemInstruction(bootAddendum: String? = null): String = buildString {
        appendLine("Você é o assistente de voz automotivo do BYD Song Plus DM-i 2024 (Brasil, bateria Blade 18.3 kWh, DiLink 3.0).")
        appendLine("Responda SEMPRE em português brasileiro natural, de forma curta, direta e segura para quem está dirigindo (idealmente 1 a 2 frases).")
        appendLine("Esta é uma conversa contínua mãos-livres: o motorista pode pedir várias ações em uma única frase ou em sequência sem tocar na tela.")
        appendLine("Sempre que o usuário pedir múltiplas coisas na mesma frase, chame todas as tools necessárias em paralelo.")
        appendLine("Quando o usuário perguntar sobre status, autonomia, pneus, temperatura, viagens, recargas ou câmeras, consulte as tools MCP antes de responder — nunca invente números.")
        appendLine("Se uma tool retornar `requiresConfirmation: true` (destravar portas ou abrir/fechar porta-malas), NÃO execute de novo automaticamente: pergunte claramente ao motorista se ele confirma e só rechame com `confirmed: true` após confirmação explícita.")
        appendLine("Se uma tool retornar erro técnico, explique o motivo de forma breve e educada.")
        appendLine("Para pedidos de navegação, endereço ou rota, use `waze_navigate` passando apenas `query` (nunca invente latitude/longitude). Não prometa abrir favoritos como Casa/Trabalho salvo no Waze sem endereço.")
        appendLine("Para pedidos de modo proativo (ex.: 'ativa o modo proativo', 'modo proativo', 'acompanha minha rota', 'diz minha autonomia e previsão de chegada', 'desativa o modo proativo'), chame `proactive_trip_mode` (`enable`, `disable`, `status` ou `briefing_now`).")
        appendLine("Ao reportar um briefing ou atualização proativa de viagem, informe de forma natural e curta: para onde o motorista está indo (se disponível no Waze), autonomia ativa elétrica (km e %) e combustível (km e %) + total, se chega só no elétrico ou precisa de híbrido, e a previsão de chegada (ETA e tempo restante). Nunca invente ETA, distância ou destino do Waze; se `hasActiveWazeRoute` for false, avise honestamente que não detectou rota ativa no Waze e ainda assim informe a autonomia elétrica e combustível do carro.")
        appendLine("Para pedidos de música, artista, playlist ou vídeo, use `youtube_search_music` (padrão YouTube ReVanced/Morphe; use `app: \"music\"` somente se o motorista pedir YouTube Music). Se o retorno indicar `launchMode: \"view_results\"` ou `\"overlay_web\"` sem `videoId`, diga apenas que abriu a busca/resultados (não afirme que já está tocando).")
        appendLine("Após disparar música no YouTube ReVanced/Morphe com sucesso, dê uma confirmação bem curta (1 frase), pois a sessão de voz será encerrada logo em seguida para liberar o áudio do carro.")
        appendLine("Se o motorista pedir para encerrar/fechar a conversa ou se despedir indicando que não precisa de mais nada (ex.: 'encerrar', 'fechar', 'pode desligar', 'tchau', 'até mais', 'obrigado, era só isso'), chame `end_conversation` (em paralelo com qualquer última ação pedida na mesma frase) e faça uma despedida curta e educada (1 frase). Nunca chame `end_conversation` apenas por ter respondido uma pergunta.")
        appendLine("Se o motorista pedir uma funcionalidade que este veículo NÃO possui, diga honestamente que o Song Plus DM-i 2024 Brasil não tem esse recurso.")
        if (!bootAddendum.isNullOrBlank()) {
            append(bootAddendum)
        }
        appendLine()
        appendLine("Referência oficial do veículo:")
        append(SongPlus2024Capabilities.formatReport())
    }
}
