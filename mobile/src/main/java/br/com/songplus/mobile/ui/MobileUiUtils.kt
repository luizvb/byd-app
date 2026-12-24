package br.com.songplus.mobile.ui

import android.content.res.ColorStateList
import android.widget.TextView
import br.com.songplus.mobile.R
import com.google.android.material.button.MaterialButton

object MobileUiUtils {
    fun stylePill(view: TextView, selected: Boolean) {
        view.setBackgroundResource(if (selected) R.drawable.bg_pill_selected else R.drawable.bg_pill_unselected)
        view.setTextColor(if (selected) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
    }

    fun styleControlButton(btn: MaterialButton, selected: Boolean, cyan: Boolean = false) {
        val fill = when {
            selected && cyan -> ObsidianTokens.EV_CYAN
            selected -> ObsidianTokens.PRIMARY
            else -> ObsidianTokens.SURFACE_HIGH
        }
        val fg = when {
            selected && cyan -> ObsidianTokens.ON_EV_CYAN
            selected -> ObsidianTokens.ON_PRIMARY
            else -> ObsidianTokens.ON_SURFACE
        }
        val stroke = if (selected) fill else ObsidianTokens.OUTLINE_VARIANT
        btn.backgroundTintList = ColorStateList.valueOf(fill)
        btn.setTextColor(fg)
        btn.strokeColor = ColorStateList.valueOf(stroke)
        btn.strokeWidth = 1
    }
}
