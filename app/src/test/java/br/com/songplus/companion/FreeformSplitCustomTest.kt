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
}
