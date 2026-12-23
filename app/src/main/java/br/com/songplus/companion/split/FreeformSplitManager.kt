package br.com.songplus.companion.split

import android.content.Context
import android.content.Intent
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SplitPreset
import kotlinx.coroutines.delay

/**
 * Launches two apps (default: Waze + YouTube ReVanced) side-by-side at ANY custom horizontal
 * ratio (50/50, 60/40, 65/35, 70/30, 80/20) on Android 10 DiLink 3.0 (13.1.32.2608).
 *
 * Strategy:
 *  1. Enables Android 10 freeform + force-resizable flags via local ADB.
 *  2. Launches App 1 and App 2 cleanly.
 *  3. Invokes our built-in [AdbWindowTool] via `app_process /system/bin` (running under the
 *     user-authorized ADB shell `uid=2000`) which calls the car's own `IActivityTaskManager`:
 *       `setTaskResizeable(3)` -> `setTaskWindowingMode(5 /* FREEFORM */, true)` ->
 *       `resizeStack(stackId, rect, true, true, false, -1)` -> `resizeTask(taskId, rect, 1)`.
 *     This bypasses BYD SystemUI's fixed 50/50 split-screen dismissal and lands exact ratios
 *     within the 1920x1080 safe viewport (top 80px status bar, bottom 90px HVAC bar).
 */
class FreeformSplitManager(
    private val context: Context,
    private val adb: LocalAdbClient,
    private val prefs: AppPrefs
) {

    data class SplitResult(val success: Boolean, val message: String)

    companion object {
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
            b2: Int
        ): String {
            return "APK=\$(pm path $selfPackage | head -n 1 | sed 's/package://'); " +
                "CLASSPATH=\"\$APK\" app_process /system/bin " +
                "br.com.songplus.companion.split.AdbWindowTool " +
                "split $pkg1 $l1 $t1 $r1 $b1 $pkg2 $l2 $t2 $r2 $b2"
        }
    }

    suspend fun launchPreset(preset: SplitPreset): SplitResult {
        val resolvedApp1 = resolvePackageWithFallback(preset.app1Pkg)
        if (preset.isSingleFullscreen || preset.app2Pkg.isBlank() || preset.ratioPercent >= 100) {
            val comp = resolveLauncherComponent(resolvedApp1)
                ?: return SplitResult(false, "App não encontrado: $resolvedApp1")
            val res = adb.shell(
                "am start --windowingMode 1 -f 0x10000000 -n $comp",
                prefs.adbHost,
                prefs.adbPort
            )
            return SplitResult(
                success = res.isSuccess,
                message = if (res.isSuccess) {
                    "Preset '${preset.name}' aberto em tela cheia."
                } else {
                    "Erro ao abrir '${preset.name}': ${res.error.ifBlank { res.output }}"
                }
            )
        }
        val resolvedApp2 = resolvePackageWithFallback(preset.app2Pkg)
        prefs.app1Package = resolvedApp1
        prefs.app2Package = resolvedApp2
        prefs.splitRatioPercent = preset.ratioPercent.coerceIn(30, 80)
        return launchCustomSplit(resolvedApp1, resolvedApp2, prefs.splitRatioPercent)
    }

    suspend fun launchCustomSplit(
        app1Pkg: String = prefs.app1Package,
        app2Pkg: String = prefs.app2Package,
        ratioPercent: Int = prefs.splitRatioPercent
    ): SplitResult {
        val host = prefs.adbHost
        val port = prefs.adbPort
        val ratio = ratioPercent.coerceIn(30, 80)
        val finalPkg1 = resolvePackageWithFallback(app1Pkg)
        val finalPkg2 = resolvePackageWithFallback(app2Pkg)

        val comp1 = resolveLauncherComponent(finalPkg1)
            ?: return SplitResult(false, "App 1 não encontrado: $finalPkg1 (use 'Escolher' nas Config)")
        val comp2 = resolveLauncherComponent(finalPkg2)
            ?: return SplitResult(false, "App 2 não encontrado: $finalPkg2 (use 'Escolher' nas Config)")

        // 1. Enable Freeform + Force Resizable flags in Global settings
        adb.shell("settings put global enable_freeform_support 1", host, port)
        adb.shell("settings put global force_resizable_activities 1", host, port)
        adb.shell("settings put global development_force_resizable_activities 1", host, port)

        // 2. Compute exact safe viewport bounds on 1920x1080 DiLink 3.0 (top 80px, bottom 90px HVAC)
        val (screenW, screenH) = readScreenSize()
        val gap = prefs.splitDividerGapPx
        val topBound = if (screenH >= 1000) 80 else 0
        val bottomBound = if (screenH >= 1000) screenH - 90 else screenH
        val leftWidth = ((screenW - gap) * ratio) / 100
        val rightStart = leftWidth + gap

        // 3. Launch both apps cleanly so they have live TaskRecords in ActivityTaskManager
        val r1 = adb.shell("am start -f 0x10000000 -n $comp1", host, port)
        if (!r1.isSuccess) {
            return SplitResult(false, "Erro ao abrir App 1 ($finalPkg1): ${r1.error.ifBlank { r1.output }}")
        }
        delay(650)

        val r2 = adb.shell("am start -f 0x10000000 -n $comp2", host, port)
        if (!r2.isSuccess) {
            return SplitResult(false, "Erro ao abrir App 2 ($finalPkg2): ${r2.error.ifBlank { r2.output }}")
        }
        delay(750)

        // 4. Switch both tasks to FREEFORM (windowingMode=5) & apply exact custom-ratio bounds via IActivityTaskManager
        val toolCmd = buildWindowToolCommand(
            selfPackage = context.packageName,
            pkg1 = finalPkg1,
            l1 = 0,
            t1 = topBound,
            r1 = leftWidth,
            b1 = bottomBound,
            pkg2 = finalPkg2,
            l2 = rightStart,
            t2 = topBound,
            r2 = screenW,
            b2 = bottomBound
        )
        val toolRes = adb.shell(toolCmd, host, port)
        val toolOut = listOf(toolRes.output, toolRes.error).filter { it.isNotBlank() }.joinToString("\n").trim()
        val ok = toolRes.isSuccess && toolOut.contains("OK_SPLIT")

        if (ok) {
            val detailLines = toolOut.lines().filter { it.startsWith("APP1:") || it.startsWith("APP2:") }
            return SplitResult(
                success = true,
                message = "Split Freeform ${ratio}% / ${100 - ratio}% (${screenW}x${screenH} · ${topBound}..${bottomBound}px)\n" +
                    detailLines.joinToString("\n")
            )
        }

        // 5. Fallback if app_process was blocked: resize stacks directly via am stack resize
        val stackList = adb.shell("am stack list", host, port).output
        val s1 = findStackIdForPackage(stackList, finalPkg1)
        val s2 = findStackIdForPackage(stackList, finalPkg2)
        val notes = mutableListOf<String>()
        notes.add("WindowTool: ${toolOut.lines().firstOrNull() ?: "sem saída"}")
        var fallbackOk = false
        if (s1 != null) {
            val rs1 = adb.shell("am stack resize $s1 0 $topBound $leftWidth $bottomBound", host, port)
            notes.add("Fallback stack#$s1 → [0,$topBound,$leftWidth,$bottomBound] ${if (rs1.isSuccess) "OK" else rs1.error}")
            fallbackOk = rs1.isSuccess
        }
        if (s2 != null) {
            val rs2 = adb.shell("am stack resize $s2 $rightStart $topBound $screenW $bottomBound", host, port)
            notes.add("Fallback stack#$s2 → [$rightStart,$topBound,$screenW,$bottomBound] ${if (rs2.isSuccess) "OK" else rs2.error}")
            fallbackOk = fallbackOk && rs2.isSuccess
        }
        return SplitResult(
            success = fallbackOk,
            message = "Tela ${screenW}x${screenH} (${ratio}% / ${100 - ratio}%)\n" + notes.joinToString("\n")
        )
    }

    private fun resolvePackageWithFallback(requestedPkg: String): String {
        val pkg = requestedPkg.trim()
        if (resolveLauncherComponent(pkg) != null) return pkg
        if (pkg in YOUTUBE_CANDIDATES) {
            for (alt in YOUTUBE_CANDIDATES) {
                if (resolveLauncherComponent(alt) != null) return alt
            }
        }
        return pkg
    }

    private fun resolveLauncherComponent(packageName: String): String? {
        if (packageName.isBlank()) return null
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            `package` = packageName
        }
        val info = context.packageManager.queryIntentActivities(intent, 0).firstOrNull() ?: return null
        return "${info.activityInfo.packageName}/${info.activityInfo.name}"
    }

    private suspend fun readScreenSize(): Pair<Int, Int> {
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

    private fun findStackIdForPackage(stackListOutput: String, packageName: String): Int? {
        var currentStack: Int? = null
        var matched: Int? = null
        val stackRegex = Regex("""Stack id=(\d+)""")
        for (line in stackListOutput.lineSequence()) {
            stackRegex.find(line)?.let { currentStack = it.groupValues[1].toIntOrNull() }
            if (line.contains("$packageName/")) {
                matched = currentStack
            }
        }
        return matched
    }
}
