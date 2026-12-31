package br.com.songplus.companion.overlay

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.service.SongPlusAccessibilityService
import br.com.songplus.companion.ui.HmiNavigator

/**
 * Controls hiding/restoring the stock Android 10 bottom navigation bar on BYD DiLink 3.0
 * via local ADB (`policy_control` immersive mode and/or `wm overscan`), executes system
 * navigation actions (AccessibilityService global actions with ADB keyevent fallback),
 * and adjusts Activity bottom padding so our replacement bar never covers controls.
 */
object SystemNavBarController {

    const val HIDE_MODE_IMMERSIVE = "IMMERSIVE"
    const val HIDE_MODE_OVERSCAN = "OVERSCAN"
    const val HIDE_MODE_OVERLAY_ONLY = "OVERLAY_ONLY"

    // Stable tag keys (unique integers with top byte >= 0x02, no ids.xml needed)
    private const val TAG_ORIG_PADDING_BOTTOM = 0x504C5553
    private const val TAG_ORIG_PADDING_TOP = 0x504C5554
    private const val TAG_INSETS_LISTENER_ATTACHED = 0x504C5555
    private const val TAG_LAST_TOP_INSET = 0x504C5556
    private const val TAG_LAST_DISPATCHED_TOP = 0x504C5557

    fun buildHideSystemNavBarCommands(mode: String, overscanPx: Int): List<String> {
        val safePx = overscanPx.coerceIn(40, 180)
        return when (mode.trim().uppercase()) {
            HIDE_MODE_OVERSCAN -> listOf(
                "settings put global policy_control immersive.navigation=*",
                "wm overscan 0,0,0,-$safePx"
            )
            HIDE_MODE_OVERLAY_ONLY -> buildRestoreSystemNavBarCommands()
            else -> listOf(
                "wm overscan reset",
                "settings put global policy_control immersive.navigation=*"
            )
        }
    }

    fun buildRestoreSystemNavBarCommands(): List<String> = listOf(
        "settings delete global policy_control",
        "wm overscan reset"
    )

    /**
     * Builds the `wm overscan` command to hide the top status bar during split-screen
     * without clobbering bottom overscan when the custom nav bar uses [HIDE_MODE_OVERSCAN].
     */
    fun buildHideStatusBarOverscanCommand(
        statusBarHeightPx: Int,
        customNavBarEnabled: Boolean,
        systemNavBarHideMode: String,
        systemNavBarOverscanPx: Int
    ): String {
        val topPx = statusBarHeightPx.coerceIn(1, 200)
        val bottomPx = if (customNavBarEnabled &&
            systemNavBarHideMode.trim().equals(HIDE_MODE_OVERSCAN, ignoreCase = true)
        ) {
            systemNavBarOverscanPx.coerceIn(40, 180)
        } else {
            0
        }
        return if (bottomPx > 0) {
            "wm overscan 0,-$topPx,0,-$bottomPx"
        } else {
            "wm overscan 0,-$topPx,0,0"
        }
    }

    /**
     * Restores top status bar overscan after leaving split-screen, preserving bottom overscan
     * if the custom nav bar uses [HIDE_MODE_OVERSCAN].
     */
    fun buildRestoreStatusBarOverscanCommand(
        customNavBarEnabled: Boolean,
        systemNavBarHideMode: String,
        systemNavBarOverscanPx: Int
    ): String {
        val bottomPx = if (customNavBarEnabled &&
            systemNavBarHideMode.trim().equals(HIDE_MODE_OVERSCAN, ignoreCase = true)
        ) {
            systemNavBarOverscanPx.coerceIn(40, 180)
        } else {
            0
        }
        return if (bottomPx > 0) {
            "wm overscan 0,0,0,-$bottomPx"
        } else {
            "wm overscan reset"
        }
    }

