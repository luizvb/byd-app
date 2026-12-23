package br.com.songplus.companion.split

import android.graphics.Rect
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Lightweight standalone shell utility invoked via `app_process /system/bin` over the
 * user-authorized local ADB shell (`uid=2000`).
 *
 * Uses the head unit's own boot-classpath `IActivityTaskManager` proxy to switch two running
 * tasks to Android 10 Freeform (`windowingMode = 5`) and apply exact custom-ratio bounds
 * (`resizeStack` + `resizeTask`), which avoids both:
 *  - BYD DiLink 3.0 ignoring `--windowingMode 5` on `am start`
 *  - BYD SystemUI dismissing native Split-Screen when resized away from 50/50.
 *
 * Usage:
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       split <pkg1> <l1> <t1> <r1> <b1> <pkg2> <l2> <t2> <r2> <b2>
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       resize <pkg1> <l1> <t1> <r1> <b1> <pkg2> <l2> <t2> <r2> <b2>
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       single <pkg> <l> <t> <r> <b>
 *   app_process /system/bin br.com.songplus.companion.split.AdbWindowTool \
 *       fullscreen <pkg>
 */
object AdbWindowTool {

    private const val WINDOWING_MODE_FULLSCREEN = 1
    private const val WINDOWING_MODE_FREEFORM = 5
    private const val RESIZE_MODE_FORCE_RESIZEABLE = 3
    private const val RESIZE_MODE_FORCED = 1

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            println("ERR usage: split|resize <pkg1> <l1> <t1> <r1> <b1> <pkg2> <l2> <t2> <r2> <b2> | single <pkg> <l> <t> <r> <b> | fullscreen <pkg>")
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
                    val log1 = placeTaskInFreeform(iAtm, pkg1, r1, forceWindowingMode = !isLiveResize)
                    Thread.sleep(if (isLiveResize) 60 else 150)
                    val log2 = placeTaskInFreeform(iAtm, pkg2, r2, forceWindowingMode = !isLiveResize)
                    Thread.sleep(if (isLiveResize) 60 else 150)

                    // Re-focus both freeform tasks so both remain visible side-by-side
                    val t1 = findTaskAndStack(iAtm, pkg1)?.first
                    val t2 = findTaskAndStack(iAtm, pkg2)?.first
                    if (t1 != null) invokeQuietly(iAtm, "setFocusedTask", arrayOf(Int::class.javaPrimitiveType!!), arrayOf(t1))
                    if (t2 != null) invokeQuietly(iAtm, "setFocusedTask", arrayOf(Int::class.javaPrimitiveType!!), arrayOf(t2))

