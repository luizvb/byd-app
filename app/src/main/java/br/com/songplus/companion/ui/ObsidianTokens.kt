package br.com.songplus.companion.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * Single source of truth for Obsidian Graphite HMI tokens in Kotlin code.
 * Matches Stitch project "App UI Modernization Overhaul" (12367769268150284243) and DESIGN.md.
 */
object ObsidianTokens {
    // Hex constants
    const val PRIMARY_HEX = "#4EDEA3"
    const val ON_PRIMARY_HEX = "#003824"
    const val PRIMARY_CONTAINER_HEX = "#10B981"
    const val ON_PRIMARY_CONTAINER_HEX = "#002B1B"

    const val SECONDARY_HEX = "#FFB95F"
    const val ON_SECONDARY_HEX = "#472A00"
    const val SECONDARY_CONTAINER_HEX = "#EE9800"
    const val ON_SECONDARY_CONTAINER_HEX = "#3B2300"

    const val TERTIARY_HEX = "#FFB3AF"
    const val EV_CYAN_HEX = "#38BDF8"
    const val ON_EV_CYAN_HEX = "#082F49"

    const val SUCCESS_HEX = "#22C55E"
    const val WARNING_HEX = "#F59E0B"
    const val ERROR_HEX = "#FFB4AB"
    const val ERROR_CONTAINER_HEX = "#93000A"
    const val ON_ERROR_HEX = "#690005"

    const val BG_HEX = "#0B0E13"
    const val SURFACE_HEX = "#111319"
    const val SURFACE_LOW_HEX = "#191C21"
    const val SURFACE_CARD_HEX = "#1D2025"
    const val SURFACE_HIGH_HEX = "#272A30"
    const val SURFACE_HIGHEST_HEX = "#32353A"

    const val ON_SURFACE_HEX = "#E1E2E9"
    const val ON_SURFACE_VARIANT_HEX = "#A9ABB2"
    const val OUTLINE_HEX = "#75777D"
    const val OUTLINE_VARIANT_HEX = "#2E3036"

    // Parsed ARGB Int constants
    val PRIMARY: Int = Color.parseColor(PRIMARY_HEX)
    val ON_PRIMARY: Int = Color.parseColor(ON_PRIMARY_HEX)
    val PRIMARY_CONTAINER: Int = Color.parseColor(PRIMARY_CONTAINER_HEX)
    val ON_PRIMARY_CONTAINER: Int = Color.parseColor(ON_PRIMARY_CONTAINER_HEX)

    val SECONDARY: Int = Color.parseColor(SECONDARY_HEX)
    val ON_SECONDARY: Int = Color.parseColor(ON_SECONDARY_HEX)
    val SECONDARY_CONTAINER: Int = Color.parseColor(SECONDARY_CONTAINER_HEX)
    val ON_SECONDARY_CONTAINER: Int = Color.parseColor(ON_SECONDARY_CONTAINER_HEX)

    val TERTIARY: Int = Color.parseColor(TERTIARY_HEX)
    val EV_CYAN: Int = Color.parseColor(EV_CYAN_HEX)
    val ON_EV_CYAN: Int = Color.parseColor(ON_EV_CYAN_HEX)

    val SUCCESS: Int = Color.parseColor(SUCCESS_HEX)
    val WARNING: Int = Color.parseColor(WARNING_HEX)
    val ERROR: Int = Color.parseColor(ERROR_HEX)
    val ERROR_CONTAINER: Int = Color.parseColor(ERROR_CONTAINER_HEX)
    val ON_ERROR: Int = Color.parseColor(ON_ERROR_HEX)

    val BG: Int = Color.parseColor(BG_HEX)
    val SURFACE: Int = Color.parseColor(SURFACE_HEX)
    val SURFACE_LOW: Int = Color.parseColor(SURFACE_LOW_HEX)
    val SURFACE_CARD: Int = Color.parseColor(SURFACE_CARD_HEX)
    val SURFACE_HIGH: Int = Color.parseColor(SURFACE_HIGH_HEX)
    val SURFACE_HIGHEST: Int = Color.parseColor(SURFACE_HIGHEST_HEX)

    val ON_SURFACE: Int = Color.parseColor(ON_SURFACE_HEX)
    val ON_SURFACE_VARIANT: Int = Color.parseColor(ON_SURFACE_VARIANT_HEX)
    val OUTLINE: Int = Color.parseColor(OUTLINE_HEX)
    val OUTLINE_VARIANT: Int = Color.parseColor(OUTLINE_VARIANT_HEX)

    // Ocean Translúcido palette (default Cockpit theme)
    val OCEAN_DEEP: Int = Color.parseColor("#061325")
    val OCEAN_GLASS: Int = Color.parseColor("#C70C1D36")
    val OCEAN_BORDER: Int = Color.parseColor("#3894D2FF")
    val OCEAN_CYAN: Int = Color.parseColor("#22D3EE")
    val OCEAN_MINT: Int = Color.parseColor("#34D399")
    val OCEAN_INK: Int = Color.parseColor("#F0F9FF")
    val OCEAN_MUTED: Int = Color.parseColor("#94A3B8")

    // Precision Chamfer shape tokens (dp)
    const val RADIUS_SM_DP = 6f
    const val RADIUS_CONTROL_DP = 8f
    const val RADIUS_CARD_DP = 12f
    const val RADIUS_LG_DP = 16f
    const val RADIUS_FULL_DP = 999f

    fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    fun surfaceDrawable(
        fillColor: Int = SURFACE_CARD,
        strokeColor: Int? = OUTLINE_VARIANT,
        radiusPx: Float = 12f,
        strokeWidthPx: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokeColor != null && strokeWidthPx > 0) {
            setStroke(strokeWidthPx, strokeColor)
        }
    }
}
