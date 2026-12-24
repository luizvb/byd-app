package br.com.songplus.companion.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.snackbar.Snackbar

/**
 * In-app obsidian-themed notification pill so feedback messages stay legible
 * regardless of whether Android / DiLink 3.0 is running in Light or Dark mode.
 */
object AppToast {
    private val BG_COLOR = ObsidianTokens.SURFACE_CARD
    private val STROKE_COLOR = ObsidianTokens.withAlpha(ObsidianTokens.PRIMARY, 0x99)
    private val TEXT_COLOR = ObsidianTokens.ON_SURFACE

    fun show(activity: Activity, message: String, longDuration: Boolean = false) {
        val root = activity.findViewById<View>(android.R.id.content)
        if (root == null) {
            Toast.makeText(
                activity,
                message,
                if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
            return
        }

        val duration = if (longDuration) Snackbar.LENGTH_LONG else Snackbar.LENGTH_SHORT
        val snackbar = Snackbar.make(root, message, duration)
        val view = snackbar.view

        val density = activity.resources.displayMetrics.density
        val strokePx = (1.2f * density).toInt().coerceAtLeast(1)
        val radiusPx = ObsidianTokens.RADIUS_CONTROL_DP * density
        val padH = (20f * density).toInt()
        val padV = (8f * density).toInt()
        val bottomMargin = (20f * density).toInt()

        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(BG_COLOR)
            setStroke(strokePx, STROKE_COLOR)
        }
        view.setPadding(padH, padV, padH, padV)
        view.minimumHeight = 0
        view.elevation = 16f * density
        view.alpha = 1f

        val params = view.layoutParams
        if (params is FrameLayout.LayoutParams) {
            params.width = ViewGroup.LayoutParams.WRAP_CONTENT
            params.height = ViewGroup.LayoutParams.WRAP_CONTENT
            params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            params.bottomMargin = bottomMargin
            view.layoutParams = params
        }

        val textView = view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)
        if (textView != null) {
            textView.setTextColor(TEXT_COLOR)
            textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            textView.setPadding(0, 0, 0, 0)
            textView.gravity = Gravity.CENTER
            textView.textAlignment = View.TEXT_ALIGNMENT_CENTER
            textView.maxLines = 3
            textView.setBackgroundColor(Color.TRANSPARENT)
        }

        // Remove default inner vertical padding from SnackbarContentLayout
        if (view is ViewGroup && view.childCount > 0) {
            val content = view.getChildAt(0)
            content.setPadding(0, 0, 0, 0)
            content.minimumHeight = 0
        }

        snackbar.show()
    }
}
