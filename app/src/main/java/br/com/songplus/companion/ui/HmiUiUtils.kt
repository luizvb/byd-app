package br.com.songplus.companion.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.TextViewCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.split.FreeformSplitManager
import kotlin.math.roundToInt

/**
 * Shared low-overhead view and formatting helpers reused across Oceano & Obsidian screens.
 */
object HmiUiUtils {

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    fun dpF(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density

    fun applyCompoundStartIconSize(context: Context, views: Iterable<TextView>, sizeDp: Int) {
        val px = dp(context, sizeDp).coerceAtLeast(1)
        views.forEach { tv ->
            val drawables = tv.compoundDrawablesRelative
            val start = drawables[0]?.mutate() ?: return@forEach
            start.setBounds(0, 0, px, px)
            tv.setCompoundDrawablesRelative(start, drawables[1], drawables[2], drawables[3])
        }
    }

    fun setCompoundTint(view: TextView, color: Int) {
        TextViewCompat.setCompoundDrawableTintList(view, ColorStateList.valueOf(color))
    }

    fun setLayoutWeight(view: View, weight: Float) {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.weight == weight) return
        lp.weight = weight
        view.layoutParams = lp
    }

    fun formatSplitButtonLabel(prefs: AppPrefs): String = when {
        prefs.splitFreeformManualEnabled -> "Split Livre"
        prefs.splitOrientation == FreeformSplitManager.ORIENTATION_VERTICAL ->
            "Split ↕ ${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}"
        else -> "Split ${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}"
    }

    fun launchPackageWithYoutubeFallback(
        context: Context,
        pkg: String,
        onMissing: (String) -> Unit
    ) {
        val pm = context.packageManager
        var intent = pm.getLaunchIntentForPackage(pkg)
        if (intent == null && pkg in FreeformSplitManager.YOUTUBE_CANDIDATES) {
            for (alt in FreeformSplitManager.YOUTUBE_CANDIDATES) {
                intent = pm.getLaunchIntentForPackage(alt)
                if (intent != null) break
            }
        }
        if (intent != null) {
            runCatching {
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }.onFailure {
                onMissing(pkg)
            }
        } else {
            onMissing(pkg)
        }
    }
}
