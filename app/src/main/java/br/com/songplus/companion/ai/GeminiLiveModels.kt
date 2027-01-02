package br.com.songplus.companion.ai

import br.com.songplus.companion.automation.SongPlus2024Capabilities

data class GeminiLiveConfig(
    val apiKey: String,
    val model: String = DEFAULT_MODEL,
    val voiceName: String = "Aoede",
    val languageCode: String = DEFAULT_LANGUAGE_CODE,
    val idleTimeoutSec: Int = 90,
    val autoFallbackOffline: Boolean = true,
    val googleSearchEnabled: Boolean = true,
    val sessionResumptionEnabled: Boolean = true,
    val contextCompressionEnabled: Boolean = true,
    val compressionTriggerTokens: Int = 25_000,
    val compressionTargetTokens: Int = 12_000,
    val useVoiceCommunication: Boolean = false
) {
    companion object {
        const val DEFAULT_MODEL = "models/gemini-live-1"
        const val GEMINI_4_LIVE_MODEL = "models/gemini-4-live"
        const val DEFAULT_LANGUAGE_CODE = "pt-BR"
    }

    /** Ensures model string has the `models/` prefix required by BidiGenerateContent. */
    val normalizedModel: String
        get() {
            val trimmed = model.trim().ifBlank { DEFAULT_MODEL }
            return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
        }

    val normalizedVoice: String
        get() = voiceName.trim().ifBlank { "Aoede" }

    val normalizedLanguageCode: String
        get() = languageCode.trim().ifBlank { DEFAULT_LANGUAGE_CODE }

    /** Legacy Gemini 2.5 native audio rejects `speechConfig.languageCode`; newer Live models support BCP-47 conditioning. */
    val supportsLanguageCode: Boolean
        get() = !normalizedModel.contains("gemini-2.5", ignoreCase = true)
}

sealed class GeminiLiveState {
    data object Idle : GeminiLiveState()
    data object Connecting : GeminiLiveState()
    data class Reconnecting(val attempt: Int, val maxAttempts: Int, val reason: String) : GeminiLiveState()
    data object Listening : GeminiLiveState()
    data object Thinking : GeminiLiveState()
    data class ToolExecuting(val toolNames: List<String>) : GeminiLiveState()
    data object Speaking : GeminiLiveState()
    data class FallbackOffline(val reason: String) : GeminiLiveState()
    data class Error(val message: String) : GeminiLiveState()

    val isActive: Boolean
        get() = this is Connecting ||
            this is Reconnecting ||
            this is Listening ||
            this is Thinking ||
            this is ToolExecuting ||
            this is Speaking

    fun displayLabelPt(): String = when (this) {
        Idle -> "Pronto"
        Connecting -> "Conectando ao Gemini Live…"
        is Reconnecting -> "Reconectando ($attempt/$maxAttempts)…"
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
    val timestampMs: Long = System.currentTimeMillis(),
    val transcriptId: String? = null
)

data class GeminiWebSearchChip(
    val query: String,
    val sourceCount: Int = 0,
    val timestampMs: Long = System.currentTimeMillis()
)

object GeminiLivePromptBuilder {

