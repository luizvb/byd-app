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
 * Single source of truth for moving between the 6 top-level HMI destinations
 * (Cockpit · Widgets · Clima · Mapa & Autonomia · Sentry · Configurações).
 *
 * Every screen change (cross-activity or in-activity section swap) uses the SAME:
 *  - intent flags (CLEAR_TOP | SINGLE_TOP | REORDER_TO_FRONT → the back stack never grows),
 *  - fade animation / duration ([FADE_MS]),
 *  - theme-matching window background (no white / mismatched flash between Oceano ⇄ Obsidian).
 */
object HmiNavigator {

    const val FADE_MS = 160L

    /** Open the unified Mapa & Autonomia screen directly on its Autonomia view. */
    const val EXTRA_VIEW_AUTONOMY = "extra_view_autonomy"

    fun intentFor(context: Context, dest: HmiNavDestination, autonomy: Boolean = false): Intent {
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
                HmiNavDestination.WIDGETS -> putExtra(CompanionService.EXTRA_OPEN_WIDGETS, true)
                HmiNavDestination.CLIMATE -> putExtra(CompanionService.EXTRA_OPEN_CLIMATE, true)
                HmiNavDestination.MAP -> if (autonomy) putExtra(EXTRA_VIEW_AUTONOMY, true)
                else -> Unit
            }
        }
    }

    fun navigate(from: Activity, dest: HmiNavDestination, autonomy: Boolean = false) {
        from.startActivity(intentFor(from, dest, autonomy))
        from.overridePendingTransition(R.anim.hmi_fade_in, R.anim.hmi_fade_out)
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