    suspend fun applyHideSystemNavBar(adb: LocalAdbClient, prefs: AppPrefs): Pair<Boolean, String> {
        val cmds = buildHideSystemNavBarCommands(prefs.systemNavBarHideMode, prefs.systemNavBarOverscanPx)
        var allOk = true
        val errors = mutableListOf<String>()
        for (cmd in cmds) {
            val res = adb.shell(cmd, prefs.adbHost, prefs.adbPort)
            if (!res.isSuccess) {
                allOk = false
                val err = res.error.ifBlank { res.output }
                if (err.isNotBlank()) errors.add(err)
            }
        }
        return if (allOk) {
            true to "Barra original do Android oculta (${prefs.systemNavBarHideMode})."
        } else {
            false to "Falha ao ocultar barra original: ${errors.joinToString("; ").ifBlank { "ADB indisponível" }}"
        }
    }

    suspend fun restoreSystemNavBar(adb: LocalAdbClient, prefs: AppPrefs): Pair<Boolean, String> {
        val cmds = buildRestoreSystemNavBarCommands()
        var anyOk = false
        val errors = mutableListOf<String>()
        for (cmd in cmds) {
            val res = adb.shell(cmd, prefs.adbHost, prefs.adbPort)
            if (res.isSuccess) {
                anyOk = true
            } else {
                val err = res.error.ifBlank { res.output }
                if (err.isNotBlank()) errors.add(err)
            }
        }
        return if (anyOk) {
            true to "Barra inferior original do Android restaurada."
        } else {
            false to "Não foi possível restaurar barra via ADB: ${errors.joinToString("; ").ifBlank { "ADB indisponível" }}"
        }
    }

    suspend fun performBack(adb: LocalAdbClient, prefs: AppPrefs): Boolean {
        if (SongPlusAccessibilityService.performSystemGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) {
            return true
        }
        return adb.shell("input keyevent 4", prefs.adbHost, prefs.adbPort).isSuccess
    }