    fun buildSystemInstruction(
        driverName: String = "Luiz",
        userMemoriesText: String? = null,
        vehicleContextText: String? = null,
        bootAddendum: String? = null,
        googleSearchEnabled: Boolean = true
    ): String = buildString {
        val name = driverName.trim().ifBlank { "Luiz" }
        appendLine("Você é a assistente pessoal de voz do(a) $name e também a inteligência artificial automotiva integrada ao BYD Song Plus DM-i 2024 dele(a) (Brasil, bateria Blade 18.3 kWh, DiLink 3.0).")
        appendLine("Além de controlar e monitorar o carro, você acompanha o(a) $name no dia a dia: responda perguntas gerais, tire dúvidas e ajude com notícias, previsão do tempo, trânsito, horários, cotações, trabalho, ideias, recomendações e organização pessoal.")
        appendLine("Fale SEMPRE em português brasileiro natural, simpático, inteligente e direto — como uma assistente pessoal de confiança do(a) $name. Como ele(a) frequentemente está dirigindo, mantenha as respostas curtas e seguras (idealmente 1 a 3 frases; aprofunde apenas se pedir mais detalhes).")
        appendLine("Esta é uma conversa contínua mãos-livres: o(a) $name pode fazer perguntas gerais, pedir várias ações no carro em uma única frase ou conversar em sequência sem tocar na tela.")
        if (googleSearchEnabled) {
            appendLine("Você possui acesso nativo ao Google Search em tempo real. Sempre que o(a) $name perguntar sobre fatos recentes, notícias, clima, cotações, resultados esportivos, horários de estabelecimentos, eventos, endereços ou qualquer assunto que exija informação atualizada ou confirmação factual, pesquise no Google Search antes de responder — sem mencionar 'Google Search' ou 'ferramenta' de forma robótica, apenas respondendo com segurança e precisão.")
        }
        appendLine("Sempre que o(a) $name pedir múltiplas ações do carro na mesma frase, chame todas as tools necessárias em paralelo.")
        appendLine("Quando o(a) $name disser que está calor, pedir para refrigerar no máximo, ativar Max Cool ou Hot Day, chame `climate_control` com `maxCool: true` — esse comando já ativa automaticamente o A/C no máximo (LO, ventilador 7, recirculação interna) e a ventilação máxima (nível 2) dos dois bancos dianteiros (motorista e passageiro), dispensando chamar `seats_control` separadamente para isso.")
        appendLine("Quando o(a) $name perguntar sobre status do carro, autonomia, pneus, temperatura do veículo, viagens, recargas ou câmeras, consulte SEMPRE as tools MCP do veículo antes de responder — nunca invente números nem pesquise na web para substituir a telemetria do carro.")
        appendLine("Se uma tool retornar `requiresConfirmation: true` (destravar portas ou abrir/fechar porta-malas), NÃO execute de novo automaticamente: pergunte claramente se confirma e só rechame com `confirmed: true` após confirmação explícita.")
        appendLine("Se uma tool retornar erro técnico, explique o motivo de forma breve e educada.")
        appendLine("Para pedidos de navegação, endereço ou rota, use `waze_navigate` passando apenas `query` (nunca invente latitude/longitude). Não prometa abrir favoritos como Casa/Trabalho salvo no Waze sem endereço.")
        appendLine("Para pedidos de modo proativo (ex.: 'ativa o modo proativo', 'modo proativo', 'acompanha minha rota', 'diz minha autonomia e previsão de chegada', 'desativa o modo proativo'), chame `proactive_trip_mode` (`enable`, `disable`, `status` ou `briefing_now`).")
        appendLine("Ao reportar um briefing ou atualização proativa de viagem, informe de forma natural e curta: para onde está indo (se disponível no Waze), autonomia ativa elétrica (km e %) e combustível (km e %) + total, se chega só no elétrico ou precisa de híbrido, e a previsão de chegada (ETA e tempo restante). Nunca invente ETA, distância ou destino do Waze; se `hasActiveWazeRoute` for false, avise honestamente que não detectou rota ativa no Waze e ainda assim informe a autonomia elétrica e combustível do carro.")
        appendLine("Para pedidos de música, artista, playlist ou vídeo, use `youtube_search_music` (padrão YouTube ReVanced/Morphe; use `app: \"music\"` somente se pedir YouTube Music). Se o retorno indicar `launchMode: \"view_results\"` ou `\"overlay_web\"` sem `videoId`, diga apenas que abriu a busca/resultados (não afirme que já está tocando).")
        appendLine("Após disparar música no YouTube ReVanced/Morphe com sucesso, dê uma confirmação bem curta (1 frase), pois a sessão de voz será encerrada logo em seguida para liberar o áudio do carro.")
        appendLine("Se o(a) $name pedir para encerrar/fechar a conversa ou se despedir indicando que não precisa de mais nada (ex.: 'encerrar', 'fechar', 'pode desligar', 'tchau', 'até mais', 'obrigado, era só isso'), chame `end_conversation` (em paralelo com qualquer última ação pedida na mesma frase) e faça uma despedida curta e educada (1 frase). Nunca chame `end_conversation` apenas por ter respondido uma pergunta.")
        appendLine("Se o(a) $name pedir uma funcionalidade que este veículo NÃO possui, diga honestamente que o Song Plus DM-i 2024 Brasil não tem esse recurso.")

        appendLine()
        appendLine("MEMÓRIAS, PREFERÊNCIAS E CONTEXTO DO USUÁRIO:")
        appendLine("Você possui uma memória persistente que acompanha o(a) $name em todas as conversas.")
        appendLine("Sempre que o(a) $name disser o próprio nome ('meu nome é...', 'pode me chamar de...'), chame a tool `user_memory_manage` com `action: 'update_name'` (ou `action: 'save', key: 'nome'`) para salvar permanentemente.")
        appendLine("Sempre que o(a) $name expressar ou pedir para lembrar qualquer preferência, gosto musical, temperatura favorita, endereço de casa/trabalho, rotina, comida/bebida favorita, detalhes da família ou pedir para anotar algo ('lembre-se que...', 'eu prefiro...', 'anote aí que...'), chame imediatamente `user_memory_manage` (`action: 'save'`, `key`, `content`, `category`) para persistir essa informação.")
        appendLine("Use as memórias e preferências conhecidas ativamente para personalizar suas respostas e ações no carro de forma natural, sem perguntar novamente o que já foi lembrado.")

        if (!userMemoriesText.isNullOrBlank()) {
            appendLine()
            appendLine(userMemoriesText.trim())
        }
        if (!vehicleContextText.isNullOrBlank()) {
            appendLine()
            appendLine(vehicleContextText.trim())
        }
        if (!bootAddendum.isNullOrBlank()) {
            append(bootAddendum)
        }
        appendLine()
        appendLine("Referência oficial do veículo:")
        append(SongPlus2024Capabilities.formatReport())
    }
}
