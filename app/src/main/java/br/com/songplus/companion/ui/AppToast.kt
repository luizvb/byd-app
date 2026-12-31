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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import br.com.songplus.companion.R
import com.google.android.material.snackbar.Snackbar

/**
 * Dual-template (Oceano Translúcido & Obsidian Graphite) notification capsule with
 * semantic severity colors (info/success/warning/error) and dynamic status-bar + header offset.
 */
object AppToast {

    enum class Severity {
        INFO,
        SUCCESS,
        WARNING,
        ERROR
    }

    fun show(
        activity: Activity,
        message: String,
        longDuration: Boolean = false,
        severity: Severity = inferSeverity(message)
    ) {
        val root = activity.findViewById<View>(android.R.id.content)
        if (root == null) {
            Toast.makeText(
                activity,
                message,
                if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
            return
        }

        val palette = ObsidianTokens.palette(activity)
        val duration = if (longDuration || severity == Severity.ERROR) Snackbar.LENGTH_LONG else Snackbar.LENGTH_SHORT
        val snackbar = Snackbar.make(root, message, duration)
        val view = snackbar.view

        val density = activity.resources.displayMetrics.density
        val strokePx = (1.5f * density).toInt().coerceAtLeast(1)
        val radiusPx = (if (palette.isOcean) ObsidianTokens.RADIUS_FULL_DP else ObsidianTokens.RADIUS_CONTROL_DP) * density
        val padH = (20f * density).toInt()
        val padV = (10f * density).toInt()

        val statusBarInset = root.rootWindowInsets?.let { raw ->
            WindowInsetsCompat.toWindowInsetsCompat(raw, root)
                .getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
                .top
        } ?: 0
        val headerHeightPx = activity.resources.getDimensionPixelSize(
            if (palette.isOcean) R.dimen.ocean_header_height else R.dimen.obsidian_header_height
        )
        val topMargin = statusBarInset + headerHeightPx + (14f * density).toInt()

        val accentColor = when (severity) {
            Severity.SUCCESS -> palette.mint
            Severity.WARNING -> palette.warning
            Severity.ERROR -> palette.error
            Severity.INFO -> palette.primary
        }
        val fillColor = when (severity) {
            Severity.ERROR -> palette.tonalDangerBg
            else -> palette.modalBg
        }

        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(ObsidianTokens.withAlpha(fillColor, 244))
            setStroke(strokePx, ObsidianTokens.withAlpha(accentColor, 0xCC))
        }
        view.setPadding(padH, padV, padH, padV)
        view.minimumHeight = 0
        view.elevation = 16f * density
        view.alpha = 1f

        val params = view.layoutParams
        if (params is FrameLayout.LayoutParams) {
            params.width = ViewGroup.LayoutParams.WRAP_CONTENT
            params.height = ViewGroup.LayoutParams.WRAP_CONTENT
            params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            params.topMargin = topMargin
            params.bottomMargin = 0
            view.layoutParams = params
        }

        val textView = view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)
        if (textView != null) {
            textView.setTextColor(if (severity == Severity.ERROR) palette.error else palette.onSurface)
            textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            textView.typeface = HmiFonts.SANS_MEDIUM
            textView.fontFeatureSettings = "tnum"
            textView.setPadding(0, 0, 0, 0)
            textView.gravity = Gravity.CENTER
            textView.textAlignment = View.TEXT_ALIGNMENT_CENTER
            textView.maxLines = 3
            textView.setBackgroundColor(Color.TRANSPARENT)
        }

        if (view is ViewGroup && view.childCount > 0) {
            val content = view.getChildAt(0)
            content.setPadding(0, 0, 0, 0)
            content.minimumHeight = 0
        }

        ViewCompat.requestApplyInsets(view)
        snackbar.show()
    }

    private fun inferSeverity(message: String): Severity {
        val m = message.lowercase()
        return when {
            m.contains("erro") || m.contains("falha") || m.contains("recusad") ||
                m.contains("não encontrad") || m.contains("não instalad") ||
                m.contains("negada") || m.contains("-10011") || m.contains("-10014") -> Severity.ERROR
            m.contains("indisponível") || m.contains("offline") || m.contains("inicializando") ||
                m.contains("não reconhecid") || m.contains("estacionado") ||
                m.contains("atenção") || m.contains("aviso") -> Severity.WARNING
            m.contains("ativo") || m.contains("ativad") || m.contains("salvo") ||
                m.contains("restaurado") || m.contains("exportado") || m.contains("concluído") -> Severity.SUCCESS
            else -> Severity.INFO
        }
    }
}
