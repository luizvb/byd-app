package br.com.songplus.companion.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.launcher.OfficialHomeManager
import br.com.songplus.companion.ui.HmiNavigator
import java.util.concurrent.atomic.AtomicLong

/**
 * BYD DiLink 3.0 Home-button safety net AND host for the replacement Android bottom navigation bar
 * (`TYPE_ACCESSIBILITY_OVERLAY` renders reliably above the system navigation bar on Android 10
 * and executes Back / Home / Recents / Notifications with zero ADB round-trip latency).
 */
class SongPlusAccessibilityService : AccessibilityService() {

    private lateinit var prefs: AppPrefs
    private var lastRedirectMs: Long = 0L
    private val lastWazeScrapeMs = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoOpenRunnable: Runnable? = null
    private var wazeScrapeThread: HandlerThread? = null
    private var wazeScrapeHandler: Handler? = null

    companion object {
        private const val TAG = "SongPlusBoot"
        private const val WAZE_PACKAGE = "com.waze"
        private const val WAZE_SCRAPE_INTERVAL_MS = 2_000L
        private const val MAX_WAZE_NODES = 120
        private const val MAX_WAZE_DEPTH = 10

        const val SERVICE_COMPONENT =
            "br.com.songplus.companion/br.com.songplus.companion.service.SongPlusAccessibilityService"
        private const val SERVICE_COMPONENT_SHORT =
            "br.com.songplus.companion/.service.SongPlusAccessibilityService"

        val STOCK_HOME_PACKAGES = setOf(
            "com.byd.wallpaperhome",
            "com.byd.launcher",
            "com.byd.home",
            "com.android.launcher3"
        )

        val TRANSIENT_BOOT_PACKAGES = setOf(
            "com.android.systemui",
            "android"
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
            val isTransient = foregroundPackage.isEmpty() || foregroundPackage in TRANSIENT_BOOT_PACKAGES
            if (prefs.autoLaunchSplitOnBoot && isTransient) return false
            return isTransient || foregroundPackage in STOCK_HOME_PACKAGES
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
            if (!force && nowMs - lastAutoOpenMs < AUTO_OPEN_DEBOUNCE_MS) {
                Log.d(TAG, "A11y launchCockpitIfAllowed debounced")
                return false
            }
            lastAutoOpenMs = nowMs
            HmiNavigator.resetToRoot()
            val intent = OfficialHomeManager.createLaunchCockpitIntent(service)
            return runCatching { service.startActivity(intent) }
                .onFailure { Log.w(TAG, "A11y startActivity failed: ${it.message}") }
                .isSuccess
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
                enabled.contains(SERVICE_COMPONENT_SHORT)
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
                it == SERVICE_COMPONENT || it == SERVICE_COMPONENT_SHORT
            }
            if (!alreadyPresent) {
                parts.add(SERVICE_COMPONENT)
            }
            return parts.joinToString(":")
        }