                    val b1 = describeStackBounds(iAtm, pkg1)
                    val b2 = describeStackBounds(iAtm, pkg2)
                    println(if (isLiveResize) "OK_RESIZE" else "OK_SPLIT")
                    println("APP1: $log1 | $b1")
                    println("APP2: $log2 | $b2")
                }

                "single" -> {
                    if (args.size < 6) {
                        println("ERR usage: single <pkg> <l> <t> <r> <b>")
                        return
                    }
                    val pkg = args[1]
                    val r = Rect(args[2].toInt(), args[3].toInt(), args[4].toInt(), args[5].toInt())
                    val log = placeTaskInFreeform(iAtm, pkg, r, forceWindowingMode = true)
                    val t = findTaskAndStack(iAtm, pkg)?.first
                    if (t != null) invokeQuietly(iAtm, "setFocusedTask", arrayOf(Int::class.javaPrimitiveType!!), arrayOf(t))
                    val b = describeStackBounds(iAtm, pkg)
                    println("OK_SINGLE")
                    println("APP1: $log | $b")
                }

                "fullscreen" -> {
                    if (args.size < 2) {
                        println("ERR usage: fullscreen <pkg>")
                        return
                    }
                    val pkg = args[1]
                    val found = findTaskAndStack(iAtm, pkg)
                    if (found == null) {
                        println("ERR $pkg taskId=NOT_FOUND")
                        return
                    }
                    val taskId = found.first
                    val modeRes = invokeBySignature(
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
                            arrayOf<Any>(taskId, WINDOWING_MODE_FULLSCREEN, true),
                            arrayOf<Any>(taskId, WINDOWING_MODE_FULLSCREEN)
                        )
                    )
                    invokeQuietly(iAtm, "setFocusedTask", arrayOf(Int::class.javaPrimitiveType!!), arrayOf(taskId))
                    println("OK_FULLSCREEN")
                    println("APP1: $pkg#$taskId mode1=$modeRes | ${describeStackBounds(iAtm, pkg)}")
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

    private fun placeTaskInFreeform(
        iAtm: Any,
        pkg: String,
        rect: Rect,
        forceWindowingMode: Boolean = true
    ): String {
        val found = findTaskAndStack(iAtm, pkg)
            ?: return "$pkg taskId=NOT_FOUND"
        val taskId = found.first
        val parts = mutableListOf("$pkg#$taskId")

        // 1. Force task resizeable
        val resz = invokeBySignature(
            iAtm,
            "setTaskResizeable",
            listOf(arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)),
            listOf(arrayOf<Any>(taskId, RESIZE_MODE_FORCE_RESIZEABLE))
        )
        parts.add("rsz=$resz")

        // 2. Switch task's stack to FREEFORM (5) via setTaskWindowingMode(taskId, 5, true)
        val needModeSwitch = forceWindowingMode || !isTaskInFreeform(iAtm, pkg)
        if (needModeSwitch) {
            val modeRes = invokeBySignature(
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
                    arrayOf<Any>(taskId, WINDOWING_MODE_FREEFORM, true),
                    arrayOf<Any>(taskId, WINDOWING_MODE_FREEFORM)
                )
            )
            parts.add("mode5=$modeRes")
        } else {
            parts.add("mode5=KEEP")
        }

        // 3. Re-query stackId (setTaskWindowingMode may have moved the task into a new freeform stack)
        val updated = findTaskAndStack(iAtm, pkg)
        val stackId = updated?.second ?: found.second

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
            parts.add("stack#$stackId=$stRes")
        }

        // 5. Resize task itself
        val tkRes = invokeBySignature(
            iAtm,
            "resizeTask",
            listOf(
                arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Rect::class.java, Int::class.javaPrimitiveType!!),
                arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Rect::class.java)
            ),
            listOf(
                arrayOf<Any>(taskId, rect, RESIZE_MODE_FORCED),
                arrayOf<Any>(taskId, rect)
            )
        )
        parts.add("task=$tkRes")

        return parts.joinToString(" ")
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

    private fun isTaskInFreeform(iAtm: Any, pkg: String): Boolean {
        val stacks = getAllStacks(iAtm)
        for (stack in stacks) {
            val taskNames = readField(stack, "taskNames") as? Array<*>
                ?: readField(stack, "childTaskNames") as? Array<*>
            val hasPkg = taskNames?.any { matchesPackage(it?.toString(), pkg) } == true
            if (hasPkg) {
                val cfg = readField(stack, "configuration")?.toString().orEmpty()
                if (cfg.contains("mWindowingMode=freeform")) return true
            }
        }
        return false
    }

    /** Returns Pair(taskId, stackId) for the most recent task matching [pkg]. */
    private fun findTaskAndStack(iAtm: Any, pkg: String): Pair<Int, Int>? {
        val stacks = getAllStacks(iAtm)
        var match: Pair<Int, Int>? = null
        for (stack in stacks) {
            val stackId = readIntField(stack, "stackId") ?: readIntField(stack, "taskId") ?: -1
            val taskIds = readField(stack, "taskIds") as? IntArray
                ?: readField(stack, "childTaskIds") as? IntArray
            val taskNames = readField(stack, "taskNames") as? Array<*>
                ?: readField(stack, "childTaskNames") as? Array<*>
            var matchedInStack = false
            if (taskIds != null && taskNames != null) {
                val n = minOf(taskIds.size, taskNames.size)
                for (i in 0 until n) {
                    if (matchesPackage(taskNames[i]?.toString(), pkg)) {
                        match = taskIds[i] to stackId
                        matchedInStack = true
                    }
                }
            }
            if (!matchedInStack) {
                val topAct = readField(stack, "topActivity")?.toString()
                val baseAct = readField(stack, "baseActivity")?.toString()
                if ((matchesPackage(topAct, pkg) || matchesPackage(baseAct, pkg)) &&
                    taskIds != null && taskIds.isNotEmpty()
                ) {
                    match = taskIds.last() to stackId
                }
            }
        }
        return match
    }

    private fun describeStackBounds(iAtm: Any, pkg: String): String {
        val stacks = getAllStacks(iAtm)
        for (stack in stacks) {
            val taskNames = readField(stack, "taskNames") as? Array<*>
                ?: readField(stack, "childTaskNames") as? Array<*>
            val hasPkg = taskNames?.any { matchesPackage(it?.toString(), pkg) } == true
            if (hasPkg) {
                val stackId = readIntField(stack, "stackId") ?: -1
                val bounds = readField(stack, "bounds")
                val cfg = readField(stack, "configuration")?.toString().orEmpty()
                val wm = Regex("""mWindowingMode=([a-z-]+)""").find(cfg)?.groupValues?.get(1) ?: "?"
                return "stack#$stackId mode=$wm bounds=$bounds"
            }
        }
        return "bounds=?"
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
                m.invoke(target, *argLists[i])
                return "OK"
            } catch (t: Throwable) {
                val root = (t as? InvocationTargetException)?.targetException ?: t
                lastErr = "${root.javaClass.simpleName}:${root.message?.take(48)}"
            }
        }
        return lastErr
    }

    private fun findMethod(cls: Class<*>, name: String, sig: Array<Class<*>>): Method? {
        return cls.methods.firstOrNull { m ->
            m.name == name && m.parameterTypes.contentEquals(sig)
        }
    }
}
