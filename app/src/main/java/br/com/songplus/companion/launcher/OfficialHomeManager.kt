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
import br.com.songplus.companion.ui.HmiNavigator

data class HomeOperationResult(
    val success: Boolean,
    val summary: String,
    val needsManualChooser: Boolean = false
)

/**
 * Manages Song Plus Companion as the active Home screen on BYD DiLink 3.0 (Android 10 / API 29).
 *
 * IMPORTANT: BYD's DiLink 3.0 PackageInstaller blocks APKs declaring `android.intent.category.HOME`
 * with "Fail in installation of desktop apps". Therefore, Home button takeover uses
 * [SongPlusAccessibilityService] (which intercepts returns to `com.byd.wallpaperhome` and brings
 * [LauncherActivity] to the front) alongside the optional Obsidian replacement navigation bar.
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
        val prefs = AppPrefs(context)
        val interceptActive = (prefs.officialHomeEnabled || prefs.homeButtonInterceptEnabled) &&
            (SongPlusAccessibilityService.isServiceRunning() ||
                SongPlusAccessibilityService.isEnabledInSettings(context))
        if (interceptActive) return true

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

    /**
     * Without `CATEGORY_HOME` (which BYD's installer blocks), manual activation happens by enabling
     * `SongPlusAccessibilityService` in Android's Accessibility Settings.
     */
    fun createRequestDefaultHomeIntent(context: Context): Intent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    fun createLaunchCockpitIntent(context: Context): Intent =
        Intent(context, LauncherActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            putExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, true)
        }

    fun buildLaunchCockpitAdbCommand(): String =
        "am start -n $LAUNCHER_COMPONENT"

    fun buildWakeLaunchCockpitAdbCommand(): String =
        "am start -n ${br.com.songplus.companion.ui.WakeActivity.COMPONENT} " +
            "--es ${br.com.songplus.companion.ui.WakeActivity.EXTRA_OPEN} " +
            br.com.songplus.companion.ui.WakeActivity.OPEN_HOME

    fun isAdbLaunchSuccessful(exitCode: Int, output: String, error: String = ""): Boolean {
        if (exitCode != 0) return false
        val combined = "$output\n$error".lowercase()
        return !combined.contains("error") &&
            !combined.contains("exception") &&
            !combined.contains("permission denial")
    }

    fun canAutoOpenCockpitNow(prefs: AppPrefs, nowMs: Long = System.currentTimeMillis()): Boolean =
        prefs.autoOpenCockpitOnBoot && nowMs >= prefs.pauseHomeInterceptUntilMs

    /**
     * Builds the safe ADB commands that append [SongPlusAccessibilityService] to Android's
     * `enabled_accessibility_services` without clobbering existing services (Yoldas, DashArc,
     * SystemUI, Sentry, GPack, etc.).
     */
    fun buildEnableAccessibilityHomeCommands(existingEnabledServices: String): List<String> {
        val merged = SongPlusAccessibilityService.appendServiceToEnabledList(existingEnabledServices)
        val escaped = merged.replace("\"", "\\\"")
        return listOf(
            "settings put secure enabled_accessibility_services \"$escaped\"",
            "settings put secure accessibility_enabled 1"
        )
    }

    @Volatile
    private var rebindInFlightUntilMs: Long = 0L

    private val rebindMutex = kotlinx.coroutines.sync.Mutex()

    fun isRebindInProgress(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < rebindInFlightUntilMs

    fun buildRemoveAccessibilityServiceCommand(existingEnabledServices: String): String {
        val remaining = SongPlusAccessibilityService.removeServiceFromEnabledList(existingEnabledServices)
        val escaped = remaining.replace("\"", "\\\"")
        return "settings put secure enabled_accessibility_services \"$escaped\""
    }

    /**
     * Enables [SongPlusAccessibilityService] via local ADB without clobbering existing services.
     * Single source of truth used by both Home takeover and custom NavBar setup.
     */
    suspend fun enableHomeAccessibilityViaAdb(
        context: Context,
        adb: LocalAdbClient,
        prefs: AppPrefs,
        enableHomeIntercept: Boolean = true
    ): HomeOperationResult {
        val alreadyActiveInSystem = SongPlusAccessibilityService.isServiceRunning() ||
            SongPlusAccessibilityService.isEnabledInSettings(context)

        val currentA11y = adb.shell(
            "settings get secure enabled_accessibility_services",
            prefs.adbHost,
            prefs.adbPort
        )

        if (!currentA11y.isSuccess) {
            if (enableHomeIntercept) {
                prefs.officialHomeEnabled = true
                prefs.homeButtonInterceptEnabled = true
                prefs.autoOpenCockpitOnBoot = true
                prefs.pauseHomeInterceptUntilMs = 0L
            }
            return if (alreadyActiveInSystem) {
                HomeOperationResult(
                    success = true,
                    summary = "Home Song Plus ativada (Acessibilidade já ativa)! Pressione o botão Home para testar."
                )
            } else {
                HomeOperationResult(
                    success = false,
                    summary = "ADB desconectado — ative 'Song Plus Companion' em Acessibilidade.",
                    needsManualChooser = true
                )
            }
        }

        val cmds = buildEnableAccessibilityHomeCommands(currentA11y.output)
        var allSucceeded = true
        val details = mutableListOf<String>()
        for (cmd in cmds) {
            val res = adb.shell(cmd, prefs.adbHost, prefs.adbPort)
            if (!res.isSuccess) {
                allSucceeded = false
                val err = res.error.ifBlank { res.output }
                if (err.isNotBlank()) details.add(err)
            }
        }

        return if (allSucceeded || alreadyActiveInSystem) {
            if (enableHomeIntercept) {
                prefs.officialHomeEnabled = true
                prefs.homeButtonInterceptEnabled = true
                prefs.autoOpenCockpitOnBoot = true
                prefs.pauseHomeInterceptUntilMs = 0L
            }
            HomeOperationResult(
                success = true,
                summary = "Home Song Plus ativada via Acessibilidade! Pressione o botão Home para abrir o cockpit."
            )
        } else {
            val suffix = if (details.isNotEmpty()) " (${details.joinToString("; ")})" else ""
            HomeOperationResult(
                success = false,
                summary = "Não foi possível ativar via ADB$suffix — abra Acessibilidade e ative 'Song Plus Companion'.",
                needsManualChooser = true
            )
        }
    }

    /**
     * Recovers an AccessibilityService that is listed in `enabled_accessibility_services` yet stuck
     * unbound ("Binding services" state common on Android 10 / DiLink 3.0 after kills or third-party
     * overwrites). Removes ONLY our component, waits [holdMs] so AccessibilityManagerService tears
     * down the half-open binding, and re-appends our component without clobbering other services.
     *
     * Prefers direct `Settings.Secure` when `WRITE_SECURE_SETTINGS` is held, falling back to ADB.
     */
    suspend fun rebindAccessibilityIfStuck(
        context: Context,
        adb: LocalAdbClient,
        prefs: AppPrefs,
        holdMs: Long = 1_500L
    ): HomeOperationResult {
        if (!SongPlusAccessibilityService.isEnabledInSettings(context) ||
            SongPlusAccessibilityService.isServiceRunning()
        ) {
            return HomeOperationResult(success = true, summary = "Acessibilidade já conectada.")
        }
        if (!rebindMutex.tryLock()) {
            return HomeOperationResult(success = false, summary = "Rebind de Acessibilidade já em andamento.")
        }
        return try {
            val safeHoldMs = holdMs.coerceIn(500L, 4_000L)
            rebindInFlightUntilMs = System.currentTimeMillis() + safeHoldMs + 1_000L

            val directOk = runCatching {
                val resolver = context.contentResolver
                val existing = Settings.Secure.getString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                val withoutUs = SongPlusAccessibilityService.removeServiceFromEnabledList(existing)
                Settings.Secure.putString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    withoutUs
                )
                true
            }.getOrDefault(false)

            if (directOk) {
                kotlinx.coroutines.delay(safeHoldMs)
                val readded = runCatching {
                    val resolver = context.contentResolver
                    val current = Settings.Secure.getString(
                        resolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                    ).orEmpty()
                    val merged = SongPlusAccessibilityService.appendServiceToEnabledList(current)
                    Settings.Secure.putString(
                        resolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        merged
                    )
                    Settings.Secure.putInt(resolver, "accessibility_enabled", 1)
                    true
                }.getOrDefault(false)
                if (readded) {
                    return HomeOperationResult(
                        success = true,
                        summary = "Acessibilidade reconectada via Settings.Secure (rebind limpo)."
                    )
                }
            }

            val currentAdb = adb.shell(
                "settings get secure enabled_accessibility_services",
                prefs.adbHost,
                prefs.adbPort
            )
            if (!currentAdb.isSuccess) {
                return HomeOperationResult(
                    success = false,
                    summary = "Falha no rebind: sem WRITE_SECURE_SETTINGS e ADB indisponível.",
                    needsManualChooser = true
                )
            }
            val removeRes = adb.shell(
                buildRemoveAccessibilityServiceCommand(currentAdb.output),
                prefs.adbHost,
                prefs.adbPort
            )
            if (!removeRes.isSuccess) {
                return HomeOperationResult(
                    success = false,
                    summary = "Falha ao remover serviço para rebind: ${removeRes.error.ifBlank { removeRes.output }}",
                    needsManualChooser = true
                )
            }
            kotlinx.coroutines.delay(safeHoldMs)
            val refreshed = adb.shell(
                "settings get secure enabled_accessibility_services",
                prefs.adbHost,
                prefs.adbPort
            )
            val baseList = if (refreshed.isSuccess) refreshed.output else currentAdb.output
            val readdCmds = buildEnableAccessibilityHomeCommands(baseList)
            val allOk = readdCmds.all { cmd ->
                adb.shell(cmd, prefs.adbHost, prefs.adbPort).isSuccess
            }
            if (allOk) {
                HomeOperationResult(
                    success = true,
                    summary = "Acessibilidade reconectada via ADB (rebind limpo)."
                )
            } else {
                HomeOperationResult(
                    success = false,
                    summary = "Rebind parcial — verifique Acessibilidade manualmente.",
                    needsManualChooser = true
                )
            }
        } finally {
            rebindInFlightUntilMs = 0L
            rebindMutex.unlock()
        }
    }

    suspend fun setAsOfficialHomeViaAdb(
        context: Context,
        adb: LocalAdbClient,
        prefs: AppPrefs
    ): HomeOperationResult = enableHomeAccessibilityViaAdb(
        context = context,
        adb = adb,
        prefs = prefs,
        enableHomeIntercept = true
    )

    suspend fun restoreStockBydHomeViaAdb(
        context: Context,
        adb: LocalAdbClient,
        prefs: AppPrefs
    ): HomeOperationResult {
        val stockComponent = findStockBydHomeComponent(context)
        val stockPkg = stockComponent?.substringBefore('/') ?: STOCK_HOME_CANDIDATES.first()

        // Disabling Home interception immediately restores BYD's stock launcher behavior
        // without disabling AccessibilityService (so the Obsidian NavBar keeps working if enabled).
        prefs.officialHomeEnabled = false
        prefs.homeButtonInterceptEnabled = false
        prefs.autoOpenCockpitOnBoot = false
        prefs.pauseHomeInterceptUntilMs = System.currentTimeMillis() + 30_000L

        return HomeOperationResult(
            success = true,
            summary = "Home original da BYD restaurada ($stockPkg)."
        )
    }
}
