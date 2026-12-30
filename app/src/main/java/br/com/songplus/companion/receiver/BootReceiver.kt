package br.com.songplus.companion.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.launcher.BydAutoStartManager
import br.com.songplus.companion.service.CompanionService

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SongPlusBoot"

        val FULL_BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "com.byd.action.ACC_ON",
            "com.byd.action.IGN_ON",
            "com.byd.accmode.ACC_MODE_CHANGED"
        )

        val WAKE_ACTIONS = setOf(
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_USER_PRESENT
        )

        fun isUserUnlockedSafe(context: Context): Boolean =
            runCatching {
                val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
                userManager?.isUserUnlocked ?: true
            }.getOrDefault(true)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action !in FULL_BOOT_ACTIONS &&
            action !in WAKE_ACTIONS
        ) {
            return
        }

        // Guard Credential-Encrypted SharedPreferences access if a broadcast arrives before unlock.
        if (!isUserUnlockedSafe(context)) {
            Log.w(TAG, "Ignoring $action while user storage is locked")
            return
        }

        val prefs = AppPrefs(context)
        val shouldRunBoot = BydAutoStartManager.hasAnyBootFeatureEnabled(prefs)

        when (action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (!shouldRunBoot) {
                    Log.i(TAG, "MY_PACKAGE_REPLACED ignored (no background/boot feature enabled)")
                    return
                }
                Log.i(TAG, "MY_PACKAGE_REPLACED -> restarting CompanionService (ACTION_START)")
                startServiceSafe(context, CompanionService.ACTION_START, action)
            }

            in FULL_BOOT_ACTIONS -> {
                Log.i(
                    TAG,
                    "Received $action shouldRun=$shouldRunBoot autoOpen=${prefs.autoOpenCockpitOnBoot} " +
                        "home=${prefs.officialHomeEnabled} intercept=${prefs.homeButtonInterceptEnabled} " +
                        "split=${prefs.autoLaunchSplitOnBoot} autoApply=${prefs.autoApplyOnBoot} navBar=${prefs.customNavBarEnabled}"
                )
                if (shouldRunBoot) {
                    startServiceSafe(context, CompanionService.ACTION_BOOT_AUTOMATION, action)
                }
            }

            in WAKE_ACTIONS -> {
                Log.i(
                    TAG,
                    "Received wake action=$action shouldRun=$shouldRunBoot autoOpen=${prefs.autoOpenCockpitOnBoot}"
                )
                if (shouldRunBoot) {
                    startServiceSafe(context, CompanionService.ACTION_WAKE_ENSURE, action)
                }
            }
        }
    }

    private fun startServiceSafe(context: Context, serviceAction: String, trigger: String) {
        val serviceIntent = Intent(context, CompanionService::class.java).apply {
            this.action = serviceAction
        }
        runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
            .onFailure { Log.e(TAG, "Failed to start CompanionService ($serviceAction) for $trigger", it) }
    }
}
