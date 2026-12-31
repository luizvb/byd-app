package br.com.songplus.companion.split

import android.graphics.Rect
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.math.abs

/**
 * Lightweight standalone shell utility invoked via `app_process /system/bin` over the
 * user-authorized local ADB shell (`uid=2000`).
 *
 * Uses the head unit's boot-classpath `IActivityTaskManager` proxy to switch running tasks
 * to Freeform (`windowingMode = 5`) and apply exact custom-ratio bounds:
 *  - On Android 10 (BYD DiLink 3.0, API 29): `getAllStackInfos` + `setTaskWindowingMode` +
 *    `resizeStack` + `resizeTask`.
 *  - On Android 11–14+ (API 30–34+, e.g. emulators / newer firmware): `getAllRootTaskInfos` +
 *    `WindowContainerTransaction` (`getWindowOrganizerController`) + `resizeTask` with
 *    `RESIZE_MODE_USER` so both size and surface position update accurately.
 *
 * Reports `OK_*` only after verifying the target tasks actually exist in the expected
 * windowing mode with non-fullscreen bounds (for split/single/resize).
 *
 * Usage:
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       split <pkg1> <l1> <t1> <r1> <b1> <pkg2> <l2> <t2> <r2> <b2>
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       resize <pkg1> <l1> <t1> <r1> <b1> <pkg2> <l2> <t2> <r2> <b2>
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       native_dock <pkg1> <l1> <t1> <r1> <b1>
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       native_split <pkg1> <l1> <t1> <r1> <b1> <pkg2> <l2> <t2> <r2> <b2>
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       native_resize <pkg1> <l1> <t1> <r1> <b1> <pkg2> <l2> <t2> <r2> <b2>
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       single <pkg> <l> <t> <r> <b>
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       fullscreen <pkg>
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       native_exit [focusPkg]
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       hide_freeform <pkg1> <pkg2> [cameraPkg]
 */
object AdbWindowTool {

    private const val WINDOWING_MODE_FULLSCREEN = 1
    private const val WINDOWING_MODE_PINNED = 2
    private const val WINDOWING_MODE_SPLIT_SCREEN_PRIMARY = 3
    private const val WINDOWING_MODE_SPLIT_SCREEN_SECONDARY = 4
    private const val WINDOWING_MODE_FREEFORM = 5
    private const val SPLIT_SCREEN_CREATE_MODE_TOP_OR_LEFT = 0
    private const val RESIZE_MODE_FORCE_RESIZEABLE = 3
    private const val RESIZE_MODE_FORCED = 1
    private const val RESIZE_MODE_USER = 2
    private const val TASK_POLL_TIMEOUT_MS = 2400L
    private const val TASK_POLL_STEP_MS = 150L
    private const val BOUNDS_TOLERANCE_PX = 80

