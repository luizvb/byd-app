package br.com.songplus.companion

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.launcher.BydAutoStartManager
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.launcher.OfficialHomeManager
import br.com.songplus.companion.receiver.BootReceiver
import br.com.songplus.companion.service.CompanionService
import br.com.songplus.companion.service.WazeNotificationListenerService
import br.com.songplus.companion.ui.WakeActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h720dp-land-mdpi")
class BydBootAutoStartTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        prefs = AppPrefs(context)
    }

    @Test
    fun manifest_declaresWakeActivityWithDumpPermissionAndNoCategoryHome() {
        val pm = context.packageManager
        val wakeInfo = pm.getActivityInfo(
            ComponentName(context.packageName, WakeActivity::class.java.name),
            0
        )
        assertTrue(wakeInfo.exported)
        assertEquals("android.permission.DUMP", wakeInfo.permission)
        assertEquals(android.R.style.Theme_NoDisplay, wakeInfo.theme)

        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val homeMatches = pm.queryIntentActivities(homeIntent, 0)
        assertFalse(homeMatches.any { it.activityInfo.packageName == context.packageName })

        assertEquals(
            "am start -n br.com.songplus.companion/br.com.songplus.companion.ui.WakeActivity --es open home",
            OfficialHomeManager.buildWakeLaunchCockpitAdbCommand()
        )
    }

    @Test
    fun wakeActivity_startsCompanionServiceAndLauncherWhenOpenHome() {
        val shadowApp = Shadows.shadowOf(context as Application)
        shadowApp.clearStartedServices()
        shadowApp.clearNextStartedActivities()

        val intent = Intent(context, WakeActivity::class.java).apply {
            putExtra(WakeActivity.EXTRA_OPEN, WakeActivity.OPEN_HOME)
        }
        val controller = Robolectric.buildActivity(WakeActivity::class.java, intent).create()
        val activity = controller.get()

        assertTrue("WakeActivity must finish immediately in onCreate for Theme.NoDisplay", activity.isFinishing)
        val startedSvc = shadowApp.nextStartedService
        assertEquals(CompanionService::class.java.name, startedSvc?.component?.className)
        assertEquals(CompanionService.ACTION_START, startedSvc?.action)

        val startedAct = shadowApp.nextStartedActivity
        assertEquals(LauncherActivity::class.java.name, startedAct?.component?.className)
    }

    @Test
    fun wakeActivity_bootModeUsesBootAutomationWithoutOpeningUiDirectly() {
        val shadowApp = Shadows.shadowOf(context as Application)
        shadowApp.clearStartedServices()
        shadowApp.clearNextStartedActivities()

        val intent = Intent(context, WakeActivity::class.java).apply {
            putExtra(WakeActivity.EXTRA_OPEN, WakeActivity.OPEN_BOOT)
        }
        Robolectric.buildActivity(WakeActivity::class.java, intent).create()

        val startedSvc = shadowApp.nextStartedService
        assertEquals(CompanionService::class.java.name, startedSvc?.component?.className)
        assertEquals(CompanionService.ACTION_BOOT_AUTOMATION, startedSvc?.action)
        assertNull(shadowApp.nextStartedActivity)
    }

    @Test
    fun bootReceiver_routesBydIgnitionAndWakeActionsAppropriately() {
        prefs.autoOpenCockpitOnBoot = true
        val shadowApp = Shadows.shadowOf(context as Application)
        val receiver = BootReceiver()

        listOf(
            "com.byd.action.ACC_ON",
            "com.byd.action.IGN_ON",
            "com.byd.accmode.ACC_MODE_CHANGED"
        ).forEach { action ->
            shadowApp.clearStartedServices()
            receiver.onReceive(context, Intent(action))
            val started = shadowApp.nextStartedService
            assertNotNull("Expected service start for $action", started)
            assertEquals(CompanionService.ACTION_BOOT_AUTOMATION, started?.action)
        }

        listOf(
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_USER_PRESENT
        ).forEach { action ->
            shadowApp.clearStartedServices()
            receiver.onReceive(context, Intent(action))
            val started = shadowApp.nextStartedService
            assertNotNull("Expected wake ensure for $action", started)
            assertEquals(CompanionService.ACTION_WAKE_ENSURE, started?.action)
        }
    }

    @Test
    fun bootReceiver_skipsWhenNoBootFeatureEnabled() {
        val shadowApp = Shadows.shadowOf(context as Application)
        shadowApp.clearStartedServices()

        val receiver = BootReceiver()
        receiver.onReceive(context, Intent("com.byd.action.ACC_ON"))
        receiver.onReceive(context, Intent(Intent.ACTION_USER_PRESENT))

        assertNull(shadowApp.nextStartedService)
    }

    @Test
    fun bydAutoStartManager_tracksInstallTagAndResolvesAppStartManagement() {
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val explicitIntent = Intent(Intent.ACTION_MAIN).apply {
            component = ComponentName(BydAutoStartManager.PACKAGE, BydAutoStartManager.ACTIVITY)
        }
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = BydAutoStartManager.PACKAGE
                name = BydAutoStartManager.ACTIVITY
                applicationInfo = ApplicationInfo().apply {
                    packageName = BydAutoStartManager.PACKAGE
                }
            }
        }
        shadowPm.addResolveInfoForIntent(explicitIntent, resolveInfo)

        assertTrue(BydAutoStartManager.isAvailable(context))
        assertTrue(BydAutoStartManager.shouldRemind(context, prefs))

        BydAutoStartManager.markReminded(context, prefs)
        assertFalse(BydAutoStartManager.shouldRemind(context, prefs))

        // Simulate APK directory changing on upgrade
        prefs.autostartRemindedFor = "/data/app/old-dir/base.apk@19"
        assertTrue(BydAutoStartManager.shouldRemind(context, prefs))

        assertEquals(
            "cmd notification allow_listener ${BydAutoStartManager.BOOT_ANCHOR_LISTENER_COMPONENT}",
            BydAutoStartManager.buildAllowBootAnchorListenerCommand()
        )
    }

    @Test
    fun notificationListener_actsAsQuickBootAnchorOnlyWhenConfigured() {
        assertNull(WazeNotificationListenerService.resolveAnchorServiceAction(prefs, 10_000L))

        prefs.autoOpenCockpitOnBoot = true
        assertEquals(
            CompanionService.ACTION_WAKE_ENSURE,
            WazeNotificationListenerService.resolveAnchorServiceAction(prefs, 45_000L)
        )
        assertEquals(
            CompanionService.ACTION_START,
            WazeNotificationListenerService.resolveAnchorServiceAction(prefs, 300_000L)
        )

        prefs.autoLaunchSplitOnBoot = true
        assertEquals(
            CompanionService.ACTION_START,
            WazeNotificationListenerService.resolveAnchorServiceAction(prefs, 45_000L)
        )

        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "com.other/com.other.Listener:${BydAutoStartManager.BOOT_ANCHOR_LISTENER_COMPONENT}"
        )
        assertTrue(BydAutoStartManager.isNotificationListenerGranted(context))
    }

    @Test
    fun manifest_registersBydActionsAndFullScreenIntentPermission() {
        val manifestInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        assertTrue(
            manifestInfo.requestedPermissions?.contains("android.permission.USE_FULL_SCREEN_INTENT") == true
        )

        val pm = context.packageManager
        listOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_USER_PRESENT,
            "com.byd.action.ACC_ON",
            "com.byd.action.IGN_ON",
            "com.byd.accmode.ACC_MODE_CHANGED"
        ).forEach { action ->
            val receivers = pm.queryBroadcastReceivers(Intent(action), 0)
            assertTrue(
                "BootReceiver should handle $action",
                receivers.any {
                    it.activityInfo.packageName == context.packageName &&
                        it.activityInfo.name == BootReceiver::class.java.name
                }
            )
        }
    }
}
