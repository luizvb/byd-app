package br.com.songplus.companion.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.transition.Fade
import android.transition.TransitionManager
import android.view.ViewGroup
import br.com.songplus.companion.R
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.service.CompanionService

/**
 * Represents a concrete navigable screen or sub-mode within the Song Plus HMI.
 *
 * - [autonomy] distinguishes Mapa (`false`) from Autonomia (`true`) inside [RouteMapActivity].
 * - [recordings] distinguishes Câmeras ao vivo (`false`) from Gravações (`true`) inside [SentryActivity].
 */
data class HmiRoute(
    val destination: HmiNavDestination,
    val autonomy: Boolean = false,
    val recordings: Boolean = false
)

/**
 * Single source of truth for moving between the 6 top-level HMI destinations and their sub-views
 * (Cockpit · Widgets · Clima · Mapa / Autonomia · Câmeras / Gravações · Configurações).
 *
 * Maintains a bounded, synchronized in-app navigation history stack anchored at Cockpit so Back
 * navigation unwinds step-by-step across activities and in-activity sub-views instead of dumping
 * the driver straight to the Cockpit from deep flows.
 *
 * Every screen change (cross-activity or in-activity section swap) uses the SAME:
 *  - intent flags (CLEAR_TOP | SINGLE_TOP | REORDER_TO_FRONT → the task stack never grows),
 *  - fade animation / duration ([FADE_MS]),
 *  - theme-matching window background (no white / mismatched flash between Oceano ⇄ Obsidian).
 */
object HmiNavigator {

    const val FADE_MS = 160L

    /** Open the unified Mapa & Autonomia screen directly on its Autonomia view. */
    const val EXTRA_VIEW_AUTONOMY = "extra_view_autonomy"

    /** Open the unified Câmeras & Gravações screen directly on its Gravações view. */
    const val EXTRA_VIEW_RECORDINGS = "extra_view_recordings"

    /** Explicitly reset LauncherActivity to the primary Cockpit view instead of keeping stale Widgets/Clima. */
    const val EXTRA_OPEN_COCKPIT = "extra_open_cockpit"

    /** Request opening the voice assistant flow on arrival. */
    const val EXTRA_OPEN_VOICE = "extra_open_voice"

    /** Marks an intent dispatched by Back navigation so target screens avoid pushing duplicate history entries. */
    const val EXTRA_IS_BACK_NAVIGATION = "extra_is_back_navigation"

    private const val MAX_HISTORY_SIZE = 20
    private val ROOT_ROUTE = HmiRoute(HmiNavDestination.COCKPIT)
    private val historyLock = Any()
    private val historyStack = ArrayDeque<HmiRoute>()

    private fun normalize(route: HmiRoute): HmiRoute = HmiRoute(
        destination = route.destination,
        autonomy = route.destination == HmiNavDestination.MAP && route.autonomy,
        recordings = route.destination == HmiNavDestination.SENTRY && route.recordings
    )

    fun resetToRoot() {
        synchronized(historyLock) {
            historyStack.clear()
            historyStack.addLast(ROOT_ROUTE)
        }
    }

    fun recordCurrent(route: HmiRoute) {
        val normalized = normalize(route)
        synchronized(historyLock) {
            if (historyStack.isEmpty() && normalized != ROOT_ROUTE) {
                historyStack.addLast(ROOT_ROUTE)
            }
            if (historyStack.lastOrNull() != normalized) {
                historyStack.addLast(normalized)
                while (historyStack.size > MAX_HISTORY_SIZE) {
                    if (historyStack.size > 1 && historyStack.first() == ROOT_ROUTE) {
                        historyStack.removeAt(1)
                        if (historyStack.size > 1 && historyStack[1] == ROOT_ROUTE) {
                            historyStack.removeAt(1)
                        }
                    } else {
                        historyStack.removeFirst()
                    }
                }
            }
        }
    }

    fun canGoBack(current: HmiRoute): Boolean {
        val normalized = normalize(current)
        return synchronized(historyLock) {
            normalized != ROOT_ROUTE || historyStack.distinct().size > 1
        }
    }

    fun peekPrevious(current: HmiRoute): HmiRoute? {
        val normalized = normalize(current)
        return synchronized(historyLock) {
            if (normalized == ROOT_ROUTE) {
                null
            } else {
                val previous = if (historyStack.lastOrNull() == normalized) {
                    historyStack.getOrNull(historyStack.lastIndex - 1)
                } else {
                    historyStack.lastOrNull()
                }
                previous ?: ROOT_ROUTE
            }
        }
    }

