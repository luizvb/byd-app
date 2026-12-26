package br.com.songplus.companion.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.service.CompanionService

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SongPlusBoot"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val prefs = AppPrefs(context)
        val shouldRunBoot = prefs.autoOpenCockpitOnBoot ||
            prefs.autoApplyOnBoot ||
            prefs.autoLaunchSplitOnBoot ||
            (prefs.geminiLiveEnabled && prefs.geminiLiveBootGreetingEnabled) ||
            prefs.eqEnabled ||
            prefs.officialHomeEnabled ||
            prefs.customNavBarEnabled ||
            prefs.homeButtonInterceptEnabled

        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (!shouldRunBoot) {
                Log.i(TAG, "MY_PACKAGE_REPLACED ignored (no background/boot feature enabled)")
                return
            }
            Log.i(TAG, "MY_PACKAGE_REPLACED -> restarting CompanionService (ACTION_START)")
            val serviceIntent = Intent(context, CompanionService::class.java).apply {
                this.action = CompanionService.ACTION_START
            }
            runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
                .onFailure { Log.e(TAG, "Failed to restart CompanionService after replace", it) }
            return
        }

        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            Log.i(
                TAG,
                "Received $action shouldRun=$shouldRunBoot autoOpen=${prefs.autoOpenCockpitOnBoot} " +
                    "home=${prefs.officialHomeEnabled} intercept=${prefs.homeButtonInterceptEnabled} " +
                    "split=${prefs.autoLaunchSplitOnBoot} autoApply=${prefs.autoApplyOnBoot} navBar=${prefs.customNavBarEnabled}"
            )
            if (shouldRunBoot) {
                val serviceIntent = Intent(context, CompanionService::class.java).apply {
                    this.action = CompanionService.ACTION_BOOT_AUTOMATION
                }
                runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
                    .onFailure { Log.e(TAG, "Failed to start CompanionService on boot", it) }
            }
        }
    }
}
