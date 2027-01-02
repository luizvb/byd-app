package br.com.songplus.companion.data

import android.content.Context
import br.com.songplus.companion.service.WazeRouteInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Represents a single remembered user preference, personal fact, routine or note.
 */
data class UserMemoryItem(
    val id: String = UUID.randomUUID().toString(),
    val key: String,
    val content: String,
    val category: String = "preference", // "identity", "preference", "vehicle", "routine", "personal", "general"
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("key", key)
        put("content", content)
        put("category", category)
        put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun fromJson(json: JSONObject): UserMemoryItem = UserMemoryItem(
            id = json.optString("id", UUID.randomUUID().toString()),
            key = json.optString("key", "").trim(),
            content = json.optString("content", "").trim(),
            category = json.optString("category", "preference").trim().ifBlank { "preference" },
            updatedAtMs = json.optLong("updatedAtMs", System.currentTimeMillis())
        )
    }
}

/**
 * Persistent repository for driver preferences, personal memories and conversational context.
 *
 * Keeps Gemini Live fully aware of:
 * - Driver identity & preferred name
 * - Long-term preferences (climate temp, audio/music taste, driving modes, home/work locations)
 * - Personal memories (family, habits, coffee/food preferences, notes)
 * - Dynamic context (active trip, recent navigation, last music, vehicle state)
 */
