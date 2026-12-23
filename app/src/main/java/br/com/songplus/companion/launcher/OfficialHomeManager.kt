package br.com.songplus.companion.launcher

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.service.SongPlusAccessibilityService

data class HomeOperationResult(
    val success: Boolean,
    val summary: String,
    val needsManualChooser: Boolean = false
)

/**
 * Manages setting and restoring Song Plus Companion as Android's official default HOME launcher
 * (ROLE_HOME / `cmd package set-home-activity`) on BYD DiLink 3.0 (Android 10 / API 29),
 * while keeping AccessibilityService redirection enabled as a safety net.
 */
object OfficialHomeManager {

    const val LAUNCHER_COMPONENT =
        "br.com.songplus.companion/br.com.songplus.companion.launcher.LauncherActivity"
    const val PACKAGE_NAME = "br.com.songplus.companion"

    val STOCK_HOME_CANDIDATES = listOf(
        "com.byd.wallpaperhome",
        "com.byd.launcher",
        "com.byd.home",
        "com.android.launcher3"
    )

    fun isOfficialHome(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = runCatching { context.getSystemService(RoleManager::class.java) }.getOrNull()
            if (rm != null && runCatching { rm.isRoleHeld(RoleManager.ROLE_HOME) }.getOrDefault(false)) {
                return true
            }
        }
        return getCurrentDefaultHomePackage(context) == context.packageName
    }

    fun getCurrentDefaultHomePackage(context: Context): String? {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            context.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull() ?: return null
        val pkg = resolved.activityInfo?.packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == "android") return null
        return pkg
    }

    fun findStockBydHomeComponent(context: Context): String? {
        val pm = context.packageManager
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val matches = runCatching {
            pm.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrDefault(emptyList())
            .filter { it.activityInfo != null && it.activityInfo.packageName != context.packageName }

        for (candidate in STOCK_HOME_CANDIDATES) {
            val hit = matches.firstOrNull { it.activityInfo.packageName == candidate }
            if (hit != null) {
                return "${hit.activityInfo.packageName}/${hit.activityInfo.name}"
            }
        }
        val fallback = matches.firstOrNull { it.activityInfo.packageName != "android" } ?: return null
        return "${fallback.activityInfo.packageName}/${fallback.activityInfo.name}"
    }

    fun findStockBydHomeIntent(context: Context): Intent? {
        val componentStr = findStockBydHomeComponent(context)
        if (!componentStr.isNullOrBlank()) {
            val parts = componentStr.split("/", limit = 2)
            if (parts.size == 2 && parts[0] != context.packageName) {
                return Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    component = ComponentName(parts[0], parts[1])
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }
        val pm = context.packageManager
        for (candidate in STOCK_HOME_CANDIDATES) {
            if (candidate == context.packageName) continue
            val launch = runCatching { pm.getLaunchIntentForPackage(candidate) }.getOrNull()
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return launch
            }
        }
        return null
    }

    fun createRequestDefaultHomeIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = runCatching { context.getSystemService(RoleManager::class.java) }.getOrNull()
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                return rm.createRequestRoleIntent(RoleManager.ROLE_HOME)
            }
        }
        return Intent(Settings.ACTION_HOME_SETTINGS)
    }

    fun buildSetOfficialHomeCommands(): List<String> = listOf(
        "cmd package set-home-activity $LAUNCHER_COMPONENT",
        "cmd role add-role-holder --user 0 android.app.role.HOME $PACKAGE_NAME"
    )

    fun buildRestoreStockHomeCommands(stockComponent: String?, stockPkg: String): List<String> {
        val cmds = mutableListOf<String>()
        if (!stockComponent.isNullOrBlank()) {
            cmds.add("cmd package set-home-activity $stockComponent")
        }
        cmds.add("cmd role add-role-holder --user 0 android.app.role.HOME $stockPkg")
        cmds.add("cmd role remove-role-holder --user 0 android.app.role.HOME $PACKAGE_NAME")
        return cmds
    }

    suspend fun setAsOfficialHomeViaAdb(
        context: Context,
        adb: LocalAdbClient,
        prefs: AppPrefs
    ): HomeOperationResult {
        val cmds = buildSetOfficialHomeCommands()
        var anySucceeded = false
        val details = mutableListOf<String>()

        for (cmd in cmds) {
            val res = adb.shell(cmd, prefs.adbHost, prefs.adbPort)
            if (res.isSuccess) {
                anySucceeded = true
            } else {
                val err = res.error.ifBlank { res.output }
                if (err.contains("ADB desativado", ignoreCase = true) ||
                    err.contains("refused", ignoreCase = true) ||
                    err.contains("Falha ao conectar", ignoreCase = true)
                ) {
                    return HomeOperationResult(
                        success = false,
                        summary = "ADB desconectado — abrindo seletor de Home do Android.",
                        needsManualChooser = true
                    )
                }
                if (err.isNotBlank()) details.add(err)
            }
        }

        // Also enable SongPlusAccessibilityService as a safety net (without clobbering existing services)
        val currentA11y = adb.shell(
            "settings get secure enabled_accessibility_services",
            prefs.adbHost,
            prefs.adbPort
        )
        if (currentA11y.isSuccess) {
            val merged = SongPlusAccessibilityService.appendServiceToEnabledList(currentA11y.output)
            val escaped = merged.replace("\"", "\\\"")
            adb.shell(
                "settings put secure enabled_accessibility_services \"$escaped\"",
                prefs.adbHost,
                prefs.adbPort
            )
            adb.shell("settings put secure accessibility_enabled 1", prefs.adbHost, prefs.adbPort)
        }

        val nowOfficial = anySucceeded || isOfficialHome(context)
        return if (nowOfficial) {
            prefs.officialHomeEnabled = true
            prefs.homeButtonInterceptEnabled = true
            HomeOperationResult(
                success = true,
                summary = "Home oficial ativada! Pressione o botão Home para abrir o Song Plus Companion."
            )
        } else {
            val suffix = if (details.isNotEmpty()) " (${details.joinToString("; ")})" else ""
            HomeOperationResult(
                success = false,
                summary = "Não foi possível definir via ADB$suffix — abrindo seletor do Android.",
                needsManualChooser = true
            )
        }
    }

    suspend fun restoreStockBydHomeViaAdb(
        context: Context,
        adb: LocalAdbClient,
        prefs: AppPrefs
    ): HomeOperationResult {
        val stockComponent = findStockBydHomeComponent(context)
        val stockPkg = stockComponent?.substringBefore('/') ?: STOCK_HOME_CANDIDATES.first()
        val cmds = buildRestoreStockHomeCommands(stockComponent, stockPkg)
        var anySucceeded = false
        val details = mutableListOf<String>()

        for (cmd in cmds) {
            val res = adb.shell(cmd, prefs.adbHost, prefs.adbPort)
            if (res.isSuccess) {
                anySucceeded = true
            } else {
                val err = res.error.ifBlank { res.output }
                if (err.contains("ADB desativado", ignoreCase = true) ||
                    err.contains("refused", ignoreCase = true) ||
                    err.contains("Falha ao conectar", ignoreCase = true)
                ) {
                    prefs.officialHomeEnabled = false
                    prefs.homeButtonInterceptEnabled = false
                    return HomeOperationResult(
                        success = false,
                        summary = "ADB desconectado — abrindo configurações de Home do Android.",
                        needsManualChooser = true
                    )
                }
                if (err.isNotBlank()) details.add(err)
            }
        }

        prefs.officialHomeEnabled = false
        prefs.homeButtonInterceptEnabled = false
        return if (anySucceeded) {
            HomeOperationResult(
                success = true,
                summary = "Home original restaurada ($stockPkg)."
            )
        } else {
            val suffix = if (details.isNotEmpty()) " (${details.joinToString("; ")})" else ""
            HomeOperationResult(
                success = false,
                summary = "Não foi possível restaurar via ADB$suffix — abrindo seletor do Android.",
                needsManualChooser = true
            )
        }
    }
}
