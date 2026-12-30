package br.com.songplus.companion.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat
import br.com.songplus.companion.launcher.OfficialHomeManager
import br.com.songplus.companion.service.CompanionService

/**
 * Invisible trampoline activity (`Theme.NoDisplay`, protected by `android.permission.DUMP`).
 *
 * On BYD DiLink 3.0, the proprietary `ssc_skip` filter blocks background broadcasts/services/binds
 * for third-party apps, but local ADB (`shell` UID holds `DUMP`) can still launch an Activity via
 * `am start -n br.com.songplus.companion/.ui.WakeActivity --es open home`.
 * Once running in the foreground, starting [CompanionService] and opening [LauncherActivity]
 * bypasses Android 10 background activity launch limits cleanly.
 */
class WakeActivity : Activity() {

    companion object {
        private const val TAG = "SongPlusBoot"
        const val EXTRA_OPEN = "open"
        const val OPEN_HOME = "home"
        const val OPEN_BOOT = "boot"
        const val COMPONENT = "br.com.songplus.companion/br.com.songplus.companion.ui.WakeActivity"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val openMode = intent?.getStringExtra(EXTRA_OPEN)
        Log.i(TAG, "WakeActivity invoked open=$openMode")
        try {
            val serviceAction = if (openMode == OPEN_BOOT) {
                CompanionService.ACTION_BOOT_AUTOMATION
            } else {
                CompanionService.ACTION_START
            }
            val serviceIntent = Intent(this, CompanionService::class.java).apply {
                action = serviceAction
            }
            runCatching { ContextCompat.startForegroundService(this, serviceIntent) }
                .onFailure { Log.w(TAG, "WakeActivity failed to start CompanionService: ${it.message}") }

            if (openMode == OPEN_HOME) {
                runCatching { startActivity(OfficialHomeManager.createLaunchCockpitIntent(this)) }
                    .onFailure { Log.w(TAG, "WakeActivity failed to open LauncherActivity: ${it.message}") }
            }
        } finally {
            // Theme.NoDisplay requires calling finish() before onResume().
            finish()
        }
    }
}