    private data class TaskInfoCompat(
        val taskId: Int,
        val stackOrRootId: Int,
        val token: Any?,
        val windowingMode: String,
        val bounds: Rect?,
        val isVisible: Boolean
    )

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            println("ERR usage: split|resize|native_split|native_resize <pkg1> <l1> <t1> <r1> <b1> <pkg2> <l2> <t2> <r2> <b2> | native_dock|single <pkg> <l> <t> <r> <b> | fullscreen <pkg> | native_exit [focusPkg] | hide_freeform <pkg1> <pkg2> [cameraPkg]")
            return
        }
        val cmd = args[0]
        try {
            val iAtm = getActivityTaskManager()
                ?: run {
                    println("ERR IActivityTaskManager unavailable")
                    return
                }

            when (cmd) {
                "split", "resize" -> {
                    if (args.size < 11) {
                        println("ERR usage: $cmd <pkg1> <l1> <t1> <r1> <b1> <pkg2> <l2> <t2> <r2> <b2>")
                        return
                    }
                    val pkg1 = args[1]
                    val r1 = Rect(args[2].toInt(), args[3].toInt(), args[4].toInt(), args[5].toInt())
                    val pkg2 = args[6]
                    val r2 = Rect(args[7].toInt(), args[8].toInt(), args[9].toInt(), args[10].toInt())

                    val isLiveResize = cmd == "resize"
                    val waitMs = if (isLiveResize) 300L else TASK_POLL_TIMEOUT_MS
                    val info1 = waitForTaskInfo(iAtm, pkg1, waitMs)
                    val info2 = waitForTaskInfo(iAtm, pkg2, waitMs)

                    // Fast atomic path for Android 11+ (where setTaskWindowingMode / resizeStack were removed):
                    // WindowContainerTransaction with setBoundsChangeTransaction(token, rect) updates both
                    // task configuration bounds AND SurfaceControl position/crop atomically across H/V/swap/live resize.
                    val supportsLegacyMode = hasMethod(
                        iAtm.javaClass,
                        "setTaskWindowingMode",
                        arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
                    ) || hasMethod(
                        iAtm.javaClass,
                        "setTaskWindowingMode",
                        arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
                    )

                    val log1: String
                    val log2: String
                    if (!supportsLegacyMode && info1?.token != null && info2?.token != null) {
                        val rsz1 = forceResizeable(iAtm, info1.taskId)
                        val rsz2 = forceResizeable(iAtm, info2.taskId)
                        val wctRes = applyDualWindowContainerTransaction(
                            iAtm = iAtm,
                            first = Triple(info1.token, WINDOWING_MODE_FREEFORM, r1),
                            second = Triple(info2.token, WINDOWING_MODE_FREEFORM, r2),
                            reorderToFront = true
                        )
                        Thread.sleep(if (isLiveResize) 100 else 180)
                        log1 = "$pkg1#${info1.taskId} rsz=$rsz1 mode5=WCT:$wctRes"
                        log2 = "$pkg2#${info2.taskId} rsz=$rsz2 mode5=WCT:$wctRes"
                        if (wctRes != "OK") {
                            placeTaskInFreeform(iAtm, pkg1, r1, forceWindowingMode = !isLiveResize, waitTimeoutMs = 0L)
                            placeTaskInFreeform(iAtm, pkg2, r2, forceWindowingMode = !isLiveResize, waitTimeoutMs = 0L)
                        }
                    } else {
                        log1 = placeTaskInFreeform(iAtm, pkg1, r1, forceWindowingMode = !isLiveResize, waitTimeoutMs = 0L, preloaded = info1)
                        Thread.sleep(if (isLiveResize) 60 else 150)
                        log2 = placeTaskInFreeform(iAtm, pkg2, r2, forceWindowingMode = !isLiveResize, waitTimeoutMs = 0L, preloaded = info2)
                        Thread.sleep(if (isLiveResize) 80 else 180)
                    }

                    // Re-focus both freeform tasks so both remain visible side-by-side above Launcher/other apps
                    val info1BeforeFocus = findTaskInfo(iAtm, pkg1)
                    val info2BeforeFocus = findTaskInfo(iAtm, pkg2)
                    bringToFront(iAtm, info1BeforeFocus)
                    bringToFront(iAtm, info2BeforeFocus)
                    Thread.sleep(80)

                    val final1 = findTaskInfo(iAtm, pkg1)
                    val final2 = findTaskInfo(iAtm, pkg2)
                    val ok1 = isFreeformSatisfied(final1, r1)
                    val ok2 = isFreeformSatisfied(final2, r2)
                    val status = if (ok1 && ok2) {
                        if (isLiveResize) "OK_RESIZE" else "OK_SPLIT"
                    } else {
                        if (isLiveResize) "ERR_RESIZE" else "ERR_SPLIT"
                    }
                    println(status)
                    println("APP1: $log1 | ${describeTaskInfo(final1)}")
                    println("APP2: $log2 | ${describeTaskInfo(final2)}")
                }

                "native_dock" -> {
                    if (args.size < 6) {
                        println("ERR usage: native_dock <pkg> <l> <t> <r> <b>")
                        return
                    }
                    val pkg = args[1]
                    val r = Rect(args[2].toInt(), args[3].toInt(), args[4].toInt(), args[5].toInt())
                    if (!hasLegacySplitScreenApi(iAtm)) {
                        println("ERR_NATIVE_DOCK")
                        println("UNSUPPORTED: Android 12L/13+ removed legacy split-screen modes 3/4; use Freeform (mode 5)")
                        return
                    }
                    val found = waitForTaskInfo(iAtm, pkg, TASK_POLL_TIMEOUT_MS)
                    if (found == null) {
                        println("ERR_NATIVE_DOCK")
                        println("APP1: $pkg taskId=NOT_FOUND | bounds=?")
                        return
                    }
                    val rsz = forceResizeable(iAtm, found.taskId)
                    val dockRes = dockTaskInSplitScreenPrimary(iAtm, found, r, displayW = r.right, displayH = r.bottom)
                    Thread.sleep(180)
                    val after = findTaskInfo(iAtm, pkg)
                    val ok = after != null && isSplitScreenMode(after.windowingMode)
                    println(if (ok) "OK_NATIVE_DOCK" else "ERR_NATIVE_DOCK")
                    println("APP1: $pkg#${found.taskId} rsz=$rsz dock=$dockRes | ${describeTaskInfo(after)}")
                }

                "native_split", "native_resize" -> {
                    if (args.size < 11) {
                        println("ERR usage: $cmd <pkg1> <l1> <t1> <r1> <b1> <pkg2> <l2> <t2> <r2> <b2>")
                        return
                    }
                    val pkg1 = args[1]
                    val r1 = Rect(args[2].toInt(), args[3].toInt(), args[4].toInt(), args[5].toInt())
                    val pkg2 = args[6]
                    val r2 = Rect(args[7].toInt(), args[8].toInt(), args[9].toInt(), args[10].toInt())

                    val isLiveResize = cmd == "native_resize"
                    if (!hasLegacySplitScreenApi(iAtm)) {
                        println(if (isLiveResize) "ERR_NATIVE_RESIZE" else "ERR_NATIVE_SPLIT")
                        println("UNSUPPORTED: Android 12L/13+ removed legacy split-screen modes 3/4; use Freeform (mode 5)")
                        return
                    }
                    val waitMs = if (isLiveResize) 350L else TASK_POLL_TIMEOUT_MS
                    val info1 = waitForTaskInfo(iAtm, pkg1, waitMs)
                    val info2 = waitForTaskInfo(iAtm, pkg2, waitMs)

                    if (info1 == null || info2 == null) {
                        println(if (isLiveResize) "ERR_NATIVE_RESIZE" else "ERR_NATIVE_SPLIT")
                        println("APP1: ${if (info1 == null) "$pkg1 taskId=NOT_FOUND" else describeTaskInfo(info1)}")
                        println("APP2: ${if (info2 == null) "$pkg2 taskId=NOT_FOUND" else describeTaskInfo(info2)}")
                        return
                    }

                    val displayW = maxOf(r1.right, r2.right)
                    val displayH = maxOf(r1.bottom, r2.bottom)
                    val rsz1 = forceResizeable(iAtm, info1.taskId)
                    val rsz2 = forceResizeable(iAtm, info2.taskId)
                    val dockLog = if (!isLiveResize && !isSplitScreenMode(info1.windowingMode)) {
                        val res = dockTaskInSplitScreenPrimary(iAtm, info1, r1, displayW = displayW, displayH = displayH)
                        Thread.sleep(180)
                        res
                    } else {
                        "KEEP"
                    }

                    val refreshed2 = findTaskInfo(iAtm, pkg2) ?: info2
                    val secLog = if (!isLiveResize && refreshed2.windowingMode != "split-screen-secondary") {
                        val res = placeTaskInSplitScreenSecondary(iAtm, refreshed2, r2)
                        Thread.sleep(160)
                        res
                    } else {
                        "KEEP"
                    }

                    val resizeLog = resizeNativeDockedStack(
                        iAtm = iAtm,
                        primary = findTaskInfo(iAtm, pkg1) ?: info1,
                        secondary = findTaskInfo(iAtm, pkg2) ?: refreshed2,
                        r1 = r1,
                        r2 = r2
                    )
                    Thread.sleep(120)

                    val final1 = findTaskInfo(iAtm, pkg1)
                    val final2 = findTaskInfo(iAtm, pkg2)
                    bringToFront(iAtm, final1)
                    val final2Ready = final2 != null && (
                        isSplitScreenMode(final2.windowingMode) ||
                            isNonFullscreenBounds(final2.bounds, displayW, displayH)
                        )
                    if (final2Ready) {
                        bringToFront(iAtm, final2)
                    }
                    Thread.sleep(80)

                    val checked1 = findTaskInfo(iAtm, pkg1) ?: final1
                    val checked2 = findTaskInfo(iAtm, pkg2) ?: final2
                    val primarySplit = checked1 != null && isSplitScreenMode(checked1.windowingMode)
                    val secondaryReady = checked2 != null && (
                        isSplitScreenMode(checked2.windowingMode) ||
                            isNonFullscreenBounds(checked2.bounds, displayW, displayH)
                        )
                    val ok = if (isLiveResize) {
                        resizeLog.startsWith("OK") && primarySplit
                    } else {
                        primarySplit && secondaryReady
                    }

                    println(
                        if (ok) {
                            if (isLiveResize) "OK_NATIVE_RESIZE" else "OK_NATIVE_SPLIT"
                        } else {
                            if (isLiveResize) "ERR_NATIVE_RESIZE" else "ERR_NATIVE_SPLIT"
                        }
                    )
                    println("APP1: $pkg1#${info1.taskId} rsz=$rsz1 dock=$dockLog rszDock=$resizeLog | ${describeTaskInfo(checked1)}")
                    println("APP2: $pkg2#${info2.taskId} rsz=$rsz2 sec=$secLog | ${describeTaskInfo(checked2)}")
                }

                "single" -> {
                    if (args.size < 6) {
                        println("ERR usage: single <pkg> <l> <t> <r> <b>")
                        return
                    }
                    val pkg = args[1]
                    val r = Rect(args[2].toInt(), args[3].toInt(), args[4].toInt(), args[5].toInt())
                    val log = placeTaskInFreeform(iAtm, pkg, r, forceWindowingMode = true, waitTimeoutMs = TASK_POLL_TIMEOUT_MS)
                    val info = findTaskInfo(iAtm, pkg)
                    bringToFront(iAtm, info)
                    Thread.sleep(80)
                    val finalInfo = findTaskInfo(iAtm, pkg)
                    println(if (isFreeformSatisfied(finalInfo, r)) "OK_SINGLE" else "ERR_SINGLE")
                    println("APP1: $log | ${describeTaskInfo(finalInfo)}")
                }

                "pip" -> {
                    if (args.size < 2) {
                        println("ERR usage: pip <pkg>")
                        return
                    }
                    val pkg = args[1]
                    val found = waitForTaskInfo(iAtm, pkg, 1200L)
                    if (found == null) {
                        println("ERR_PIP $pkg taskId=NOT_FOUND")
                        return
                    }
                    val pipRes = invokeBySignature(
                        iAtm,
                        "setTaskWindowingMode",
                        listOf(
                            arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!),
                            arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
                        ),
                        listOf(
                            arrayOf<Any>(found.taskId, WINDOWING_MODE_PINNED, true),
                            arrayOf<Any>(found.taskId, WINDOWING_MODE_PINNED)
                        )
                    )
                    Thread.sleep(120)
                    val after = findTaskInfo(iAtm, pkg)
                    val ok = after?.windowingMode == "pinned"
                    println(if (ok) "OK_PIP" else "ERR_PIP")
                    println("APP1: $pkg#${found.taskId} mode2=$pipRes | ${describeTaskInfo(after)}")
                }

                "native_exit" -> {
                    val focusPkg = args.getOrNull(1)?.takeIf { it.isNotBlank() }
                    val dismissLog = dismissAllNativeSplitStacks(iAtm, focusPkg)
                    Thread.sleep(160)

                    var focusLog = "no_focus"
                    if (focusPkg != null) {
                        val focusInfo = findTaskInfo(iAtm, focusPkg)
                        if (focusInfo != null) {
                            if (focusInfo.windowingMode != "fullscreen") {
                                val (modeRes, _) = switchWindowingMode(
                                    iAtm = iAtm,
                                    info = focusInfo,
                                    targetMode = WINDOWING_MODE_FULLSCREEN,
                                    boundsToApply = Rect(),
                                    reorderToFront = true
                                )
                                focusLog = "$focusPkg#${focusInfo.taskId}:$modeRes"
                            } else {
                                focusLog = "$focusPkg#${focusInfo.taskId}:already_full"
                            }
                            bringToFront(iAtm, findTaskInfo(iAtm, focusPkg) ?: focusInfo)
                        } else {
                            focusLog = "$focusPkg:not_found"
                        }
                        Thread.sleep(80)
                    }

                    val remainingSplit = getAllStacks(iAtm).count { isSplitScreenMode(extractWindowingMode(it)) }
                    println(if (remainingSplit == 0) "OK_NATIVE_EXIT" else "ERR_NATIVE_EXIT")
                    println("EXIT: $dismissLog | focus=$focusLog | remainingSplit=$remainingSplit")
                }

                "hide_freeform" -> {
                    if (args.size < 3) {
                        println("ERR usage: hide_freeform <pkg1> <pkg2> [cameraPkg]")
                        return
                    }
                    val pkg1 = args[1]
                    val pkg2 = args[2]
                    val cameraPkg = args.getOrNull(3)?.takeIf { it.isNotBlank() }
                    val logs = mutableListOf<String>()
                    for (pkg in listOf(pkg1, pkg2)) {
                        val info = findTaskInfo(iAtm, pkg)
                        if (info != null && info.windowingMode == "freeform") {
                            val (modeRes, _) = switchWindowingMode(
                                iAtm = iAtm,
                                info = info,
                                targetMode = WINDOWING_MODE_FULLSCREEN,
                                boundsToApply = Rect(),
                                reorderToFront = false
                            )
                            logs.add("$pkg#${info.taskId}:$modeRes")
                        } else if (info != null) {
                            logs.add("$pkg#${info.taskId}:${info.windowingMode}")
                        }
                    }
                    Thread.sleep(100)
                    if (cameraPkg != null) {
                        val camInfo = findTaskInfo(iAtm, cameraPkg)
                        if (camInfo != null) {
                            if (camInfo.windowingMode != "fullscreen") {
                                switchWindowingMode(
                                    iAtm = iAtm,
                                    info = camInfo,
                                    targetMode = WINDOWING_MODE_FULLSCREEN,
                                    boundsToApply = Rect(),
                                    reorderToFront = true
                                )
                            }
                            bringToFront(iAtm, findTaskInfo(iAtm, cameraPkg) ?: camInfo)
                            logs.add("cam=$cameraPkg#${camInfo.taskId}")
                        }
                    }
                    val remainingFreeform = listOf(pkg1, pkg2).count {
                        findTaskInfo(iAtm, it)?.windowingMode == "freeform"
                    }
                    println(if (remainingFreeform == 0) "OK_HIDE_FREEFORM" else "ERR_HIDE_FREEFORM")
                    println("HIDE: ${logs.joinToString(" ")} | remainingFreeform=$remainingFreeform")
                }

                "fullscreen" -> {
                    if (args.size < 2) {
                        println("ERR usage: fullscreen <pkg>")
                        return
                    }
                    val pkg = args[1]
                    val found = findTaskInfo(iAtm, pkg)
                    if (found == null) {
                        println("ERR_FULLSCREEN $pkg taskId=NOT_FOUND")
                        return
                    }
                    val anySplit = getAllStacks(iAtm).any { isSplitScreenMode(extractWindowingMode(it)) }
                    if (anySplit || isSplitScreenMode(found.windowingMode)) {
                        dismissAllNativeSplitStacks(iAtm, pkg)
                        Thread.sleep(140)
                    }
                    val refreshed = findTaskInfo(iAtm, pkg) ?: found
                    val (modeRes, usedWct) = switchWindowingMode(
                        iAtm = iAtm,
                        info = refreshed,
                        targetMode = WINDOWING_MODE_FULLSCREEN,
                        boundsToApply = Rect(),
                        reorderToFront = true
                    )
                    if (usedWct) {
                        Thread.sleep(100)
                    }
                    val after = findTaskInfo(iAtm, pkg)
                    bringToFront(iAtm, after ?: refreshed)
                    val ok = after != null && after.windowingMode == "fullscreen"
                    println(if (ok) "OK_FULLSCREEN" else "ERR_FULLSCREEN")
                    println("APP1: $pkg#${found.taskId} mode1=$modeRes | ${describeTaskInfo(after)}")
                }

                else -> println("ERR unknown cmd: $cmd")
            }
        } catch (t: Throwable) {
            val root = (t as? InvocationTargetException)?.targetException ?: t
            println("ERR ${root.javaClass.simpleName}: ${root.message}")
        }
    }

    private fun getActivityTaskManager(): Any? {
        runCatching {
            val cls = Class.forName("android.app.ActivityTaskManager")
            cls.getMethod("getService").invoke(null)?.let { return it }
        }
        runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "activity_task")
            if (binder != null) {
                val stub = Class.forName("android.app.IActivityTaskManager\$Stub")
                stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)?.let { return it }
            }
        }
        return null
    }

    private fun waitForTaskInfo(iAtm: Any, pkg: String, timeoutMs: Long): TaskInfoCompat? {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        while (true) {
            findTaskInfo(iAtm, pkg)?.let { return it }
            if (System.currentTimeMillis() >= deadline) return null
            Thread.sleep(TASK_POLL_STEP_MS)
        }
    }

    private fun forceResizeable(iAtm: Any, taskId: Int): String = invokeBySignature(
        iAtm,
        "setTaskResizeable",
        listOf(arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)),
        listOf(arrayOf<Any>(taskId, RESIZE_MODE_FORCE_RESIZEABLE))
    )

    private fun placeTaskInFreeform(
        iAtm: Any,
        pkg: String,
        rect: Rect,
        forceWindowingMode: Boolean = true,
        waitTimeoutMs: Long = TASK_POLL_TIMEOUT_MS,
        preloaded: TaskInfoCompat? = null
    ): String {
        val found = preloaded ?: waitForTaskInfo(iAtm, pkg, waitTimeoutMs)
            ?: return "$pkg taskId=NOT_FOUND"
        val taskId = found.taskId
        val parts = mutableListOf("$pkg#$taskId")

        // 1. Force task resizeable
        parts.add("rsz=${forceResizeable(iAtm, taskId)}")

        // 2. Switch task's stack/rootTask to FREEFORM (5) via Android 10 API or Android 11+ WCT
        val needModeSwitch = forceWindowingMode || found.windowingMode != "freeform"
        var usedAtomicWctBounds = false
        if (needModeSwitch) {
            val (modeRes, usedWct) = switchWindowingMode(
                iAtm = iAtm,
                info = found,
                targetMode = WINDOWING_MODE_FREEFORM,
                boundsToApply = rect,
                reorderToFront = true
            )
            parts.add("mode5=$modeRes")
            usedAtomicWctBounds = usedWct && modeRes == "WCT_OK"
            if (usedWct || modeRes == "OK") {
                Thread.sleep(140)
            }
        } else {
            parts.add("mode5=KEEP")
        }

        if (usedAtomicWctBounds) {
            return parts.joinToString(" ")
        }

        // 3. Re-query stack/rootTask (setTaskWindowingMode may have moved the task into a new freeform stack)
        val updated = findTaskInfo(iAtm, pkg) ?: found
        val stackId = updated.stackOrRootId
        val currentTaskId = updated.taskId

        // 4. Resize stack (AOSP Android 10 6-arg signature with allowResizeInDockedMode=true, preserveWindows=true)
        if (stackId > 0) {
            val stRes = invokeBySignature(
                iAtm,
                "resizeStack",
                listOf(
                    arrayOf<Class<*>>(
                        Int::class.javaPrimitiveType!!,
                        Rect::class.java,
                        Boolean::class.javaPrimitiveType!!,
                        Boolean::class.javaPrimitiveType!!,
                        Boolean::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!
                    ),
                    arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Rect::class.java)
                ),
                listOf(
                    arrayOf<Any>(stackId, rect, true, true, false, -1),
                    arrayOf<Any>(stackId, rect)
                )
            )
            if (stRes != "no_method") {
                parts.add("stack#$stackId=$stRes")
            } else {
                parts.add("root#$stackId=skip")
            }
        }

        // 5. Resize task itself: prefer RESIZE_MODE_USER (2) so Android 12/13 updates SurfaceControl position too
        val tkRes = invokeBySignature(
            iAtm,
            "resizeTask",
            listOf(
                arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Rect::class.java, Int::class.javaPrimitiveType!!),
                arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Rect::class.java, Int::class.javaPrimitiveType!!),
                arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Rect::class.java)
            ),
            listOf(
                arrayOf<Any>(currentTaskId, rect, RESIZE_MODE_USER),
                arrayOf<Any>(currentTaskId, rect, RESIZE_MODE_FORCED),
                arrayOf<Any>(currentTaskId, rect)
            )
        )
        parts.add("task=$tkRes")

        return parts.joinToString(" ")
    }

    /**
     * Switches a task's windowing mode using `setTaskWindowingMode` (Android 10 / OEMs)
     * with fallback to `WindowContainerTransaction` via `getWindowOrganizerController()` (Android 11+).
     * Returns Pair(statusText, usedWct).
     */
    private fun switchWindowingMode(
        iAtm: Any,
        info: TaskInfoCompat,
        targetMode: Int,
        boundsToApply: Rect?,
        reorderToFront: Boolean
    ): Pair<String, Boolean> {
        val legacyRes = invokeBySignature(
            iAtm,
            "setTaskWindowingMode",
            listOf(
                arrayOf<Class<*>>(
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!
                ),
                arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
            ),
            listOf(
                arrayOf<Any>(info.taskId, targetMode, true),
                arrayOf<Any>(info.taskId, targetMode)
            )
        )
        if (legacyRes == "OK") {
            return "OK" to false
        }

        val token = info.token ?: return legacyRes to false
        val wctRes = applyWindowContainerTransaction(
            iAtm = iAtm,
            token = token,
            windowingMode = targetMode,
            bounds = boundsToApply,
            reorderToFront = reorderToFront
        )
        return if (wctRes == "OK") "WCT_OK" to true else "$legacyRes/$wctRes" to true
    }

    private fun applyDualWindowContainerTransaction(
        iAtm: Any,
        first: Triple<Any, Int, Rect>,
        second: Triple<Any, Int, Rect>,
        reorderToFront: Boolean
    ): String {
        return try {
            val woc = iAtm.javaClass.getMethod("getWindowOrganizerController").invoke(iAtm)
                ?: return "no_woc"
            val wctCls = Class.forName("android.window.WindowContainerTransaction")
            val tokCls = Class.forName("android.window.WindowContainerToken")
            val wct = wctCls.getDeclaredConstructor().newInstance()
            val setWm = wctCls.getMethod("setWindowingMode", tokCls, Int::class.javaPrimitiveType!!)
            val setBounds = wctCls.getMethod("setBounds", tokCls, Rect::class.java)
            val setBct = runCatching {
                wctCls.getMethod("setBoundsChangeTransaction", tokCls, Rect::class.java)
            }.getOrNull()
            val reorder = if (reorderToFront) {
                runCatching {
                    wctCls.getMethod("reorder", tokCls, Boolean::class.javaPrimitiveType!!)
                }.getOrNull()
            } else null

            for ((token, wmMode, rect) in listOf(first, second)) {
                setWm.invoke(wct, token, wmMode)
                setBounds.invoke(wct, token, rect)
                setBct?.invoke(wct, token, rect)
                reorder?.invoke(wct, token, true)
            }

            woc.javaClass.getMethod("applyTransaction", wctCls).invoke(woc, wct)
            "OK"
        } catch (t: Throwable) {
            val root = (t as? InvocationTargetException)?.targetException ?: t
            "wct_${root.javaClass.simpleName}:${root.message?.take(48)}"
        }
    }

    private fun applyWindowContainerTransaction(
        iAtm: Any,
        token: Any,
        windowingMode: Int? = null,
        bounds: Rect? = null,
        reorderToFront: Boolean = false
    ): String {
        return try {
            val woc = iAtm.javaClass.getMethod("getWindowOrganizerController").invoke(iAtm)
                ?: return "no_woc"
            val wctCls = Class.forName("android.window.WindowContainerTransaction")
            val tokCls = Class.forName("android.window.WindowContainerToken")
            val wct = wctCls.getDeclaredConstructor().newInstance()

            if (windowingMode != null) {
                wctCls.getMethod("setWindowingMode", tokCls, Int::class.javaPrimitiveType!!)
                    .invoke(wct, token, windowingMode)
            }
            if (bounds != null) {
                wctCls.getMethod("setBounds", tokCls, Rect::class.java)
                    .invoke(wct, token, bounds)
                runCatching {
                    wctCls.getMethod("setBoundsChangeTransaction", tokCls, Rect::class.java)
                        .invoke(wct, token, bounds)
                }
            }
            if (reorderToFront) {
                runCatching {
                    wctCls.getMethod("reorder", tokCls, Boolean::class.javaPrimitiveType!!)
                        .invoke(wct, token, true)
                }
            }

            woc.javaClass.getMethod("applyTransaction", wctCls).invoke(woc, wct)
            "OK"
        } catch (t: Throwable) {
            val root = (t as? InvocationTargetException)?.targetException ?: t
            "wct_${root.javaClass.simpleName}:${root.message?.take(48)}"
        }
    }

    private fun bringToFront(iAtm: Any, info: TaskInfoCompat?) {
        if (info == null) return
        invokeQuietly(iAtm, "setFocusedTask", arrayOf(Int::class.javaPrimitiveType!!), arrayOf(info.taskId))
        if (info.stackOrRootId > 0) {
            invokeQuietly(iAtm, "setFocusedRootTask", arrayOf(Int::class.javaPrimitiveType!!), arrayOf(info.stackOrRootId))
        }
    }

    private fun getAllStacks(iAtm: Any): List<Any> {
        val raw = runCatching {
            iAtm.javaClass.getMethod("getAllStackInfos").invoke(iAtm)
        }.getOrNull() ?: runCatching {
            iAtm.javaClass.getMethod("getAllRootTaskInfos").invoke(iAtm)
        }.getOrNull() ?: return emptyList()
        return when (raw) {
            is List<*> -> raw.filterNotNull()
            is Array<*> -> raw.filterNotNull()
            else -> emptyList()
        }
    }

    private fun matchesPackage(raw: String?, pkg: String): Boolean {
        if (raw.isNullOrBlank()) return false
        return raw == pkg ||
            raw.startsWith("$pkg/") ||
            raw.contains("{$pkg/") ||
            raw.contains(" $pkg/")
    }

    private fun extractWindowingMode(stack: Any): String {
        val cfg = readField(stack, "configuration")?.toString().orEmpty()
        return Regex("""mWindowingMode=([a-z-]+)""").find(cfg)?.groupValues?.get(1) ?: "?"
    }

    private fun findTaskInfo(iAtm: Any, pkg: String): TaskInfoCompat? {
        val stacks = getAllStacks(iAtm)
        var fallbackMatch: TaskInfoCompat? = null
        for (stack in stacks) {
            val stackOrRootId = readIntField(stack, "stackId") ?: readIntField(stack, "taskId") ?: -1
            val taskIds = readField(stack, "taskIds") as? IntArray
                ?: readField(stack, "childTaskIds") as? IntArray
            val taskNames = readField(stack, "taskNames") as? Array<*>
                ?: readField(stack, "childTaskNames") as? Array<*>
            val token = readField(stack, "token")
            val bounds = readField(stack, "bounds") as? Rect
            val isVisible = (readField(stack, "visible") as? Boolean)
                ?: (readField(stack, "isVisible") as? Boolean)
                ?: false
            val wm = extractWindowingMode(stack)

            var matchedTaskId: Int? = null
            if (taskIds != null && taskNames != null) {
                val n = minOf(taskIds.size, taskNames.size)
                for (i in 0 until n) {
                    if (matchesPackage(taskNames[i]?.toString(), pkg)) {
                        matchedTaskId = taskIds[i]
                    }
                }
            }
            if (matchedTaskId == null) {
                val topAct = readField(stack, "topActivity")?.toString()
                val baseAct = readField(stack, "baseActivity")?.toString()
                if (matchesPackage(topAct, pkg) || matchesPackage(baseAct, pkg)) {
                    matchedTaskId = if (taskIds != null && taskIds.isNotEmpty()) {
                        taskIds.last()
                    } else if (stackOrRootId > 0) {
                        stackOrRootId
                    } else {
                        null
                    }
                }
            }

            if (matchedTaskId != null) {
                val info = TaskInfoCompat(
                    taskId = matchedTaskId,
                    stackOrRootId = stackOrRootId,
                    token = token,
                    windowingMode = wm,
                    bounds = bounds?.let { Rect(it) },
                    isVisible = isVisible
                )
                if (isVisible) return info
                if (fallbackMatch == null) fallbackMatch = info
            }
        }
        return fallbackMatch
    }

    private fun dockTaskInSplitScreenPrimary(
        iAtm: Any,
        info: TaskInfoCompat,
        initialBounds: Rect,
        displayW: Int = initialBounds.right,
        displayH: Int = initialBounds.bottom
    ): String {
        val fullSpanBounds = Rect(0, 0, displayW, displayH)
        val android10Sig = arrayOf<Class<*>>(
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Rect::class.java,
            Boolean::class.javaPrimitiveType!!
        )
        val android11Sig = arrayOf<Class<*>>(
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!
        )

        // Try null bounds first so Android 10 SystemUI computes valid system-inset docked bounds,
        // then full-span bounds, then requested bounds, then Android 11 2-arg signature.
        val primaryRes = invokeBySignatureNullable(
            iAtm,
            "setTaskWindowingModeSplitScreenPrimary",
            listOf(android10Sig, android10Sig, android10Sig, android11Sig),
            listOf(
                arrayOf<Any?>(info.taskId, SPLIT_SCREEN_CREATE_MODE_TOP_OR_LEFT, true, false, null, false),
                arrayOf<Any?>(info.taskId, SPLIT_SCREEN_CREATE_MODE_TOP_OR_LEFT, true, false, fullSpanBounds, false),
                arrayOf<Any?>(info.taskId, SPLIT_SCREEN_CREATE_MODE_TOP_OR_LEFT, true, false, initialBounds, false),
                arrayOf<Any?>(info.taskId, true)
            )
        )
        if (primaryRes == "OK") return "OK"

        val (wmNullRes, _) = switchWindowingMode(
            iAtm = iAtm,
            info = info,
            targetMode = WINDOWING_MODE_SPLIT_SCREEN_PRIMARY,
            boundsToApply = null,
            reorderToFront = true
        )
        if (wmNullRes == "OK" || wmNullRes == "WCT_OK") return wmNullRes

        val (wmRes, _) = switchWindowingMode(
            iAtm = iAtm,
            info = info,
            targetMode = WINDOWING_MODE_SPLIT_SCREEN_PRIMARY,
            boundsToApply = initialBounds,
            reorderToFront = true
        )
        return if (wmRes == "OK" || wmRes == "WCT_OK") wmRes else "$primaryRes/$wmNullRes/$wmRes"
    }

    private fun placeTaskInSplitScreenSecondary(iAtm: Any, info: TaskInfoCompat, bounds: Rect): String {
        val (wmNullRes, _) = switchWindowingMode(
            iAtm = iAtm,
            info = info,
            targetMode = WINDOWING_MODE_SPLIT_SCREEN_SECONDARY,
            boundsToApply = null,
            reorderToFront = true
        )
        if (wmNullRes == "OK" || wmNullRes == "WCT_OK") return wmNullRes

        val (wmRes, _) = switchWindowingMode(
            iAtm = iAtm,
            info = info,
            targetMode = WINDOWING_MODE_SPLIT_SCREEN_SECONDARY,
            boundsToApply = bounds,
            reorderToFront = true
        )
        if (wmRes == "OK" || wmRes == "WCT_OK") return wmRes

        // Fallback: if a split-screen-secondary stack already exists, move this task into it
        val secStackId = getAllStacks(iAtm).firstOrNull {
            extractWindowingMode(it) == "split-screen-secondary"
        }?.let { readIntField(it, "stackId") ?: readIntField(it, "taskId") }
        if (secStackId != null && secStackId > 0) {
            val moveRes = invokeBySignature(
                iAtm,
                "moveTaskToStack",
                listOf(
                    arrayOf<Class<*>>(
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                        Boolean::class.javaPrimitiveType!!
                    )
                ),
                listOf(arrayOf<Any>(info.taskId, secStackId, true))
            )
            if (moveRes == "OK") return "MOVE_OK"
            return "$wmNullRes/$wmRes/move:$moveRes"
        }
        return "$wmNullRes/$wmRes"
    }

    private fun resizeNativeDockedStack(
        iAtm: Any,
        primary: TaskInfoCompat,
        secondary: TaskInfoCompat,
        r1: Rect,
        r2: Rect
    ): String {
        val dockSig = arrayOf<Class<*>>(
            Rect::class.java,
            Rect::class.java,
            Rect::class.java,
            Rect::class.java,
            Rect::class.java
        )
        val isHorizontal = r2.left >= r1.right - BOUNDS_TOLERANCE_PX && r1.width() > 0 && r2.width() > 0
        val displayW = maxOf(r1.right, r2.right)
        val displayH = maxOf(r1.bottom, r2.bottom)
        val fullSpanR1 = if (isHorizontal) Rect(0, 0, r1.right, displayH) else Rect(0, 0, displayW, r1.bottom)

        val dockedRes = invokeBySignatureNullable(
            iAtm,
            "resizeDockedStack",
            listOf(dockSig, dockSig),
            listOf(
                arrayOf<Any?>(r1, null, null, null, null),
                arrayOf<Any?>(fullSpanR1, null, null, null, null)
            )
        )
        if (dockedRes == "OK") return "OK"

        // Fallback to resizeStack on primary/secondary stacks
        var anyOk = false
        if (primary.stackOrRootId > 0) {
            val s1 = invokeBySignature(
                iAtm,
                "resizeStack",
                listOf(
                    arrayOf<Class<*>>(
                        Int::class.javaPrimitiveType!!,
                        Rect::class.java,
                        Boolean::class.javaPrimitiveType!!,
                        Boolean::class.javaPrimitiveType!!,
                        Boolean::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!
                    ),
                    arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Rect::class.java)
                ),
                listOf(
                    arrayOf<Any>(primary.stackOrRootId, r1, true, true, false, -1),
                    arrayOf<Any>(primary.stackOrRootId, r1)
                )
            )
            if (s1 == "OK") anyOk = true
        }
        if (secondary.stackOrRootId > 0 && secondary.stackOrRootId != primary.stackOrRootId) {
            val s2 = invokeBySignature(
                iAtm,
                "resizeStack",
                listOf(
                    arrayOf<Class<*>>(
                        Int::class.javaPrimitiveType!!,
                        Rect::class.java,
                        Boolean::class.javaPrimitiveType!!,
                        Boolean::class.javaPrimitiveType!!,
                        Boolean::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!
                    ),
                    arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Rect::class.java)
                ),
                listOf(
                    arrayOf<Any>(secondary.stackOrRootId, r2, true, true, false, -1),
                    arrayOf<Any>(secondary.stackOrRootId, r2)
                )
            )
            if (s2 == "OK") anyOk = true
        }
        if (anyOk) return "OK"

        // Fallback (Android 10 / DiLink 3.0): shell `am stack resize <stackId> <l> <t> <r> <b>`
        var shellOk = false
        if (primary.stackOrRootId > 0) {
            if (runShellCommand("am stack resize ${primary.stackOrRootId} ${r1.left} ${r1.top} ${r1.right} ${r1.bottom}")) {
                shellOk = true
            }
        }
        if (secondary.stackOrRootId > 0 && secondary.stackOrRootId != primary.stackOrRootId) {
            if (runShellCommand("am stack resize ${secondary.stackOrRootId} ${r2.left} ${r2.top} ${r2.right} ${r2.bottom}")) {
                shellOk = true
            }
        }
        return if (shellOk) "OK_AM_STACK_RESIZE" else dockedRes
    }

    private fun runShellCommand(cmd: String, timeoutMs: Long = 5_000L): Boolean {
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val outReader = Thread {
                runCatching { outBuf.append(proc.inputStream.bufferedReader().readText()) }
            }.apply { isDaemon = true; start() }
            val errReader = Thread {
                runCatching { errBuf.append(proc.errorStream.bufferedReader().readText()) }
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return false
            }
            outReader.join(500L)
            errReader.join(500L)
            val out = outBuf.toString()
            val err = errBuf.toString()
            val exit = proc.exitValue()
            exit == 0 && !out.contains("Exception") && !err.contains("Exception") && !err.contains("Error")
        }.getOrDefault(false)
    }

    private fun isSplitScreenMode(windowingMode: String?): Boolean {
        if (windowingMode.isNullOrBlank()) return false
        return windowingMode.startsWith("split-screen") || windowingMode == "multi-window"
    }

    private fun isNonFullscreenBounds(bounds: Rect?, displayW: Int, displayH: Int): Boolean {
        if (bounds == null || bounds.isEmpty) return false
        return bounds.width() < displayW - BOUNDS_TOLERANCE_PX ||
            bounds.height() < displayH - BOUNDS_TOLERANCE_PX
    }

    private fun isFreeformSatisfied(info: TaskInfoCompat?, target: Rect): Boolean {
        if (info == null) return false
        if (info.windowingMode != "freeform") return false
        val actual = info.bounds ?: return false
        if (actual.isEmpty) return false
        return abs(actual.left - target.left) <= BOUNDS_TOLERANCE_PX &&
            abs(actual.top - target.top) <= BOUNDS_TOLERANCE_PX &&
            abs(actual.right - target.right) <= BOUNDS_TOLERANCE_PX &&
            abs(actual.bottom - target.bottom) <= BOUNDS_TOLERANCE_PX
    }

    private fun describeTaskInfo(info: TaskInfoCompat?): String {
        if (info == null) return "bounds=?"
        val boundsStr = info.bounds?.toString() ?: "?"
        return "stack#${info.stackOrRootId} mode=${info.windowingMode} bounds=$boundsStr"
    }

    private fun dismissAllNativeSplitStacks(iAtm: Any, focusPkg: String?): String {
        val parts = mutableListOf<String>()
        val focusInfo = focusPkg?.let { findTaskInfo(iAtm, it) }
        val toTop = when (focusInfo?.windowingMode) {
            "split-screen-secondary" -> false
            else -> true
        }

        val dismissRes = invokeBySignature(
            iAtm,
            "dismissSplitScreenMode",
            listOf(
                arrayOf<Class<*>>(Boolean::class.javaPrimitiveType!!),
                emptyArray()
            ),
            listOf(
                arrayOf<Any>(toTop),
                emptyArray()
            )
        )
        parts.add("dismiss($toTop)=$dismissRes")
        Thread.sleep(120)

        // Fallback: explicitly move any remaining split-screen tasks to FULLSCREEN
        val remaining = getAllStacks(iAtm).filter { isSplitScreenMode(extractWindowingMode(it)) }
        if (remaining.isNotEmpty()) {
            // Try shell dismiss/toggle first on some DiLink builds
            for (stack in remaining) {
                val stackId = readIntField(stack, "stackId") ?: readIntField(stack, "taskId") ?: -1
                val taskIds = (readField(stack, "taskIds") as? IntArray)
                    ?: (readField(stack, "childTaskIds") as? IntArray)
                val targetTaskId = taskIds?.lastOrNull() ?: stackId
                if (targetTaskId > 0) {
                    val info = TaskInfoCompat(
                        taskId = targetTaskId,
                        stackOrRootId = stackId,
                        token = readField(stack, "token"),
                        windowingMode = extractWindowingMode(stack),
                        bounds = (readField(stack, "bounds") as? Rect)?.let { Rect(it) },
                        isVisible = true
                    )
                    val (wmRes, _) = switchWindowingMode(
                        iAtm = iAtm,
                        info = info,
                        targetMode = WINDOWING_MODE_FULLSCREEN,
                        boundsToApply = Rect(),
                        reorderToFront = (focusPkg != null && focusInfo?.taskId == targetTaskId)
                    )
                    parts.add("task#$targetTaskId:$wmRes")
                }
            }
            // Retry with opposite toTop in case primary/secondary ordering was inverted on vendor ROM
            if (getAllStacks(iAtm).any { isSplitScreenMode(extractWindowingMode(it)) }) {
                val retryRes = invokeBySignature(
                    iAtm,
                    "dismissSplitScreenMode",
                    listOf(arrayOf<Class<*>>(Boolean::class.javaPrimitiveType!!)),
                    listOf(arrayOf<Any>(!toTop))
                )
                parts.add("dismiss(${!toTop})=$retryRes")
            }
        }
        return parts.joinToString(" ")
    }

    private fun readField(obj: Any, name: String): Any? = runCatching {
        val f = obj.javaClass.getField(name)
        f.get(obj)
    }.getOrNull()

    private fun readIntField(obj: Any, name: String): Int? = readField(obj, name) as? Int

    private fun invokeQuietly(target: Any, methodName: String, sig: Array<Class<*>>, args: Array<Any>) {
        runCatching {
            val m = findMethod(target.javaClass, methodName, sig) ?: return
            m.invoke(target, *args)
        }
    }

    private fun invokeBySignature(
        target: Any,
        methodName: String,
        signatures: List<Array<Class<*>>>,
        argLists: List<Array<Any>>
    ): String {
        var lastErr = "no_method"
        for (i in signatures.indices) {
            val m = findMethod(target.javaClass, methodName, signatures[i]) ?: continue
            try {
                val ret = m.invoke(target, *argLists[i])
                if (ret is Boolean && !ret) {
                    lastErr = "returned_false"
                    continue
                }
                return "OK"
            } catch (t: Throwable) {
                val root = (t as? InvocationTargetException)?.targetException ?: t
                lastErr = "${root.javaClass.simpleName}:${root.message?.take(48)}"
            }
        }
        return lastErr
    }

    private fun invokeBySignatureNullable(
        target: Any,
        methodName: String,
        signatures: List<Array<Class<*>>>,
        argLists: List<Array<Any?>>
    ): String {
        var lastErr = "no_method"
        for (i in signatures.indices) {
            val m = findMethod(target.javaClass, methodName, signatures[i]) ?: continue
            try {
                val ret = m.invoke(target, *argLists[i])
                if (ret is Boolean && !ret) {
                    lastErr = "returned_false"
                    continue
                }
                return "OK"
            } catch (t: Throwable) {
                val root = (t as? InvocationTargetException)?.targetException ?: t
                lastErr = "${root.javaClass.simpleName}:${root.message?.take(48)}"
            }
        }
        return lastErr
    }

    private fun hasLegacySplitScreenApi(iAtm: Any): Boolean {
        val hasPrimary6 = hasMethod(
            iAtm.javaClass,
            "setTaskWindowingModeSplitScreenPrimary",
            arrayOf(
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Rect::class.java,
                Boolean::class.javaPrimitiveType!!
            )
        )
        val hasSetMode = hasMethod(
            iAtm.javaClass,
            "setTaskWindowingMode",
            arrayOf(
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!
            )
        ) || hasMethod(
            iAtm.javaClass,
            "setTaskWindowingMode",
            arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
        )
        return hasPrimary6 || hasSetMode
    }

    private fun hasMethod(cls: Class<*>, name: String, sig: Array<Class<*>>): Boolean =
        findMethod(cls, name, sig) != null

    private fun findMethod(cls: Class<*>, name: String, sig: Array<Class<*>>): Method? {
        return cls.methods.firstOrNull { m ->
            m.name == name && m.parameterTypes.contentEquals(sig)
        }
    }
}