    fun popBack(current: HmiRoute): HmiRoute? {
        val normalized = normalize(current)
        return synchronized(historyLock) {
            if (normalized == ROOT_ROUTE && historyStack.size <= 1) {
                null
            } else {
                if (historyStack.lastOrNull() == normalized) {
                    historyStack.removeLast()
                }
                val next = historyStack.lastOrNull()
                when {
                    next != null -> next
                    normalized != ROOT_ROUTE -> {
                        historyStack.addLast(ROOT_ROUTE)
                        ROOT_ROUTE
                    }
                    else -> null
                }
            }
        }
    }

    fun intentFor(
        context: Context,
        dest: HmiNavDestination,
        autonomy: Boolean = false,
        recordings: Boolean = false,
        openVoice: Boolean = false,
        isBack: Boolean = false
    ): Intent {
        val target = when (dest) {
            HmiNavDestination.COCKPIT,
            HmiNavDestination.WIDGETS,
            HmiNavDestination.CLIMATE -> LauncherActivity::class.java
            HmiNavDestination.MAP -> RouteMapActivity::class.java
            HmiNavDestination.SENTRY -> SentryActivity::class.java
            HmiNavDestination.SETTINGS -> MainActivity::class.java
        }
        return Intent(context, target).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            when (dest) {
                HmiNavDestination.COCKPIT -> putExtra(EXTRA_OPEN_COCKPIT, true)
                HmiNavDestination.WIDGETS -> putExtra(CompanionService.EXTRA_OPEN_WIDGETS, true)
                HmiNavDestination.CLIMATE -> putExtra(CompanionService.EXTRA_OPEN_CLIMATE, true)
                HmiNavDestination.MAP -> putExtra(EXTRA_VIEW_AUTONOMY, autonomy)
                HmiNavDestination.SENTRY -> putExtra(EXTRA_VIEW_RECORDINGS, recordings)
                HmiNavDestination.SETTINGS -> Unit
            }
            if (openVoice) {
                putExtra(EXTRA_OPEN_VOICE, true)
            }
            if (isBack) {
                putExtra(EXTRA_IS_BACK_NAVIGATION, true)
            }
        }
    }

    fun navigate(
        from: Activity,
        dest: HmiNavDestination,
        autonomy: Boolean = false,
        recordings: Boolean = false,
        fromRoute: HmiRoute? = null
    ) {
        if (fromRoute != null) {
            recordCurrent(fromRoute)
        }
        val target = HmiRoute(
            destination = dest,
            autonomy = dest == HmiNavDestination.MAP && autonomy,
            recordings = dest == HmiNavDestination.SENTRY && recordings
        )
        if (dest == HmiNavDestination.COCKPIT) {
            resetToRoot()
        } else {
            recordCurrent(target)
        }
        from.startActivity(
            intentFor(
                from,
                dest,
                autonomy = target.autonomy,
                recordings = target.recordings
            )
        )
        from.overridePendingTransition(R.anim.hmi_fade_in, R.anim.hmi_fade_out)
    }

    fun navigateBack(
        from: Activity,
        current: HmiRoute,
        onSameActivityRoute: ((HmiRoute) -> Boolean)? = null
    ): Boolean {
        val prev = popBack(current) ?: return false
        if (onSameActivityRoute != null && onSameActivityRoute(prev)) {
            return true
        }
        from.startActivity(
            intentFor(
                from,
                prev.destination,
                autonomy = prev.autonomy,
                recordings = prev.recordings,
                isBack = true
            )
        )
        from.overridePendingTransition(R.anim.hmi_fade_in, R.anim.hmi_fade_out)
        return true
    }

    /** Paints the window with the active theme's stage color so crossfades never flash another color. */
    fun applyWindowBackground(activity: Activity, stageColor: Int) {
        activity.window.setBackgroundDrawable(ColorDrawable(stageColor))
    }

    /** Fades in-place section swaps (e.g. Launcher Cockpit ⇄ Widgets ⇄ Clima) with the same timing as activities. */
    fun fadeSections(root: ViewGroup) {
        TransitionManager.beginDelayedTransition(root, Fade().setDuration(FADE_MS))
    }
}
