package br.com.songplus.companion

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SplitPreset
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.split.FreeformSplitManager
import br.com.songplus.companion.split.InstalledAppsCatalog
import br.com.songplus.companion.split.WindowRect
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class FreeformSplitCustomTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    private class FakeAdb(
        context: Context,
        private val handler: (String) -> ShellResult
    ) : LocalAdbClient(context) {
        val commands = mutableListOf<String>()
        override suspend fun shell(command: String, host: String, port: Int): ShellResult {
            commands.add(command)
            return handler(command)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("song_plus_split_presets", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = AppPrefs(context)
    }

    @Suppress("DEPRECATION")
    private fun registerLauncherApp(pkg: String, activity: String, category: String = Intent.CATEGORY_LAUNCHER) {
        val pm = shadowOf(context.packageManager)
        val ri = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = activity
                exported = true
                applicationInfo = android.content.pm.ApplicationInfo().apply {
                    packageName = pkg
                    nonLocalizedLabel = pkg
                }
            }
        }
        pm.addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(category).setPackage(pkg),
            ri
        )
        pm.addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(category),
            ri
        )
    }

    @Test
    fun installedAppsCatalog_findsStandardAndLeanbackAndDeduplicates() {
        registerLauncherApp("com.example.nav", "com.example.nav.MainActivity", Intent.CATEGORY_LAUNCHER)
        registerLauncherApp("com.example.nav", "com.example.nav.AltActivity", Intent.CATEGORY_LEANBACK_LAUNCHER)
        registerLauncherApp("com.example.tv", "com.example.tv.TvActivity", Intent.CATEGORY_LEANBACK_LAUNCHER)

        val apps = InstalledAppsCatalog.loadApps(context, includeAllInstalled = false)
        assertEquals(1, apps.count { it.packageName == "com.example.nav" })
        assertTrue(apps.any { it.packageName == "com.example.tv" })
        assertEquals("com.example.tv/com.example.tv.TvActivity", InstalledAppsCatalog.resolveLaunchComponent(context, "com.example.tv"))
    }

    @Test
    fun computeSplitLayout_usesMaximumHeightWithCustomNavBarAndHiddenStatusBar() {
        // Custom nav bar (56px) replaces the system bar: windows stop exactly above it (+2px), not at a fixed 90px.
        val withNav = FreeformSplitManager.computeSplitLayout(
            screenW = 1920, screenH = 1080, ratioPercent = 50, gapPx = 8,
            customNavBarHeightPx = 56
        )
        assertEquals(1080 - 58, withNav.app1Rect.bottom)
        assertEquals(1080 - 58, withNav.app2Rect.bottom)

        // Status bar hidden by the split -> windows start at y = 0 (effective top margin 0)
        prefs.splitTopMarginPx = -1
        prefs.splitHideStatusBar = true
        assertEquals(0, FreeformSplitManager.effectiveTopMarginPref(prefs))
        val full = FreeformSplitManager.computeSplitLayout(
            screenW = 1920, screenH = 1080, ratioPercent = 50, gapPx = 8,
            topMarginPref = FreeformSplitManager.effectiveTopMarginPref(prefs),
            customNavBarHeightPx = 56
        )
        assertEquals(0, full.app1Rect.top)
        assertEquals(1022 - 0, full.app1Rect.height)

        // Explicit user margin always wins
        prefs.splitTopMarginPx = 30
        assertEquals(30, FreeformSplitManager.effectiveTopMarginPref(prefs))
    }

    @Test
    fun computeSplitLayout_supportsHorizontalVerticalAndManualFreeformBounds() {
        // Horizontal 25/75
        val horiz = FreeformSplitManager.computeSplitLayout(
            screenW = 1920,
            screenH = 1080,
            ratioPercent = 25,
            gapPx = 8,
            orientation = FreeformSplitManager.ORIENTATION_HORIZONTAL
        )
        assertEquals(0, horiz.app1Rect.left)
        assertEquals(80, horiz.app1Rect.top)
        assertEquals(478, horiz.app1Rect.right) // (1920 - 8) * 25 / 100 = 478
        assertEquals(990, horiz.app1Rect.bottom)
        assertEquals(486, horiz.app2Rect.left)
        assertEquals(1920, horiz.app2Rect.right)
        assertFalse(horiz.isManualBounds)

        // Vertical 60/40 with custom margins (top=0, bottom=0)
        val vert = FreeformSplitManager.computeSplitLayout(
            screenW = 1920,
            screenH = 1080,
            ratioPercent = 60,
            gapPx = 10,
            orientation = FreeformSplitManager.ORIENTATION_VERTICAL,
            topMarginPref = 0,
            bottomMarginPref = 0
        )
        assertEquals(0, vert.app1Rect.top)
        assertEquals(1920, vert.app1Rect.right)
        assertEquals(642, vert.app1Rect.bottom) // (1080 - 10) * 60 / 100 = 642
        assertEquals(652, vert.app2Rect.top)
        assertEquals(1080, vert.app2Rect.bottom)

        // Independent custom bounds
        val manual = FreeformSplitManager.computeSplitLayout(
            screenW = 1920,
            screenH = 1080,
            ratioPercent = 50,
            gapPx = 8,
            customApp1Bounds = "20,90,1220,980",
            customApp2Bounds = "1240,120,1900,820"
        )
        assertTrue(manual.isManualBounds)
        assertEquals(WindowRect(20, 90, 1220, 980), manual.app1Rect)
        assertEquals(WindowRect(1240, 120, 1900, 820), manual.app2Rect)
    }

    @Test
    fun splitManager_resizeActiveSplitAndSwap_useResizeWithoutRelaunching() = runTest {
        registerLauncherApp("com.app.one", "com.app.one.Main")
        registerLauncherApp("com.app.two", "com.app.two.Main")
        prefs.splitMode = FreeformSplitManager.MODE_FREEFORM

        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool split") -> ShellResult(0, "OK_SPLIT\nAPP1: ok\nAPP2: ok")
                cmd.contains("AdbWindowTool resize") -> ShellResult(0, "OK_RESIZE\nAPP1: ok\nAPP2: ok")
                else -> ShellResult(0, "ok")
            }
        }
        val manager = FreeformSplitManager(context, fakeAdb, prefs)
        val launchRes = manager.launchCustomSplit("com.app.one", "com.app.two", ratioPercent = 65)
        assertTrue(launchRes.success)
        assertEquals(FreeformSplitManager.MODE_FREEFORM, manager.activeSession?.mode)
        fakeAdb.commands.clear()

        // Resize live -> should NOT call `am start` again!
        val resizeRes = manager.resizeActiveSplit(ratioPercent = 40, orientation = FreeformSplitManager.ORIENTATION_VERTICAL)
        assertTrue(resizeRes.success)
        assertFalse(fakeAdb.commands.any { it.startsWith("am start") })
        assertTrue(fakeAdb.commands.any { it.contains("AdbWindowTool resize com.app.one") })

        // Swap sides
        fakeAdb.commands.clear()
        val swapRes = manager.swapActiveSplit()
        assertTrue(swapRes.success)
        assertEquals("com.app.two", manager.activeSession?.app1Pkg)
        assertEquals("com.app.one", manager.activeSession?.app2Pkg)
        assertTrue(fakeAdb.commands.any { it.contains("AdbWindowTool resize com.app.two") })
    }

    @Test
    fun splitPreset_roundTripsOrientationAndCustomBounds() {
        val repo = SplitPresetRepository(context)
        val custom = SplitPreset(
            id = "livre_1",
            name = "Meu Split Livre",
            app1Pkg = "com.spotify.music",
            app2Pkg = "com.waze",
            ratioPercent = 35,
            orientation = "VERTICAL",
            app1Bounds = "10,80,950,980",
            app2Bounds = "960,80,1910,980"
        )
        repo.addOrUpdate(custom)
        val loaded = repo.loadAll().first { it.id == "livre_1" }
        assertEquals("VERTICAL", loaded.orientation)
        assertEquals("10,80,950,980", loaded.app1Bounds)
        assertEquals("960,80,1910,980", loaded.app2Bounds)
    }

    @Test
    fun splitManager_parsesAndroid13RootTaskFormatAndRejectsErrOrMissingTask() = runTest {
        prefs.splitMode = FreeformSplitManager.MODE_FREEFORM
        val rootTaskDump = """
            RootTask id=54 bounds=[0,80][1147,990] displayId=0 userId=0
             configuration={1.0 winConfig={ mWindowingMode=freeform }}
              taskId=54: com.waze/com.waze.FreeMapAppActivity bounds=[0,80][1147,990] userId=0 visible=true
            RootTask id=56 bounds=[0,0][1920,1080] displayId=0 userId=0
             configuration={1.0 winConfig={ mWindowingMode=fullscreen }}
              taskId=56: com.android.settings/com.android.settings.Settings bounds=[0,0][1920,1080] userId=0 visible=false
        """.trimIndent()

        assertEquals(null to 54, FreeformSplitManager.findStackOrTaskIdForPackage(rootTaskDump, "com.waze"))
        assertEquals(null to 56, FreeformSplitManager.findStackOrTaskIdForPackage(rootTaskDump, "com.android.settings"))
        assertTrue(FreeformSplitManager.isPackageInFreeform(rootTaskDump, "com.waze"))
        assertFalse(FreeformSplitManager.isPackageInFreeform(rootTaskDump, "com.android.settings"))
        assertFalse(FreeformSplitManager.isWindowToolResultOk("OK_SPLIT\nAPP2: com.google.android.youtube taskId=NOT_FOUND", "split"))
        assertFalse(FreeformSplitManager.isWindowToolResultOk("ERR_SPLIT\nAPP1: fail", "split"))
        assertTrue(FreeformSplitManager.isWindowToolResultOk("OK_SPLIT\nAPP1: ok\nAPP2: ok", "split"))

        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.android.settings", "com.android.settings.Settings")

        var verified = false
        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool split") -> ShellResult(0, "ERR_SPLIT\nAPP1: com.waze#54 mode=fullscreen\nAPP2: com.android.settings#56 mode=fullscreen")
                cmd == "am stack list" -> ShellResult(
                    0,
                    if (verified) rootTaskDump.replace("mWindowingMode=fullscreen", "mWindowingMode=freeform") else rootTaskDump
                )
                cmd.startsWith("am task resize 56") -> {
                    verified = true
                    ShellResult(0, "")
                }
                else -> ShellResult(0, "ok")
            }
        }
        val manager = FreeformSplitManager(context, fakeAdb, prefs)
        val res = manager.launchCustomSplit("com.waze", "com.android.settings", ratioPercent = 60)
        assertTrue(res.success)
        assertTrue(fakeAdb.commands.any { it.contains("am start --windowingMode 5 -f 0x10000000 -n com.android.settings/") })
        assertTrue(fakeAdb.commands.any { it.startsWith("am task resize 54 0 80 1147 990") })
        assertTrue(fakeAdb.commands.any { it.startsWith("am task resize 56 1155 80 1920 990") })
    }

    @Test
    fun splitManager_reportsFailureWhenAppExitsBeforeSplit() = runTest {
        prefs.splitMode = FreeformSplitManager.MODE_FREEFORM
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")

        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool split") -> ShellResult(
                    0,
                    "ERR_SPLIT\nAPP1: com.waze#54 rsz=OK mode5=WCT_OK task=OK | stack#54 mode=freeform bounds=Rect(0, 80 - 1338, 990)\nAPP2: com.google.android.youtube taskId=NOT_FOUND | bounds=?"
                )
                cmd == "am stack list" -> ShellResult(0, "RootTask id=54 bounds=[0,80][1338,990]\n  taskId=54: com.waze/com.waze.FreeMapAppActivity")
                else -> ShellResult(0, "ok")
            }
        }
        val manager = FreeformSplitManager(context, fakeAdb, prefs)
        val res = manager.launchCustomSplit("com.waze", "com.google.android.youtube", ratioPercent = 70)
        assertFalse(res.success)
        assertTrue(res.message.contains("com.google.android.youtube"))
    }

    @Test
    fun splitMode_prefDefaultsToNativeAndNormalizesAllThreeModes() {
        assertEquals(FreeformSplitManager.MODE_NATIVE, prefs.splitMode)
        prefs.splitMode = "overlay"
        assertEquals(FreeformSplitManager.MODE_OVERLAY, prefs.splitMode)
        prefs.splitMode = "FREEFORM"
        assertEquals(FreeformSplitManager.MODE_FREEFORM, prefs.splitMode)
        prefs.splitMode = "invalid_value"
        assertEquals(FreeformSplitManager.MODE_NATIVE, prefs.splitMode)
    }

    @Test
    fun nativeSplitMode_usesAdbNativeDockSecondaryAndResizeDockedStack() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_NATIVE

        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool native_dock") -> ShellResult(0, "OK_NATIVE_DOCK\nAPP1: com.waze#10")
                cmd.contains("AdbWindowTool native_split") -> ShellResult(
                    0,
                    "OK_NATIVE_SPLIT\nAPP1: com.waze#10 stack#3 mode=split-screen-primary\nAPP2: com.google.android.youtube#11 stack#4 mode=split-screen-secondary"
                )
                cmd.contains("AdbWindowTool native_resize") -> ShellResult(0, "OK_NATIVE_RESIZE\nAPP1: ok\nAPP2: ok")
                else -> ShellResult(0, "ok")
            }
        }

        val manager = FreeformSplitManager(context, fakeAdb, prefs)
        val res = manager.launchCustomSplit("com.waze", "com.google.android.youtube", ratioPercent = 65)
        assertTrue(res.success)
        assertEquals(FreeformSplitManager.MODE_NATIVE, manager.activeSession?.mode)
        assertTrue(fakeAdb.commands.any { it.contains("AdbWindowTool native_dock com.waze") })
        assertTrue(fakeAdb.commands.any { it.contains("am start --windowingMode 4 -f 0x10001000 -n com.google.android.youtube/") })
        assertTrue(fakeAdb.commands.any { it.contains("AdbWindowTool native_split com.waze") })

        val resizeRes = manager.resizeActiveSplit(ratioPercent = 50)
        assertTrue(resizeRes.success)
        assertTrue(fakeAdb.commands.any { it.contains("AdbWindowTool native_resize com.waze") })
    }

    @Test
    fun nativeSplitMode_worksWithoutAdbUsingAccessibilityGlobalActionAndLaunchAdjacent() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.spotify.music", "com.spotify.music.MainActivity")
        prefs.splitMode = FreeformSplitManager.MODE_NATIVE

        val fakeAdb = FakeAdb(context) { ShellResult(-1, "", "ADB desativado em 127.0.0.1:5555") }
        val launchedIntents = mutableListOf<Intent>()
        val actions = mutableListOf<Int>()

        val manager = FreeformSplitManager(context, fakeAdb, prefs).apply {
            accessibilityRunningProvider = { true }
            accessibilityActionRunner = { action ->
                actions.add(action)
                true
            }
            localActivityLauncher = { intent ->
                launchedIntents.add(intent)
                true
            }
        }

        val res = manager.launchCustomSplit("com.waze", "com.spotify.music", ratioPercent = 60)
        assertTrue(res.success)
        assertEquals(FreeformSplitManager.MODE_NATIVE, manager.activeSession?.mode)
        assertEquals(listOf(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN), actions)
        assertEquals(2, launchedIntents.size)
        assertTrue((launchedIntents[1].flags and Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT) != 0)
    }

    @Test
    fun overlaySplitMode_worksWithoutAdbAndSupportsLiveResizeAndSwap() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_OVERLAY

        val fakeAdb = FakeAdb(context) { ShellResult(-1, "", "ADB desativado") }
        val launchedIntents = mutableListOf<Intent>()
        val sessions = mutableListOf<br.com.songplus.companion.split.ActiveSplitSession?>()

        val manager = FreeformSplitManager(context, fakeAdb, prefs).apply {
            canDrawOverlaysProvider = { true }
            localActivityLauncher = { intent ->
                launchedIntents.add(intent)
                true
            }
            onSessionChanged = { sessions.add(it) }
        }

        val res = manager.launchCustomSplit("com.waze", "com.google.android.youtube", ratioPercent = 70)
        assertTrue(res.success)
        assertEquals(FreeformSplitManager.MODE_OVERLAY, manager.activeSession?.mode)
        assertEquals(1, launchedIntents.size)
        assertEquals("https://m.youtube.com", br.com.songplus.companion.overlay.SplitAppOverlay.resolveOverlayWebUrl("app.revanced.android.youtube"))
        assertEquals("https://open.spotify.com", br.com.songplus.companion.overlay.SplitAppOverlay.resolveOverlayWebUrl("com.spotify.music"))
        assertEquals(null, br.com.songplus.companion.overlay.SplitAppOverlay.resolveOverlayWebUrl("com.waze"))
        assertEquals(null, br.com.songplus.companion.overlay.SplitAppOverlay.resolveOverlayWebUrl("com.google.android.apps.maps"))
        assertTrue(br.com.songplus.companion.overlay.SplitAppOverlay.isNativePreferredPackage("com.waze"))
        assertTrue(br.com.songplus.companion.overlay.SplitAppOverlay.isTrustedGeolocationOrigin("https://www.waze.com"))
        assertTrue(br.com.songplus.companion.overlay.SplitAppOverlay.isTrustedGeolocationOrigin("https://maps.google.com"))
        assertFalse(br.com.songplus.companion.overlay.SplitAppOverlay.isTrustedGeolocationOrigin("https://evil.example.com"))

        // Live resize in OVERLAY mode updates session bounds immediately without touching ADB
        val resizeRes = manager.resizeActiveSplit(ratioPercent = 50)
        assertTrue(resizeRes.success)
        assertEquals(50, manager.activeSession?.layout?.ratioPercent)

        // Swap in OVERLAY mode with native Waze + YouTube flips the overlay side instead of replacing Waze with a WebView
        val swapRes = manager.swapActiveSplit()
        assertTrue(swapRes.success)
        assertEquals("com.waze", manager.activeSession?.app1Pkg)
        assertEquals("com.google.android.youtube", manager.activeSession?.app2Pkg)
        assertTrue(manager.activeSession?.overlayOnStart == true)
        assertEquals(manager.activeSession?.layout?.app1Rect, manager.activeSession?.overlayRect)
        assertEquals(1, launchedIntents.size)
        assertTrue(sessions.size >= 3)

        // Swap back returns overlay to right side while keeping Waze native
        val swapBackRes = manager.swapActiveSplit()
        assertTrue(swapBackRes.success)
        assertFalse(manager.activeSession?.overlayOnStart == true)
        assertEquals(manager.activeSession?.layout?.app2Rect, manager.activeSession?.overlayRect)
    }

    @Test
    fun overlaySplitMode_promotesWazeToNativeBaseWhenSelectedAsApp2() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_OVERLAY

        val fakeAdb = FakeAdb(context) { ShellResult(-1, "", "ADB desativado") }
        val launchedIntents = mutableListOf<Intent>()

        val manager = FreeformSplitManager(context, fakeAdb, prefs).apply {
            canDrawOverlaysProvider = { true }
            localActivityLauncher = { intent ->
                launchedIntents.add(intent)
                true
            }
        }

        val res = manager.launchCustomSplit("com.google.android.youtube", "com.waze", ratioPercent = 65)
        assertTrue(res.success)
        assertEquals("com.waze", manager.activeSession?.app1Pkg)
        assertEquals("com.google.android.youtube", manager.activeSession?.app2Pkg)
        assertTrue(manager.activeSession?.overlayOnStart == true)
        assertEquals(35, manager.activeSession?.layout?.ratioPercent)
        assertEquals(1, launchedIntents.size)
        assertEquals("com.waze", launchedIntents.first().component?.packageName)
        assertTrue(res.message.contains("nativo"))
    }

    @Test
    fun overlaySplitMode_stillSwapsTwoWebCapableAppsNormally() = runTest {
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        registerLauncherApp("com.spotify.music", "com.spotify.music.MainActivity")
        prefs.splitMode = FreeformSplitManager.MODE_OVERLAY

        val fakeAdb = FakeAdb(context) { ShellResult(-1, "", "ADB desativado") }
        val launchedIntents = mutableListOf<Intent>()

        val manager = FreeformSplitManager(context, fakeAdb, prefs).apply {
            canDrawOverlaysProvider = { true }
            localActivityLauncher = { intent ->
                launchedIntents.add(intent)
                true
            }
        }

        val res = manager.launchCustomSplit("com.google.android.youtube", "com.spotify.music", ratioPercent = 60)
        assertTrue(res.success)
        assertEquals("com.google.android.youtube", manager.activeSession?.app1Pkg)
        assertEquals("com.spotify.music", manager.activeSession?.app2Pkg)

        val swapRes = manager.swapActiveSplit()
        assertTrue(swapRes.success)
        assertEquals("com.spotify.music", manager.activeSession?.app1Pkg)
        assertEquals("com.google.android.youtube", manager.activeSession?.app2Pkg)
        assertEquals(2, launchedIntents.size)
    }

    @Test
    fun overlaySplitMode_reportsClearErrorWhenOverlayPermissionMissing() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_OVERLAY

        val fakeAdb = FakeAdb(context) { ShellResult(-1, "", "ADB desativado") }
        val manager = FreeformSplitManager(context, fakeAdb, prefs).apply {
            canDrawOverlaysProvider = { false }
        }

        val res = manager.launchCustomSplit("com.waze", "com.google.android.youtube")
        assertFalse(res.success)
        assertTrue(res.message.contains("Sobrepor a outros apps"))
    }

    @Test
    fun nativeSplitMode_reportsHonestDiagnosticsWhenDiLinkKeepsBothFullscreen() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_NATIVE

        val fullscreenDump = """
            Stack id=12 bounds=[0,0][1920,1080] displayId=0 userId=0
             configuration={1.0 winConfig={ mWindowingMode=fullscreen }}
              taskId=41: com.waze/com.waze.FreeMapAppActivity bounds=[0,0][1920,1080]
            Stack id=13 bounds=[0,0][1920,1080] displayId=0 userId=0
             configuration={1.0 winConfig={ mWindowingMode=fullscreen }}
              taskId=42: com.google.android.youtube/com.google.android.youtube.HomeActivity bounds=[0,0][1920,1080]
        """.trimIndent()

        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool native_dock") -> ShellResult(0, "ERR_NATIVE_DOCK\nAPP1: com.waze#41 rsz=OK dock=returned_false | stack#12 mode=fullscreen bounds=Rect(0, 0 - 1920, 1080)")
                cmd.contains("AdbWindowTool native_split") -> ShellResult(0, "ERR_NATIVE_SPLIT\nAPP1: com.waze#41 dock=returned_false | stack#12 mode=fullscreen\nAPP2: com.google.android.youtube#42 sec=returned_false | stack#13 mode=fullscreen")
                cmd == "am stack list" -> ShellResult(0, fullscreenDump)
                else -> ShellResult(0, "ok")
            }
        }

        val manager = FreeformSplitManager(context, fakeAdb, prefs).apply {
            accessibilityRunningProvider = { true }
            accessibilityActionRunner = { true }
            localActivityLauncher = { true }
        }
        val res = manager.launchCustomSplit("com.waze", "com.google.android.youtube", ratioPercent = 65)
        assertFalse(res.success)
        assertTrue(res.message.contains("returned_false"))
        assertTrue(res.message.contains("Stacks: com.waze=fullscreen"))
        assertTrue(res.message.contains("Freeform"))
    }

    @Test
    fun isPackageInSplitOrResized_detectsSecondaryBoundsWithoutFalsePositiveOnFullscreen() {
        val mixedDump = """
            Stack id=12 bounds=[0,0][1240,1080] displayId=0 userId=0
             configuration={1.0 winConfig={ mWindowingMode=split-screen-primary }}
              taskId=41: com.waze/com.waze.FreeMapAppActivity bounds=[0,0][1240,1080]
            Stack id=13 bounds=[1248,0][1920,1080] displayId=0 userId=0
             configuration={1.0 winConfig={ mWindowingMode=fullscreen }}
              taskId=42: com.spotify.music/com.spotify.music.MainActivity bounds=[1248,0][1920,1080]
            Stack id=14 bounds=[0,0][1920,1080] displayId=0 userId=0
             configuration={1.0 winConfig={ mWindowingMode=fullscreen }}
              taskId=43: com.google.android.youtube/com.google.android.youtube.HomeActivity bounds=[0,0][1920,1080]
        """.trimIndent()

        assertTrue(FreeformSplitManager.isPackageInSplitScreen(mixedDump, "com.waze"))
        assertTrue(FreeformSplitManager.isPackageInSplitOrResized(mixedDump, "com.spotify.music", 1920, 1080))
        assertFalse(FreeformSplitManager.isPackageInSplitOrResized(mixedDump, "com.google.android.youtube", 1920, 1080))
    }

    @Test
    fun escapeShellComponent_escapesDollarInYouTubeActivityName() {
        assertEquals(
            "com.google.android.youtube/.app.honeycomb.Shell\\\$HomeActivity",
            FreeformSplitManager.escapeShellComponent("com.google.android.youtube/.app.honeycomb.Shell\$HomeActivity")
        )
        assertEquals(
            "com.waze/com.waze.FreeMapAppActivity",
            FreeformSplitManager.escapeShellComponent("com.waze/com.waze.FreeMapAppActivity")
        )
    }

    @Test
    fun freeformAndroid10Fallback_reportsHonestFailureWhenDiLinkKeepsFullscreen() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_FREEFORM

        val android10FullscreenDump = """
            Stack id=12 bounds=[0,0][1920,1080] displayId=0 userId=0
             configuration={1.0 winConfig={ mWindowingMode=fullscreen }}
              taskId=41: com.waze/com.waze.FreeMapAppActivity bounds=[0,0][1920,1080]
            Stack id=13 bounds=[0,0][1920,1080] displayId=0 userId=0
             configuration={1.0 winConfig={ mWindowingMode=fullscreen }}
              taskId=42: com.google.android.youtube/com.google.android.youtube.HomeActivity bounds=[0,0][1920,1080]
        """.trimIndent()

        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool split") -> ShellResult(0, "ERR_SPLIT\nAPP1: com.waze#41 mode=fullscreen\nAPP2: com.google.android.youtube#42 mode=fullscreen")
                cmd == "am stack list" -> ShellResult(0, android10FullscreenDump)
                else -> ShellResult(0, "ok")
            }
        }

        val manager = FreeformSplitManager(context, fakeAdb, prefs)
        val res = manager.launchCustomSplit("com.waze", "com.google.android.youtube", ratioPercent = 65)
        assertFalse(res.success)
        assertTrue(fakeAdb.commands.any { it.contains("am start --windowingMode 5") })
        assertTrue(res.message.contains("Split Nativo"))
    }

    @Test
    fun mainActivity_settingsAllowsSelectingAllThreeSplitModes() {
        val controller = org.robolectric.Robolectric.buildActivity(br.com.songplus.companion.ui.MainActivity::class.java).setup()
        val activity = controller.get()

        val btnNative = activity.findViewById<android.widget.TextView>(R.id.btnCfgSplitNative)
        val btnOverlay = activity.findViewById<android.widget.TextView>(R.id.btnCfgSplitOverlay)
        val btnFreeform = activity.findViewById<android.widget.TextView>(R.id.btnCfgSplitFreeform)
        val tvStatus = activity.findViewById<android.widget.TextView>(R.id.tvSplitModeStatus)

        assertEquals(FreeformSplitManager.MODE_NATIVE, prefs.splitMode)
        assertTrue(tvStatus.text.toString().contains("Acessibilidade"))

        btnOverlay.performClick()
        assertEquals(FreeformSplitManager.MODE_OVERLAY, prefs.splitMode)
        assertTrue(tvStatus.text.toString().contains("Permissão Sobrepor Apps"))

        btnFreeform.performClick()
        assertEquals(FreeformSplitManager.MODE_FREEFORM, prefs.splitMode)
        assertTrue(tvStatus.text.toString().contains("modo 5"))

        btnNative.performClick()
        assertEquals(FreeformSplitManager.MODE_NATIVE, prefs.splitMode)
    }

    @Test
    fun statusBarOverscanCommands_preserveBottomNavBarOverscanWhenActive() {
        assertEquals(
            "wm overscan 0,-48,0,0",
            br.com.songplus.companion.overlay.SystemNavBarController.buildHideStatusBarOverscanCommand(
                statusBarHeightPx = 48,
                customNavBarEnabled = false,
                systemNavBarHideMode = br.com.songplus.companion.overlay.SystemNavBarController.HIDE_MODE_IMMERSIVE,
                systemNavBarOverscanPx = 90
            )
        )
        assertEquals(
            "wm overscan reset",
            br.com.songplus.companion.overlay.SystemNavBarController.buildRestoreStatusBarOverscanCommand(
                customNavBarEnabled = false,
                systemNavBarHideMode = br.com.songplus.companion.overlay.SystemNavBarController.HIDE_MODE_OVERSCAN,
                systemNavBarOverscanPx = 90
            )
        )
        assertEquals(
            "wm overscan 0,-48,0,-90",
            br.com.songplus.companion.overlay.SystemNavBarController.buildHideStatusBarOverscanCommand(
                statusBarHeightPx = 48,
                customNavBarEnabled = true,
                systemNavBarHideMode = br.com.songplus.companion.overlay.SystemNavBarController.HIDE_MODE_OVERSCAN,
                systemNavBarOverscanPx = 90
            )
        )
        assertEquals(
            "wm overscan 0,0,0,-90",
            br.com.songplus.companion.overlay.SystemNavBarController.buildRestoreStatusBarOverscanCommand(
                customNavBarEnabled = true,
                systemNavBarHideMode = br.com.songplus.companion.overlay.SystemNavBarController.HIDE_MODE_OVERSCAN,
                systemNavBarOverscanPx = 90
            )
        )
    }

    @Test
    fun amStackResizeHelper_andBoundsDriftDetection_workAsExpected() {
        val target = WindowRect(0, 80, 1344, 990)
        assertEquals("am stack resize 7 0 80 1344 990", FreeformSplitManager.buildAmStackResizeCommand(7, target))
        assertFalse(FreeformSplitManager.areBoundsDrifted(WindowRect(0, 80, 1340, 990), target))
        assertTrue(FreeformSplitManager.areBoundsDrifted(WindowRect(0, 80, 960, 990), target))
        assertFalse(FreeformSplitManager.areBoundsDrifted(null, target))
    }

    @Test
    fun stickySplitMonitor_restoresOverscanOnLeaveAndReappliesDriftedBoundsOnReturn() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_NATIVE
        prefs.splitHideStatusBar = true

        val driftedStackDump = """
            Stack id=3 bounds=[0,80][960,990] displayId=0 userId=0
              configuration={1.0 ?mcc?mnc [pt_BR] mWindowingMode=split-screen-primary}
              taskId=10: com.waze/com.waze.FreeMapAppActivity bounds=[0,80][960,990]
            Stack id=4 bounds=[960,80][1920,990] displayId=0 userId=0
              configuration={1.0 ?mcc?mnc [pt_BR] mWindowingMode=split-screen-secondary}
              taskId=11: com.google.android.youtube/com.google.android.youtube.HomeActivity bounds=[960,80][1920,990]
        """.trimIndent()

        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool native_dock") -> ShellResult(0, "OK_NATIVE_DOCK\nAPP1: com.waze#10")
                cmd.contains("AdbWindowTool native_split") -> ShellResult(
                    0,
                    "OK_NATIVE_SPLIT\nAPP1: com.waze#10 stack#3 mode=split-screen-primary\nAPP2: com.google.android.youtube#11 stack#4 mode=split-screen-secondary"
                )
                cmd == "am stack list" -> ShellResult(0, driftedStackDump)
                else -> ShellResult(0, "ok")
            }
        }

        val manager = FreeformSplitManager(context, fakeAdb, prefs)
        val res = manager.launchCustomSplit("com.waze", "com.google.android.youtube", ratioPercent = 70)
        assertTrue(res.success)
        assertTrue(fakeAdb.commands.any { it.startsWith("wm overscan 0,-") })

        // Leaving both split apps resets overscan
        fakeAdb.commands.clear()
        manager.onForegroundPackageChanged("com.other.app")
        assertTrue(fakeAdb.commands.any { it == "wm overscan reset" })

        // Returning to a split app re-applies overscan and re-applies drifted bounds via `am stack resize`
        fakeAdb.commands.clear()
        manager.onForegroundPackageChanged("com.waze")
        assertTrue(fakeAdb.commands.any { it.startsWith("wm overscan 0,-") })
        assertTrue(fakeAdb.commands.any { it.startsWith("am stack resize 3 ") })
        assertTrue(fakeAdb.commands.any { it.startsWith("am stack resize 4 ") })
    }

    @Test
    fun exitSplit_nativeMode_usesAdbNativeExitAndFallsBackToAccessibility() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_NATIVE
        prefs.splitHideStatusBar = true

        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool native_dock") -> ShellResult(0, "OK_NATIVE_DOCK\nAPP1: com.waze#10")
                cmd.contains("AdbWindowTool native_split") -> ShellResult(
                    0,
                    "OK_NATIVE_SPLIT\nAPP1: com.waze#10 stack#3 mode=split-screen-primary\nAPP2: com.google.android.youtube#11 stack#4 mode=split-screen-secondary"
                )
                cmd.contains("AdbWindowTool native_exit") -> ShellResult(0, "OK_NATIVE_EXIT\nEXIT: dismiss(true)=OK | remainingSplit=0")
                else -> ShellResult(0, "ok")
            }
        }

        val manager = FreeformSplitManager(context, fakeAdb, prefs)
        val launchRes = manager.launchCustomSplit("com.waze", "com.google.android.youtube", ratioPercent = 65)
        assertTrue(launchRes.success)
        assertTrue(manager.hasActiveOrSuspendedSplit)

        fakeAdb.commands.clear()
        val exitRes = manager.exitSplit()
        assertTrue(exitRes.success)
        assertFalse(manager.hasActiveOrSuspendedSplit)
        assertTrue(fakeAdb.commands.any { it.contains("AdbWindowTool native_exit com.waze") })
        assertTrue(fakeAdb.commands.any { it == "wm overscan reset" })

        // Fallback via Accessibility when ADB is offline
        val actions = mutableListOf<Int>()
        val offlineAdb = FakeAdb(context) { ShellResult(-1, "", "ADB offline") }
        val offlineMgr = FreeformSplitManager(context, offlineAdb, prefs).apply {
            accessibilityRunningProvider = { true }
            accessibilityActionRunner = { action ->
                actions.add(action)
                true
            }
        }
        val a11yExit = offlineMgr.exitSplit()
        assertTrue(a11yExit.success)
        assertEquals(listOf(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN), actions)
    }

    @Test
    fun isLikelyReverseCameraPackage_matchesBydAvmAndRejectsOthers() {
        assertTrue(FreeformSplitManager.isLikelyReverseCameraPackage("com.byd.avm"))
        assertTrue(FreeformSplitManager.isLikelyReverseCameraPackage("com.byd.panorama"))
        assertTrue(FreeformSplitManager.isLikelyReverseCameraPackage("com.byd.camera"))
        assertTrue(FreeformSplitManager.isLikelyReverseCameraPackage("com.vendor.surroundview"))
        assertFalse(FreeformSplitManager.isLikelyReverseCameraPackage("br.com.songplus.companion"))
        assertFalse(FreeformSplitManager.isLikelyReverseCameraPackage("com.waze"))
        assertFalse(FreeformSplitManager.isLikelyReverseCameraPackage("com.google.android.youtube"))
    }

    @Test
    fun reverseGear_nativeSplit_exitsSplitForFullscreenCameraAndRestoresAfterLeavingReverse() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_NATIVE
        prefs.splitAutoFullscreenOnReverse = true
        prefs.splitHideStatusBar = true

        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool native_dock") -> ShellResult(0, "OK_NATIVE_DOCK\nAPP1: com.waze#10")
                cmd.contains("AdbWindowTool native_split") -> ShellResult(
                    0,
                    "OK_NATIVE_SPLIT\nAPP1: com.waze#10 stack#3 mode=split-screen-primary\nAPP2: com.google.android.youtube#11 stack#4 mode=split-screen-secondary"
                )
                cmd.contains("AdbWindowTool native_exit") -> ShellResult(0, "OK_NATIVE_EXIT\nEXIT: ok | remainingSplit=0")
                else -> ShellResult(0, "ok")
            }
        }

        val manager = FreeformSplitManager(context, fakeAdb, prefs).apply {
            reverseExitDebounceMs = 500L
            reverseCameraMaxWaitAfterGearExitMs = 3_000L
        }
        val launchRes = manager.launchCustomSplit("com.waze", "com.google.android.youtube", ratioPercent = 70)
        assertTrue(launchRes.success)

        // Engaging reverse exits native split immediately and restores status bar overscan
        fakeAdb.commands.clear()
        manager.onGearChanged("R", foregroundPkg = "com.byd.avm", nowMs = 1_000L)
        assertEquals(null, manager.activeSession)
        assertTrue(manager.isReverseCameraSuspended)
        assertTrue(fakeAdb.commands.any { it.contains("AdbWindowTool native_exit com.byd.avm") })
        assertTrue(fakeAdb.commands.any { it == "wm overscan reset" })

        // Shifting to D while camera is still open waits briefly (does NOT snap back immediately)
        fakeAdb.commands.clear()
        manager.onGearChanged("D", foregroundPkg = "com.byd.avm", nowMs = 2_000L)
        assertTrue(manager.isReverseCameraSuspended)
        assertFalse(manager.checkPendingReverseRestore(foregroundPkg = "com.byd.avm", nowMs = 2_600L))

        // Camera leaves foreground after debounce -> restores exact previous native split (70/30)
        assertTrue(manager.checkPendingReverseRestore(foregroundPkg = "com.waze", nowMs = 2_700L))
        assertFalse(manager.isReverseCameraSuspended)
        assertEquals("com.waze", manager.activeSession?.app1Pkg)
        assertEquals("com.google.android.youtube", manager.activeSession?.app2Pkg)
        assertEquals(70, manager.activeSession?.layout?.ratioPercent)
        assertTrue(fakeAdb.commands.any { it.contains("AdbWindowTool native_split com.waze") })
    }

    @Test
    fun reverseGear_overlaySplit_hidesAndRestoresOverlayWithoutRelaunch() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_OVERLAY
        prefs.splitAutoFullscreenOnReverse = true

        val fakeAdb = FakeAdb(context) { ShellResult(-1, "", "ADB offline") }
        val launchedIntents = mutableListOf<Intent>()
        val manager = FreeformSplitManager(context, fakeAdb, prefs).apply {
            canDrawOverlaysProvider = { true }
            localActivityLauncher = { intent -> launchedIntents.add(intent); true }
            reverseExitDebounceMs = 300L
        }

        assertTrue(manager.launchCustomSplit("com.waze", "com.google.android.youtube", ratioPercent = 65).success)
        assertEquals(1, launchedIntents.size)

        // Camera enters foreground even before gear poll -> suspends overlay immediately
        manager.onForegroundPackageChanged("com.byd.panorama")
        assertEquals(null, manager.activeSession)
        assertTrue(manager.isReverseCameraSuspended)

        // Camera exits -> wait debounce -> overlay restores with zero extra activity launches
        manager.onForegroundPackageChanged("com.waze")
        assertTrue(manager.checkPendingReverseRestore(foregroundPkg = "com.waze", nowMs = System.currentTimeMillis() + 500L))
        assertFalse(manager.isReverseCameraSuspended)
        assertEquals(FreeformSplitManager.MODE_OVERLAY, manager.activeSession?.mode)
        assertEquals(1, launchedIntents.size)
    }

    @Test
    fun reverseGear_freeformSplit_hidesFreeformAndRestoresAfterExit() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.spotify.music", "com.spotify.music.MainActivity")
        prefs.splitMode = FreeformSplitManager.MODE_FREEFORM
        prefs.splitAutoFullscreenOnReverse = true

        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool split") -> ShellResult(0, "OK_SPLIT\nAPP1: ok\nAPP2: ok")
                cmd.contains("AdbWindowTool hide_freeform") -> ShellResult(0, "OK_HIDE_FREEFORM\nHIDE: ok | remainingFreeform=0")
                else -> ShellResult(0, "ok")
            }
        }
        val manager = FreeformSplitManager(context, fakeAdb, prefs).apply {
            reverseExitDebounceMs = 200L
        }
        assertTrue(manager.launchCustomSplit("com.waze", "com.spotify.music", ratioPercent = 60).success)

        fakeAdb.commands.clear()
        manager.onGearChanged("R", foregroundPkg = "com.byd.avm", nowMs = 1_000L)
        assertTrue(manager.isReverseCameraSuspended)
        assertTrue(fakeAdb.commands.any { it.contains("AdbWindowTool hide_freeform com.waze com.spotify.music com.byd.avm") })

        fakeAdb.commands.clear()
        manager.onGearChanged("P", foregroundPkg = "com.waze", nowMs = 1_500L)
        assertTrue(manager.checkPendingReverseRestore(foregroundPkg = "com.waze", nowMs = 2_000L))
        assertFalse(manager.isReverseCameraSuspended)
        assertEquals(FreeformSplitManager.MODE_FREEFORM, manager.activeSession?.mode)
        assertTrue(fakeAdb.commands.any { it.contains("AdbWindowTool split com.waze") })
    }

    @Test
    fun reverseGear_manualExitDuringReverseCancelsAutoRestore() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_OVERLAY
        prefs.splitAutoFullscreenOnReverse = true

        val fakeAdb = FakeAdb(context) { ShellResult(-1, "", "ADB offline") }
        val manager = FreeformSplitManager(context, fakeAdb, prefs).apply {
            canDrawOverlaysProvider = { true }
            localActivityLauncher = { true }
            reverseExitDebounceMs = 100L
        }
        assertTrue(manager.launchCustomSplit("com.waze", "com.google.android.youtube").success)
        manager.onGearChanged("R", foregroundPkg = "com.byd.avm", nowMs = 1_000L)
        assertTrue(manager.isReverseCameraSuspended)

        // User explicitly exits split while suspended
        assertTrue(manager.exitSplit().success)
        assertFalse(manager.isReverseCameraSuspended)
        manager.onGearChanged("D", foregroundPkg = "com.waze", nowMs = 2_000L)
        assertFalse(manager.checkPendingReverseRestore(foregroundPkg = "com.waze", nowMs = 3_000L))
        assertEquals(null, manager.activeSession)
    }

    @Test
    fun foregroundChange_clearsStaleNativeSessionWhenOsAlreadyExitedSplit() = runTest {
        registerLauncherApp("com.waze", "com.waze.FreeMapAppActivity")
        registerLauncherApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity")
        prefs.splitMode = FreeformSplitManager.MODE_NATIVE
        prefs.splitHideStatusBar = true

        val fullscreenDump = """
            Stack id=12 bounds=[0,0][1920,1080] displayId=0 userId=0
              configuration={1.0 mWindowingMode=fullscreen}
              taskId=10: com.waze/com.waze.FreeMapAppActivity bounds=[0,0][1920,1080]
            Stack id=13 bounds=[0,0][1920,1080] displayId=0 userId=0
              configuration={1.0 mWindowingMode=fullscreen}
              taskId=11: com.google.android.youtube/com.google.android.youtube.HomeActivity bounds=[0,0][1920,1080]
        """.trimIndent()

        val fakeAdb = FakeAdb(context) { cmd ->
            when {
                cmd == "wm size" -> ShellResult(0, "Physical size: 1920x1080")
                cmd.contains("AdbWindowTool native_dock") -> ShellResult(0, "OK_NATIVE_DOCK\nAPP1: com.waze#10")
                cmd.contains("AdbWindowTool native_split") -> ShellResult(
                    0,
                    "OK_NATIVE_SPLIT\nAPP1: com.waze#10 stack#3 mode=split-screen-primary\nAPP2: com.google.android.youtube#11 stack#4 mode=split-screen-secondary"
                )
                cmd == "am stack list" -> ShellResult(0, fullscreenDump)
                else -> ShellResult(0, "ok")
            }
        }

        val manager = FreeformSplitManager(context, fakeAdb, prefs)
        assertTrue(manager.launchCustomSplit("com.waze", "com.google.android.youtube").success)
        assertTrue(manager.activeSession != null)

        fakeAdb.commands.clear()
        manager.onForegroundPackageChanged("com.waze")
        assertEquals(null, manager.activeSession)
        assertTrue(fakeAdb.commands.any { it == "wm overscan reset" })
    }
}
