package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.mcp.McpToGeminiSchemaConverter
import br.com.songplus.companion.mcp.SongPlusMcpTools
import br.com.songplus.companion.mcp.VehicleMcpServer
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VehicleMcpServerTest {

    private fun buildServer(
        gear: String = "P",
        applyOnlyInPark: Boolean = true,
        requireConfirmation: Boolean = true
    ): Pair<VehicleMcpServer, VehicleStateStore> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = AppPrefs(context)
        val store = VehicleStateStore(VehicleSnapshot(gear = gear, socPercent = 64, evRangeKm = 52, fuelRangeKm = 780, totalRangeKm = 832))
        val adb = LocalAdbClient(context)
        val controller = BydVehicleController(adb, prefs, store)
        val server = VehicleMcpServer(
            serverVersion = "3.1.1",
            applyOnlyInParkProvider = { applyOnlyInPark },
            requireConfirmationProvider = { requireConfirmation },
            isVehicleInParkProvider = { store.current.gear == "P" }
        )
        SongPlusMcpTools.registerAll(
            server = server,
            stateStore = store,
            vehicleController = controller,
            onNavigateWaze = { query, _, _, _ ->
                br.com.songplus.companion.mcp.McpToolResult.ok("Waze: ${query ?: "home"}")
            },
            onSearchYouTubeMusic = { query, app, _ ->
                br.com.songplus.companion.mcp.McpToolResult.ok("YouTube ($app): $query")
            }
        )
        return server to store
    }

    @Test
    fun initializeAndToolsList_followMcpSpecAndExcludeUnsupportedFeatures() = runTest {
        val (server, _) = buildServer()

        val initRaw = server.handleJsonRpc("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
        assertNotNull(initRaw)
        val initObj = JSONObject(initRaw!!)
        assertEquals("2025-11-25", initObj.getJSONObject("result").getString("protocolVersion"))
        assertTrue(initObj.getJSONObject("result").getJSONObject("capabilities").has("tools"))
        assertTrue(initObj.getJSONObject("result").getJSONObject("capabilities").has("resources"))

        // Notification returns null (202 Accepted)
        assertNull(server.handleJsonRpc("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))

        val listRaw = server.handleJsonRpc("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        val toolsArr = JSONObject(listRaw!!).getJSONObject("result").getJSONArray("tools")
        assertEquals(21, toolsArr.length())

        val names = (0 until toolsArr.length()).map { toolsArr.getJSONObject(it).getString("name") }
        assertEquals(names.size, names.toSet().size) // no duplicates

        val forbiddenFragments = listOf("wind_mode", "anion", "ac_eco", "seat_memory", "rear_seat", "fatigue", "dms", "cpd", "dc_charge", "cluster")
        names.forEach { name ->
            forbiddenFragments.forEach { forbidden ->
                assertFalse("Tool '$name' must not expose unsupported feature '$forbidden'", name.contains(forbidden))
            }
        }
    }

    @Test
    fun vehicleGetStatusAndCapabilities_andResources_returnValidJson() = runTest {
        val (server, _) = buildServer()

        val statusRaw = server.handleJsonRpc(
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"vehicle_get_status","arguments":{}}}"""
        )
        val statusRes = JSONObject(statusRaw!!).getJSONObject("result")
        assertFalse(statusRes.getBoolean("isError"))
        val structured = statusRes.getJSONObject("structuredContent")
        assertEquals(64, structured.getInt("socPercent"))
        assertEquals(832, structured.getInt("totalRangeKm"))

        val resListRaw = server.handleJsonRpc("""{"jsonrpc":"2.0","id":4,"method":"resources/list"}""")
        val resources = JSONObject(resListRaw!!).getJSONObject("result").getJSONArray("resources")
        assertEquals(3, resources.length())

        val readCapRaw = server.handleJsonRpc(
            """{"jsonrpc":"2.0","id":5,"method":"resources/read","params":{"uri":"vehicle://songplus/capabilities"}}"""
        )
        val text = JSONObject(readCapRaw!!).getJSONObject("result")
            .getJSONArray("contents").getJSONObject(0).getString("text")
        assertTrue(text.contains("BYD Song Plus DM-i 2024"))
    }

    @Test
    fun mcpTools_blockRestrictedActionsOnDriveGear_andAllowSafeOnes() = runTest {
        val (server, _) = buildServer(gear = "D", applyOnlyInPark = true, requireConfirmation = true)

        // Unlock doors and trunk MUST be blocked with REQUIRES_PARK when driving (even if confirmed=true)
        val unlockConfirmed = server.callTool(
            name = "body_access_control",
            arguments = JSONObject().put("action", "unlock_doors").put("confirmed", true),
            source = "gemini_live"
        )
        assertTrue(unlockConfirmed.isError)
        assertEquals("REQUIRES_PARK", unlockConfirmed.contentJson.optString("code"))

        val trunkConfirmed = server.callTool(
            name = "body_access_control",
            arguments = JSONObject().put("action", "toggle_trunk").put("confirmed", true),
            source = "gemini_live"
        )
        assertTrue(trunkConfirmed.isError)
        assertEquals("REQUIRES_PARK", trunkConfirmed.contentJson.optString("code"))

        // Windows open_all and sunroof open are blocked fail-closed by controller Park guard in D / UNKNOWN
        val windowsOpen = server.callTool(
            name = "windows_control",
            arguments = JSONObject().put("action", "open_all"),
            source = "gemini_live"
        )
        assertFalse(windowsOpen.contentJson.optBoolean("requiresConfirmation", false))
        assertTrue(windowsOpen.isError)
        assertTrue(windowsOpen.textSummary.contains("Abortado", ignoreCase = true))

        val sunroofOpen = server.callTool(
            name = "sunroof_control",
            arguments = JSONObject().put("sunroof", "open"),
            source = "gemini_live"
        )
        assertFalse(sunroofOpen.contentJson.optBoolean("requiresConfirmation", false))
        assertTrue(sunroofOpen.isError)
        assertTrue(sunroofOpen.textSummary.contains("Abortado", ignoreCase = true))

        // Waze navigation and YouTube ReVanced search do NOT require Park or confirmation
        val wazeRes = server.callTool(
            name = "waze_navigate",
            arguments = JSONObject().put("query", "Shopping Iguatemi"),
            source = "gemini_live"
        )
        assertFalse(wazeRes.isError)
        assertFalse(wazeRes.contentJson.optBoolean("requiresConfirmation", false))

        val ytRes = server.callTool(
            name = "youtube_search_music",
            arguments = JSONObject().put("query", "Legião Urbana"),
            source = "gemini_live"
        )
        assertFalse(ytRes.isError)
        assertFalse(ytRes.contentJson.optBoolean("requiresConfirmation", false))

        assertTrue(server.auditLog.value.isNotEmpty())
    }

    @Test
    fun twoStepConfirmationGate_onlyForUnlockDoorsAndTrunk() = runTest {
        // Run in P so Gate 1 (REQUIRES_PARK) passes and Gate 2 (confirmation) is verified
        val (server, _) = buildServer(gear = "P", applyOnlyInPark = true, requireConfirmation = true)

        val unlockUnconfirmed = server.callTool(
            name = "body_access_control",
            arguments = JSONObject().put("action", "unlock_doors"),
            source = "gemini_live"
        )
        assertFalse(unlockUnconfirmed.isError)
        assertTrue(unlockUnconfirmed.contentJson.optBoolean("requiresConfirmation", false))
        assertTrue(unlockUnconfirmed.textSummary.contains("destravar", ignoreCase = true))

        val trunkUnconfirmed = server.callTool(
            name = "body_access_control",
            arguments = JSONObject().put("action", "toggle_trunk"),
            source = "gemini_live"
        )
        assertFalse(trunkUnconfirmed.isError)
        assertTrue(trunkUnconfirmed.contentJson.optBoolean("requiresConfirmation", false))
        assertTrue(trunkUnconfirmed.textSummary.contains("porta-malas", ignoreCase = true))

        // Lock doors & flash lights/horn do NOT require confirmation
        val lockRes = server.callTool(
            name = "body_access_control",
            arguments = JSONObject().put("action", "lock_doors"),
            source = "gemini_live"
        )
        assertFalse(lockRes.contentJson.optBoolean("requiresConfirmation", false))

        val hornRes = server.callTool(
            name = "body_access_control",
            arguments = JSONObject().put("action", "flash_lights_horn"),
            source = "gemini_live"
        )
        assertFalse(hornRes.contentJson.optBoolean("requiresConfirmation", false))
    }

    @Test
    fun geminiSchemaConverter_uppercasesTypesAndDropsAdditionalProperties() {
        val (server, _) = buildServer()
        val decls = server.listGeminiFunctionDeclarations()
        assertEquals(21, decls.length())

        val waze = (0 until decls.length())
            .map { decls.getJSONObject(it) }
            .first { it.getString("name") == "waze_navigate" }
        assertEquals("NUMBER", waze.getJSONObject("parameters").getJSONObject("properties").getJSONObject("latitude").getString("type"))
        assertFalse(waze.getJSONObject("parameters").has("additionalProperties"))

        val youtube = (0 until decls.length())
            .map { decls.getJSONObject(it) }
            .first { it.getString("name") == "youtube_search_music" }
        assertEquals("STRING", youtube.getJSONObject("parameters").getJSONObject("properties").getJSONObject("query").getString("type"))
        assertFalse(youtube.getJSONObject("parameters").has("additionalProperties"))

        val climate = (0 until decls.length())
            .map { decls.getJSONObject(it) }
            .first { it.getString("name") == "climate_control" }
        val params = climate.getJSONObject("parameters")
        assertEquals("OBJECT", params.getString("type"))
        assertFalse(params.has("additionalProperties"))
        val props = params.getJSONObject("properties")
        assertEquals("INTEGER", props.getJSONObject("driverTempC").getString("type"))
        assertEquals("BOOLEAN", props.getJSONObject("power").getString("type"))
        assertEquals("STRING", props.getJSONObject("cycleMode").getString("type"))

        // Sanity check standalone node conversion
        val raw = JSONObject("""{"type":"object","additionalProperties":false,"properties":{"x":{"type":"integer"}}}""")
        val converted = McpToGeminiSchemaConverter.convertSchemaNode(raw)
        assertEquals("OBJECT", converted.getString("type"))
        assertEquals("INTEGER", converted.getJSONObject("properties").getJSONObject("x").getString("type"))
    }

    @Test
    fun invalidJsonAndUnknownMethod_returnStandardJsonRpcErrors() = runTest {
        val (server, _) = buildServer()

        val parseErr = JSONObject(server.handleJsonRpc("{broken json")!!)
        assertEquals(VehicleMcpServer.JSONRPC_PARSE_ERROR, parseErr.getJSONObject("error").getInt("code"))

        val methodErr = JSONObject(server.handleJsonRpc("""{"jsonrpc":"2.0","id":9,"method":"unknown/op"}""")!!)
        assertEquals(VehicleMcpServer.JSONRPC_METHOD_NOT_FOUND, methodErr.getJSONObject("error").getInt("code"))

        val toolErr = JSONObject(server.handleJsonRpc("""{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"does_not_exist"}}""")!!)
        assertEquals(VehicleMcpServer.JSONRPC_INVALID_PARAMS, toolErr.getJSONObject("error").getInt("code"))
    }
}
