package br.com.songplus.companion.split

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SplitPreset
import br.com.songplus.companion.overlay.SplitAppOverlay
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.SongPlusAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class WindowRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun toCsv(): String = "$left,$top,$right,$bottom"
    fun toArgs(): String = "$left $top $right $bottom"
    fun toPretty(): String = "${width}×${height} px ($left,$top–$right,$bottom)"

    fun clamped(screenW: Int, screenH: Int, minSize: Int = 180): WindowRect {
        val safeMinW = minSize.coerceAtMost(screenW)
        val safeMinH = minSize.coerceAtMost(screenH)
        val l = left.coerceIn(0, (screenW - safeMinW).coerceAtLeast(0))
        val t = top.coerceIn(0, (screenH - safeMinH).coerceAtLeast(0))
        val r = right.coerceIn(l + safeMinW, screenW)
        val b = bottom.coerceIn(t + safeMinH, screenH)
        return WindowRect(l, t, r, b)
    }
}

data class SplitLayout(
    val screenW: Int,
    val screenH: Int,
    val topBound: Int,
    val bottomBound: Int,
    val gapPx: Int,
    val orientation: String, // "HORIZONTAL" or "VERTICAL"
    val ratioPercent: Int,
    val app1Rect: WindowRect,
    val app2Rect: WindowRect,
    val isManualBounds: Boolean = false
)

data class ActiveSplitSession(
    val app1Pkg: String,
    val app2Pkg: String,
    val layout: SplitLayout,
    val mode: String = FreeformSplitManager.MODE_NATIVE,
    val overlayOnStart: Boolean = false
) {
    /** Rect used by [SplitAppOverlay] (allows moving the overlay left/top without swapping away native Waze/Maps). */
    val overlayRect: WindowRect
        get() = if (overlayOnStart) layout.app1Rect else layout.app2Rect
}

/**
 * Multi-engine split-screen manager for BYD DiLink 3.0 (Android 10 / 13.1.32.2608) and Android 11+.
 *
 * Supports 3 user-configurable modes in Settings ([AppPrefs.splitMode]):
 *  1. [MODE_NATIVE] ("NATIVE"): Official Android / BYD split-screen (`WINDOWING_MODE_SPLIT_SCREEN_PRIMARY` /
 *     `SECONDARY` + `resizeDockedStack` via ADB `AdbWindowTool`, with automatic fallback to
 *     `AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN` + `FLAG_ACTIVITY_LAUNCH_ADJACENT`,
 *     which works even without ADB).
 *  2. [MODE_OVERLAY] ("OVERLAY"): Real draw-over-apps (`TYPE_APPLICATION_OVERLAY`) via [SplitAppOverlay].
 *     Keeps App 1 running natively fullscreen underneath and floats App 2 on top at `app2Rect`
 *     (zero ADB required; live draggable & resizable).
 *  3. [MODE_FREEFORM] ("FREEFORM"): Independent Freeform windows (`windowingMode=5`) via local ADB
 *     (`AdbWindowTool` + verified Android 10/11+ fallback).
 */
