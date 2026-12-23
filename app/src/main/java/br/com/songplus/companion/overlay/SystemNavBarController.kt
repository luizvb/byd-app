package br.com.songplus.companion.overlay

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.View
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.service.SongPlusAccessibilityService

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

    // Stable tag key (unique integer derived without needing an ids.xml file)
    private const val TAG_ORIG_PADDING_BOTTOM = 0x504C5553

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
        val intent = Intent(context, LauncherActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        }
        runCatching { context.startActivity(intent) }
    }

    @Suppress("DEPRECATION")
    fun applyActivityBottomBarInsets(activity: Activity, rootView: View, prefs: AppPrefs) {
        val originalBottom = (rootView.getTag(TAG_ORIG_PADDING_BOTTOM) as? Int) ?: run {
            rootView.setTag(TAG_ORIG_PADDING_BOTTOM, rootView.paddingBottom)
            rootView.paddingBottom
        }
        val decor = activity.window?.decorView ?: return
        if (prefs.customNavBarEnabled) {
            decor.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
            val density = activity.resources.displayMetrics.density
            val barPx = (prefs.customNavBarHeightDp * density).toInt()
            rootView.setPadding(
                rootView.paddingLeft,
                rootView.paddingTop,
                rootView.paddingRight,
                originalBottom + barPx
            )
        } else {
            decor.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            rootView.setPadding(
                rootView.paddingLeft,
                rootView.paddingTop,
                rootView.paddingRight,
                originalBottom
            )
        }
    }
}
