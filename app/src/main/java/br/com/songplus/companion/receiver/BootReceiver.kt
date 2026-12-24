package br.com.songplus.companion.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.service.CompanionService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            val prefs = AppPrefs(context)
            if (prefs.autoOpenCockpitOnBoot ||
                prefs.autoApplyOnBoot ||
                prefs.autoLaunchSplitOnBoot ||
                (prefs.geminiLiveEnabled && prefs.geminiLiveBootGreetingEnabled) ||
                prefs.eqEnabled ||
                prefs.officialHomeEnabled ||
                prefs.customNavBarEnabled ||
                prefs.homeButtonInterceptEnabled
            ) {
                val serviceIntent = Intent(context, CompanionService::class.java).apply {
                    this.action = CompanionService.ACTION_BOOT_AUTOMATION
                }
                ContextCompat.startForegroundService(context, serviceIntent)
            }
        }
    }
}
