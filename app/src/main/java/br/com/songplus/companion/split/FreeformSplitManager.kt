package br.com.songplus.companion.split

import android.content.Context
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SplitPreset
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
    val layout: SplitLayout
)

/**
 * Launches ANY two installed apps side-by-side (HORIZONTAL) or stacked (VERTICAL) — or at
 * independent freeform bounds — on Android 10 DiLink 3.0 (13.1.32.2608).
 *
 * Strategy:
 *  1. Enables Android 10 freeform + force-resizable flags via local ADB so even apps declaring
 *     `resizeableActivity=false` can be split and resized.
 *  2. Resolves ANY installed app via [InstalledAppsCatalog] (LAUNCHER, LEANBACK, launch intent,
 *     exported activity) plus an ADB `cmd package resolve-activity` / `monkey` fallback.
 *  3. Invokes [AdbWindowTool] via `app_process /system/bin` (under user-authorized ADB shell
 *     `uid=2000`) to switch tasks to FREEFORM (`windowingMode=5`) and apply exact bounds.
 *  4. Supports instant live resizing (`resize`) without relaunching apps, powering the floating
 *     draggable divider handle and exact dimension toolbar right over the split screen.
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

    var onSessionChanged: ((ActiveSplitSession?) -> Unit)? = null

    companion object {
        const val ORIENTATION_HORIZONTAL = "HORIZONTAL"
        const val ORIENTATION_VERTICAL = "VERTICAL"
        const val MIN_RATIO = 15
        const val MAX_RATIO = 85

        val YOUTUBE_CANDIDATES = listOf(
            "app.revanced.android.youtube",
            "app.rvx.android.youtube",
            "com.google.android.youtube",
            "com.vanced.android.youtube"
        )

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
                val defaultBottom = if (screenH >= 1000) 90 else 0
                if (customNavBarHeightPx > 0) maxOf(defaultBottom, customNavBarHeightPx + 6) else defaultBottom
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
            var currentMode = ""
            for (line in stackListOutput.lineSequence()) {
                if (line.startsWith("Stack id=") || line.startsWith("RootTask id=")) {
                    currentMode = ""
                }
                Regex("""mWindowingMode=([a-z-]+)""").find(line)?.let {
                    currentMode = it.groupValues[1]
                }
                if (line.contains("$packageName/")) {
                    return currentMode == "freeform"
                }
            }
            return false
        }

        fun isWindowToolResultOk(output: String, expectedAction: String): Boolean {
            val okToken = if (expectedAction == "resize") "OK_RESIZE" else "OK_SPLIT"
            val lines = output.lines().map { it.trim() }
            val hasOk = lines.any { it == okToken || it == "OK_SPLIT" || it == "OK_RESIZE" }
            val hasErr = lines.any {
                it.startsWith("ERR") || it.contains("taskId=NOT_FOUND")
            }
            return hasOk && !hasErr
        }
    }

    suspend fun launchPreset(preset: SplitPreset): SplitResult {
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
            customApp2Bounds = if (hasCustomBounds) preset.app2Bounds else null
        )
    }

    suspend fun launchCustomSplit(
        app1Pkg: String = prefs.app1Package,
        app2Pkg: String = prefs.app2Package,
        ratioPercent: Int = prefs.splitRatioPercent,
        orientation: String = prefs.splitOrientation,
        customApp1Bounds: String? = if (prefs.splitFreeformManualEnabled) prefs.splitApp1CustomBounds else null,
        customApp2Bounds: String? = if (prefs.splitFreeformManualEnabled) prefs.splitApp2CustomBounds else null
    ): SplitResult = mutex.withLock {
        val host = prefs.adbHost
        val port = prefs.adbPort
        val ratio = ratioPercent.coerceIn(MIN_RATIO, MAX_RATIO)
        val normOrient = normalizeOrientation(orientation)
        val finalPkg1 = resolvePackageWithFallback(app1Pkg)
        val finalPkg2 = resolvePackageWithFallback(app2Pkg)

        if (finalPkg1.isBlank() || finalPkg2.isBlank()) {
            return@withLock SplitResult(false, "Escolha os dois aplicativos antes de abrir o split.")
        }
        if (finalPkg1 == finalPkg2) {
            return@withLock SplitResult(false, "Escolha dois aplicativos diferentes para o split.")
        }

        val comp1 = resolveComponentWithAdbFallback(finalPkg1)
        val comp2 = resolveComponentWithAdbFallback(finalPkg2)

        // 1. Enable Freeform + Force Resizable flags in Global settings (for ANY app)
        adb.shell("settings put global enable_freeform_support 1", host, port)
        adb.shell("settings put global force_resizable_activities 1", host, port)
        adb.shell("settings put global development_force_resizable_activities 1", host, port)
        adb.shell("settings put global enable_non_resizable_multi_window 1", host, port)

        // 2. Compute layout bounds (side-by-side, stacked, or independent custom freeform)
        val (screenW, screenH) = readScreenSize()
        val layout = computeSplitLayout(
            screenW = screenW,
            screenH = screenH,
            ratioPercent = ratio,
            gapPx = prefs.splitDividerGapPx,
            orientation = normOrient,
            topMarginPref = prefs.splitTopMarginPx,
            bottomMarginPref = prefs.splitBottomMarginPx,
            customApp1Bounds = customApp1Bounds,
            customApp2Bounds = customApp2Bounds,
            customNavBarHeightPx = activeCustomNavBarHeightPx()
        )

        // 3. Launch both apps cleanly so they have live TaskRecords in ActivityTaskManager
        val r1 = startAppViaAdb(finalPkg1, comp1, host, port)
        if (!r1.isSuccess) {
            return@withLock SplitResult(false, "Erro ao abrir App 1 ($finalPkg1): ${r1.error.ifBlank { r1.output }}")
        }
        delay(650)

        val r2 = startAppViaAdb(finalPkg2, comp2, host, port)
        if (!r2.isSuccess) {
            return@withLock SplitResult(false, "Erro ao abrir App 2 ($finalPkg2): ${r2.error.ifBlank { r2.output }}")
        }
        delay(750)

        // 4. Switch both tasks to FREEFORM (windowingMode=5) & apply exact bounds
        val res = applyBoundsViaWindowTool(finalPkg1, finalPkg2, layout, action = "split")
        if (res.success) {
            val session = ActiveSplitSession(finalPkg1, finalPkg2, layout)
            activeSession = session
            onSessionChanged?.invoke(session)
        }
        res
    }

    /**
     * Resizes the already-open split tasks live in place without relaunching either app.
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
        val normOrient = normalizeOrientation(orientation)
        val safeRatio = ratioPercent.coerceIn(MIN_RATIO, MAX_RATIO)

        val (screenW, screenH) = if (current != null) {
            current.layout.screenW to current.layout.screenH
        } else {
            readScreenSize()
        }

        val layout = computeSplitLayout(
            screenW = screenW,
            screenH = screenH,
            ratioPercent = safeRatio,
            gapPx = prefs.splitDividerGapPx,
            orientation = normOrient,
            topMarginPref = prefs.splitTopMarginPx,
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

        val res = applyBoundsViaWindowTool(pkg1, pkg2, layout, action = "resize")
        if (res.success) {
            val session = ActiveSplitSession(pkg1, pkg2, layout)
            activeSession = session
            onSessionChanged?.invoke(session)
        }
        res
    }

    /**
     * Replaces one of the two apps in the active split and places it into that exact window rect.
     */
    suspend fun replaceAppInActiveSplit(slot: Int, newPkgRaw: String): SplitResult = mutex.withLock {
        val host = prefs.adbHost
        val port = prefs.adbPort
        val current = activeSession
        val newPkg = resolvePackageWithFallback(newPkgRaw)
        if (newPkg.isBlank()) return@withLock SplitResult(false, "Pacote inválido.")

        val pkg1 = if (slot == 1) newPkg else (current?.app1Pkg ?: prefs.app1Package)
        val pkg2 = if (slot == 2) newPkg else (current?.app2Pkg ?: prefs.app2Package)
        if (pkg1 == pkg2) return@withLock SplitResult(false, "Os dois apps precisam ser diferentes.")

        val comp = resolveComponentWithAdbFallback(newPkg)
        val launchRes = startAppViaAdb(newPkg, comp, host, port)
        if (!launchRes.isSuccess) {
            return@withLock SplitResult(false, "Erro ao abrir $newPkg: ${launchRes.error.ifBlank { launchRes.output }}")
        }
        delay(650)

        val (screenW, screenH) = current?.let { it.layout.screenW to it.layout.screenH } ?: readScreenSize()
        val layout = current?.layout ?: computeSplitLayout(
            screenW = screenW,
            screenH = screenH,
            ratioPercent = prefs.splitRatioPercent,
            gapPx = prefs.splitDividerGapPx,
            orientation = prefs.splitOrientation,
            topMarginPref = prefs.splitTopMarginPx,
            bottomMarginPref = prefs.splitBottomMarginPx,
            customApp1Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp1CustomBounds else null,
            customApp2Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp2CustomBounds else null
        )

        prefs.app1Package = pkg1
        prefs.app2Package = pkg2

        val res = applyBoundsViaWindowTool(pkg1, pkg2, layout, action = "split")
        if (res.success) {
            val session = ActiveSplitSession(pkg1, pkg2, layout)
            activeSession = session
            onSessionChanged?.invoke(session)
        }
        res
    }

    suspend fun swapActiveSplit(): SplitResult {
        val current = activeSession
        val pkg1 = current?.app1Pkg ?: prefs.app1Package
        val pkg2 = current?.app2Pkg ?: prefs.app2Package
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
        val comp = resolveComponentWithAdbFallback(pkg)
        val toolCmd = buildWindowToolSingleCommand(context.packageName, "fullscreen", pkg)
        val toolRes = adb.shell(toolCmd, host, port)
        val okTool = toolRes.isSuccess && toolRes.output.contains("OK_FULLSCREEN")

        val finalOk: Boolean
        val msg: String
        if (okTool) {
            finalOk = true
            msg = "${label ?: pkg} em tela cheia."
        } else {
            val res = if (comp != null) {
                adb.shell("am start --windowingMode 1 -f 0x10000000 -n $comp", host, port)
            } else {
                adb.shell("monkey -p $pkg -c android.intent.category.LAUNCHER 1", host, port)
            }
            finalOk = res.isSuccess
            msg = if (finalOk) "${label ?: pkg} aberto em tela cheia."
            else "Erro ao abrir ${label ?: pkg}: ${res.error.ifBlank { res.output }}"
        }

        if (finalOk) {
            activeSession = null
            onSessionChanged?.invoke(null)
        }
        SplitResult(finalOk, msg)
    }

    fun clearActiveSession() {
        activeSession = null
        onSessionChanged?.invoke(null)
    }

    suspend fun readScreenSize(): Pair<Int, Int> {
        val out = adb.shell("wm size", prefs.adbHost, prefs.adbPort).output
        val overrideMatch = Regex("""Override size:\s*(\d+)x(\d+)""").find(out)
        val physicalMatch = Regex("""Physical size:\s*(\d+)x(\d+)""").find(out)
        val match = overrideMatch ?: physicalMatch
        return if (match != null) {
            Pair(match.groupValues[1].toInt(), match.groupValues[2].toInt())
        } else {
            Pair(1920, 1080)
        }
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
        val toolOut = listOf(toolRes.output, toolRes.error).filter { it.isNotBlank() }.joinToString("\n").trim()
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

        // If WindowTool explicitly reported a missing task (app failed to stay open / crashed),
        // avoid masking that with a silent fallback success.
        val missingPkg = when {
            toolOut.contains("$pkg1 taskId=NOT_FOUND") -> pkg1
            toolOut.contains("$pkg2 taskId=NOT_FOUND") -> pkg2
            else -> null
        }

        // Fallback if app_process was blocked or window mode could not be updated via binder:
        // Android 10 uses `am stack resize <stackId> l t r b`;
        // Android 11+ uses `am start --windowingMode 5` + `am task resizeable` + `am task resize <taskId> l t r b`.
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

        var fallbackOk1 = false
        var fallbackOk2 = false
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
            if (s1 != null) {
                val rs1 = adb.shell("am stack resize $s1 ${a1.toArgs()}", host, port)
                notes.add("Fallback stack#$s1 → [${a1.toCsv()}] ${if (rs1.isSuccess) "OK" else rs1.error}")
                fallbackOk1 = rs1.isSuccess
            }
            if (s2 != null) {
                val rs2 = adb.shell("am stack resize $s2 ${a2.toArgs()}", host, port)
                notes.add("Fallback stack#$s2 → [${a2.toCsv()}] ${if (rs2.isSuccess) "OK" else rs2.error}")
                fallbackOk2 = rs2.isSuccess
            }
        }

        return SplitResult(
            success = fallbackOk1 && fallbackOk2,
            message = "Tela ${layout.screenW}x${layout.screenH} (${layout.ratioPercent}% / ${100 - layout.ratioPercent}%)\n" + notes.joinToString("\n")
        )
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
                adb.shell("am start --windowingMode 5 -f 0x10000000 -n $comp", host, port)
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

    private suspend fun startAppViaAdb(
        pkg: String,
        comp: String?,
        host: String,
        port: Int
    ): br.com.songplus.companion.adb.ShellResult {
        if (comp != null) {
            val r = adb.shell("am start -f 0x10000000 -n $comp", host, port)
            if (r.isSuccess && !r.output.contains("Error type") && !r.error.contains("Error type")) {
                return r
            }
        }
        // Fallback: monkey launcher handles apps without explicit exported component resolution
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

    private fun findStackIdForPackage(stackListOutput: String, packageName: String): Int? =
        findStackOrTaskIdForPackage(stackListOutput, packageName).first
}
