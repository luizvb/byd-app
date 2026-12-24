package br.com.songplus.companion

import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.extras.ExternalAppNavigator
import br.com.songplus.companion.mcp.McpToolResult
import br.com.songplus.companion.mcp.SongPlusMcpTools
import br.com.songplus.companion.mcp.VehicleMcpServer
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ExternalAppNavigatorTest {

    private fun newNavigator(): ExternalAppNavigator {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = AppPrefs(context)
        val adb = LocalAdbClient(context)
        return ExternalAppNavigator(context, adb, prefs)
    }

    @Test
    fun urlBuilders_encodeAccentsAndSpacesProperly() {
        val wazeQuery = ExternalAppNavigator.buildWazeUniversalUri(query = "Avenida Paulista, 1000 São Paulo")
        assertTrue(wazeQuery.startsWith("https://waze.com/ul?q="))
        assertTrue(wazeQuery.contains("S%C3%A3o%20Paulo"))
        assertTrue(wazeQuery.endsWith("&navigate=yes"))
        assertFalse(wazeQuery.contains("+"))

        val wazeCoords = ExternalAppNavigator.buildWazeUniversalUri(latitude = -23.561414, longitude = -46.655881)
        assertEquals("https://waze.com/ul?ll=-23.561414,-46.655881&navigate=yes", wazeCoords)

        val wazeScheme = ExternalAppNavigator.buildWazeSchemeUri(query = "Aeroporto Guarulhos", navigate = false)
        assertEquals("waze://?q=Aeroporto%20Guarulhos", wazeScheme)

        val ytVideo = ExternalAppNavigator.buildYouTubeSearchUrl("Legião Urbana - Tempo Perdido", isMusicApp = false)
        assertTrue(ytVideo.startsWith("https://www.youtube.com/results?search_query="))
        assertTrue(ytVideo.contains("Legi%C3%A3o%20Urbana"))

        val ytMobile = ExternalAppNavigator.buildYouTubeSearchUrl("Djavan Oceano", isMusicApp = false, mobileWeb = true)
        assertEquals("https://m.youtube.com/results?search_query=Djavan%20Oceano", ytMobile)

        val ytMusic = ExternalAppNavigator.buildYouTubeSearchUrl("Djavan Oceano", isMusicApp = true)
        assertEquals("https://music.youtube.com/search?q=Djavan%20Oceano", ytMusic)

        assertEquals("'it'\\''s \$safe; ok'", ExternalAppNavigator.shellQuote("it's \$safe; ok"))
    }

    @Test
    fun navigateWaze_usesUniversalLinkThenSchemeFallbackAndAdbFallback() = runTest {
        val nav = newNavigator()
        val launched = mutableListOf<Intent>()
        nav.packageInstalledChecker = { it == ExternalAppNavigator.WAZE_PACKAGE }
        nav.intentResolver = { intent -> intent.dataString?.startsWith("waze://") == true }
        nav.activityLauncher = { intent -> launched.add(intent); true }

        val schemeRes = nav.navigateWaze(query = "Shopping Iguatemi")
        assertTrue(schemeRes.success)
        assertEquals(ExternalAppNavigator.MODE_SCHEME_URI, schemeRes.launchMode)
        assertEquals(ExternalAppNavigator.WAZE_PACKAGE, launched.single().`package`)
        assertTrue(launched.single().dataString!!.startsWith("waze://?q=Shopping%20Iguatemi&navigate=yes"))

        // If local activity launch fails completely -> ADB fallback
        val adbCommands = mutableListOf<String>()
        nav.intentResolver = { true }
        nav.activityLauncher = { false }
        nav.adbShellRunner = { cmd ->
            adbCommands.add(cmd)
            ShellResult(exitCode = 0, output = "Starting: Intent { ... }", error = "")
        }
        val adbRes = nav.navigateWaze(query = "Estação Sé")
        assertTrue(adbRes.success)
        assertEquals(ExternalAppNavigator.MODE_ADB_FALLBACK, adbRes.launchMode)
        assertTrue(adbCommands.single().contains("am start -a android.intent.action.VIEW"))
        assertTrue(adbCommands.single().contains("Esta%C3%A7%C3%A3o%20S%C3%A9"))

        // Missing Waze
        nav.packageInstalledChecker = { false }
        val missingRes = nav.navigateWaze(query = "Casa")
        assertFalse(missingRes.success)
        assertEquals("APP_NOT_INSTALLED", missingRes.errorCode)
    }

    @Test
    fun searchYouTubeMusic_prefersReVancedAndFallsBackThroughIntents() = runTest {
        val nav = newNavigator()
        val installed = setOf(
            "app.revanced.android.youtube",
            "app.revanced.android.apps.youtube.music",
            "com.google.android.youtube"
        )
        nav.packageInstalledChecker = { it in installed }
        nav.activeOverlayYouTubePackageProvider = { null }

        // Default "auto" ALWAYS picks YouTube ReVanced (not YT Music)
        val launched = mutableListOf<Intent>()
        nav.intentResolver = { it.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH }
        nav.activityLauncher = { launched.add(it); true }

        val playRes = nav.searchYouTubeMusic(query = "Legião Urbana", appPreference = "auto", autoplay = true)
        assertTrue(playRes.success)
        assertEquals("app.revanced.android.youtube", playRes.packageName)
        assertEquals(ExternalAppNavigator.MODE_MEDIA_PLAY_FROM_SEARCH, playRes.launchMode)
        assertEquals("app.revanced.android.youtube", launched.single().`package`)

        // Explicit "music" picks YouTube Music ReVanced and falls back to VIEW URL when search actions don't resolve
        launched.clear()
        nav.intentResolver = { it.action == Intent.ACTION_VIEW }
        val viewRes = nav.searchYouTubeMusic(query = "Coldplay", appPreference = "music", autoplay = true)
        assertTrue(viewRes.success)
        assertEquals("app.revanced.android.apps.youtube.music", viewRes.packageName)
        assertEquals(ExternalAppNavigator.MODE_VIEW_RESULTS, viewRes.launchMode)
        assertTrue(launched.single().dataString!!.startsWith("https://music.youtube.com/search?q=Coldplay"))

        // Action search fallback
        launched.clear()
        nav.intentResolver = { it.action == Intent.ACTION_SEARCH }
        val searchRes = nav.searchYouTubeMusic(query = "Djavan", appPreference = "youtube", autoplay = false)
        assertTrue(searchRes.success)
        assertEquals("app.revanced.android.youtube", searchRes.packageName)
        assertEquals(ExternalAppNavigator.MODE_ACTION_SEARCH, searchRes.launchMode)
    }

    @Test
    fun searchYouTubeMusic_reusesActiveOverlayWithoutCoveringWaze() = runTest {
        val nav = newNavigator()
        val overlayUrls = mutableListOf<String>()
        nav.activeOverlayYouTubePackageProvider = { "app.revanced.android.youtube" }
        nav.overlayUrlLoader = { url -> overlayUrls.add(url); true }
        nav.packageInstalledChecker = { error("Should not query package when overlay handles search") }

        val res = nav.searchYouTubeMusic(query = "Chico Buarque", appPreference = "auto", preferOverlay = true)
        assertTrue(res.success)
        assertEquals(ExternalAppNavigator.MODE_OVERLAY_WEB, res.launchMode)
        assertEquals("https://m.youtube.com/results?search_query=Chico%20Buarque", overlayUrls.single())
    }

    @Test
    fun mcpTools_validateArgumentsAndReturnLaunchMetadata() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = AppPrefs(context)
        val store = VehicleStateStore(VehicleSnapshot(gear = "D"))
        val controller = BydVehicleController(LocalAdbClient(context), prefs, store)
        val server = VehicleMcpServer(serverVersion = "3.2.0")
        SongPlusMcpTools.registerAll(
            server = server,
            stateStore = store,
            vehicleController = controller,
            onNavigateWaze = { q, lat, lon, nav ->
                McpToolResult.ok(
                    "ok",
                    JSONObject().put("query", q ?: "").put("hasCoords", lat != null && lon != null).put("nav", nav)
                )
            },
            onSearchYouTubeMusic = { q, app, auto ->
                McpToolResult.ok(
                    "ok",
                    JSONObject().put("query", q).put("app", app).put("autoplay", auto).put("launchMode", "media_play_from_search")
                )
            }
        )

        // Invalid partial coordinates
        val badCoords = server.callTool("waze_navigate", JSONObject().put("latitude", -23.5))
        assertTrue(badCoords.isError)
        assertEquals("INVALID_ARGS", badCoords.contentJson.getString("code"))

        // Out-of-range latitude
        val badLat = server.callTool("waze_navigate", JSONObject().put("latitude", 120.0).put("longitude", -46.6))
        assertTrue(badLat.isError)

        // Empty query in YouTube tool
        val badYt = server.callTool("youtube_search_music", JSONObject().put("query", "   "))
        assertTrue(badYt.isError)
        assertEquals("INVALID_ARGS", badYt.contentJson.getString("code"))

        // Valid JSON-RPC call
        val rpcRaw = server.handleJsonRpc(
            """{"jsonrpc":"2.0","id":42,"method":"tools/call","params":{"name":"youtube_search_music","arguments":{"query":"Tim Maia"}}}"""
        )
        val resultObj = JSONObject(rpcRaw!!).getJSONObject("result")
        assertFalse(resultObj.getBoolean("isError"))
        val sc = resultObj.getJSONObject("structuredContent")
        assertEquals("auto", sc.getString("app"))
        assertEquals("media_play_from_search", sc.getString("launchMode"))
    }
}
