package br.com.songplus.companion.launcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import br.com.songplus.companion.data.AppPrefs

/**
 * Helper for BYD DiLink's proprietary auto-start block list (`com.byd.appstartmanagement`).
 *
 * Two non-obvious quirks verified across BYD DiLink open-source projects:
 * 1. It is a **block list with inverted switches**: ON ("LIG") means auto-start is *disabled*
 *    (`ssc_skip ... ignored !!!` in `services.jar`), and OFF ("DESL") means auto-start is allowed.
 * 2. It is keyed by the APK directory (`sourceDir`), which changes on every install or update,
 *    so an app that was allowed goes back to blocked after an APK upgrade until allowed again.
 */
object BydAutoStartManager {

    const val PACKAGE = "com.byd.appstartmanagement"
    const val ACTIVITY = "com.byd.appstartmanagement.frame.AppStartManagement"

    const val BOOT_ANCHOR_LISTENER_COMPONENT =
        "br.com.songplus.companion/br.com.songplus.companion.service.WazeNotificationListenerService"
    private const val BOOT_ANCHOR_LISTENER_SHORT =
        "br.com.songplus.companion/.service.WazeNotificationListenerService"

    fun resolveOpenIntent(context: Context): Intent? {
        val pm = context.packageManager
        val explicit = Intent(Intent.ACTION_MAIN).apply {
            component = ComponentName(PACKAGE, ACTIVITY)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val explicitResolved = runCatching { pm.resolveActivity(explicit, 0) }.getOrNull()
        if (explicitResolved != null) {
            return explicit
        }

        val launch = runCatching { pm.getLaunchIntentForPackage(PACKAGE) }.getOrNull()
        if (launch != null && runCatching { launch.resolveActivity(pm) }.getOrNull() != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return launch
        }
        return null
    }

    fun isAvailable(context: Context): Boolean = resolveOpenIntent(context) != null

    /**
     * Opens BYD's auto-start management screen. Falls back to Android's app details screen
     * when the BYD package is absent (e.g. non-BYD test devices or changed firmware).
     *
     * @return `true` if BYD's auto-start screen was launched, `false` if unavailable/fallback used.
     */
    fun open(context: Context): Boolean {
        val bydIntent = resolveOpenIntent(context)
        if (bydIntent != null) {
            val started = runCatching { context.startActivity(bydIntent) }.isSuccess
            if (started) return true
        }
        runCatching {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
        }
        return false
    }

    /**
     * Returns `true` when the user has not yet been reminded for the currently installed APK
     * (`sourceDir@versionCode`). Re-arms automatically after every install or in-place upgrade.
     */
    fun shouldRemind(context: Context, prefs: AppPrefs): Boolean =
        isAvailable(context) && installTag(context) != prefs.autostartRemindedFor

    fun markReminded(context: Context, prefs: AppPrefs) {
        prefs.autostartRemindedFor = installTag(context)
    }

    fun installTag(context: Context): String {
        val sourceDir = runCatching { context.applicationInfo?.sourceDir }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "?"
        val versionCode = runCatching {
            val pm = context.packageManager
            val info = pm.getPackageInfo(context.packageName, 0)
            info.longVersionCode
        }.getOrDefault(-1L)
        return "$sourceDir@$versionCode"
    }

    fun buildAllowBootAnchorListenerCommand(): String =
        "cmd notification allow_listener $BOOT_ANCHOR_LISTENER_COMPONENT"

    fun isNotificationListenerGranted(context: Context): Boolean {
        val enabled = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            )
        }.getOrNull().orEmpty()
        return enabled.split(':')
            .map { it.trim() }
            .any { it == BOOT_ANCHOR_LISTENER_COMPONENT || it == BOOT_ANCHOR_LISTENER_SHORT }
    }

    fun hasAnyBootFeatureEnabled(prefs: AppPrefs): Boolean =
        prefs.autoOpenCockpitOnBoot ||
            prefs.autoApplyOnBoot ||
            prefs.autoLaunchSplitOnBoot ||
            (prefs.geminiLiveEnabled && prefs.geminiLiveBootGreetingEnabled) ||
            prefs.eqEnabled ||
            prefs.officialHomeEnabled ||
            prefs.customNavBarEnabled ||
            prefs.homeButtonInterceptEnabled
}