class UserMemoryRepository(
    context: Context,
    private val appPrefs: AppPrefs? = null
) {
    companion object {
        private const val PREFS_NAME = "song_plus_user_memories"
        private const val KEY_MEMORIES_JSON = "memories_json"
        private const val KEY_RECENT_CONTEXT = "recent_context"
        private const val KEY_LAST_CONTEXT_TS = "last_context_ts"
        private const val MAX_RECENT_ACTIONS = 6

        fun normalizeKey(rawKey: String): String {
            val unaccented = java.text.Normalizer.normalize(rawKey, java.text.Normalizer.Form.NFD)
                .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            return unaccented.trim()
                .lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9_]+"), "_")
                .trim('_')
                .ifBlank { "preferencia" }
        }
    }

    private val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun loadAll(): MutableList<UserMemoryItem> {
        val raw = sp.getString(KEY_MEMORIES_JSON, null)
        if (raw.isNullOrBlank()) {
            return defaults().also { saveAll(it) }
        }
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<UserMemoryItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val item = UserMemoryItem.fromJson(obj)
                if (item.key.isNotBlank() && item.content.isNotBlank()) {
                    list.add(item)
                }
            }
            if (list.isEmpty()) defaults().also { saveAll(it) } else list
        }.getOrElse {
            defaults().also { saveAll(it) }
        }
    }

    @Synchronized
    fun saveAll(items: List<UserMemoryItem>) {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        sp.edit().putString(KEY_MEMORIES_JSON, arr.toString()).apply()
    }

    @Synchronized
    fun saveMemory(
        key: String,
        content: String,
        category: String = "preference"
    ): UserMemoryItem {
        val normKey = normalizeKey(key)
        val cleanContent = content.trim()
        val all = loadAll()

        // Sync with driver display name if identity key
        if (normKey in setOf("nome", "name", "driver_name", "condutor", "motorista")) {
            updateDriverName(cleanContent)
        }

        val existingIdx = all.indexOfFirst { it.key.equals(normKey, ignoreCase = true) }
        val item = if (existingIdx >= 0) {
            val old = all[existingIdx]
            old.copy(
                content = cleanContent,
                category = category.trim().ifBlank { old.category },
                updatedAtMs = System.currentTimeMillis()
            ).also { all[existingIdx] = it }
        } else {
            UserMemoryItem(
                key = normKey,
                content = cleanContent,
                category = category.trim().ifBlank { "preference" },
                updatedAtMs = System.currentTimeMillis()
            ).also { all.add(it) }
        }
        saveAll(all)
        return item
    }

    @Synchronized
    fun deleteMemory(keyOrId: String): Boolean {
        val clean = keyOrId.trim()
        val normKey = normalizeKey(clean)
        val all = loadAll()
        val removed = all.removeAll { it.id == clean || it.key.equals(normKey, ignoreCase = true) }
        if (removed) {
            saveAll(all)
        }
        return removed
    }

    @Synchronized
    fun clearAllMemories() {
        saveAll(defaults())
    }

    fun getDriverName(fallback: String = "Luiz"): String {
        return appPrefs?.driverDisplayName?.trim()?.ifBlank { fallback }
            ?: fallback
    }

    @Synchronized
    fun updateDriverName(newName: String): String {
        val clean = newName.trim().ifBlank { "Luiz" }
        appPrefs?.driverDisplayName = clean

        val all = loadAll()
        val normKey = "nome"
        val existingIdx = all.indexOfFirst { it.key.equals(normKey, ignoreCase = true) }
        if (existingIdx >= 0) {
            all[existingIdx] = all[existingIdx].copy(
                content = clean,
                category = "identity",
                updatedAtMs = System.currentTimeMillis()
            )
        } else {
            all.add(0, UserMemoryItem(key = normKey, content = clean, category = "identity"))
        }
        saveAll(all)
        return clean
    }

    @Synchronized
    fun getRecentContext(): String {
        return sp.getString(KEY_RECENT_CONTEXT, "")?.trim().orEmpty()
    }

    @Synchronized
    fun saveRecentContext(notes: String) {
        val clean = notes.trim()
        sp.edit()
            .putString(KEY_RECENT_CONTEXT, clean)
            .putLong(KEY_LAST_CONTEXT_TS, System.currentTimeMillis())
            .apply()
    }

    @Synchronized
    fun recordAction(actionType: String, detail: String) {
        val cleanDetail = detail.trim()
        if (cleanDetail.isBlank()) return
        val existing = getRecentContext()
        val entry = "[$actionType] $cleanDetail"
        val lines = existing.lines().filter { it.isNotBlank() }.toMutableList()
        lines.removeAll { it.startsWith("[$actionType]") }
        lines.add(0, entry)
        val trimmed = lines.take(MAX_RECENT_ACTIONS).joinToString("\n")
        saveRecentContext(trimmed)
    }

    /**
     * Formats stored memories into a readable, natural markdown block for the Gemini Live system prompt.
     */
    fun formatMemoriesForPrompt(driverName: String = getDriverName()): String {
        val items = loadAll()
        if (items.isEmpty()) return ""
        val sb = StringBuilder()
        sb.appendLine("[Memórias e Preferências Salvas do(a) $driverName]:")
        sb.appendLine("- Condutor principal: $driverName")
        items.filterNot { it.key == "nome" }.forEach { item ->
            val catLabel = when (item.category.lowercase(Locale.ROOT)) {
                "preference" -> "preferência"
                "identity" -> "identidade"
                "vehicle" -> "veículo"
                "routine" -> "rotina"
                "personal" -> "pessoal"
                else -> item.category
            }
            sb.appendLine("- ${item.key}: ${item.content} [$catLabel]")
        }
        return sb.toString().trimEnd()
    }

    /**
     * Builds real-time vehicle and route context so Gemini Live starts every conversation
     * with fresh, accurate awareness of telemetry and trip progress.
     */
    fun formatContextForPrompt(
        vehicle: VehicleSnapshot? = null,
        route: WazeRouteInfo? = null,
        driverName: String = getDriverName()
    ): String {
        val sb = StringBuilder()
        sb.appendLine("[Contexto em Tempo Real do Veículo e Viagem]:")
        sb.appendLine("- Condutor ativo: $driverName")

        if (vehicle != null) {
            val soc = vehicle.socPercent
            val evKm = vehicle.evRangeKm
            val fuelKm = vehicle.fuelRangeKm
            val totalKm = vehicle.totalRangeKm
            sb.appendLine("- Bateria Blade: $soc% (~$evKm km elétrico) | Combustível: ~$fuelKm km | Autonomia total: ~$totalKm km")
            sb.appendLine("- Modo de condução: ${vehicle.driveMode} / ${vehicle.evHevMode} | Câmbio: ${vehicle.gear}")
            val acStatus = if (vehicle.acOn) "Ligado em ${vehicle.acTargetTempC}°C" else "Desligado"
            sb.appendLine("- Clima cabine: ${vehicle.cabinTempC}°C (Externo: ${vehicle.outsideTempC}°C) | A/C: $acStatus")
            sb.appendLine("- Bancos dianteiros: Motorista ventilação=${vehicle.seatVentLevel}, aquecimento=${vehicle.seatHeatLevel} | Passageiro ventilação=${vehicle.seatPassVentLevel}, aquecimento=${vehicle.seatPassHeatLevel}")
        }

        if (route != null && !route.destination.isNullOrBlank()) {
            val distStr = route.remainingDistanceKm?.let { String.format(Locale.US, "%.1f", it) } ?: "?"
            val etaStr = route.etaClockText ?: route.remainingMinutes?.let { "$it min" } ?: "?"
            sb.appendLine("- Navegação Waze: Destino '${route.destination}', restante ~$distStr km, previsão $etaStr")
        } else {
            sb.appendLine("- Navegação Waze: Nenhuma rota ativa no momento")
        }

        val recent = getRecentContext()
        if (recent.isNotBlank()) {
            sb.appendLine("- Ações e contexto recente:")
            recent.lines().forEach { sb.appendLine("  * $it") }
        }

        return sb.toString().trimEnd()
    }

    private fun defaults(): MutableList<UserMemoryItem> {
        val name = appPrefs?.driverDisplayName?.trim()?.ifBlank { "Luiz" } ?: "Luiz"
        val work = appPrefs?.geminiLiveWorkDestination?.trim()?.ifBlank { "Google Office Vila Olímpia, São Paulo" }
            ?: "Google Office Vila Olímpia, São Paulo"
        val home = appPrefs?.geminiLiveHomeDestination?.trim().orEmpty()

        val list = mutableListOf(
            UserMemoryItem(key = "nome", content = name, category = "identity"),
            UserMemoryItem(
                key = "veiculo",
                content = "BYD Song Plus DM-i 2024 (Brasil, bateria Blade 18.3 kWh, DiLink 3.0)",
                category = "vehicle"
            ),
            UserMemoryItem(
                key = "ar_condicionado",
                content = "Temperatura preferida de conforto 21°C",
                category = "preference"
            ),
            UserMemoryItem(
                key = "trabalho",
                content = work,
                category = "routine"
            )
        )
        if (home.isNotBlank()) {
            list.add(UserMemoryItem(key = "casa", content = home, category = "routine"))
        }
        return list
    }
}