class FreeformSplitManager(
    private val context: Context,
    private val adb: LocalAdbClient,
    private val prefs: AppPrefs
) {

    data class SplitResult(val success: Boolean, val message: String)

    private val mutex = Mutex()

    @Volatile
    var activeSession: ActiveSplitSession? = null
        private set

    @Volatile
    var suspendedSplitForReverse: ActiveSplitSession? = null
        private set

    @Volatile
    var isReverseCameraSuspended: Boolean = false
        private set

    val hasActiveOrSuspendedSplit: Boolean
        get() = activeSession != null || suspendedSplitForReverse != null

    @Volatile
    private var reverseCameraPackage: String? = null

    @Volatile
    private var lastGear: String? = null

    @Volatile
    private var gearExitedReverseAtMs: Long = 0L

    @Volatile
    private var currentForegroundPkg: String = ""

    @Volatile
    private var statusBarHiddenBySplit: Boolean = false

    @Volatile
    private var lastStickyReapplyMs: Long = 0L

    @Volatile
    private var cachedGlobalSettingsEndpoint: String? = null

    @Volatile
    private var cachedIncludeFreeform: Boolean = false

    fun resetGlobalSettingsCache() {
        cachedGlobalSettingsEndpoint = null
        cachedIncludeFreeform = false
    }

    private suspend fun ensureGlobalSplitSettings(host: String, port: Int, includeFreeform: Boolean) {
        val endpoint = "$host:$port"
        if (cachedGlobalSettingsEndpoint == endpoint && (!includeFreeform || cachedIncludeFreeform)) {
            return
        }
        val cmd = if (includeFreeform) {
            "settings put global enable_freeform_support 1; " +
                "settings put global force_resizable_activities 1; " +
                "settings put global development_force_resizable_activities 1; " +
                "settings put global enable_non_resizable_multi_window 1"
        } else {
            "settings put global force_resizable_activities 1; " +
                "settings put global development_force_resizable_activities 1; " +
                "settings put global enable_non_resizable_multi_window 1"
        }
        if (adb.shell(cmd, host, port).isSuccess) {
            cachedGlobalSettingsEndpoint = endpoint
            if (includeFreeform) cachedIncludeFreeform = true
        }
    }

    // Testable timing hooks for reverse camera suspend/restore debounce
    internal var reverseExitDebounceMs: Long = 1_200L
    internal var reverseCameraMaxWaitAfterGearExitMs: Long = 6_000L

    var onSessionChanged: ((ActiveSplitSession?) -> Unit)? = null

    // Testable platform hooks (default to live Android APIs)
    internal var accessibilityRunningProvider: () -> Boolean = {
        SongPlusAccessibilityService.isServiceRunning()
    }
    internal var accessibilityActionRunner: (Int) -> Boolean = { action ->
        SongPlusAccessibilityService.performSystemGlobalAction(action)
    }
    internal var canDrawOverlaysProvider: () -> Boolean = {
        runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
    }
    internal var localActivityLauncher: (Intent) -> Boolean = { intent ->
        runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    companion object {
        const val MODE_NATIVE = "NATIVE"
        const val MODE_OVERLAY = "OVERLAY"
        const val MODE_FREEFORM = "FREEFORM"

        const val ORIENTATION_HORIZONTAL = "HORIZONTAL"
        const val ORIENTATION_VERTICAL = "VERTICAL"
        const val MIN_RATIO = 15
        const val MAX_RATIO = 85

        val YOUTUBE_CANDIDATES = listOf(
            "app.revanced.android.youtube",
            "app.rvx.android.youtube",
            "app.morphe.android.youtube",
            "com.google.android.youtube",
            "com.vanced.android.youtube"
        )

        fun normalizeSplitMode(raw: String?): String {
            return when (raw?.trim()?.uppercase()) {
                MODE_OVERLAY -> MODE_OVERLAY
                MODE_FREEFORM -> MODE_FREEFORM
                else -> MODE_NATIVE
            }
        }

        fun splitModeShortLabel(mode: String?): String = when (normalizeSplitMode(mode)) {
            MODE_NATIVE -> "Split Nativo (BYD)"
            MODE_OVERLAY -> "Sobrepor Apps"
            else -> "Freeform (ADB)"
        }

        fun splitModeDescription(mode: String?): String = when (normalizeSplitMode(mode)) {
            MODE_NATIVE ->
                "Usa a tela dividida oficial do Android/BYD (via Acessibilidade ou ADB). Mais compatível com o DiLink 3.0."
            MODE_OVERLAY ->
                "Mantém o App 1 real em tela cheia (ex.: Waze nativo) e abre o App 2 flutuante por cima (mídia/web, sem ADB). Para 2 apps nativos reais, use Split Nativo ou Freeform."
            else ->
                "Usa janelas livres Freeform (modo 5 via ADB) com proporção 15–85% e coordenadas livres em px."
        }

        fun resolveBestYouTubePackage(context: Context): String {
            val pm = context.packageManager
            for (pkg in YOUTUBE_CANDIDATES) {
                if (runCatching { pm.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)) {
                    return pkg
                }
            }
            return "app.revanced.android.youtube"
        }

        fun normalizeOrientation(raw: String?): String {
            return if (raw.equals(ORIENTATION_VERTICAL, ignoreCase = true)) {
                ORIENTATION_VERTICAL
            } else {
                ORIENTATION_HORIZONTAL
            }
        }

        fun parseBounds(raw: String?, screenW: Int, screenH: Int): WindowRect? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split(",").map { it.trim().toIntOrNull() }
            if (parts.size != 4 || parts.any { it == null }) return null
            return WindowRect(parts[0]!!, parts[1]!!, parts[2]!!, parts[3]!!)
                .clamped(screenW, screenH, minSize = 180)
        }

        /**
         * Top margin preference actually used for layout: explicit user value wins; otherwise when the
         * split hides the status bar the windows may use the full height from y=0.
         */
        fun effectiveTopMarginPref(prefs: br.com.songplus.companion.data.AppPrefs): Int {
            val explicit = prefs.splitTopMarginPx
            if (explicit >= 0) return explicit
            return if (prefs.splitHideStatusBar) 0 else -1
        }

        fun computeSafeVerticalBounds(
            screenH: Int,
            topMarginPref: Int,
            bottomMarginPref: Int,
            customNavBarHeightPx: Int = 0
        ): Pair<Int, Int> {
            val top = if (topMarginPref >= 0) {
                topMarginPref.coerceIn(0, (screenH / 3).coerceAtLeast(0))
            } else {
                if (screenH >= 1000) 80 else 0
            }
            val bottomMargin = if (bottomMarginPref >= 0) {
                bottomMarginPref.coerceIn(0, (screenH / 3).coerceAtLeast(0))
            } else {
                // Custom nav bar replaces the system one: windows stop exactly at its top edge
                // (2px safety), instead of leaving the old fixed 90px strip unused.
                val defaultBottom = if (screenH >= 1000) 90 else 0
                if (customNavBarHeightPx > 0) customNavBarHeightPx + 2 else defaultBottom
            }
            val bottom = (screenH - bottomMargin).coerceAtLeast(top + 200).coerceAtMost(screenH)
            return top to bottom
        }

        fun computeSplitLayout(
            screenW: Int,
            screenH: Int,
            ratioPercent: Int,
            gapPx: Int,
            orientation: String = ORIENTATION_HORIZONTAL,
            topMarginPref: Int = -1,
            bottomMarginPref: Int = -1,
            customApp1Bounds: String? = null,
            customApp2Bounds: String? = null,
            customNavBarHeightPx: Int = 0
        ): SplitLayout {
            val safeRatio = ratioPercent.coerceIn(MIN_RATIO, MAX_RATIO)
            val safeGap = gapPx.coerceIn(0, 48)
            val normOrient = normalizeOrientation(orientation)
            val (topBound, bottomBound) = computeSafeVerticalBounds(
                screenH,
                topMarginPref,
                bottomMarginPref,
                customNavBarHeightPx
            )

            val custom1 = parseBounds(customApp1Bounds, screenW, screenH)
            val custom2 = parseBounds(customApp2Bounds, screenW, screenH)
            if (custom1 != null && custom2 != null) {
                return SplitLayout(
                    screenW = screenW,
                    screenH = screenH,
                    topBound = topBound,
                    bottomBound = bottomBound,
                    gapPx = safeGap,
                    orientation = normOrient,
                    ratioPercent = safeRatio,
                    app1Rect = custom1,
                    app2Rect = custom2,
                    isManualBounds = true
                )
            }

            return if (normOrient == ORIENTATION_VERTICAL) {
                val usableH = (bottomBound - topBound - safeGap).coerceAtLeast(200)
                val topH = (usableH * safeRatio) / 100
                val app1Bottom = (topBound + topH).coerceIn(topBound + 120, bottomBound - safeGap - 120)
                val app2Top = (app1Bottom + safeGap).coerceAtMost(bottomBound - 120)
                SplitLayout(
                    screenW = screenW,
                    screenH = screenH,
                    topBound = topBound,
                    bottomBound = bottomBound,
                    gapPx = safeGap,
                    orientation = ORIENTATION_VERTICAL,
                    ratioPercent = safeRatio,
                    app1Rect = WindowRect(0, topBound, screenW, app1Bottom),
                    app2Rect = WindowRect(0, app2Top, screenW, bottomBound),
                    isManualBounds = false
                )
            } else {
                val usableW = (screenW - safeGap).coerceAtLeast(200)
                val leftW = ((usableW * safeRatio) / 100).coerceIn(120, screenW - safeGap - 120)
                val rightStart = (leftW + safeGap).coerceAtMost(screenW - 120)
                SplitLayout(
                    screenW = screenW,
                    screenH = screenH,
                    topBound = topBound,
                    bottomBound = bottomBound,
                    gapPx = safeGap,
                    orientation = ORIENTATION_HORIZONTAL,
                    ratioPercent = safeRatio,
                    app1Rect = WindowRect(0, topBound, leftW, bottomBound),
                    app2Rect = WindowRect(rightStart, topBound, screenW, bottomBound),
                    isManualBounds = false
                )
            }
        }

        /** Escapes shell metacharacters (notably `$` in `Shell$HomeActivity` for YouTube/ReVanced). */
        fun escapeShellComponent(component: String): String {
            return component
                .replace("\\", "\\\\")
                .replace("$", "\\$")
                .replace("\"", "\\\"")
                .replace("`", "\\`")
                .replace(" ", "\\ ")
        }

        fun buildWindowToolCommand(
            selfPackage: String,
            pkg1: String,
            l1: Int,
            t1: Int,
            r1: Int,
            b1: Int,
            pkg2: String,
            l2: Int,
            t2: Int,
            r2: Int,
            b2: Int,
            action: String = "split"
        ): String {
            return "APK=\$(pm path $selfPackage | head -n 1 | sed 's/package://'); " +
                "CLASSPATH=\"\$APK\" app_process /system/bin " +
                "br.com.songplus.companion.split.AdbWindowTool " +
                "$action $pkg1 $l1 $t1 $r1 $b1 $pkg2 $l2 $t2 $r2 $b2"
        }

        fun buildWindowToolSingleCommand(
            selfPackage: String,
            action: String,
            pkg: String,
            rect: WindowRect? = null
        ): String {
            val args = if (rect != null) "$action $pkg ${rect.toArgs()}" else "$action $pkg"
            return "APK=\$(pm path $selfPackage | head -n 1 | sed 's/package://'); " +
                "CLASSPATH=\"\$APK\" app_process /system/bin " +
                "br.com.songplus.companion.split.AdbWindowTool $args"
        }

        fun findStackOrTaskIdForPackage(stackListOutput: String, packageName: String): Pair<Int?, Int?> {
            var currentStackId: Int? = null
            var currentRootTaskId: Int? = null
            var matchedStackId: Int? = null
            var matchedTaskId: Int? = null
            val stackRegex = Regex("""Stack id=(\d+)""")
            val rootTaskRegex = Regex("""RootTask id=(\d+)""")
            val taskLineRegex = Regex("""taskId=(\d+):\s*(\S+)""")
            for (line in stackListOutput.lineSequence()) {
                stackRegex.find(line)?.let {
                    currentStackId = it.groupValues[1].toIntOrNull()
                    currentRootTaskId = null
                }
                rootTaskRegex.find(line)?.let {
                    currentRootTaskId = it.groupValues[1].toIntOrNull()
                    currentStackId = null
                }
                val taskMatch = taskLineRegex.find(line)
                if (taskMatch != null) {
                    val tid = taskMatch.groupValues[1].toIntOrNull()
                    val name = taskMatch.groupValues[2]
                    if (name == packageName || name.startsWith("$packageName/")) {
                        if (matchedTaskId == null) {
                            matchedStackId = currentStackId
                            matchedTaskId = tid ?: currentRootTaskId
                        }
                    }
                } else if (line.contains("$packageName/") && matchedTaskId == null) {
                    matchedStackId = currentStackId
                    matchedTaskId = currentRootTaskId
                }
            }
            return matchedStackId to matchedTaskId
        }

        fun isPackageInFreeform(stackListOutput: String, packageName: String): Boolean {
            return readPackageWindowingMode(stackListOutput, packageName) == "freeform"
        }

        fun isPackageInSplitScreen(stackListOutput: String, packageName: String): Boolean {
            val mode = readPackageWindowingMode(stackListOutput, packageName)
            return mode.startsWith("split-screen") || mode == "multi-window"
        }

        fun isPackageInSplitOrResized(
            stackListOutput: String,
            packageName: String,
            screenW: Int,
            screenH: Int
        ): Boolean {
            if (isPackageInSplitScreen(stackListOutput, packageName)) return true
            val bounds = readPackageBounds(stackListOutput, packageName) ?: return false
            return bounds.width < screenW - 80 || bounds.height < screenH - 80
        }

        fun buildAmStackResizeCommand(stackId: Int, rect: WindowRect): String =
            "am stack resize $stackId ${rect.toArgs()}"

        fun areBoundsDrifted(actual: WindowRect?, target: WindowRect, tolerancePx: Int = 80): Boolean {
            if (actual == null) return false
            return kotlin.math.abs(actual.left - target.left) > tolerancePx ||
                kotlin.math.abs(actual.top - target.top) > tolerancePx ||
                kotlin.math.abs(actual.right - target.right) > tolerancePx ||
                kotlin.math.abs(actual.bottom - target.bottom) > tolerancePx
        }

        internal fun readPackageBounds(stackListOutput: String, packageName: String): WindowRect? {
            var currentBounds: WindowRect? = null
            val boundsRegex = Regex("""bounds=\[(\d+),(\d+)]\[(\d+),(\d+)]""")
            for (line in stackListOutput.lineSequence()) {
                if (line.startsWith("Stack id=") || line.startsWith("RootTask id=")) {
                    currentBounds = boundsRegex.find(line)?.let {
                        WindowRect(
                            it.groupValues[1].toInt(),
                            it.groupValues[2].toInt(),
                            it.groupValues[3].toInt(),
                            it.groupValues[4].toInt()
                        )
                    }
                }
                if (line.contains("$packageName/")) {
                    return boundsRegex.find(line)?.let {
                        WindowRect(
                            it.groupValues[1].toInt(),
                            it.groupValues[2].toInt(),
                            it.groupValues[3].toInt(),
                            it.groupValues[4].toInt()
                        )
                    } ?: currentBounds
                }
            }
            return null
        }

        private fun readPackageWindowingMode(stackListOutput: String, packageName: String): String {
            var currentMode = ""
            for (line in stackListOutput.lineSequence()) {
                if (line.startsWith("Stack id=") || line.startsWith("RootTask id=")) {
                    currentMode = ""
                }
                Regex("""mWindowingMode=([a-z-]+)""").find(line)?.let {
                    currentMode = it.groupValues[1]
                }
                if (line.contains("$packageName/")) {
                    return currentMode
                }
            }
            return ""
        }

        fun buildWindowToolCommandNoArgs(
            selfPackage: String,
            action: String,
            extraArgs: String = ""
        ): String {
            val suffix = if (extraArgs.isNotBlank()) " $extraArgs" else ""
            return "APK=\$(pm path $selfPackage | head -n 1 | sed 's/package://'); " +
                "CLASSPATH=\"\$APK\" app_process /system/bin " +
                "br.com.songplus.companion.split.AdbWindowTool $action$suffix"
        }

        /**
         * Identifies BYD DiLink surround-view / reverse camera packages so the app can exit split
         * immediately when the camera appears (even before the next gear poll).
         */
        fun isLikelyReverseCameraPackage(pkg: String): Boolean {
            val p = pkg.trim().lowercase()
            if (p.isBlank() || p.startsWith("br.com.songplus.")) return false
            return p == "com.byd.avm" ||
                p.startsWith("com.byd.avm.") ||
                p == "com.byd.panorama" ||
                p.startsWith("com.byd.panorama.") ||
                p == "com.byd.camera" ||
                p.startsWith("com.byd.camera.") ||
                p == "com.byd.rearcamera" ||
                p == "com.byd.backcamera" ||
                p == "com.byd.reversecamera" ||
                p.contains("panorama") ||
                p.contains("rearcamera") ||
                p.contains("backcamera") ||
                p.contains("reversecamera") ||
                p.contains("surroundview") ||
                p.contains("360camera") ||
                p.endsWith(".avm") ||
                p.contains(".avm.")
        }

        fun isWindowToolResultOk(output: String, expectedAction: String): Boolean {
            val okToken = when (expectedAction) {
                "resize" -> "OK_RESIZE"
                "native_dock" -> "OK_NATIVE_DOCK"
                "native_split" -> "OK_NATIVE_SPLIT"
                "native_resize" -> "OK_NATIVE_RESIZE"
                "native_exit" -> "OK_NATIVE_EXIT"
                "hide_freeform" -> "OK_HIDE_FREEFORM"
                "pip" -> "OK_PIP"
                else -> "OK_SPLIT"
            }
            val lines = output.lines().map { it.trim() }
            val hasOk = lines.any { it == okToken }
            val hasErr = lines.any {
                it.startsWith("ERR") || it.contains("taskId=NOT_FOUND")
            }
            return hasOk && !hasErr
        }
    }

    suspend fun launchPreset(preset: SplitPreset, modeOverride: String? = null): SplitResult {
        val resolvedApp1 = resolvePackageWithFallback(preset.app1Pkg)
        if (preset.isSingleFullscreen || preset.app2Pkg.isBlank() || preset.ratioPercent >= 100) {
            return makeFullscreen(resolvedApp1, preset.name)
        }
        val resolvedApp2 = resolvePackageWithFallback(preset.app2Pkg)
        val hasCustomBounds = preset.app1Bounds.isNotBlank() && preset.app2Bounds.isNotBlank()
        prefs.app1Package = resolvedApp1
        prefs.app2Package = resolvedApp2
        prefs.splitOrientation = normalizeOrientation(preset.orientation)
        prefs.splitRatioPercent = preset.ratioPercent.coerceIn(MIN_RATIO, MAX_RATIO)
        prefs.splitFreeformManualEnabled = hasCustomBounds
        if (hasCustomBounds) {
            prefs.splitApp1CustomBounds = preset.app1Bounds
            prefs.splitApp2CustomBounds = preset.app2Bounds
        }
        return launchCustomSplit(
            app1Pkg = resolvedApp1,
            app2Pkg = resolvedApp2,
            ratioPercent = prefs.splitRatioPercent,
            orientation = prefs.splitOrientation,
            customApp1Bounds = if (hasCustomBounds) preset.app1Bounds else null,
            customApp2Bounds = if (hasCustomBounds) preset.app2Bounds else null,
            modeOverride = modeOverride
        )
    }

    suspend fun launchCustomSplit(
        app1Pkg: String = prefs.app1Package,
        app2Pkg: String = prefs.app2Package,
        ratioPercent: Int = prefs.splitRatioPercent,
        orientation: String = prefs.splitOrientation,
        customApp1Bounds: String? = if (prefs.splitFreeformManualEnabled) prefs.splitApp1CustomBounds else null,
        customApp2Bounds: String? = if (prefs.splitFreeformManualEnabled) prefs.splitApp2CustomBounds else null,
        modeOverride: String? = null
    ): SplitResult = mutex.withLock {
        val ratio = ratioPercent.coerceIn(MIN_RATIO, MAX_RATIO)
        val normOrient = normalizeOrientation(orientation)
        val finalPkg1 = resolvePackageWithFallback(app1Pkg)
        val finalPkg2 = resolvePackageWithFallback(app2Pkg)
        val effectiveMode = normalizeSplitMode(modeOverride ?: prefs.splitMode)

        if (finalPkg1.isBlank() || finalPkg2.isBlank()) {
            return@withLock SplitResult(false, "Escolha os dois aplicativos antes de abrir o split.")
        }
        if (finalPkg1 == finalPkg2) {
            return@withLock SplitResult(false, "Escolha dois aplicativos diferentes para o split.")
        }

        clearReverseSuspendStateLocked()

        return@withLock when (effectiveMode) {
            MODE_OVERLAY -> launchOverlaySplitLocked(
                finalPkg1 = finalPkg1,
                finalPkg2 = finalPkg2,
                ratio = ratio,
                normOrient = normOrient,
                customApp1Bounds = customApp1Bounds,
                customApp2Bounds = customApp2Bounds
            )
            MODE_NATIVE -> launchNativeSplitLocked(
                finalPkg1 = finalPkg1,
                finalPkg2 = finalPkg2,
                ratio = ratio,
                normOrient = normOrient,
                customApp1Bounds = customApp1Bounds,
                customApp2Bounds = customApp2Bounds
            )
            else -> launchFreeformSplitLocked(
                finalPkg1 = finalPkg1,
                finalPkg2 = finalPkg2,
                ratio = ratio,
                normOrient = normOrient,
                customApp1Bounds = customApp1Bounds,
                customApp2Bounds = customApp2Bounds
            )
        }
    }

    // =========================================================================
    // MODE 1: NATIVE SPLIT-SCREEN (Android / BYD DiLink 3.0)
    // =========================================================================
    private suspend fun launchNativeSplitLocked(
        finalPkg1: String,
        finalPkg2: String,
        ratio: Int,
        normOrient: String,
        customApp1Bounds: String?,
        customApp2Bounds: String?
    ): SplitResult {
        val host = prefs.adbHost
        val port = prefs.adbPort

        // Probe ADB connectivity separately so a rejected `settings put` doesn't look like ADB offline
        val adbAvailable = adb.shell("echo ok", host, port).isSuccess

        val (screenW, screenH) = readScreenSize(allowAdb = adbAvailable)
        val layout = computeSplitLayout(
            screenW = screenW,
            screenH = screenH,
            ratioPercent = ratio,
            gapPx = prefs.splitDividerGapPx,
            orientation = normOrient,
            topMarginPref = effectiveTopMarginPref(prefs),
            bottomMarginPref = prefs.splitBottomMarginPx,
            customApp1Bounds = customApp1Bounds,
            customApp2Bounds = customApp2Bounds,
            customNavBarHeightPx = activeCustomNavBarHeightPx()
        )

        if (!adbAvailable) {
            return launchNativeSplitViaAccessibilityLocked(finalPkg1, finalPkg2, layout)
        }

        ensureGlobalSplitSettings(host, port, includeFreeform = false)

        val comp1 = resolveComponentWithAdbFallback(finalPkg1)
        val comp2 = resolveComponentWithAdbFallback(finalPkg2)

        // 1. Open App 1 cleanly
        val r1 = startAppViaAdb(finalPkg1, comp1, host, port)
        if (!r1.isSuccess && !launchAppLocally(finalPkg1)) {
            return SplitResult(false, "Erro ao abrir App 1 ($finalPkg1): ${r1.error.ifBlank { r1.output }}")
        }
        delay(550)

        // 2. Dock App 1 into SPLIT_SCREEN_PRIMARY (3)
        val dockCmd = buildWindowToolSingleCommand(context.packageName, "native_dock", finalPkg1, layout.app1Rect)
        val dockRes = adb.shell(dockCmd, host, port)
        val dockOut = joinShellOutput(dockRes)
        if (dockOut.contains("UNSUPPORTED:")) {
            val reason = dockOut.lines().firstOrNull { it.startsWith("UNSUPPORTED:") } ?: dockOut
            return SplitResult(
                success = false,
                message = "Split Nativo legado não suportado neste Android ($reason).\n" +
                    "Use 'Freeform (ADB)' nos Ajustes para dividir apps reais com proporção livre."
            )
        }
        var dockedPrimary = dockRes.isSuccess && isWindowToolResultOk(dockOut, "native_dock")

        var usedA11yToggle = false
        if (!dockedPrimary && accessibilityRunningProvider()) {
            usedA11yToggle = accessibilityActionRunner(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
            if (usedA11yToggle) {
                delay(550)
                val checkStacks = adb.shell("am stack list", host, port).output
                dockedPrimary = isPackageInSplitScreen(checkStacks, finalPkg1)
            }
        }
        if (!dockedPrimary) {
            if (comp1 != null) {
                adb.shell("am start --windowingMode 3 -f 0x10000000 -n ${escapeShellComponent(comp1)}", host, port)
            } else {
                adb.shell("am start --windowingMode 3 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $finalPkg1", host, port)
            }
            delay(500)
        } else {
            delay(400)
        }

        // 3. Launch App 2 into SPLIT_SCREEN_SECONDARY (4) with FLAG_ACTIVITY_LAUNCH_ADJACENT
        val r2 = if (comp2 != null) {
            adb.shell("am start --windowingMode 4 -f 0x10001000 -n ${escapeShellComponent(comp2)}", host, port)
        } else {
            adb.shell("am start --windowingMode 4 -f 0x10001000 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $finalPkg2", host, port)
        }
        if (!r2.isSuccess || r2.output.contains("Error type")) {
            val localOk = launchAppLocally(finalPkg2, adjacent = true)
            if (!localOk) {
                startAppViaAdb(finalPkg2, comp2, host, port)
            }
        }
        delay(650)

        // 4. Finalize & resize native docked stack via AdbWindowTool
        val nsCmd = buildWindowToolCommand(
            selfPackage = context.packageName,
            pkg1 = finalPkg1,
            l1 = layout.app1Rect.left,
            t1 = layout.app1Rect.top,
            r1 = layout.app1Rect.right,
            b1 = layout.app1Rect.bottom,
            pkg2 = finalPkg2,
            l2 = layout.app2Rect.left,
            t2 = layout.app2Rect.top,
            r2 = layout.app2Rect.right,
            b2 = layout.app2Rect.bottom,
            action = "native_split"
        )
        val nsRes = adb.shell(nsCmd, host, port)
        val nsOut = joinShellOutput(nsRes)
        if (nsRes.isSuccess && isWindowToolResultOk(nsOut, "native_split")) {
            val session = ActiveSplitSession(finalPkg1, finalPkg2, layout, mode = MODE_NATIVE)
            activeSession = session
            applyStatusBarHiddenIfEnabled()
            onSessionChanged?.invoke(session)
            val details = nsOut.lines().filter { it.startsWith("APP1:") || it.startsWith("APP2:") }
            return SplitResult(
                success = true,
                message = "Split Nativo (BYD/Android ${layout.ratioPercent}/${100 - layout.ratioPercent}%)\n" +
                    details.joinToString("\n")
            )
        }

        // 5. Verify via `am stack list` requiring App 1 split AND App 2 split or non-fullscreen bounds
        val stackList = adb.shell("am stack list", host, port).output
        val app1Split = isPackageInSplitScreen(stackList, finalPkg1)
        val app2Split = isPackageInSplitOrResized(stackList, finalPkg2, layout.screenW, layout.screenH)
        if (app1Split && app2Split) {
            val session = ActiveSplitSession(finalPkg1, finalPkg2, layout, mode = MODE_NATIVE)
            activeSession = session
            applyStatusBarHiddenIfEnabled()
            onSessionChanged?.invoke(session)
            return SplitResult(
                success = true,
                message = "Split Nativo (Android/BYD) ativo: ${labelOf(finalPkg1)} + ${labelOf(finalPkg2)}"
            )
        }

        // 6. Final fallback: Accessibility toggle verified via `am stack list`
        if (!usedA11yToggle && accessibilityRunningProvider()) {
            val a11yRes = launchNativeSplitViaAccessibilityLocked(finalPkg1, finalPkg2, layout)
            if (a11yRes.success) {
                delay(500)
                val afterStacks = adb.shell("am stack list", host, port).output
                if (isPackageInSplitScreen(afterStacks, finalPkg1) &&
                    isPackageInSplitOrResized(afterStacks, finalPkg2, layout.screenW, layout.screenH)
                ) {
                    return a11yRes
                }
                activeSession = null
                onSessionChanged?.invoke(null)
            }
        }

        val diagLines = buildList {
            if (dockOut.isNotBlank()) add("Dock: ${dockOut.replace('\n', ' ')}")
            if (nsOut.isNotBlank()) add(nsOut)
            val m1 = readPackageWindowingMode(stackList, finalPkg1).ifBlank { "?" }
            val m2 = readPackageWindowingMode(stackList, finalPkg2).ifBlank { "?" }
            add("Stacks: $finalPkg1=$m1, $finalPkg2=$m2")
        }
        return SplitResult(
            success = false,
            message = "Split Nativo recusado pela central BYD (${nsOut.lines().firstOrNull() ?: "sem saída"}).\n" +
                diagLines.joinToString("\n") +
                "\nDica: tente 'Freeform (ADB)' ou 'Sobrepor Apps' (com Waze como App 1) nos Ajustes."
        )
    }

    private suspend fun launchNativeSplitViaAccessibilityLocked(
        finalPkg1: String,
        finalPkg2: String,
        layout: SplitLayout
    ): SplitResult {
        if (!accessibilityRunningProvider()) {
            return SplitResult(
                success = false,
                message = "Split Nativo precisa da Acessibilidade 'Song Plus Companion' ativa ou do ADB local conectado. Você também pode usar o modo 'Sobrepor Apps' nos Ajustes."
            )
        }
        val launched1 = launchAppLocally(finalPkg1, adjacent = false)
        if (!launched1) {
            return SplitResult(false, "Não foi possível abrir o App 1 ($finalPkg1) localmente.")
        }
        delay(650)

        val toggled = accessibilityActionRunner(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
        if (!toggled) {
            return SplitResult(
                success = false,
                message = "A central BYD recusou o comando nativo de tela dividida via Acessibilidade. Ative o ADB local para diagnóstico ou use 'Sobrepor Apps' nos Ajustes."
            )
        }
        delay(650)

        val launched2 = launchAppLocally(finalPkg2, adjacent = true)
        if (!launched2) {
            return SplitResult(false, "App 1 fixado no Split Nativo, mas não foi possível abrir o App 2 ($finalPkg2).")
        }

        val session = ActiveSplitSession(finalPkg1, finalPkg2, layout, mode = MODE_NATIVE)
        activeSession = session
        onSessionChanged?.invoke(session)
        return SplitResult(
            success = true,
            message = "Split Nativo solicitado via Acessibilidade: ${labelOf(finalPkg1)} + ${labelOf(finalPkg2)} (sem ADB não é possível confirmar se o DiLink aceitou; se não dividir, ative o ADB ou use 'Sobrepor Apps')."
        )
    }

    // =========================================================================
    // MODE 2: OVERLAY ("Sobrepor Apps" · TYPE_APPLICATION_OVERLAY)
    // =========================================================================
    private suspend fun launchOverlaySplitLocked(
        finalPkg1: String,
        finalPkg2: String,
        ratio: Int,
        normOrient: String,
        customApp1Bounds: String?,
        customApp2Bounds: String?
    ): SplitResult {
        var canOverlay = canDrawOverlaysProvider()
        if (!canOverlay) {
            // Best-effort auto-grant if local ADB is connected
            adb.shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow", prefs.adbHost, prefs.adbPort)
            canOverlay = canDrawOverlaysProvider()
        }
        if (!canOverlay) {
            return SplitResult(
                success = false,
                message = "Permissão 'Sobrepor a outros apps' desativada. Abra Ajustes > Condução & Split e toque em 'Permissão Sobrepor'."
            )
        }

        val shouldPromoteNavApp =
            SplitAppOverlay.isNativePreferredPackage(finalPkg2) &&
                SplitAppOverlay.resolveOverlayWebUrl(finalPkg1) != null
        val basePkg = if (shouldPromoteNavApp) finalPkg2 else finalPkg1
        val overlayPkg = if (shouldPromoteNavApp) finalPkg1 else finalPkg2
        val effectiveRatio = if (shouldPromoteNavApp) minOf(ratio, 100 - ratio) else ratio
        val overlayOnStart = shouldPromoteNavApp

        val (screenW, screenH) = readScreenSize(allowAdb = false)
        val layout = computeSplitLayout(
            screenW = screenW,
            screenH = screenH,
            ratioPercent = effectiveRatio,
            gapPx = prefs.splitDividerGapPx,
            orientation = normOrient,
            topMarginPref = effectiveTopMarginPref(prefs),
            bottomMarginPref = prefs.splitBottomMarginPx,
            customApp1Bounds = customApp1Bounds,
            customApp2Bounds = customApp2Bounds,
            customNavBarHeightPx = activeCustomNavBarHeightPx()
        )

        // Open base app natively in fullscreen (no ADB required; ADB only as fallback)
        var launched1 = launchAppLocally(basePkg, adjacent = false)
        if (!launched1) {
            val comp1 = resolveComponentWithAdbFallback(basePkg)
            launched1 = startAppViaAdb(basePkg, comp1, prefs.adbHost, prefs.adbPort).isSuccess
        }
        if (!launched1) {
            return SplitResult(false, "Não foi possível abrir o App 1 ($basePkg).")
        }
        delay(400)

        val session = ActiveSplitSession(
            app1Pkg = basePkg,
            app2Pkg = overlayPkg,
            layout = layout,
            mode = MODE_OVERLAY,
            overlayOnStart = overlayOnStart
        )
        activeSession = session
        onSessionChanged?.invoke(session)

        val hasWeb = SplitAppOverlay.resolveOverlayWebUrl(overlayPkg) != null
        val kind = if (hasWeb) "Overlay Web flutuante" else "Painel flutuante sobreposto"
        val note = if (shouldPromoteNavApp) {
            " · ${labelOf(basePkg)} mantido nativo em tela cheia"
        } else {
            ""
        }
        val baseShare = if (overlayOnStart) 100 - layout.ratioPercent else layout.ratioPercent
        val overlayShare = 100 - baseShare
        return SplitResult(
            success = true,
            message = "Split Sobrepor Apps ($baseShare% ${labelOf(basePkg)} / $overlayShare% ${labelOf(overlayPkg)} · $kind$note)"
        )
    }

    // =========================================================================
    // MODE 3: FREEFORM (Android Windowing Mode 5 via ADB)
    // =========================================================================
    private suspend fun launchFreeformSplitLocked(
        finalPkg1: String,
        finalPkg2: String,
        ratio: Int,
        normOrient: String,
        customApp1Bounds: String?,
        customApp2Bounds: String?
    ): SplitResult {
        val host = prefs.adbHost
        val port = prefs.adbPort
        val comp1 = resolveComponentWithAdbFallback(finalPkg1)
        val comp2 = resolveComponentWithAdbFallback(finalPkg2)

        // 1. Enable Freeform + Force Resizable flags in Global settings (batched & cached per ADB session)
        ensureGlobalSplitSettings(host, port, includeFreeform = true)

        // 2. Compute layout bounds (side-by-side, stacked, or independent custom freeform)
        val (screenW, screenH) = readScreenSize(allowAdb = true)
        val layout = computeSplitLayout(
            screenW = screenW,
            screenH = screenH,
            ratioPercent = ratio,
            gapPx = prefs.splitDividerGapPx,
            orientation = normOrient,
            topMarginPref = effectiveTopMarginPref(prefs),
            bottomMarginPref = prefs.splitBottomMarginPx,
            customApp1Bounds = customApp1Bounds,
            customApp2Bounds = customApp2Bounds,
            customNavBarHeightPx = activeCustomNavBarHeightPx()
        )

        // 3. Launch both apps cleanly so they have live TaskRecords in ActivityTaskManager
        val r1 = startAppViaAdb(finalPkg1, comp1, host, port)
        if (!r1.isSuccess) {
            return SplitResult(false, "Erro ao abrir App 1 ($finalPkg1): ${r1.error.ifBlank { r1.output }}")
        }
        delay(650)

        val r2 = startAppViaAdb(finalPkg2, comp2, host, port)
        if (!r2.isSuccess) {
            return SplitResult(false, "Erro ao abrir App 2 ($finalPkg2): ${r2.error.ifBlank { r2.output }}")
        }
        delay(750)

        // 4. Switch both tasks to FREEFORM (windowingMode=5) & apply exact bounds
        val res = applyBoundsViaWindowTool(finalPkg1, finalPkg2, layout, action = "split")
        if (res.success) {
            val session = ActiveSplitSession(finalPkg1, finalPkg2, layout, mode = MODE_FREEFORM)
            activeSession = session
            applyStatusBarHiddenIfEnabled()
            onSessionChanged?.invoke(session)
        }
        return res
    }

    /**
     * Resizes the already-open split tasks live in place without relaunching apps.
     */
    suspend fun resizeActiveSplit(
        ratioPercent: Int = prefs.splitRatioPercent,
        orientation: String = prefs.splitOrientation,
        customApp1Bounds: String? = null,
        customApp2Bounds: String? = null,
        pkg1Override: String? = null,
        pkg2Override: String? = null
    ): SplitResult = mutex.withLock {
        val current = activeSession
        val pkg1 = (pkg1Override ?: current?.app1Pkg ?: prefs.app1Package).trim()
        val pkg2 = (pkg2Override ?: current?.app2Pkg ?: prefs.app2Package).trim()
        val effectiveMode = normalizeSplitMode(current?.mode ?: prefs.splitMode)
        val normOrient = normalizeOrientation(orientation)
        val safeRatio = ratioPercent.coerceIn(MIN_RATIO, MAX_RATIO)

        val (screenW, screenH) = if (current != null) {
            current.layout.screenW to current.layout.screenH
        } else {
            readScreenSize(allowAdb = effectiveMode != MODE_OVERLAY)
        }

        val layout = computeSplitLayout(
            screenW = screenW,
            screenH = screenH,
            ratioPercent = safeRatio,
            gapPx = prefs.splitDividerGapPx,
            orientation = normOrient,
            topMarginPref = effectiveTopMarginPref(prefs),
            bottomMarginPref = prefs.splitBottomMarginPx,
            customApp1Bounds = customApp1Bounds,
            customApp2Bounds = customApp2Bounds,
            customNavBarHeightPx = activeCustomNavBarHeightPx()
        )

        prefs.app1Package = pkg1
        prefs.app2Package = pkg2
        prefs.splitOrientation = normOrient
        prefs.splitRatioPercent = safeRatio
        if (layout.isManualBounds) {
            prefs.splitFreeformManualEnabled = true
            prefs.splitApp1CustomBounds = layout.app1Rect.toCsv()
            prefs.splitApp2CustomBounds = layout.app2Rect.toCsv()
        } else {
            prefs.splitFreeformManualEnabled = false
        }

        when (effectiveMode) {
            MODE_OVERLAY -> {
                if (pkg1Override != null && pkg1 != current?.app1Pkg) {
                    launchAppLocally(pkg1, adjacent = false)
                }
                val session = ActiveSplitSession(
                    app1Pkg = pkg1,
                    app2Pkg = pkg2,
                    layout = layout,
                    mode = MODE_OVERLAY,
                    overlayOnStart = current?.overlayOnStart ?: false
                )
                activeSession = session
                onSessionChanged?.invoke(session)
                SplitResult(
                    success = true,
                    message = "Overlay redimensionado (${layout.ratioPercent}% / ${100 - layout.ratioPercent}%)"
                )
            }
            MODE_NATIVE -> {
                val cmd = buildWindowToolCommand(
                    selfPackage = context.packageName,
                    pkg1 = pkg1,
                    l1 = layout.app1Rect.left,
                    t1 = layout.app1Rect.top,
                    r1 = layout.app1Rect.right,
                    b1 = layout.app1Rect.bottom,
                    pkg2 = pkg2,
                    l2 = layout.app2Rect.left,
                    t2 = layout.app2Rect.top,
                    r2 = layout.app2Rect.right,
                    b2 = layout.app2Rect.bottom,
                    action = "native_resize"
                )
                val res = adb.shell(cmd, prefs.adbHost, prefs.adbPort)
                val out = joinShellOutput(res)
                val ok = res.isSuccess && isWindowToolResultOk(out, "native_resize")
                val session = ActiveSplitSession(pkg1, pkg2, layout, mode = MODE_NATIVE)
                activeSession = session
                onSessionChanged?.invoke(session)
                if (ok) {
                    SplitResult(true, "Split Nativo ajustado (${layout.ratioPercent}% / ${100 - layout.ratioPercent}%)")
                } else {
                    SplitResult(false, "A central BYD controla a divisória do Split Nativo diretamente na barra do sistema.")
                }
            }
            else -> {
                val res = applyBoundsViaWindowTool(pkg1, pkg2, layout, action = "resize")
                if (res.success) {
                    val session = ActiveSplitSession(pkg1, pkg2, layout, mode = MODE_FREEFORM)
                    activeSession = session
                    onSessionChanged?.invoke(session)
                }
                res
            }
        }
    }

    /**
     * Replaces one of the two apps in the active split and places it into that exact window rect.
     */
    suspend fun replaceAppInActiveSplit(slot: Int, newPkgRaw: String): SplitResult {
        val current = activeSession
        val effectiveMode = normalizeSplitMode(current?.mode ?: prefs.splitMode)
        val newPkg = resolvePackageWithFallback(newPkgRaw)
        if (newPkg.isBlank()) return SplitResult(false, "Pacote inválido.")

        val pkg1 = if (slot == 1) newPkg else (current?.app1Pkg ?: prefs.app1Package)
        val pkg2 = if (slot == 2) newPkg else (current?.app2Pkg ?: prefs.app2Package)
        if (pkg1 == pkg2) return SplitResult(false, "Os dois apps precisam ser diferentes.")

        if (effectiveMode == MODE_NATIVE) {
            prefs.app1Package = pkg1
            prefs.app2Package = pkg2
            return launchCustomSplit(
                app1Pkg = pkg1,
                app2Pkg = pkg2,
                ratioPercent = current?.layout?.ratioPercent ?: prefs.splitRatioPercent,
                orientation = current?.layout?.orientation ?: prefs.splitOrientation,
                modeOverride = MODE_NATIVE
            )
        }

        if (effectiveMode == MODE_OVERLAY) {
            return mutex.withLock {
                val promoteNav =
                    SplitAppOverlay.isNativePreferredPackage(pkg2) &&
                        SplitAppOverlay.resolveOverlayWebUrl(pkg1) != null
                val finalBase = if (promoteNav) pkg2 else pkg1
                val finalOverlay = if (promoteNav) pkg1 else pkg2
                val overlayOnStart = if (promoteNav) true else (current?.overlayOnStart ?: false)
                if (slot == 1 || promoteNav) {
                    launchAppLocally(finalBase, adjacent = false)
                }
                val (screenW, screenH) = current?.let { it.layout.screenW to it.layout.screenH }
                    ?: readScreenSize(allowAdb = false)
                val baseRatio = current?.layout?.ratioPercent ?: prefs.splitRatioPercent
                val effRatio = if (promoteNav) minOf(baseRatio, 100 - baseRatio) else baseRatio
                val layout = if (!promoteNav && current != null) {
                    current.layout
                } else {
                    computeSplitLayout(
                        screenW = screenW,
                        screenH = screenH,
                        ratioPercent = effRatio,
                        gapPx = prefs.splitDividerGapPx,
                        orientation = current?.layout?.orientation ?: prefs.splitOrientation,
                        topMarginPref = effectiveTopMarginPref(prefs),
                        bottomMarginPref = prefs.splitBottomMarginPx,
                        customApp1Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp1CustomBounds else null,
                        customApp2Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp2CustomBounds else null,
                        customNavBarHeightPx = activeCustomNavBarHeightPx()
                    )
                }
                prefs.app1Package = finalBase
                prefs.app2Package = finalOverlay
                val session = ActiveSplitSession(
                    app1Pkg = finalBase,
                    app2Pkg = finalOverlay,
                    layout = layout,
                    mode = MODE_OVERLAY,
                    overlayOnStart = overlayOnStart
                )
                activeSession = session
                onSessionChanged?.invoke(session)
                val note = if (promoteNav) " (${labelOf(finalBase)} mantido nativo em tela cheia)" else ""
                SplitResult(true, "Overlay atualizado: ${labelOf(finalBase)} + ${labelOf(finalOverlay)}$note")
            }
        }

        return mutex.withLock {
            val host = prefs.adbHost
            val port = prefs.adbPort
            val comp = resolveComponentWithAdbFallback(newPkg)
            val launchRes = startAppViaAdb(newPkg, comp, host, port)
            if (!launchRes.isSuccess) {
                return@withLock SplitResult(false, "Erro ao abrir $newPkg: ${launchRes.error.ifBlank { launchRes.output }}")
            }
            delay(650)

            val (screenW, screenH) = current?.let { it.layout.screenW to it.layout.screenH } ?: readScreenSize(allowAdb = true)
            val layout = current?.layout ?: computeSplitLayout(
                screenW = screenW,
                screenH = screenH,
                ratioPercent = prefs.splitRatioPercent,
                gapPx = prefs.splitDividerGapPx,
                orientation = prefs.splitOrientation,
                topMarginPref = effectiveTopMarginPref(prefs),
                bottomMarginPref = prefs.splitBottomMarginPx,
                customApp1Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp1CustomBounds else null,
                customApp2Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp2CustomBounds else null
            )

            prefs.app1Package = pkg1
            prefs.app2Package = pkg2

            val res = applyBoundsViaWindowTool(pkg1, pkg2, layout, action = "split")
            if (res.success) {
                val session = ActiveSplitSession(pkg1, pkg2, layout, mode = MODE_FREEFORM)
                activeSession = session
                onSessionChanged?.invoke(session)
            }
            res
        }
    }

    suspend fun swapActiveSplit(): SplitResult {
        val current = activeSession
        val pkg1 = current?.app1Pkg ?: prefs.app1Package
        val pkg2 = current?.app2Pkg ?: prefs.app2Package
        val effectiveMode = normalizeSplitMode(current?.mode ?: prefs.splitMode)

        if (effectiveMode == MODE_NATIVE) {
            prefs.app1Package = pkg2
            prefs.app2Package = pkg1
            return launchCustomSplit(
                app1Pkg = pkg2,
                app2Pkg = pkg1,
                ratioPercent = current?.layout?.ratioPercent ?: prefs.splitRatioPercent,
                orientation = current?.layout?.orientation ?: prefs.splitOrientation,
                modeOverride = MODE_NATIVE
            )
        }

        if (effectiveMode == MODE_OVERLAY &&
            current != null &&
            SplitAppOverlay.isNativePreferredPackage(pkg1) &&
            SplitAppOverlay.resolveOverlayWebUrl(pkg2) != null
        ) {
            return mutex.withLock {
                val cur = activeSession ?: current
                val newOnStart = !cur.overlayOnStart
                val mirroredRatio = (100 - cur.layout.ratioPercent).coerceIn(MIN_RATIO, MAX_RATIO)
                val newLayout = if (cur.layout.isManualBounds) {
                    cur.layout.copy(
                        app1Rect = cur.layout.app2Rect,
                        app2Rect = cur.layout.app1Rect
                    )
                } else {
                    computeSplitLayout(
                        screenW = cur.layout.screenW,
                        screenH = cur.layout.screenH,
                        ratioPercent = mirroredRatio,
                        gapPx = cur.layout.gapPx,
                        orientation = cur.layout.orientation,
                        topMarginPref = effectiveTopMarginPref(prefs),
                        bottomMarginPref = prefs.splitBottomMarginPx,
                        customNavBarHeightPx = activeCustomNavBarHeightPx()
                    )
                }
                prefs.splitRatioPercent = newLayout.ratioPercent
                val session = cur.copy(layout = newLayout, overlayOnStart = newOnStart)
                activeSession = session
                onSessionChanged?.invoke(session)
                val side = if (newLayout.orientation == ORIENTATION_VERTICAL) {
                    if (newOnStart) "topo" else "base"
                } else {
                    if (newOnStart) "esquerda" else "direita"
                }
                SplitResult(
                    true,
                    "Overlay movido para $side — ${labelOf(pkg1)} nativo mantido em tela cheia."
                )
            }
        }

        val custom1 = if (current?.layout?.isManualBounds == true) current.layout.app1Rect.toCsv() else null
        val custom2 = if (current?.layout?.isManualBounds == true) current.layout.app2Rect.toCsv() else null
        return resizeActiveSplit(
            ratioPercent = current?.layout?.ratioPercent ?: prefs.splitRatioPercent,
            orientation = current?.layout?.orientation ?: prefs.splitOrientation,
            customApp1Bounds = custom1,
            customApp2Bounds = custom2,
            pkg1Override = pkg2,
            pkg2Override = pkg1
        )
    }

    suspend fun makeFullscreen(pkgRaw: String, label: String? = null): SplitResult = mutex.withLock {
        val host = prefs.adbHost
        val port = prefs.adbPort
        val pkg = resolvePackageWithFallback(pkgRaw)
        val prevSession = activeSession ?: suspendedSplitForReverse
        val prevMode = prevSession?.mode
        val otherPkg = when {
            prevSession == null -> null
            prevSession.app1Pkg == pkg -> prevSession.app2Pkg
            prevSession.app2Pkg == pkg -> prevSession.app1Pkg
            else -> null
        }

        // Clear session first so any floating overlay closes cleanly before maximizing
        activeSession = null
        clearReverseSuspendStateLocked()
        restoreStatusBarIfHidden()
        onSessionChanged?.invoke(null)

        if (prevMode == MODE_OVERLAY) {
            val localOk = launchAppLocally(pkg, adjacent = false)
            if (localOk) {
                return@withLock SplitResult(true, "${label ?: labelOf(pkg)} em tela cheia.")
            }
        }

        val adbAvailable = adb.shell("echo ok", host, port).isSuccess
        if (!adbAvailable) {
            if (prevMode == MODE_NATIVE && accessibilityRunningProvider()) {
                accessibilityActionRunner(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
                delay(250)
            }
            return@withLock if (launchAppLocally(pkg, adjacent = false)) {
                SplitResult(true, "${label ?: labelOf(pkg)} em tela cheia.")
            } else {
                SplitResult(false, "ADB offline e não foi possível maximizar ${label ?: pkg}.")
            }
        }

        val comp = resolveComponentWithAdbFallback(pkg)
        val toolCmd = if (prevMode == MODE_NATIVE) {
            buildWindowToolSingleCommand(context.packageName, "native_exit", pkg)
        } else {
            buildWindowToolSingleCommand(context.packageName, "fullscreen", pkg)
        }
        val toolRes = adb.shell(toolCmd, host, port)
        val toolOut = joinShellOutput(toolRes)
        val okTool = toolRes.isSuccess && (
            toolOut.contains("OK_FULLSCREEN") || isWindowToolResultOk(toolOut, "native_exit")
            )

        // In freeform mode, ensure the other app does not stay floating on top of the maximized one
        if (prevMode == MODE_FREEFORM && !otherPkg.isNullOrBlank()) {
            val hideCmd = buildWindowToolCommandNoArgs(
                context.packageName,
                "hide_freeform",
                "$otherPkg $otherPkg $pkg"
            )
            adb.shell(hideCmd, host, port)
        }

        val finalOk: Boolean
        val msg: String
        if (okTool) {
            finalOk = true
            msg = "${label ?: labelOf(pkg)} em tela cheia."
        } else {
            if (prevMode == MODE_NATIVE && accessibilityRunningProvider()) {
                accessibilityActionRunner(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
                delay(200)
            }
            val res = if (comp != null) {
                adb.shell("am start --windowingMode 1 -f 0x10000000 -n ${escapeShellComponent(comp)}", host, port)
            } else {
                adb.shell("monkey -p $pkg -c android.intent.category.LAUNCHER 1", host, port)
            }
            if (res.isSuccess) {
                finalOk = true
                msg = "${label ?: labelOf(pkg)} aberto em tela cheia."
            } else if (launchAppLocally(pkg, adjacent = false)) {
                finalOk = true
                msg = "${label ?: labelOf(pkg)} aberto em tela cheia."
            } else {
                finalOk = false
                msg = "Erro ao abrir ${label ?: pkg}: ${res.error.ifBlank { res.output }}"
            }
        }
        SplitResult(finalOk, msg)
    }

    /**
     * Cleanly exits the active (or reverse-suspended) split screen in one call.
     * Also dismisses any OS-level native split even if [activeSession] is null.
     */
    suspend fun exitSplit(focusPkg: String? = null): SplitResult = mutex.withLock {
        val host = prefs.adbHost
        val port = prefs.adbPort
        val current = activeSession ?: suspendedSplitForReverse
        val prevMode = current?.mode ?: normalizeSplitMode(prefs.splitMode)
        val targetFocus = focusPkg?.trim()?.takeIf { it.isNotBlank() } ?: current?.app1Pkg

        activeSession = null
        clearReverseSuspendStateLocked()
        restoreStatusBarIfHidden()
        onSessionChanged?.invoke(null)

        if (prevMode == MODE_OVERLAY) {
            if (focusPkg != null && focusPkg.isNotBlank()) {
                launchAppLocally(resolvePackageWithFallback(focusPkg), adjacent = false)
            }
            return@withLock SplitResult(true, "Split fechado (overlay encerrado).")
        }

        val adbAvailable = adb.shell("echo ok", host, port).isSuccess
        if (!adbAvailable) {
            val toggled = if (accessibilityRunningProvider()) {
                accessibilityActionRunner(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
            } else {
                false
            }
            if (toggled) {
                return@withLock SplitResult(true, "Split Nativo fechado via Acessibilidade.")
            }
            return@withLock SplitResult(
                false,
                "ADB offline e Acessibilidade indisponível para fechar o Split Nativo."
            )
        }

        if (prevMode == MODE_FREEFORM && current != null) {
            val focusArg = targetFocus ?: current.app1Pkg
            val cmd = buildWindowToolCommandNoArgs(
                context.packageName,
                "hide_freeform",
                "${current.app1Pkg} ${current.app2Pkg} $focusArg"
            )
            val res = adb.shell(cmd, host, port)
            val ok = res.isSuccess && isWindowToolResultOk(joinShellOutput(res), "hide_freeform")
            return@withLock if (ok) {
                SplitResult(true, "Split Freeform fechado (${labelOf(focusArg)} em tela cheia).")
            } else {
                val fallbackRes = adb.shell(
                    buildWindowToolSingleCommand(context.packageName, "fullscreen", focusArg),
                    host,
                    port
                )
                SplitResult(
                    fallbackRes.isSuccess && fallbackRes.output.contains("OK_FULLSCREEN"),
                    "Split Freeform encerrado."
                )
            }
        }

        // Native split exit (also handles OS-opened native splits where activeSession was null)
        val cmd = if (!targetFocus.isNullOrBlank()) {
            buildWindowToolSingleCommand(context.packageName, "native_exit", targetFocus)
        } else {
            buildWindowToolCommandNoArgs(context.packageName, "native_exit")
        }
        val res = adb.shell(cmd, host, port)
        val out = joinShellOutput(res)
        if (res.isSuccess && isWindowToolResultOk(out, "native_exit")) {
            val focusNote = targetFocus?.let { " (${labelOf(it)} em tela cheia)" }.orEmpty()
            return@withLock SplitResult(true, "Split Nativo fechado$focusNote.")
        }

        if (accessibilityRunningProvider() &&
            accessibilityActionRunner(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
        ) {
            return@withLock SplitResult(true, "Split Nativo fechado via Acessibilidade.")
        }

        SplitResult(
            false,
            "Não foi possível confirmar o fechamento do Split Nativo (${out.lines().firstOrNull() ?: "sem saída"})."
        )
    }

    suspend fun tryPipApp(pkgRaw: String): SplitResult = mutex.withLock {
        val pkg = resolvePackageWithFallback(pkgRaw)
        val host = prefs.adbHost
        val port = prefs.adbPort
        if (!launchAppLocally(pkg, adjacent = false)) {
            val comp = resolveComponentWithAdbFallback(pkg)
            startAppViaAdb(pkg, comp, host, port)
        }
        delay(600)
        val pipCmd = buildWindowToolSingleCommand(context.packageName, "pip", pkg)
        val pipRes = adb.shell(pipCmd, host, port)
        val out = joinShellOutput(pipRes)
        if (pipRes.isSuccess && isWindowToolResultOk(out, "pip")) {
            return@withLock SplitResult(true, "${labelOf(pkg)} em modo PiP (mini-player).")
        }
        val moveRes = adb.shell("am stack move-top-activity-to-pinned-stack 0 0 0 640 360", host, port)
        if (moveRes.isSuccess && !moveRes.output.contains("Error") && !moveRes.error.contains("Exception")) {
            return@withLock SplitResult(true, "PiP solicitado para ${labelOf(pkg)}.")
        }
        SplitResult(false, "${labelOf(pkg)} não aceitou modo PiP nesta central.")
    }

    fun clearActiveSession() {
        activeSession = null
        suspendedSplitForReverse = null
        isReverseCameraSuspended = false
        reverseCameraPackage = null
        gearExitedReverseAtMs = 0L
        onSessionChanged?.invoke(null)
    }

    private fun clearReverseSuspendStateLocked() {
        suspendedSplitForReverse = null
        isReverseCameraSuspended = false
        reverseCameraPackage = null
        gearExitedReverseAtMs = 0L
    }

    /**
     * Handles gear transitions so engaging Reverse (`R`) exits split mode immediately (giving the
     * reverse/360° camera 100% fullscreen) and shifting out of `R` restores the exact previous split.
     */
    suspend fun onGearChanged(
        gear: String?,
        foregroundPkg: String = currentForegroundPkg,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val norm = gear?.trim()?.uppercase()?.takeIf { it.isNotBlank() } ?: return
        val fg = foregroundPkg.trim()
        if (fg.isNotBlank()) currentForegroundPkg = fg
        val prevGear = lastGear
        lastGear = norm

        if (!prefs.splitAutoFullscreenOnReverse) return

        if (norm == "R") {
            gearExitedReverseAtMs = 0L
            mutex.withLock {
                if (activeSession != null && suspendedSplitForReverse == null) {
                    suspendSplitForReverseLocked(fg)
                } else if (suspendedSplitForReverse != null && fg.isNotBlank() && isLikelyReverseCameraPackage(fg)) {
                    ensureReverseCameraFullscreenLocked(fg)
                }
            }
        } else {
            if (prevGear == "R" || (suspendedSplitForReverse != null && gearExitedReverseAtMs == 0L)) {
                gearExitedReverseAtMs = nowMs
            }
            checkPendingReverseRestore(fg, nowMs)
        }
    }

    /**
     * Checks whether a reverse-suspended split session is ready to be restored after leaving `R`
     * and after the reverse camera window has closed (with a safety cap).
     */
    suspend fun checkPendingReverseRestore(
        foregroundPkg: String = currentForegroundPkg,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = mutex.withLock {
        checkPendingReverseRestoreLocked(foregroundPkg, nowMs)
    }

    private suspend fun checkPendingReverseRestoreLocked(
        foregroundPkg: String = currentForegroundPkg,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val fg = foregroundPkg.trim()
        if (fg.isNotBlank()) currentForegroundPkg = fg
        if (!prefs.splitAutoFullscreenOnReverse) return false
        if (suspendedSplitForReverse == null) return false
        if (lastGear.equals("R", ignoreCase = true)) return false

        val exitAt = gearExitedReverseAtMs
        if (exitAt == 0L) {
            gearExitedReverseAtMs = nowMs
            return false
        }
        val elapsed = (nowMs - exitAt).coerceAtLeast(0L)
        val camPkg = reverseCameraPackage
        val camStillForeground = !camPkg.isNullOrBlank() && fg == camPkg
        if (camStillForeground && elapsed < reverseCameraMaxWaitAfterGearExitMs) {
            return false
        }
        if (elapsed < reverseExitDebounceMs) {
            return false
        }

        return restoreSplitAfterReverseLocked().success
    }

    private suspend fun suspendSplitForReverseLocked(foregroundPkg: String) {
        val saved = activeSession ?: return
        suspendedSplitForReverse = saved
        isReverseCameraSuspended = true
        gearExitedReverseAtMs = 0L
        val camPkg = foregroundPkg.takeIf { isLikelyReverseCameraPackage(it) } ?: reverseCameraPackage
        if (camPkg != null) reverseCameraPackage = camPkg

        activeSession = null
        restoreStatusBarIfHidden()
        onSessionChanged?.invoke(null)

        when (saved.mode) {
            MODE_OVERLAY -> {
                // Hiding the overlay (via onSessionChanged(null)) lets the camera use 100% fullscreen.
            }
            MODE_FREEFORM -> {
                val host = prefs.adbHost
                val port = prefs.adbPort
                if (adb.shell("echo ok", host, port).isSuccess) {
                    val args = listOfNotNull(saved.app1Pkg, saved.app2Pkg, camPkg).joinToString(" ")
                    adb.shell(buildWindowToolCommandNoArgs(context.packageName, "hide_freeform", args), host, port)
                }
            }
            else -> {
                val host = prefs.adbHost
                val port = prefs.adbPort
                if (adb.shell("echo ok", host, port).isSuccess) {
                    val cmd = if (!camPkg.isNullOrBlank()) {
                        buildWindowToolSingleCommand(context.packageName, "native_exit", camPkg)
                    } else {
                        buildWindowToolCommandNoArgs(context.packageName, "native_exit")
                    }
                    val res = adb.shell(cmd, host, port)
                    if (!res.isSuccess || !isWindowToolResultOk(joinShellOutput(res), "native_exit")) {
                        if (accessibilityRunningProvider()) {
                            accessibilityActionRunner(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
                        }
                    }
                } else if (accessibilityRunningProvider()) {
                    accessibilityActionRunner(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
                }
            }
        }
    }

    private suspend fun ensureReverseCameraFullscreenLocked(cameraPkg: String) {
        reverseCameraPackage = cameraPkg
        val saved = suspendedSplitForReverse ?: return
        if (saved.mode == MODE_OVERLAY) return
        val host = prefs.adbHost
        val port = prefs.adbPort
        val stackListRes = adb.shell("am stack list", host, port)
        if (!stackListRes.isSuccess) return
        val stackList = stackListRes.output
        val camInSplit = isPackageInSplitScreen(stackList, cameraPkg)
        val anyFreeform = saved.mode == MODE_FREEFORM && (
            isPackageInFreeform(stackList, saved.app1Pkg) || isPackageInFreeform(stackList, saved.app2Pkg)
            )
        if (camInSplit) {
            adb.shell(buildWindowToolSingleCommand(context.packageName, "native_exit", cameraPkg), host, port)
        } else if (anyFreeform) {
            adb.shell(
                buildWindowToolCommandNoArgs(
                    context.packageName,
                    "hide_freeform",
                    "${saved.app1Pkg} ${saved.app2Pkg} $cameraPkg"
                ),
                host,
                port
            )
        }
    }

    private suspend fun restoreSplitAfterReverseLocked(): SplitResult {
        val saved = suspendedSplitForReverse ?: return SplitResult(false, "Nenhum split suspenso.")
        clearReverseSuspendStateLocked()

        val layout = saved.layout
        val custom1 = if (layout.isManualBounds) layout.app1Rect.toCsv() else null
        val custom2 = if (layout.isManualBounds) layout.app2Rect.toCsv() else null

        return when (saved.mode) {
            MODE_OVERLAY -> {
                activeSession = saved
                applyStatusBarHiddenIfEnabled()
                onSessionChanged?.invoke(saved)
                SplitResult(true, "Split overlay restaurado após a ré.")
            }
            MODE_NATIVE -> launchNativeSplitLocked(
                finalPkg1 = saved.app1Pkg,
                finalPkg2 = saved.app2Pkg,
                ratio = layout.ratioPercent,
                normOrient = layout.orientation,
                customApp1Bounds = custom1,
                customApp2Bounds = custom2
            )
            else -> launchFreeformSplitLocked(
                finalPkg1 = saved.app1Pkg,
                finalPkg2 = saved.app2Pkg,
                ratio = layout.ratioPercent,
                normOrient = layout.orientation,
                customApp1Bounds = custom1,
                customApp2Bounds = custom2
            )
        }
    }

    /**
     * Watches foreground app transitions while a split session is active or suspended for reverse:
     * - If a BYD reverse/360° camera opens while split is active, exits split immediately for 100% view.
     * - When the camera closes after leaving `R`, checks pending restore.
     * - Leaving both split apps (and this app) restores top status-bar overscan once.
     * - Returning to either split app re-applies status-bar overscan (if enabled), clears stale
     *   native session if the OS already exited split, and re-applies drifted bounds.
     */
    suspend fun onForegroundPackageChanged(foregroundPkg: String) {
        val pkg = foregroundPkg.trim()
        if (pkg.isBlank()) return
        currentForegroundPkg = pkg

        mutex.withLock {
            // 1. Reverse / 360° camera entered foreground while split is active or suspended
            if (prefs.splitAutoFullscreenOnReverse && isLikelyReverseCameraPackage(pkg)) {
                reverseCameraPackage = pkg
                if (activeSession != null && suspendedSplitForReverse == null) {
                    suspendSplitForReverseLocked(pkg)
                } else if (suspendedSplitForReverse != null) {
                    ensureReverseCameraFullscreenLocked(pkg)
                }
                return@withLock
            }

            // 2. If split is suspended waiting for the reverse camera to close, check restore
            if (suspendedSplitForReverse != null) {
                if (!lastGear.equals("R", ignoreCase = true) && pkg != reverseCameraPackage) {
                    checkPendingReverseRestoreLocked(pkg)
                }
                return@withLock
            }

            val session = activeSession ?: run {
                restoreStatusBarIfHidden()
                return@withLock
            }
            val inSplit = pkg == session.app1Pkg || pkg == session.app2Pkg
            val inSelf = pkg == context.packageName

            if (!inSplit && !inSelf) {
                restoreStatusBarIfHidden()
                return@withLock
            }

            if (!inSplit) return@withLock
            val now = System.currentTimeMillis()
            if (now - lastStickyReapplyMs < 2500L) return@withLock

            // Re-apply status bar overscan if user enabled it and it was previously restored
            if (prefs.splitHideStatusBar && !statusBarHiddenBySplit) {
                applyStatusBarHiddenIfEnabled()
            }

            if (session.mode == MODE_OVERLAY) return@withLock

            val stackListRes = adb.shell("am stack list", prefs.adbHost, prefs.adbPort)
            if (!stackListRes.isSuccess) return@withLock
            val stackList = stackListRes.output

            // If session changed while waiting on ADB, bail cleanly instead of clobbering new state
            if (activeSession !== session) return@withLock

            // If the user manually exited native split via BYD UI, clear our stale session & hide handle
            if (session.mode == MODE_NATIVE) {
                val s1Split = isPackageInSplitScreen(stackList, session.app1Pkg)
                val s2Split = isPackageInSplitScreen(stackList, session.app2Pkg)
                val anyKnownMode = readPackageWindowingMode(stackList, session.app1Pkg).isNotBlank() ||
                    readPackageWindowingMode(stackList, session.app2Pkg).isNotBlank()
                if (anyKnownMode && !s1Split && !s2Split) {
                    activeSession = null
                    restoreStatusBarIfHidden()
                    onSessionChanged?.invoke(null)
                    return@withLock
                }
            }

            val bothInSplit = if (session.mode == MODE_NATIVE) {
                isPackageInSplitScreen(stackList, session.app1Pkg) &&
                    isPackageInSplitScreen(stackList, session.app2Pkg)
            } else {
                isPackageInFreeform(stackList, session.app1Pkg) &&
                    isPackageInFreeform(stackList, session.app2Pkg)
            }
            if (!bothInSplit) return@withLock

            val bounds1 = readPackageBounds(stackList, session.app1Pkg)
            val bounds2 = readPackageBounds(stackList, session.app2Pkg)
            val drifted = areBoundsDrifted(bounds1, session.layout.app1Rect) ||
                areBoundsDrifted(bounds2, session.layout.app2Rect)
            if (!drifted) return@withLock

            lastStickyReapplyMs = now
            val (s1, _) = findStackOrTaskIdForPackage(stackList, session.app1Pkg)
            val (s2, _) = findStackOrTaskIdForPackage(stackList, session.app2Pkg)
            if (s1 != null) {
                adb.shell(buildAmStackResizeCommand(s1, session.layout.app1Rect), prefs.adbHost, prefs.adbPort)
            }
            if (s2 != null && s2 != s1) {
                adb.shell(buildAmStackResizeCommand(s2, session.layout.app2Rect), prefs.adbHost, prefs.adbPort)
            }
        }
    }

    private fun readStatusBarHeightPx(): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
    }

    suspend fun applyStatusBarHiddenIfEnabled() {
        if (!prefs.splitHideStatusBar) return
        val h = readStatusBarHeightPx()
        if (h <= 0) return
        val cmd = SystemNavBarController.buildHideStatusBarOverscanCommand(
            statusBarHeightPx = h,
            customNavBarEnabled = prefs.customNavBarEnabled,
            systemNavBarHideMode = prefs.systemNavBarHideMode,
            systemNavBarOverscanPx = prefs.systemNavBarOverscanPx
        )
        if (adb.shell(cmd, prefs.adbHost, prefs.adbPort).isSuccess) {
            statusBarHiddenBySplit = true
        }
    }

    suspend fun restoreStatusBarIfHidden() {
        if (!statusBarHiddenBySplit) return
        val cmd = SystemNavBarController.buildRestoreStatusBarOverscanCommand(
            customNavBarEnabled = prefs.customNavBarEnabled,
            systemNavBarHideMode = prefs.systemNavBarHideMode,
            systemNavBarOverscanPx = prefs.systemNavBarOverscanPx
        )
        adb.shell(cmd, prefs.adbHost, prefs.adbPort)
        statusBarHiddenBySplit = false
    }

    suspend fun readScreenSize(allowAdb: Boolean = true): Pair<Int, Int> {
        if (allowAdb) {
            val out = adb.shell("wm size", prefs.adbHost, prefs.adbPort).output
            val overrideMatch = Regex("""Override size:\s*(\d+)x(\d+)""").find(out)
            val physicalMatch = Regex("""Physical size:\s*(\d+)x(\d+)""").find(out)
            val match = overrideMatch ?: physicalMatch
            if (match != null) {
                return Pair(match.groupValues[1].toInt(), match.groupValues[2].toInt())
            }
        }
        val localSize = readLocalDisplaySize()
        return localSize ?: Pair(1920, 1080)
    }

    @Suppress("DEPRECATION")
    private fun readLocalDisplaySize(): Pair<Int, Int>? {
        return runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val dm = DisplayMetrics()
            if (wm?.defaultDisplay != null) {
                wm.defaultDisplay.getRealMetrics(dm)
            } else {
                val resDm = context.resources.displayMetrics
                dm.widthPixels = resDm.widthPixels
                dm.heightPixels = resDm.heightPixels
            }
            if (dm.widthPixels >= 640 && dm.heightPixels >= 480) {
                Pair(dm.widthPixels, dm.heightPixels)
            } else {
                null
            }
        }.getOrNull()
    }

    private suspend fun applyBoundsViaWindowTool(
        pkg1: String,
        pkg2: String,
        layout: SplitLayout,
        action: String
    ): SplitResult {
        val host = prefs.adbHost
        val port = prefs.adbPort
        val a1 = layout.app1Rect
        val a2 = layout.app2Rect

        val toolCmd = buildWindowToolCommand(
            selfPackage = context.packageName,
            pkg1 = pkg1,
            l1 = a1.left,
            t1 = a1.top,
            r1 = a1.right,
            b1 = a1.bottom,
            pkg2 = pkg2,
            l2 = a2.left,
            t2 = a2.top,
            r2 = a2.right,
            b2 = a2.bottom,
            action = action
        )
        val toolRes = adb.shell(toolCmd, host, port)
        val toolOut = joinShellOutput(toolRes)
        val ok = toolRes.isSuccess && isWindowToolResultOk(toolOut, action)

        if (ok) {
            val detailLines = toolOut.lines().filter { it.startsWith("APP1:") || it.startsWith("APP2:") }
            val modeLabel = when {
                layout.isManualBounds -> "Livre (${a1.width}×${a1.height} | ${a2.width}×${a2.height})"
                layout.orientation == ORIENTATION_VERTICAL -> "Vertical ${layout.ratioPercent}% / ${100 - layout.ratioPercent}%"
                else -> "${layout.ratioPercent}% / ${100 - layout.ratioPercent}%"
            }
            return SplitResult(
                success = true,
                message = "Split Freeform $modeLabel (${layout.screenW}x${layout.screenH} · ${layout.topBound}..${layout.bottomBound}px)\n" +
                    detailLines.joinToString("\n")
            )
        }

        val missingPkg = when {
            toolOut.contains("$pkg1 taskId=NOT_FOUND") -> pkg1
            toolOut.contains("$pkg2 taskId=NOT_FOUND") -> pkg2
            else -> null
        }

        val stackList = adb.shell("am stack list", host, port).output
        val isRootTaskFormat = stackList.contains("RootTask id=")
        val (s1, t1) = findStackOrTaskIdForPackage(stackList, pkg1)
        val (s2, t2) = findStackOrTaskIdForPackage(stackList, pkg2)
        val notes = mutableListOf<String>()
        notes.add("WindowTool: ${toolOut.lines().firstOrNull() ?: "sem saída"}")
        if (missingPkg != null) {
            notes.add("App não permaneceu aberto: $missingPkg")
            return SplitResult(
                success = false,
                message = "Não foi possível dividir: $missingPkg não permaneceu aberto.\n" + notes.joinToString("\n")
            )
        }

        var fallbackOk1: Boolean
        var fallbackOk2: Boolean
        if (isRootTaskFormat) {
            fallbackOk1 = applyFallbackRootTask(pkg1, t1, a1, stackList, host, port, notes)
            fallbackOk2 = applyFallbackRootTask(pkg2, t2, a2, stackList, host, port, notes)
            if (fallbackOk1 && fallbackOk2) {
                val verifyList = adb.shell("am stack list", host, port).output
                fallbackOk1 = isPackageInFreeform(verifyList, pkg1)
                fallbackOk2 = isPackageInFreeform(verifyList, pkg2)
                if (!fallbackOk1) notes.add("Verificação: $pkg1 não está em modo freeform")
                if (!fallbackOk2) notes.add("Verificação: $pkg2 não está em modo freeform")
            }
        } else {
            // Android 10 (DiLink 3.0) fallback: switch each task into freeform (mode 5) before resizing
            fallbackOk1 = applyFallbackAndroid10Stack(pkg1, s1, t1, a1, stackList, host, port, notes)
            fallbackOk2 = applyFallbackAndroid10Stack(pkg2, s2, t2, a2, stackList, host, port, notes)
            if (fallbackOk1 && fallbackOk2) {
                val verifyList = adb.shell("am stack list", host, port).output
                fallbackOk1 = isPackageInFreeform(verifyList, pkg1)
                fallbackOk2 = isPackageInFreeform(verifyList, pkg2)
                if (!fallbackOk1) notes.add("Verificação: $pkg1 permaneceu fora do modo freeform")
                if (!fallbackOk2) notes.add("Verificação: $pkg2 permaneceu fora do modo freeform")
            }
        }

        val finalSuccess = fallbackOk1 && fallbackOk2
        val hint = if (!finalSuccess) {
            "\nDica: se o DiLink bloquear Freeform (modo 5), mude para 'Split Nativo' ou 'Sobrepor Apps' em Ajustes > Condução & Split."
        } else {
            ""
        }
        return SplitResult(
            success = finalSuccess,
            message = "Tela ${layout.screenW}x${layout.screenH} (${layout.ratioPercent}% / ${100 - layout.ratioPercent}%)\n" +
                notes.joinToString("\n") + hint
        )
    }

    private suspend fun applyFallbackAndroid10Stack(
        pkg: String,
        stackId: Int?,
        taskId: Int?,
        rect: WindowRect,
        stackList: String,
        host: String,
        port: Int,
        notes: MutableList<String>
    ): Boolean {
        if (!isPackageInFreeform(stackList, pkg)) {
            val comp = resolveComponentWithAdbFallback(pkg)
            if (comp != null) {
                adb.shell("am start --windowingMode 5 -f 0x10000000 -n ${escapeShellComponent(comp)}", host, port)
            } else {
                adb.shell("am start --windowingMode 5 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $pkg", host, port)
            }
            delay(250)
        }
        val refreshed = adb.shell("am stack list", host, port).output
        val (curStack, curTask) = findStackOrTaskIdForPackage(refreshed, pkg)
        val effStack = curStack ?: stackId
        val effTask = curTask ?: taskId

        if (effTask != null) {
            adb.shell("am task resizeable $effTask 3", host, port)
        }
        var ok = false
        if (effStack != null) {
            val rs = adb.shell("am stack resize $effStack ${rect.toArgs()}", host, port)
            ok = rs.isSuccess && !rs.output.contains("Exception") && !rs.error.contains("Exception")
            notes.add("Fallback stack#$effStack → [${rect.toCsv()}] ${if (ok) "OK" else rs.error.ifBlank { rs.output }}")
        }
        if (effTask != null) {
            val rt = adb.shell("am task resize $effTask ${rect.toArgs()}", host, port)
            if (rt.isSuccess && !rt.output.contains("Exception") && !rt.error.contains("Exception")) {
                ok = true
            }
        }
        if (effStack == null && effTask == null) {
            notes.add("Fallback $pkg: stack/taskId não encontrado")
        }
        return ok
    }

    private suspend fun applyFallbackRootTask(
        pkg: String,
        taskId: Int?,
        rect: WindowRect,
        stackList: String,
        host: String,
        port: Int,
        notes: MutableList<String>
    ): Boolean {
        val id = taskId ?: run {
            notes.add("Fallback $pkg: taskId não encontrado")
            return false
        }
        if (!isPackageInFreeform(stackList, pkg)) {
            val comp = resolveComponentWithAdbFallback(pkg)
            if (comp != null) {
                adb.shell("am start --windowingMode 5 -f 0x10000000 -n ${escapeShellComponent(comp)}", host, port)
            } else {
                adb.shell("am start --windowingMode 5 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $pkg", host, port)
            }
            delay(200)
        }
        adb.shell("am task resizeable $id 3", host, port)
        val res = adb.shell("am task resize $id ${rect.toArgs()}", host, port)
        val ok = res.isSuccess && !res.output.contains("Exception") && !res.error.contains("Exception")
        notes.add("Fallback task#$id → [${rect.toCsv()}] ${if (ok) "OK" else res.error.ifBlank { res.output }}")
        return ok
    }

    private fun launchAppLocally(pkg: String, adjacent: Boolean = false): Boolean {
        val pm = context.packageManager
        val intent = runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull()
            ?: run {
                val comp = InstalledAppsCatalog.resolveLaunchComponent(context, pkg) ?: return false
                val parts = comp.split("/", limit = 2)
                if (parts.size != 2) return false
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setClassName(parts[0], parts[1])
                }
            }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (adjacent) {
            intent.addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
        }
        return localActivityLauncher(intent)
    }

    private suspend fun startAppViaAdb(
        pkg: String,
        comp: String?,
        host: String,
        port: Int
    ): ShellResult {
        if (comp != null) {
            val r = adb.shell("am start -f 0x10000000 -n ${escapeShellComponent(comp)}", host, port)
            if (r.isSuccess && !r.output.contains("Error type") && !r.error.contains("Error type")) {
                return r
            }
        }
        return adb.shell("monkey -p $pkg -c android.intent.category.LAUNCHER 1", host, port)
    }

    private suspend fun resolveComponentWithAdbFallback(pkg: String): String? {
        InstalledAppsCatalog.resolveLaunchComponent(context, pkg)?.let { return it }
        val res = adb.shell("cmd package resolve-activity --brief $pkg", prefs.adbHost, prefs.adbPort)
        if (res.isSuccess) {
            val candidate = res.output.lines()
                .map { it.trim() }
                .lastOrNull { it.contains("/") && !it.startsWith("No activity") }
            if (candidate != null) return candidate
        }
        return null
    }

    private fun activeCustomNavBarHeightPx(): Int {
        if (!prefs.customNavBarEnabled) return 0
        val density = context.resources.displayMetrics.density
        return (prefs.customNavBarHeightDp * density).toInt()
    }

    private fun resolvePackageWithFallback(requestedPkg: String): String {
        val pkg = requestedPkg.trim()
        if (InstalledAppsCatalog.resolveLaunchComponent(context, pkg) != null) return pkg
        if (pkg in YOUTUBE_CANDIDATES) {
            for (alt in YOUTUBE_CANDIDATES) {
                if (InstalledAppsCatalog.resolveLaunchComponent(context, alt) != null) return alt
            }
        }
        return pkg
    }

    private fun labelOf(pkg: String): String = InstalledAppsCatalog.getAppLabel(context, pkg)

    private fun joinShellOutput(res: ShellResult): String =
        listOf(res.output, res.error).filter { it.isNotBlank() }.joinToString("\n").trim()

    private fun findStackIdForPackage(stackListOutput: String, packageName: String): Int? =
        findStackOrTaskIdForPackage(stackListOutput, packageName).first
}