        /**
         * Pure helper that removes ONLY our accessibility component from the colon-separated list,
         * preserving every other enabled accessibility service.
         */
        fun removeServiceFromEnabledList(existing: String): String {
            val cleaned = existing.trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
            return cleaned.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != SERVICE_COMPONENT && it != SERVICE_COMPONENT_SHORT }
                .joinToString(":")
        }
    }

    private fun ensureScrapeHandler(): Handler {
        val existing = wazeScrapeHandler
        if (existing != null && wazeScrapeThread?.isAlive == true) return existing
        val thread = HandlerThread("waze-a11y-scraper").apply { start() }
        wazeScrapeThread = thread
        return Handler(thread.looper).also { wazeScrapeHandler = it }
    }

    private fun cancelPendingCallbacksAndScraper() {
        autoOpenRunnable?.let { mainHandler.removeCallbacks(it) }
        autoOpenRunnable = null
        wazeScrapeHandler?.removeCallbacksAndMessages(null)
        wazeScrapeHandler = null
        wazeScrapeThread?.quitSafely()
        wazeScrapeThread = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = AppPrefs(this)
        activeInstance = this
        ensureScrapeHandler()
        Log.i(
            TAG,
            "AccessibilityService connected fg='$currentForegroundPackage' autoOpen=${prefs.autoOpenCockpitOnBoot} " +
                "home=${prefs.officialHomeEnabled} intercept=${prefs.homeButtonInterceptEnabled} split=${prefs.autoLaunchSplitOnBoot}"
        )
        // Ensure CompanionService is running even if OS rebound Accessibility after a standby kill
        // without delivering BOOT_COMPLETED.
        val svcIntent = Intent(this, CompanionService::class.java).apply {
            action = CompanionService.ACTION_START
        }
        runCatching { ContextCompat.startForegroundService(this, svcIntent) }
            .onFailure { Log.w(TAG, "Failed to start CompanionService from A11y: ${it.message}") }
        mainHandler.post { onConnectionChanged?.invoke(true) }
        autoOpenRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            autoOpenRunnable = null
            if (activeInstance !== this) return@Runnable
            if (shouldLaunchOnServiceConnect(prefs, currentForegroundPackage)) {
                val ok = launchCockpitIfAllowed(prefs)
                Log.i(TAG, "A11y connect auto-open attempted=$ok fg='$currentForegroundPackage'")
            } else {
                Log.i(TAG, "A11y connect auto-open skipped fg='$currentForegroundPackage'")
            }
        }
        autoOpenRunnable = runnable
        mainHandler.postDelayed(runnable, 800L)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cancelPendingCallbacksAndScraper()
        if (activeInstance === this) {
            activeInstance = null
            mainHandler.post { onConnectionChanged?.invoke(false) }
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cancelPendingCallbacksAndScraper()
        if (activeInstance === this) {
            activeInstance = null
            mainHandler.post { onConnectionChanged?.invoke(false) }
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (pkg == WAZE_PACKAGE) {
                scrapeWazeRouteThrottled()
            }
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (!::prefs.isInitialized) prefs = AppPrefs(this)

        if (pkg.isNotEmpty()) {
            currentForegroundPackage = pkg
            mainHandler.post { onForegroundPackageChanged?.invoke(pkg) }
            if (pkg == WAZE_PACKAGE) {
                scrapeWazeRouteThrottled()
            }
        }

        if (!prefs.homeButtonInterceptEnabled && !prefs.officialHomeEnabled) return
        if (pkg !in STOCK_HOME_PACKAGES) {
            if (pkg.contains("home", ignoreCase = true) || pkg.contains("launcher", ignoreCase = true)) {
                Log.d(TAG, "Ignoring unlisted launcher-like package: '$pkg'")
            }
            return
        }

        val now = System.currentTimeMillis()
        if (now < prefs.pauseHomeInterceptUntilMs) return
        if (now - lastRedirectMs < 450L) return
        lastRedirectMs = now

        Log.i(TAG, "Redirecting stock home '$pkg' to LauncherActivity")
        HmiNavigator.resetToRoot()
        val intent = Intent(this, LauncherActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            putExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, true)
        }
        runCatching { startActivity(intent) }
            .onFailure { Log.w(TAG, "Redirect startActivity failed: ${it.message}") }
    }

    private fun scrapeWazeRouteThrottled() {
        val now = System.currentTimeMillis()
        val prev = lastWazeScrapeMs.get()
        if (now - prev < WAZE_SCRAPE_INTERVAL_MS) return
        if (!lastWazeScrapeMs.compareAndSet(prev, now)) return
        val handler = runCatching { ensureScrapeHandler() }.getOrNull() ?: return
        handler.post {
            if (activeInstance !== this) return@post
            val root = runCatching { rootInActiveWindow }.getOrNull() ?: return@post
            try {
                // Privacy guard: strictly ignore any non-Waze window content.
                if (root.packageName?.toString() != WAZE_PACKAGE) return@post
                val texts = mutableListOf<String>()
                val visited = intArrayOf(0)
                collectNodeTexts(root, texts, visited, depth = 0)
                if (texts.isNotEmpty()) {
                    WazeRouteMonitor.updateFromTexts(
                        texts = texts,
                        source = WazeRouteInfo.SOURCE_ACCESSIBILITY,
                        nowMs = now
                    )
                }
            } catch (t: Throwable) {
                Log.d(TAG, "Waze scrape skipped: ${t.message}")
            } finally {
                runCatching { root.recycle() }
            }
        }
    }

    private fun collectNodeTexts(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        visited: IntArray,
        depth: Int
    ) {
        if (visited[0] >= MAX_WAZE_NODES || depth > MAX_WAZE_DEPTH) return
        visited[0]++
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        val count = node.childCount
        for (i in 0 until count) {
            if (visited[0] >= MAX_WAZE_NODES) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                collectNodeTexts(child, out, visited, depth + 1)
            } finally {
                runCatching { child.recycle() }
            }
        }
    }

    override fun onInterrupt() {
        // No-op
    }
}
