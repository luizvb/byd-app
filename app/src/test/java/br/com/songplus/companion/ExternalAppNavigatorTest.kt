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
import br.com.songplus.companion.extras.YouTubeTrackMatch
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

        assertEquals(
            "https://www.youtube.com/watch?v=tI9kSZgMLsc",
            ExternalAppNavigator.buildYouTubeWatchUrl("tI9kSZgMLsc", isMusicApp = false)
        )
        assertEquals(
            "https://m.youtube.com/watch?v=tI9kSZgMLsc",
            ExternalAppNavigator.buildYouTubeWatchUrl("tI9kSZgMLsc", isMusicApp = false, mobileWeb = true)
        )
        assertEquals(
            "https://music.youtube.com/watch?v=tI9kSZgMLsc",
            ExternalAppNavigator.buildYouTubeWatchUrl("tI9kSZgMLsc", isMusicApp = true)
        )

        assertEquals("'it'\\''s \$safe; ok'", ExternalAppNavigator.shellQuote("it's \$safe; ok"))
    }

    @Test
    fun parseFirstYouTubeVideoFromInnerTube_supportsWebAndMusicResponses() {
        val webJson = """
            {
              "contents": {
                "twoColumnSearchResultsRenderer": {
                  "primaryContents": {
                    "sectionListRenderer": {
                      "contents": [
                        {
                          "itemSectionRenderer": {
                            "contents": [
                              {
                                "videoRenderer": {
                                  "videoId": "tI9kSZgMLsc",
                                  "title": {"runs": [{"text": "Legião Urbana - Tempo Perdido"}]},
                                  "ownerText": {"runs": [{"text": "Musicalidade"}]}
                                }
                              }
                            ]
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val webMatch = ExternalAppNavigator.parseFirstYouTubeVideoFromInnerTube(webJson)
        assertEquals("tI9kSZgMLsc", webMatch?.videoId)
        assertEquals("Legião Urbana - Tempo Perdido", webMatch?.title)
        assertEquals("Musicalidade", webMatch?.artist)

        val musicJson = """
            {
              "contents": {
                "tabbedSearchResultsRenderer": {
                  "tabs": [{
                    "musicResponsiveListItemRenderer": {
                      "playlistItemData": {"videoId": "M4uG1MmZVl0"},
                      "flexColumns": [
                        {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Tempo Perdido"}]}}},
                        {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Legião Urbana"}]}}}
                      ]
                    }
                  }]
                }
              }
            }
        """.trimIndent()
        val musicMatch = ExternalAppNavigator.parseFirstYouTubeVideoFromInnerTube(musicJson)
        assertEquals("M4uG1MmZVl0", musicMatch?.videoId)
        assertEquals("Tempo Perdido", musicMatch?.title)
        assertEquals("Legião Urbana", musicMatch?.artist)

        // Invalid JSON or missing videoId returns null
        assertEquals(null, ExternalAppNavigator.parseFirstYouTubeVideoFromInnerTube("not json"))
        assertEquals(null, ExternalAppNavigator.parseFirstYouTubeVideoFromInnerTube("""{"videoRenderer":{"videoId":"bad"}}"""))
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
    fun searchYouTubeMusic_prefersReVancedAndMorpheAndUsesActionView() = runTest {
        val nav = newNavigator()
        val installed = setOf(
            "app.revanced.android.youtube",
            "app.revanced.android.apps.youtube.music",
            "com.google.android.youtube"
        )
        nav.packageInstalledChecker = { it in installed }
        nav.activeOverlayYouTubePackageProvider = { null }
        nav.topVideoResolver = { _, _ ->
            YouTubeTrackMatch("tI9kSZgMLsc", "Legião Urbana - Tempo Perdido", "Musicalidade")
        }

        // Default "auto" ALWAYS picks YouTube ReVanced and launches ACTION_VIEW watch?v= (never MEDIA_PLAY_FROM_SEARCH)
        val launched = mutableListOf<Intent>()
        nav.intentResolver = { it.action == Intent.ACTION_VIEW }
        nav.activityLauncher = { launched.add(it); true }

        val playRes = nav.searchYouTubeMusic(query = "Legião Urbana", appPreference = "auto", autoplay = true)
        assertTrue(playRes.success)
        assertEquals("app.revanced.android.youtube", playRes.packageName)
        assertEquals(ExternalAppNavigator.MODE_PLAY_VIDEO, playRes.launchMode)
        assertEquals("tI9kSZgMLsc", playRes.videoId)
        assertEquals("Legião Urbana - Tempo Perdido", playRes.title)
        assertEquals(Intent.ACTION_VIEW, launched.single().action)
        assertEquals("app.revanced.android.youtube", launched.single().`package`)
        assertEquals("https://www.youtube.com/watch?v=tI9kSZgMLsc", launched.single().dataString)

        // When only YouTube Morphe + stock YouTube are installed, picks YouTube Morphe before stock YouTube
        val navMorphe = newNavigator()
        navMorphe.packageInstalledChecker = { it in setOf("app.morphe.android.youtube", "com.google.android.youtube") }
        navMorphe.activeOverlayYouTubePackageProvider = { null }
        navMorphe.topVideoResolver = { _, _ ->
            YouTubeTrackMatch("tI9kSZgMLsc", "Legião Urbana - Tempo Perdido", "Musicalidade")
        }
        val morpheLaunched = mutableListOf<Intent>()
        navMorphe.intentResolver = { it.action == Intent.ACTION_VIEW }
        navMorphe.activityLauncher = { morpheLaunched.add(it); true }
        val morpheRes = navMorphe.searchYouTubeMusic(query = "Tempo Perdido", appPreference = "auto", autoplay = true)
        assertTrue(morpheRes.success)
        assertEquals("app.morphe.android.youtube", morpheRes.packageName)
        assertTrue(morpheRes.message.contains("YouTube Morphe"))
        assertEquals("app.morphe.android.youtube", morpheLaunched.single().`package`)

        // Explicit "music" picks YouTube Music ReVanced and falls back to search URL when resolver returns null
        launched.clear()
        nav.topVideoResolver = { _, _ -> null }
        val viewRes = nav.searchYouTubeMusic(query = "Coldplay", appPreference = "music", autoplay = true)
        assertTrue(viewRes.success)
        assertEquals("app.revanced.android.apps.youtube.music", viewRes.packageName)
        assertEquals(ExternalAppNavigator.MODE_VIEW_RESULTS, viewRes.launchMode)
        assertEquals("https://music.youtube.com/search?q=Coldplay", launched.single().dataString)

        // autoplay = false opens search results via ACTION_VIEW (never ACTION_SEARCH)
        launched.clear()
        val searchRes = nav.searchYouTubeMusic(query = "Djavan", appPreference = "youtube", autoplay = false)
        assertTrue(searchRes.success)
        assertEquals("app.revanced.android.youtube", searchRes.packageName)
        assertEquals(ExternalAppNavigator.MODE_VIEW_RESULTS, searchRes.launchMode)
        assertEquals(Intent.ACTION_VIEW, launched.single().action)
        assertEquals("https://www.youtube.com/results?search_query=Djavan", launched.single().dataString)

        // When local launch fails (e.g. Android 10 background restriction), ADB fallback uses ACTION_VIEW watch?v=
        val adbCommands = mutableListOf<String>()
        nav.topVideoResolver = { _, _ ->
            YouTubeTrackMatch("tI9kSZgMLsc", "Tempo Perdido", "Legião Urbana")
        }
        nav.activityLauncher = { false }
        nav.adbShellRunner = { cmd ->
            adbCommands.add(cmd)
            ShellResult(exitCode = 0, output = "Starting: Intent { ... }", error = "")
        }
        val adbRes = nav.searchYouTubeMusic(query = "Tempo Perdido", appPreference = "auto", autoplay = true)
        assertTrue(adbRes.success)
        assertEquals(ExternalAppNavigator.MODE_ADB_FALLBACK, adbRes.launchMode)
        assertEquals("tI9kSZgMLsc", adbRes.videoId)
        assertTrue(adbCommands.single().contains("am start -a android.intent.action.VIEW"))
        assertTrue(adbCommands.single().contains("watch?v=tI9kSZgMLsc"))
    }

    @Test
    fun searchYouTubeMusic_reusesActiveOverlayWithoutCoveringWaze() = runTest {
        val nav = newNavigator()
        val overlayUrls = mutableListOf<String>()
        nav.activeOverlayYouTubePackageProvider = { "app.revanced.android.youtube" }
        nav.overlayUrlLoader = { url -> overlayUrls.add(url); true }
        nav.packageInstalledChecker = { error("Should not query package when overlay handles search") }
        nav.topVideoResolver = { _, _ -> null }

        val res = nav.searchYouTubeMusic(query = "Chico Buarque", appPreference = "auto", preferOverlay = true)
        assertTrue(res.success)
        assertEquals(ExternalAppNavigator.MODE_OVERLAY_WEB, res.launchMode)
        assertEquals("https://m.youtube.com/results?search_query=Chico%20Buarque", overlayUrls.single())

        overlayUrls.clear()
        nav.topVideoResolver = { _, _ -> YouTubeTrackMatch("tI9kSZgMLsc", "Tempo Perdido") }
        val playOverlayRes = nav.searchYouTubeMusic(query = "Tempo Perdido", appPreference = "auto", autoplay = true, preferOverlay = true)
        assertTrue(playOverlayRes.success)
        assertEquals(ExternalAppNavigator.MODE_OVERLAY_WEB, playOverlayRes.launchMode)
        assertEquals("tI9kSZgMLsc", playOverlayRes.videoId)
        assertEquals("https://m.youtube.com/watch?v=tI9kSZgMLsc", overlayUrls.single())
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
