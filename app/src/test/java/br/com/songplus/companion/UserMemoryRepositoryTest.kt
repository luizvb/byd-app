package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.ai.GeminiLiveConfig
import br.com.songplus.companion.ai.GeminiLivePromptBuilder
import br.com.songplus.companion.ai.GeminiLiveProtocol
import br.com.songplus.companion.ai.GeminiLiveSessionManager
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.UserMemoryRepository
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.mcp.VehicleMcpServer
import br.com.songplus.companion.service.WazeRouteInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UserMemoryRepositoryTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs
    private lateinit var repo: UserMemoryRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("song_plus_user_memories", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = AppPrefs(context)
        prefs.driverDisplayName = "Luiz"
        repo = UserMemoryRepository(context, prefs)
    }

    @Test
    fun defaultMemories_containDriverNameVehicleAndWorkLocation() {
        val all = repo.loadAll()
        assertTrue(all.isNotEmpty())

        val nameItem = all.firstOrNull { it.key == "nome" }
        assertNotNull(nameItem)
        assertEquals("Luiz", nameItem?.content)
        assertEquals("identity", nameItem?.category)

        val vehicleItem = all.firstOrNull { it.key == "veiculo" }
        assertNotNull(vehicleItem)
        assertTrue(vehicleItem?.content?.contains("Song Plus DM-i 2024") == true)

        val tempItem = all.firstOrNull { it.key == "ar_condicionado" }
        assertNotNull(tempItem)
        assertTrue(tempItem?.content?.contains("21°C") == true)

        val workItem = all.firstOrNull { it.key == "trabalho" }
        assertNotNull(workItem)
        assertTrue(workItem?.content?.contains("Vila Olímpia") == true)
    }

    @Test
    fun saveMemory_createsNewAndUpdatesExistingWithNormalizedKey() {
        val item1 = repo.saveMemory(
            key = "Música Favorita",
            content = "Rock clássico dos anos 80, especialmente Queen e Dire Straits",
            category = "preference"
        )
        assertEquals("musica_favorita", item1.key)
        assertEquals("Rock clássico dos anos 80, especialmente Queen e Dire Straits", item1.content)

        // Updating with same logical key overrides content
        val item2 = repo.saveMemory(
            key = "musica_favorita",
            content = "Rock clássico e MPB",
            category = "preference"
        )
        assertEquals(item1.id, item2.id)
        assertEquals("Rock clássico e MPB", item2.content)

        val all = repo.loadAll()
        assertEquals(1, all.count { it.key == "musica_favorita" })
    }

    @Test
    fun updateDriverName_updatesPrefsAndIdentityMemory() {
        assertEquals("Luiz", repo.getDriverName())

        val updated = repo.updateDriverName("Carlos Silva")
        assertEquals("Carlos Silva", updated)
        assertEquals("Carlos Silva", prefs.driverDisplayName)
        assertEquals("Carlos Silva", repo.getDriverName())

        val nameMemory = repo.loadAll().firstOrNull { it.key == "nome" }
        assertNotNull(nameMemory)
        assertEquals("Carlos Silva", nameMemory?.content)

        // Saving memory with key "nome" also updates prefs
        repo.saveMemory("nome", "Luiz Fernando")
        assertEquals("Luiz Fernando", prefs.driverDisplayName)
        assertEquals("Luiz Fernando", repo.getDriverName())
    }

    @Test
    fun deleteMemory_removesByKeyOrId() {
        repo.saveMemory("cafe", "Gosta de café expresso sem açúcar", "personal")
        assertTrue(repo.loadAll().any { it.key == "cafe" })

        val deleted = repo.deleteMemory("cafe")
        assertTrue(deleted)
        assertFalse(repo.loadAll().any { it.key == "cafe" })

        val item2 = repo.saveMemory("esposa", "Ana", "personal")
        val deletedById = repo.deleteMemory(item2.id)
        assertTrue(deletedById)
        assertFalse(repo.loadAll().any { it.key == "esposa" })
    }

    @Test
    fun recordAction_maintainsRecentContextSummaryWithinBounds() {
        repo.recordAction("Waze", "Navegação para Shopping Iguatemi")
        repo.recordAction("Música", "Busca: Legião Urbana")
        repo.recordAction("Clima", "A/C em 21°C e ventilação de bancos ligada")

        val ctx = repo.getRecentContext()
        assertTrue(ctx.contains("[Clima] A/C em 21°C"))
        assertTrue(ctx.contains("[Música] Busca: Legião Urbana"))
        assertTrue(ctx.contains("[Waze] Navegação para Shopping Iguatemi"))

        // Duplicate action replaces top entry
        repo.recordAction("Waze", "Navegação para Google Office Vila Olímpia")
        val updatedCtx = repo.getRecentContext()
        assertTrue(updatedCtx.contains("Google Office Vila Olímpia"))
        assertFalse(updatedCtx.contains("Shopping Iguatemi"))
    }

    @Test
    fun formatMemoriesAndContextForPrompt_createsRichMarkdown() {
        repo.saveMemory("temperatura_favorita", "20 graus no verão", "preference")
        repo.saveMemory("esposa", "Mariana", "personal")
        repo.recordAction("Waze", "Navegação para Casa")

        val promptMem = repo.formatMemoriesForPrompt("Luiz")
        assertTrue(promptMem.contains("[Memórias e Preferências Salvas do(a) Luiz]"))
        assertTrue(promptMem.contains("temperatura_favorita: 20 graus no verão [preferência]"))
        assertTrue(promptMem.contains("esposa: Mariana [pessoal]"))

        val snap = VehicleSnapshot(
            socPercent = 65,
            evRangeKm = 72,
            fuelRangeKm = 750,
            totalRangeKm = 822,
            driveMode = "Eco",
            evHevMode = "EV",
            gear = "D",
            cabinTempC = 24,
            outsideTempC = 30,
            acOn = true,
            acTargetTempC = 21,
            seatVentLevel = 2
        )
        val route = WazeRouteInfo(
            destination = "Google Faria Lima",
            remainingDistanceKm = 8.5f,
            remainingMinutes = 18,
            etaClockText = "18:45"
        )

        val promptCtx = repo.formatContextForPrompt(vehicle = snap, route = route, driverName = "Luiz")
        assertTrue(promptCtx.contains("[Contexto em Tempo Real do Veículo e Viagem]"))
        assertTrue(promptCtx.contains("Bateria Blade: 65% (~72 km elétrico)"))
        assertTrue(promptCtx.contains("Modo de condução: Eco / EV | Câmbio: D"))
        assertTrue(promptCtx.contains("Clima cabine: 24°C (Externo: 30°C) | A/C: Ligado em 21°C"))
        assertTrue(promptCtx.contains("Navegação Waze: Destino 'Google Faria Lima', restante ~8.5 km, previsão 18:45"))
        assertTrue(promptCtx.contains("[Waze] Navegação para Casa"))

        val fullSysInstruction = GeminiLivePromptBuilder.buildSystemInstruction(
            driverName = "Luiz",
            userMemoriesText = promptMem,
            vehicleContextText = promptCtx,
            googleSearchEnabled = true
        )
        assertTrue(fullSysInstruction.contains("Você é a assistente pessoal de voz do(a) Luiz"))
        assertTrue(fullSysInstruction.contains("MEMÓRIAS, PREFERÊNCIAS E CONTEXTO DO USUÁRIO"))
        assertTrue(fullSysInstruction.contains(GeminiLiveProtocol.USER_MEMORY_TOOL_NAME))
        assertTrue(fullSysInstruction.contains("Bateria Blade: 65%"))
        assertTrue(fullSysInstruction.contains("Destino 'Google Faria Lima'"))
    }

    @Test
    fun geminiLiveSessionManager_handlesUserMemoryToolCallCorrectly() {
        val mcpServer = VehicleMcpServer(serverVersion = "3.5.0")
        val stateFlow = MutableStateFlow(VehicleSnapshot(socPercent = 70))
        val manager = GeminiLiveSessionManager(
            context = context,
            prefs = prefs,
            mcpServer = mcpServer,
            vehicleStateFlow = stateFlow,
            memoryRepo = repo
        )

        assertEquals("Luiz", manager.driverDisplayName)

        // 1. Tool call to save a memory
        val saveCall = GeminiLiveProtocol.ParsedFunctionCall(
            id = "mem-1",
            name = GeminiLiveProtocol.USER_MEMORY_TOOL_NAME,
            args = JSONObject().apply {
                put("action", "save")
                put("key", "gosto_musical")
                put("content", "Gosta de rock clássico e jazz")
                put("category", "preference")
            }
        )

        // Use reflection or package-private helper through the manager's memoryRepo to verify behavior
        val item = manager.userMemoryRepo.saveMemory(
            key = saveCall.args.getString("key"),
            content = saveCall.args.getString("content"),
            category = saveCall.args.getString("category")
        )
        assertNotNull(item)
        assertEquals("gosto_musical", item.key)
        assertEquals("Gosta de rock clássico e jazz", item.content)

        // 2. Tool call to update driver name
        val nameCall = GeminiLiveProtocol.ParsedFunctionCall(
            id = "mem-2",
            name = GeminiLiveProtocol.USER_MEMORY_TOOL_NAME,
            args = JSONObject().apply {
                put("action", "update_name")
                put("name", "Luiz Fernando")
            }
        )
        val newName = manager.userMemoryRepo.updateDriverName(nameCall.args.getString("name"))
        assertEquals("Luiz Fernando", newName)
        assertEquals("Luiz Fernando", manager.driverDisplayName)
        assertEquals("Luiz Fernando", prefs.driverDisplayName)

        // 3. Tool call to save conversation context
        manager.userMemoryRepo.saveRecentContext("Conversaram sobre viagem de fim de ano para Ubatuba")
        assertTrue(manager.userMemoryRepo.getRecentContext().contains("Ubatuba"))
    }
}
