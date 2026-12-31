package br.com.songplus.companion

import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.DockRepository
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.NavBarButtonType
import br.com.songplus.companion.data.NavBarPreset
import br.com.songplus.companion.data.NavBarRepository
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.extras.BackupManager
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.launcher.OfficialHomeManager
import br.com.songplus.companion.launcher.WidgetRepository
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.SongPlusAccessibilityService
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h720dp-land-mdpi")
class OfficialHomeAndNavBarTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    private class FakeAdbClient(
        context: Context,
        private val responder: (String) -> ShellResult = { ShellResult(0, "ok") }
    ) : LocalAdbClient(context) {
        val commands = mutableListOf<String>()
        override suspend fun shell(command: String, host: String, port: Int): ShellResult {
            commands.add(command)
            return responder(command)
        }
    }

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        listOf(
            "song_plus_companion_prefs",
            "song_plus_navbar",
            "song_plus_launcher_widgets",
            "song_plus_profiles",
            "song_plus_split_presets",
            "song_plus_dock",
            "song_plus_trips_battery"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        prefs = AppPrefs(context)
        SongPlusAccessibilityService.activeInstance = null
    }

    @Test
    fun manifestDoesNotDeclareCategoryHomeForBydInstallerCompatibility() {
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val launcherMatches = context.packageManager.queryIntentActivities(launcherIntent, 0)
        assertTrue(
            "LauncherActivity must remain a standard LAUNCHER activity",
            launcherMatches.any {
                it.activityInfo.packageName == context.packageName &&
                    it.activityInfo.name == LauncherActivity::class.java.name
            }
        )

        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
        }
        val homeMatches = context.packageManager.queryIntentActivities(homeIntent, 0)
        assertFalse(
            "Must NOT declare CATEGORY_HOME: BYD DiLink 3.0 rejects APKs with 'Fail in installation of desktop apps'",
            homeMatches.any { it.activityInfo.packageName == context.packageName }
        )
    }

    @Test
    fun officialHomeCommands_andSetViaAdb_preserveExistingAccessibilityServices() = runTest {
        val expected = OfficialHomeManager.buildEnableAccessibilityHomeCommands(
            "com.yoldas.car/com.yoldas.car.HomeService"
        )
        assertEquals(2, expected.size)
        assertTrue(expected[0].contains("settings put secure enabled_accessibility_services"))
        assertTrue(expected[0].contains("com.yoldas.car/com.yoldas.car.HomeService"))
        assertTrue(expected[0].contains(SongPlusAccessibilityService.SERVICE_COMPONENT))
        assertEquals("settings put secure accessibility_enabled 1", expected[1])

        val fakeAdb = FakeAdbClient(context) { cmd ->
            if (cmd.startsWith("settings get secure enabled_accessibility_services")) {
                ShellResult(0, "com.yoldas.car/com.yoldas.car.HomeService")
            } else {
                ShellResult(0, "ok")
            }
        }

        val result = OfficialHomeManager.setAsOfficialHomeViaAdb(context, fakeAdb, prefs)
        assertTrue(result.success)
        assertTrue(prefs.officialHomeEnabled)
        assertTrue(prefs.homeButtonInterceptEnabled)
        assertTrue(prefs.autoOpenCockpitOnBoot)

        val putA11yCmd = fakeAdb.commands.firstOrNull {
            it.startsWith("settings put secure enabled_accessibility_services")
        }
        assertTrue("Must merge accessibility service", putA11yCmd != null)
        assertTrue(putA11yCmd!!.contains("com.yoldas.car/com.yoldas.car.HomeService"))
        assertTrue(putA11yCmd.contains(SongPlusAccessibilityService.SERVICE_COMPONENT))
        assertFalse(
            "Must not invoke cmd package set-home-activity without CATEGORY_HOME",
            fakeAdb.commands.any { it.contains("set-home-activity") }
        )
    }

    @Test
    fun restoreStockBydHomeViaAdb_clearsFlagsAndPausesIntercept() = runTest {
        prefs.officialHomeEnabled = true
        prefs.homeButtonInterceptEnabled = true
        prefs.autoOpenCockpitOnBoot = true

        val fakeAdb = FakeAdbClient(context)
        val result = OfficialHomeManager.restoreStockBydHomeViaAdb(context, fakeAdb, prefs)
        assertTrue(result.success)
        assertFalse(prefs.officialHomeEnabled)
        assertFalse(prefs.homeButtonInterceptEnabled)
        assertFalse(prefs.autoOpenCockpitOnBoot)
        assertTrue(prefs.pauseHomeInterceptUntilMs > System.currentTimeMillis())
    }

    @Test
    fun autoOpenCockpitOnBoot_inheritsHomeModeRespectsPauseAndLaunchRules() {
        // Unset auto_open_cockpit_on_boot inherits from officialHomeEnabled / homeButtonInterceptEnabled
        assertFalse(prefs.autoOpenCockpitOnBoot)
        prefs.homeButtonInterceptEnabled = true
        assertTrue(prefs.autoOpenCockpitOnBoot)
        assertTrue(OfficialHomeManager.canAutoOpenCockpitNow(prefs, nowMs = 1_000L))

        // Explicit false overrides Home mode inheritance
        prefs.autoOpenCockpitOnBoot = false
        assertFalse(prefs.autoOpenCockpitOnBoot)
        assertFalse(OfficialHomeManager.canAutoOpenCockpitNow(prefs, nowMs = 1_000L))

        // Explicit true respects pauseHomeInterceptUntilMs
        prefs.autoOpenCockpitOnBoot = true
        prefs.pauseHomeInterceptUntilMs = 5_000L
        assertFalse(OfficialHomeManager.canAutoOpenCockpitNow(prefs, nowMs = 4_999L))
        assertTrue(OfficialHomeManager.canAutoOpenCockpitNow(prefs, nowMs = 5_000L))

        // Accessibility reconnect rule skips Android Settings and respects autoLaunchSplitOnBoot
        prefs.pauseHomeInterceptUntilMs = 0L
        assertTrue(SongPlusAccessibilityService.shouldLaunchOnServiceConnect(prefs, "", 10_000L))
        assertTrue(
            SongPlusAccessibilityService.shouldLaunchOnServiceConnect(prefs, "com.android.systemui", 10_000L)
        )
        assertTrue(
            SongPlusAccessibilityService.shouldLaunchOnServiceConnect(prefs, "com.byd.wallpaperhome", 10_000L)
        )
        assertFalse(
            SongPlusAccessibilityService.shouldLaunchOnServiceConnect(prefs, "com.android.settings", 10_000L)
        )
        prefs.autoLaunchSplitOnBoot = true
        assertFalse(SongPlusAccessibilityService.shouldLaunchOnServiceConnect(prefs, "", 10_000L))
        assertFalse(
            SongPlusAccessibilityService.shouldLaunchOnServiceConnect(prefs, "com.android.systemui", 10_000L)
        )
        assertTrue(
            SongPlusAccessibilityService.shouldLaunchOnServiceConnect(prefs, "com.byd.wallpaperhome", 10_000L)
        )

        assertEquals(
            "am start -n br.com.songplus.companion/br.com.songplus.companion.launcher.LauncherActivity",
            OfficialHomeManager.buildLaunchCockpitAdbCommand()
        )
        assertTrue(
            OfficialHomeManager.isAdbLaunchSuccessful(
                0,
                "Starting: Intent { cmp=br.com.songplus.companion/.launcher.LauncherActivity }"
            )
        )
        assertTrue(
            OfficialHomeManager.isAdbLaunchSuccessful(
                0,
                "Warning: Activity not started, its current task has been brought to the front"
            )
        )
        assertFalse(
            OfficialHomeManager.isAdbLaunchSuccessful(
                0,
                "Error type 3: Activity class does not exist."
            )
        )
        assertFalse(
            OfficialHomeManager.isAdbLaunchSuccessful(
                0,
                "SecurityException: Permission Denial: starting Intent"
            )
        )
        assertFalse(OfficialHomeManager.isAdbLaunchSuccessful(1, ""))
        val launchIntent = OfficialHomeManager.createLaunchCockpitIntent(context)
        assertEquals(LauncherActivity::class.java.name, launchIntent.component?.className)
    }

    @Test
    fun bootReceiver_startsCompanionServiceWhenOnlyAutoOpenCockpitEnabled() {
        prefs.autoOpenCockpitOnBoot = true
        val shadowApp = org.robolectric.Shadows.shadowOf(context as android.app.Application)
        shadowApp.clearStartedServices()

        val receiver = br.com.songplus.companion.receiver.BootReceiver()
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        val started = shadowApp.nextStartedService
        assertEquals(
            br.com.songplus.companion.service.CompanionService::class.java.name,
            started?.component?.className
        )
        assertEquals(
            br.com.songplus.companion.service.CompanionService.ACTION_BOOT_AUTOMATION,
            started?.action
        )
    }

    @Test
    fun bootReceiver_restartsCompanionServiceOnPackageReplacedWithActionStart() {
        val shadowApp = org.robolectric.Shadows.shadowOf(context as android.app.Application)
        shadowApp.clearStartedServices()

        val receiver = br.com.songplus.companion.receiver.BootReceiver()
        receiver.onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(null, shadowApp.nextStartedService)

        prefs.autoOpenCockpitOnBoot = true
        receiver.onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        val started = shadowApp.nextStartedService
        assertEquals(
            br.com.songplus.companion.service.CompanionService::class.java.name,
            started?.component?.className
        )
        assertEquals(
            br.com.songplus.companion.service.CompanionService.ACTION_START,
            started?.action
        )
    }

    @Test
    fun settingsSwitch_autoOpenCockpitPersistsPreference() {
        prefs.autoOpenCockpitOnBoot = false
        val controller = Robolectric.buildActivity(br.com.songplus.companion.ui.MainActivity::class.java).setup()
        val activity = controller.get()
        val toggle = activity.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(
            R.id.switchAutoOpenCockpit
        )
        assertFalse(toggle.isChecked)
        toggle.performClick()
        assertTrue(prefs.autoOpenCockpitOnBoot)
        toggle.performClick()
        assertFalse(prefs.autoOpenCockpitOnBoot)
    }

    @Test
    fun settingsSwitch_homeInterceptorReEnablesAutoOpenAfterRestore() {
        prefs.autoOpenCockpitOnBoot = false
        prefs.homeButtonInterceptEnabled = false
        prefs.pauseHomeInterceptUntilMs = System.currentTimeMillis() + 30_000L

        val controller = Robolectric.buildActivity(br.com.songplus.companion.ui.MainActivity::class.java).setup()
        val activity = controller.get()
        val homeToggle = activity.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(
            R.id.switchHomeInterceptor
        )
        val autoOpenToggle = activity.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(
            R.id.switchAutoOpenCockpit
        )

        assertFalse(homeToggle.isChecked)
        assertFalse(autoOpenToggle.isChecked)
        homeToggle.performClick()
        assertTrue(prefs.homeButtonInterceptEnabled)
        assertTrue(prefs.autoOpenCockpitOnBoot)
        assertTrue(autoOpenToggle.isChecked)
        assertEquals(0L, prefs.pauseHomeInterceptUntilMs)
    }

    @Test
    fun findStockBydHomeIntent_neverTargetsOurOwnPackage() {
        val stockIntent = OfficialHomeManager.findStockBydHomeIntent(context)
        if (stockIntent != null) {
            val targetPkg = stockIntent.component?.packageName ?: stockIntent.`package`
            assertNotEquals(context.packageName, targetPkg)
        }
    }

    @Test
    fun navBarRepository_defaultsPresetsAndBackupRoundTrip() {
        val navRepo = NavBarRepository(context)
        val defaults = navRepo.loadAll()
        assertEquals(8, defaults.size)
        assertEquals(NavBarButtonType.BACK, defaults[0].type)
        assertEquals(NavBarButtonType.HOME, defaults[1].type)
        assertEquals(NavBarButtonType.LAUNCH_APP, defaults[2].type)
        assertEquals("com.waze", defaults[2].targetPackage)

        val full = navRepo.applyPreset(NavBarPreset.BYD_FULL)
        assertEquals(11, full.size)
        assertEquals(NavBarButtonType.RECENTS, full[2].type)

        val classic = navRepo.applyPreset(NavBarPreset.ANDROID_CLASSIC_3)
        assertEquals(3, classic.size)
        assertEquals(3, navRepo.loadAll().size)

        val minimal = navRepo.applyPreset(NavBarPreset.DRIVER_MINIMAL)
        assertEquals(7, minimal.size)

        val backup = BackupManager(
            context = context,
            prefs = prefs,
            widgetRepo = WidgetRepository(context),
            profileRepo = DriverProfileRepository(context),
            splitPresetRepo = SplitPresetRepository(context),
            dockRepo = DockRepository(context),
            tripRepo = TripAndBatteryRepository(context, prefs),
            navBarRepo = navRepo
        )
        val json = backup.exportAllJson()
        navRepo.applyPreset(NavBarPreset.ANDROID_CLASSIC_3)
        assertEquals(3, navRepo.loadAll().size)

        assertTrue(backup.importAllJson(json).isSuccess)
        assertEquals(7, navRepo.loadAll().size)
    }

    @Test
    fun systemNavBarController_buildsCommandsAndFallsBackToAdbKeyevents() = runTest {
        val imm = SystemNavBarController.buildHideSystemNavBarCommands(
            SystemNavBarController.HIDE_MODE_IMMERSIVE,
            90
        )
        assertTrue(imm.contains("wm overscan reset"))
        assertTrue(imm.contains("settings put global policy_control immersive.navigation=*"))

        val overscan = SystemNavBarController.buildHideSystemNavBarCommands(
            SystemNavBarController.HIDE_MODE_OVERSCAN,
            100
        )
        assertTrue(overscan.contains("wm overscan 0,0,0,-100"))

        val overlayOnly = SystemNavBarController.buildHideSystemNavBarCommands(
            SystemNavBarController.HIDE_MODE_OVERLAY_ONLY,
            90
        )
        assertEquals(SystemNavBarController.buildRestoreSystemNavBarCommands(), overlayOnly)

        val restore = SystemNavBarController.buildRestoreSystemNavBarCommands()
        assertTrue(restore.contains("settings delete global policy_control"))
        assertTrue(restore.contains("wm overscan reset"))

        val fakeAdb = FakeAdbClient(context)
        assertTrue(SystemNavBarController.performBack(fakeAdb, prefs))
        assertTrue(SystemNavBarController.performRecents(fakeAdb, prefs))
        assertTrue(fakeAdb.commands.contains("input keyevent 4"))
        assertTrue(fakeAdb.commands.contains("input keyevent 187"))
    }

    @Test
    fun launcherBackPress_closesWidgetsBoardAndDoesNotFinishHome() {
        // 1. Default Ocean Spatial theme
        prefs.cockpitTheme = br.com.songplus.companion.data.CockpitTheme.OCEAN_SPATIAL.key
        val oceanController = Robolectric.buildActivity(LauncherActivity::class.java).setup()
        val oceanActivity = oceanController.get()
        val oceanBoard = oceanActivity.findViewById<View>(R.id.widgetsBoardContainer)
        val oceanCockpit = oceanActivity.findViewById<View>(R.id.oceanSpatialCockpitContainer)

        assertEquals(View.VISIBLE, oceanCockpit.visibility)
        oceanActivity.findViewById<TextView>(R.id.btnOceanNavWidgets).performClick()
        assertEquals(View.VISIBLE, oceanBoard.visibility)
        assertEquals(View.GONE, oceanCockpit.visibility)

        @Suppress("DEPRECATION")
        oceanActivity.onBackPressed()
        assertEquals(View.GONE, oceanBoard.visibility)
        assertEquals(View.VISIBLE, oceanCockpit.visibility)
        assertFalse(oceanActivity.isFinishing)

        @Suppress("DEPRECATION")
        oceanActivity.onBackPressed()
        assertFalse("Pressing Back on official Home must not finish LauncherActivity", oceanActivity.isFinishing)

        // 2. Secondary Obsidian Detailed theme
        prefs.cockpitTheme = br.com.songplus.companion.data.CockpitTheme.OBSIDIAN_DETAILED.key
        val controller = Robolectric.buildActivity(LauncherActivity::class.java).setup()
        val activity = controller.get()

        val board = activity.findViewById<View>(R.id.widgetsBoardContainer)
        val cockpit = activity.findViewById<View>(R.id.luxuryCockpitContainer)

        activity.findViewById<TextView>(R.id.btnToggleBoard).performClick()
        assertEquals(View.VISIBLE, board.visibility)
        assertEquals(View.GONE, cockpit.visibility)

        @Suppress("DEPRECATION")
        activity.onBackPressed()
        assertEquals(View.GONE, board.visibility)
        assertEquals(View.VISIBLE, cockpit.visibility)
        assertFalse(activity.isFinishing)

        @Suppress("DEPRECATION")
        activity.onBackPressed()
        assertFalse("Pressing Back on official Home must not finish LauncherActivity", activity.isFinishing)
    }

    @Test
    fun applyActivityBottomBarInsets_doesNotDrawUnderStatusBarAndHandlesTopInsets() {
        @Suppress("DEPRECATION")
        val enabledFlags = SystemNavBarController.buildActivitySystemUiFlags(true)
        @Suppress("DEPRECATION")
        assertEquals(0, enabledFlags and View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        @Suppress("DEPRECATION")
        assertEquals(0, enabledFlags and View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        @Suppress("DEPRECATION")
        assertEquals(0, enabledFlags and View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        @Suppress("DEPRECATION")
        assertTrue((enabledFlags and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) != 0)
        @Suppress("DEPRECATION")
        assertTrue((enabledFlags and View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY) != 0)
        @Suppress("DEPRECATION")
        assertEquals(View.SYSTEM_UI_FLAG_VISIBLE, SystemNavBarController.buildActivitySystemUiFlags(false))

        // Pure overlap calculation avoids double-padding when DecorView already shifted root down
        assertEquals(0, SystemNavBarController.computeExtraTopInsetPx(0, decorTopInset = 80, rootLocationYOnScreen = 80))
        assertEquals(80, SystemNavBarController.computeExtraTopInsetPx(0, decorTopInset = 80, rootLocationYOnScreen = 0))
        assertEquals(48, SystemNavBarController.computeExtraTopInsetPx(0, decorTopInset = 80, rootLocationYOnScreen = 32))
        assertEquals(80, SystemNavBarController.computeExtraTopInsetPx(80, decorTopInset = 80, rootLocationYOnScreen = 0))
        assertEquals(0, SystemNavBarController.computeExtraTopInsetPx(0, decorTopInset = 80, rootLocationYOnScreen = null))

        prefs.customNavBarEnabled = true
        prefs.customNavBarHeightDp = 56
        val controller = Robolectric.buildActivity(LauncherActivity::class.java).setup()
        val activity = controller.get()
        val content = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
        val root = content.getChildAt(0)
        val expectedBarPx = (56 * activity.resources.displayMetrics.density).toInt()

        @Suppress("DEPRECATION")
        assertEquals(enabledFlags, activity.window.decorView.systemUiVisibility)
        assertEquals(0, root.paddingTop)
        assertEquals(expectedBarPx, root.paddingBottom)

        // If the OEM ROM passes an unconsumed status bar top inset, rootView pads top and consumes it
        val statusBarInsets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 64, 0, 0))
            .build()
        val remaining = ViewCompat.dispatchApplyWindowInsets(root, statusBarInsets)
        assertEquals(64, root.paddingTop)
        assertEquals(expectedBarPx, root.paddingBottom)
        assertEquals(0, remaining.getInsets(WindowInsetsCompat.Type.statusBars()).top)

        // Re-applying insets (idempotency check) does not accumulate padding
        SystemNavBarController.applyActivityBottomBarInsets(activity, root, prefs)
        assertEquals(64, root.paddingTop)
        assertEquals(expectedBarPx, root.paddingBottom)

        // Disabling the custom bottom bar cleanly restores original paddings and system UI flags
        prefs.customNavBarEnabled = false
        SystemNavBarController.applyActivityBottomBarInsets(activity, root, prefs)
        @Suppress("DEPRECATION")
        assertEquals(View.SYSTEM_UI_FLAG_VISIBLE, activity.window.decorView.systemUiVisibility)
        assertEquals(0, root.paddingTop)
        assertEquals(0, root.paddingBottom)
    }
}
