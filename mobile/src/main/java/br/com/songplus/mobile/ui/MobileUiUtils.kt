package br.com.songplus.mobile.ui

import android.graphics.Color
import android.widget.TextView
import br.com.songplus.mobile.R

object MobileUiUtils {
    fun stylePill(view: TextView, selected: Boolean) {
        view.setBackgroundResource(if (selected) R.drawable.bg_pill_selected else R.drawable.bg_pill_unselected)
        view.setTextColor(Color.parseColor(if (selected) "#E1E2E9" else "#A9ABB2"))
    }
}
