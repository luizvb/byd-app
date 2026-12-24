package br.com.songplus.companion.ui

import android.graphics.Typeface
import android.widget.TextView

/**
 * Canonical cached typography tokens for BYD Song Plus Companion (Android 10 / API 29+).
 *
 * Eliminates repeated `Typeface.create(...)` allocations in render loops and prevents
 * `setTypeface(null, style)` from accidentally resetting monospace / custom font families.
 */
object HmiFonts {
    private val BASE_SANS: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val BASE_MONO: Typeface = Typeface.MONOSPACE

    val SANS_LIGHT: Typeface = Typeface.create(BASE_SANS, 300, false)
    val SANS_REGULAR: Typeface = Typeface.create(BASE_SANS, 400, false)
    val SANS_MEDIUM: Typeface = Typeface.create(BASE_SANS, 500, false)
    val SANS_SEMIBOLD: Typeface = Typeface.create(BASE_SANS, 600, false)
    val SANS_BOLD: Typeface = Typeface.create(BASE_SANS, 700, false)

    val MONO_REGULAR: Typeface = Typeface.create(BASE_MONO, 400, false)
    val MONO_MEDIUM: Typeface = Typeface.create(BASE_MONO, 500, false)
    val MONO_BOLD: Typeface = Typeface.create(BASE_MONO, 700, false)

    fun sans(bold: Boolean): Typeface = if (bold) SANS_BOLD else SANS_REGULAR
    fun mono(bold: Boolean): Typeface = if (bold) MONO_BOLD else MONO_REGULAR
}

fun TextView.setSansWeight(bold: Boolean, tabular: Boolean = false) {
    typeface = HmiFonts.sans(bold)
    if (tabular) {
        fontFeatureSettings = "tnum"
    }
}

fun TextView.setMonoWeight(bold: Boolean = false) {
    typeface = HmiFonts.mono(bold)
    fontFeatureSettings = "tnum"
}