    suspend fun performRecents(adb: LocalAdbClient, prefs: AppPrefs): Boolean {
        if (SongPlusAccessibilityService.performSystemGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)) {
            return true
        }
        return adb.shell("input keyevent 187", prefs.adbHost, prefs.adbPort).isSuccess
    }

    suspend fun performNotifications(adb: LocalAdbClient, prefs: AppPrefs): Boolean {
        if (SongPlusAccessibilityService.performSystemGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)) {
            return true
        }
        return adb.shell("cmd statusbar expand-notifications", prefs.adbHost, prefs.adbPort).isSuccess
    }

    fun performHome(context: Context, prefs: AppPrefs? = null) {
        prefs?.pauseHomeInterceptUntilMs = 0L
        HmiNavigator.resetToRoot()
        val intent = Intent(context, LauncherActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            putExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, true)
        }
        runCatching { context.startActivity(intent) }
    }

    internal fun buildActivitySystemUiFlags(customNavBarEnabled: Boolean): Int {
        @Suppress("DEPRECATION")
        return if (customNavBarEnabled) {
            // Avoid LAYOUT_HIDE_NAVIGATION and LAYOUT_STABLE: on Android 10 / BYD DiLink 3.0
            // those flags expand the Activity under the top status bar (y = 0) and clip the
            // top bar of the homepage when the custom bottom bar is enabled.
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        } else {
            View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    internal fun computeExtraTopInsetPx(
        dispatchedTopInset: Int,
        decorTopInset: Int,
        rootLocationYOnScreen: Int?
    ): Int {
        val dispatched = dispatchedTopInset.coerceAtLeast(0)
        val overlap = if (rootLocationYOnScreen != null && decorTopInset > 0) {
            (decorTopInset - rootLocationYOnScreen).coerceAtLeast(0)
        } else {
            0
        }
        return maxOf(dispatched, overlap)
    }

    private fun computeCustomBarHeightPx(activity: Activity, prefs: AppPrefs): Int {
        val density = activity.resources.displayMetrics.density
        return (prefs.customNavBarHeightDp * density).toInt()
    }

    private fun readDecorTopInsetPx(decor: View): Int {
        val rootInsets = decor.rootWindowInsets ?: return 0
        val compat = WindowInsetsCompat.toWindowInsetsCompat(rootInsets, decor)
        return compat.getInsets(
            WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
        ).top.coerceAtLeast(0)
    }

    private fun updateRootPadding(
        rootView: View,
        originalTop: Int,
        originalBottom: Int,
        topInset: Int,
        bottomBarPx: Int
    ) {
        val targetTop = originalTop + topInset.coerceAtLeast(0)
        val targetBottom = originalBottom + bottomBarPx.coerceAtLeast(0)
        rootView.setTag(TAG_LAST_TOP_INSET, topInset.coerceAtLeast(0))
        if (rootView.paddingTop != targetTop || rootView.paddingBottom != targetBottom) {
            rootView.setPadding(
                rootView.paddingLeft,
                targetTop,
                rootView.paddingRight,
                targetBottom
            )
        }
    }

    @Suppress("DEPRECATION")
    fun applyActivityBottomBarInsets(activity: Activity, rootView: View, prefs: AppPrefs) {
        val originalTop = (rootView.getTag(TAG_ORIG_PADDING_TOP) as? Int) ?: run {
            rootView.setTag(TAG_ORIG_PADDING_TOP, rootView.paddingTop)
            rootView.paddingTop
        }
        val originalBottom = (rootView.getTag(TAG_ORIG_PADDING_BOTTOM) as? Int) ?: run {
            rootView.setTag(TAG_ORIG_PADDING_BOTTOM, rootView.paddingBottom)
            rootView.paddingBottom
        }
        val decor = activity.window?.decorView ?: return
        decor.systemUiVisibility = buildActivitySystemUiFlags(prefs.customNavBarEnabled)

        if (rootView.getTag(TAG_INSETS_LISTENER_ATTACHED) != true) {
            rootView.setTag(TAG_INSETS_LISTENER_ATTACHED, true)
            ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
                if (!prefs.customNavBarEnabled) {
                    updateRootPadding(view, originalTop, originalBottom, topInset = 0, bottomBarPx = 0)
                    return@setOnApplyWindowInsetsListener insets
                }
                val dispatchedTop = insets.getInsets(
                    WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
                ).top.coerceAtLeast(0)
                view.setTag(TAG_LAST_DISPATCHED_TOP, dispatchedTop)
                val decorTop = readDecorTopInsetPx(decor)
                val locY = if (view.isAttachedToWindow && view.isLaidOut) {
                    IntArray(2).also { view.getLocationOnScreen(it) }[1]
                } else {
                    null
                }
                val topInset = computeExtraTopInsetPx(dispatchedTop, decorTop, locY)
                updateRootPadding(
                    view,
                    originalTop,
                    originalBottom,
                    topInset = topInset,
                    bottomBarPx = computeCustomBarHeightPx(activity, prefs)
                )
                if (dispatchedTop > 0) insets.inset(0, dispatchedTop, 0, 0) else insets
            }
        }

        if (prefs.customNavBarEnabled) {
            val lastTopInset = (rootView.getTag(TAG_LAST_TOP_INSET) as? Int) ?: 0
            val barPx = computeCustomBarHeightPx(activity, prefs)
            updateRootPadding(rootView, originalTop, originalBottom, lastTopInset, barPx)
            rootView.post {
                if (!prefs.customNavBarEnabled || !rootView.isAttachedToWindow || !rootView.isLaidOut) {
                    return@post
                }
                val decorTop = readDecorTopInsetPx(decor)
                val locY = IntArray(2).also { rootView.getLocationOnScreen(it) }[1]
                val lastDispatchedTop = (rootView.getTag(TAG_LAST_DISPATCHED_TOP) as? Int) ?: 0
                val topInset = computeExtraTopInsetPx(lastDispatchedTop, decorTop, locY)
                updateRootPadding(
                    rootView,
                    originalTop,
                    originalBottom,
                    topInset = topInset,
                    bottomBarPx = computeCustomBarHeightPx(activity, prefs)
                )
            }
        } else {
            rootView.setTag(TAG_LAST_DISPATCHED_TOP, 0)
            updateRootPadding(rootView, originalTop, originalBottom, topInset = 0, bottomBarPx = 0)
        }
        ViewCompat.requestApplyInsets(rootView)
    }
}
