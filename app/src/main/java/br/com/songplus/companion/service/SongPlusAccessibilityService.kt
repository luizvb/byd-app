package br.com.songplus.companion.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.launcher.OfficialHomeManager

/**
 * BYD DiLink 3.0 Home-button safety net AND host for the replacement Android bottom navigation bar
 * (`TYPE_ACCESSIBILITY_OVERLAY` renders reliably above the system navigation bar on Android 10
 * and executes Back / Home / Recents / Notifications with zero ADB round-trip latency).
 */
class SongPlusAccessibilityService : AccessibilityService() {

    private lateinit var prefs: AppPrefs
    private var lastRedirectMs: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        const val SERVICE_COMPONENT =
            "br.com.songplus.companion/br.com.songplus.companion.service.SongPlusAccessibilityService"

        val STOCK_HOME_PACKAGES = setOf(
            "com.byd.wallpaperhome",
            "com.byd.launcher",
            "com.byd.home",
            "com.android.launcher3"
        )

        @Volatile
        var activeInstance: SongPlusAccessibilityService? = null

        @Volatile
        var currentForegroundPackage: String = ""

        @Volatile
        var onConnectionChanged: ((Boolean) -> Unit)? = null

        @Volatile
        var onForegroundPackageChanged: ((String) -> Unit)? = null

        @Volatile
        private var lastAutoOpenMs: Long = 0L

        private const val AUTO_OPEN_DEBOUNCE_MS = 2_000L

        fun isServiceRunning(): Boolean = activeInstance != null

        /**
         * Avoids yanking the user out of Android Settings immediately after manually toggling
         * Accessibility ON, while still opening the Cockpit on boot/reconnect or from stock Home.
         */
        fun shouldLaunchOnServiceConnect(
            prefs: AppPrefs,
            foregroundPackage: String,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean {
            if (!OfficialHomeManager.canAutoOpenCockpitNow(prefs, nowMs)) return false
            if (prefs.autoLaunchSplitOnBoot && foregroundPackage.isEmpty()) return false
            return foregroundPackage.isEmpty() || foregroundPackage in STOCK_HOME_PACKAGES
        }

        /**
         * Starts [LauncherActivity] using the privileged AccessibilityService context so Android 10
         * background activity start restrictions (BAL) do not block opening the Cockpit on boot/wake.
         */
        fun launchCockpitIfAllowed(
            prefs: AppPrefs,
            force: Boolean = false,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean {
            val service = activeInstance ?: return false
            if (!force && !OfficialHomeManager.canAutoOpenCockpitNow(prefs, nowMs)) return false
            if (!force && nowMs - lastAutoOpenMs < AUTO_OPEN_DEBOUNCE_MS) return false
            lastAutoOpenMs = nowMs
            val intent = OfficialHomeManager.createLaunchCockpitIntent(service)
            return runCatching { service.startActivity(intent) }.isSuccess
        }

        fun resetAutoOpenDebounceForTests() {
            lastAutoOpenMs = 0L
        }

        fun performSystemGlobalAction(action: Int): Boolean =
            activeInstance?.performGlobalAction(action) ?: false

        fun getOverlayWindowManager(): WindowManager? =
            activeInstance?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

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
        activeInstance = this
        mainHandler.post { onConnectionChanged?.invoke(true) }
        mainHandler.postDelayed({
            if (activeInstance !== this) return@postDelayed
            if (shouldLaunchOnServiceConnect(prefs, currentForegroundPackage)) {
                launchCockpitIfAllowed(prefs)
            }
        }, 800L)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (activeInstance === this) {
            activeInstance = null
            mainHandler.post { onConnectionChanged?.invoke(false) }
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
            mainHandler.post { onConnectionChanged?.invoke(false) }
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (!::prefs.isInitialized) prefs = AppPrefs(this)

        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isNotEmpty()) {
            currentForegroundPackage = pkg
            mainHandler.post { onForegroundPackageChanged?.invoke(pkg) }
        }

        if (!prefs.homeButtonInterceptEnabled && !prefs.officialHomeEnabled) return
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
