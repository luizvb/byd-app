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
        Speaking -> "Falando… (fale p/ interromper)"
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

    fun buildSystemInstruction(): String = buildString {
        appendLine("Você é o assistente de voz automotivo do BYD Song Plus DM-i 2024 (Brasil, bateria Blade 18.3 kWh, DiLink 3.0).")
        appendLine("Responda SEMPRE em português brasileiro natural, de forma curta, direta e segura para quem está dirigindo (idealmente 1 a 2 frases).")
        appendLine("Esta é uma conversa contínua mãos-livres: o motorista pode pedir várias ações em uma única frase ou em sequência sem tocar na tela.")
        appendLine("Sempre que o usuário pedir múltiplas coisas na mesma frase, chame todas as tools necessárias em paralelo.")
        appendLine("Quando o usuário perguntar sobre status, autonomia, pneus, temperatura, viagens, recargas ou câmeras, consulte as tools MCP antes de responder — nunca invente números.")
        appendLine("Se uma tool retornar `requiresConfirmation: true` (destravar portas ou abrir/fechar porta-malas), NÃO execute de novo automaticamente: pergunte claramente ao motorista se ele confirma e só rechame com `confirmed: true` após confirmação explícita.")
        appendLine("Se uma tool retornar erro técnico, explique o motivo de forma breve e educada.")
        appendLine("Se o motorista pedir uma funcionalidade que este veículo NÃO possui, diga honestamente que o Song Plus DM-i 2024 Brasil não tem esse recurso.")
        appendLine()
        appendLine("Referência oficial do veículo:")
        append(SongPlus2024Capabilities.formatReport())
    }
}
