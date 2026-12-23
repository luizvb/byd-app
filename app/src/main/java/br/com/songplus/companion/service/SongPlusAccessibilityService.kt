package br.com.songplus.companion.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.launcher.LauncherActivity

/**
 * BYD DiLink 3.0 safe Home-button launcher interceptor.
 *
 * BYD's PackageInstaller rejects APKs that declare `android.intent.category.HOME`
 * ("Fail in installation of desktop apps"). Instead, just like Yoldas and GPack on DiLink 3.0,
 * this AccessibilityService detects when pressing the physical/dock Home button brings the
 * stock BYD launcher (`com.byd.wallpaperhome`) to the foreground and immediately opens
 * [LauncherActivity], while honoring a temporary pause window when the user explicitly
 * taps "BYD Original" to visit the factory desktop.
 */
class SongPlusAccessibilityService : AccessibilityService() {

    private lateinit var prefs: AppPrefs
    private var lastRedirectMs: Long = 0L

    companion object {
        const val SERVICE_COMPONENT =
            "br.com.songplus.companion/br.com.songplus.companion.service.SongPlusAccessibilityService"

        val STOCK_HOME_PACKAGES = setOf(
            "com.byd.wallpaperhome",
            "com.byd.launcher",
            "com.byd.home",
            "com.android.launcher3"
        )

        fun isEnabledInSettings(context: Context): Boolean {
            val enabled = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull().orEmpty()
            return enabled.contains(SERVICE_COMPONENT) ||
                enabled.contains("br.com.songplus.companion/.service.SongPlusAccessibilityService")
        }

        /**
         * Pure helper that appends our accessibility component to the colon-separated list
         * without clobbering existing services (e.g. SystemUI, Yoldas, DashArc, GPack, Sentry).
         */
        fun appendServiceToEnabledList(existing: String): String {
            val cleaned = existing.trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
            val parts = cleaned.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()
            val alreadyPresent = parts.any {
                it == SERVICE_COMPONENT ||
                    it == "br.com.songplus.companion/.service.SongPlusAccessibilityService"
            }
            if (!alreadyPresent) {
                parts.add(SERVICE_COMPONENT)
            }
            return parts.joinToString(":")
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = AppPrefs(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (!::prefs.isInitialized) prefs = AppPrefs(this)
        if (!prefs.homeButtonInterceptEnabled) return

        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg !in STOCK_HOME_PACKAGES) return

        val now = System.currentTimeMillis()
        if (now < prefs.pauseHomeInterceptUntilMs) return
        if (now - lastRedirectMs < 450L) return
        lastRedirectMs = now

        val intent = Intent(this, LauncherActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        }
        runCatching { startActivity(intent) }
    }

    override fun onInterrupt() {
        // No-op
    }
}
