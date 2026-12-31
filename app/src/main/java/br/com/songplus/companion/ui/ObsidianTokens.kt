package br.com.songplus.companion.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import br.com.songplus.companion.R
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import kotlin.math.roundToInt

/**
 * Semantic dual-template palette resolving every UI token for either:
 * - [CockpitTheme.OCEAN_SPATIAL] (Oceano Translúcido — spatial glass & cyan/mint capsules)
 * - [CockpitTheme.OBSIDIAN_DETAILED] (Obsidian Graphite — Precision Chamfer carbon surfaces)
 */
data class HmiPalette(
    val theme: CockpitTheme,
    val isOcean: Boolean,
    val stageBg: Int,
    val chromeBg: Int,
    val modalBg: Int,
    val surfaceCard: Int,
    val surfaceLow: Int,
    val surfaceHigh: Int,
    val primary: Int,
    val onPrimary: Int,
    val secondary: Int,
    val onSecondary: Int,
    val cyan: Int,
    val onCyan: Int,
    val mint: Int,
    val onMint: Int,
    val warning: Int,
    val error: Int,
    val errorContainer: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val outline: Int,
    val outlineVariant: Int,
    val tonalActiveBg: Int,
    val tonalDangerBg: Int,
    val cardRadiusDp: Float,
    val controlRadiusDp: Float,
    val rowRadiusDp: Float,
    val cardDrawableRes: Int,
    val inputDrawableRes: Int,
    val primaryBtnDrawableRes: Int,
    val secondaryBtnDrawableRes: Int,
    val segContainerDrawableRes: Int,
    val segActiveDrawableRes: Int,
    val segInactiveDrawableRes: Int
)

/**
 * Single source of truth for Obsidian Graphite & Ocean Translúcido HMI tokens in Kotlin.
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

    // Parsed ARGB Int constants (Obsidian Graphite)
    val PRIMARY: Int = Color.parseColor(PRIMARY_HEX)
    val ON_PRIMARY: Int = Color.parseColor(ON_PRIMARY_HEX)
    val PRIMARY_CONTAINER: Int = Color.parseColor(PRIMARY_CONTAINER_HEX)
    val ON_PRIMARY_CONTAINER: Int = Color.parseColor(ON_PRIMARY_CONTAINER_HEX)
    val TONAL_PRIMARY_BG: Int = Color.parseColor("#162922")
    val TONAL_DANGER_BG: Int = Color.parseColor("#2C1618")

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

    // Ocean Translúcido palette (aligned 1:1 with colors.xml)
    val OCEAN_DEEP: Int = Color.parseColor("#061325")
    val OCEAN_GLASS: Int = Color.parseColor("#EB0C1D36")
    val OCEAN_MODAL_BG: Int = Color.parseColor("#F20A1A30")
    val OCEAN_SURFACE_LOW: Int = Color.parseColor("#1494D2FF")
    val OCEAN_SURFACE_HIGH: Int = Color.parseColor("#2494D2FF")
    val OCEAN_TONAL_ACTIVE: Int = Color.parseColor("#2922D3EE")
    val OCEAN_TONAL_DANGER: Int = Color.parseColor("#3393000A")
    val OCEAN_BORDER: Int = Color.parseColor("#5294D2FF")
    val OCEAN_BORDER_SUBTLE: Int = Color.parseColor("#2E94D2FF")
    val OCEAN_CYAN: Int = Color.parseColor("#22D3EE")
    val OCEAN_MINT: Int = Color.parseColor("#34D399")
    val OCEAN_INK: Int = Color.parseColor("#F0F9FF")
    val OCEAN_MUTED: Int = Color.parseColor("#B4C2D4")
    val OCEAN_PILL_FILL: Int = Color.parseColor("#1F94D2FF")
    val OCEAN_ROW_FILL: Int = Color.parseColor("#1294D2FF")

    // High-contrast matte daylight tokens (zero pure #000000 / #FFFFFF for anti-glare driving)
    val DAY_STAGE_BG: Int = Color.parseColor("#DCE4EE")
    val DAY_CHROME_BG: Int = Color.parseColor("#E8EEF5")
    val DAY_SURFACE_CARD: Int = Color.parseColor("#F2E8EEF5")
    val DAY_SURFACE_LOW: Int = Color.parseColor("#D5E0EC")
    val DAY_SURFACE_HIGH: Int = Color.parseColor("#C6D4E3")
    val DAY_INK: Int = Color.parseColor("#0F172A")
    val DAY_MUTED: Int = Color.parseColor("#334155")
    val DAY_BORDER: Int = Color.parseColor("#64748B")
    val DAY_PRIMARY_CYAN: Int = Color.parseColor("#0369A1")
    val DAY_PRIMARY_MINT: Int = Color.parseColor("#047857")
    val DAY_SECONDARY_AMBER: Int = Color.parseColor("#B45309")
    val DAY_ERROR: Int = Color.parseColor("#B91C1C")
    val DAY_ON_ACCENT: Int = Color.parseColor("#F1F5F9")
    const val PREF_FILE_NAME = "song_plus_companion_prefs"
    const val PREF_HIGH_CONTRAST_DAY = "high_contrast_day_mode"

    // Shape tokens (dp)
    const val RADIUS_SM_DP = 6f
    const val RADIUS_CONTROL_DP = 8f
    const val RADIUS_CARD_DP = 12f
    const val RADIUS_LG_DP = 16f
    const val RADIUS_OCEAN_BTN_DP = 14f
    const val RADIUS_OCEAN_CARD_DP = 24f
    const val RADIUS_FULL_DP = 999f

    val PALETTE_OCEAN = HmiPalette(
        theme = CockpitTheme.OCEAN_SPATIAL,
        isOcean = true,
        stageBg = OCEAN_DEEP,
        chromeBg = OCEAN_DEEP,
        modalBg = OCEAN_MODAL_BG,
        surfaceCard = OCEAN_GLASS,
        surfaceLow = OCEAN_SURFACE_LOW,
        surfaceHigh = OCEAN_SURFACE_HIGH,
        primary = OCEAN_CYAN,
        onPrimary = OCEAN_DEEP,
        secondary = SECONDARY,
        onSecondary = ON_SECONDARY,
        cyan = OCEAN_CYAN,
        onCyan = OCEAN_DEEP,
        mint = OCEAN_MINT,
        onMint = OCEAN_DEEP,
        warning = WARNING,
        error = ERROR,
        errorContainer = ERROR_CONTAINER,
        onSurface = OCEAN_INK,
        onSurfaceVariant = OCEAN_MUTED,
        outline = OCEAN_MUTED,
        outlineVariant = OCEAN_BORDER,
        tonalActiveBg = OCEAN_TONAL_ACTIVE,
        tonalDangerBg = TONAL_DANGER_BG,
        cardRadiusDp = RADIUS_OCEAN_CARD_DP,
        controlRadiusDp = RADIUS_LG_DP,
        rowRadiusDp = RADIUS_OCEAN_BTN_DP,
        cardDrawableRes = R.drawable.bg_ocean_glass_card,
        inputDrawableRes = R.drawable.bg_ocean_input,
        primaryBtnDrawableRes = R.drawable.bg_ocean_pill_cyan,
        secondaryBtnDrawableRes = R.drawable.bg_ocean_pill_ghost,
        segContainerDrawableRes = R.drawable.bg_ocean_seg_track,
        segActiveDrawableRes = R.drawable.bg_ocean_btn_cyan_sm,
        segInactiveDrawableRes = 0
    )

    val PALETTE_OCEAN_DAY = PALETTE_OCEAN.copy(
        stageBg = DAY_STAGE_BG,
        chromeBg = DAY_CHROME_BG,
        modalBg = DAY_CHROME_BG,
        surfaceCard = DAY_SURFACE_CARD,
        surfaceLow = DAY_SURFACE_LOW,
        surfaceHigh = DAY_SURFACE_HIGH,
        primary = DAY_PRIMARY_CYAN,
        onPrimary = DAY_ON_ACCENT,
        secondary = DAY_SECONDARY_AMBER,
        onSecondary = DAY_ON_ACCENT,
        cyan = DAY_PRIMARY_CYAN,
        onCyan = DAY_ON_ACCENT,
        mint = DAY_PRIMARY_MINT,
        onMint = DAY_ON_ACCENT,
        warning = DAY_SECONDARY_AMBER,
        error = DAY_ERROR,
        onSurface = DAY_INK,
        onSurfaceVariant = DAY_MUTED,
        outline = DAY_BORDER,
        outlineVariant = DAY_BORDER,
        tonalActiveBg = Color.parseColor("#290369A1"),
        tonalDangerBg = Color.parseColor("#26B91C1C"),
        cardDrawableRes = R.drawable.bg_ocean_glass_card_day
    )

    val PALETTE_OBSIDIAN = HmiPalette(
        theme = CockpitTheme.OBSIDIAN_DETAILED,
        isOcean = false,
        stageBg = SURFACE,
        chromeBg = BG,
        modalBg = SURFACE_CARD,
        surfaceCard = SURFACE_CARD,
        surfaceLow = SURFACE_LOW,
        surfaceHigh = SURFACE_HIGH,
        primary = PRIMARY,
        onPrimary = ON_PRIMARY,
        secondary = SECONDARY,
        onSecondary = ON_SECONDARY,
        cyan = EV_CYAN,
        onCyan = ON_EV_CYAN,
        mint = PRIMARY,
        onMint = ON_PRIMARY,
        warning = WARNING,
        error = ERROR,
        errorContainer = ERROR_CONTAINER,
        onSurface = ON_SURFACE,
        onSurfaceVariant = ON_SURFACE_VARIANT,
        outline = OUTLINE,
        outlineVariant = OUTLINE_VARIANT,
        tonalActiveBg = TONAL_PRIMARY_BG,
        tonalDangerBg = TONAL_DANGER_BG,
        cardRadiusDp = RADIUS_CARD_DP,
        controlRadiusDp = RADIUS_CONTROL_DP,
        rowRadiusDp = RADIUS_CONTROL_DP,
        cardDrawableRes = R.drawable.bg_luxury_card,
        inputDrawableRes = R.drawable.bg_input_obsidian,
        primaryBtnDrawableRes = R.drawable.bg_btn_primary_obsidian,
        secondaryBtnDrawableRes = R.drawable.bg_btn_secondary_obsidian,
        segContainerDrawableRes = R.drawable.bg_seg_container,
        segActiveDrawableRes = R.drawable.bg_seg_active,
        segInactiveDrawableRes = R.drawable.bg_seg_inactive
    )

    val PALETTE_OBSIDIAN_DAY = PALETTE_OBSIDIAN.copy(
        stageBg = DAY_STAGE_BG,
        chromeBg = DAY_CHROME_BG,
        modalBg = DAY_CHROME_BG,
        surfaceCard = DAY_SURFACE_CARD,
        surfaceLow = DAY_SURFACE_LOW,
        surfaceHigh = DAY_SURFACE_HIGH,
        primary = DAY_PRIMARY_MINT,
        onPrimary = DAY_ON_ACCENT,
        secondary = DAY_SECONDARY_AMBER,
        onSecondary = DAY_ON_ACCENT,
        cyan = DAY_PRIMARY_CYAN,
        onCyan = DAY_ON_ACCENT,
        mint = DAY_PRIMARY_MINT,
        onMint = DAY_ON_ACCENT,
        warning = DAY_SECONDARY_AMBER,
        error = DAY_ERROR,
        onSurface = DAY_INK,
        onSurfaceVariant = DAY_MUTED,
        outline = DAY_BORDER,
        outlineVariant = DAY_BORDER,
        tonalActiveBg = Color.parseColor("#26047857"),
        tonalDangerBg = Color.parseColor("#26B91C1C")
    )

    fun isHighContrastDay(context: Context): Boolean = runCatching {
        context.getSharedPreferences(PREF_FILE_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_HIGH_CONTRAST_DAY, false)
    }.getOrDefault(false)

    fun setHighContrastDay(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_FILE_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_HIGH_CONTRAST_DAY, enabled)
            .apply()
    }

    fun palette(theme: CockpitTheme): HmiPalette = palette(theme, highContrastDay = false)

    fun palette(theme: CockpitTheme, highContrastDay: Boolean): HmiPalette = when {
        theme == CockpitTheme.OCEAN_SPATIAL && highContrastDay -> PALETTE_OCEAN_DAY
        theme == CockpitTheme.OCEAN_SPATIAL -> PALETTE_OCEAN
        highContrastDay -> PALETTE_OBSIDIAN_DAY
        else -> PALETTE_OBSIDIAN
    }

    fun palette(context: Context): HmiPalette =
        palette(AppPrefs(context).activeCockpitTheme, isHighContrastDay(context))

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

    fun rippleSurface(
        context: Context,
        fillColor: Int,
        strokeColor: Int? = OUTLINE_VARIANT,
        radiusDp: Float = RADIUS_CONTROL_DP,
        strokeWidthDp: Float = 1f,
        rippleColor: Int = withAlpha(PRIMARY, 42)
    ): RippleDrawable {
        val density = context.resources.displayMetrics.density
        val radiusPx = radiusDp * density
        val strokePx = (strokeWidthDp * density).roundToInt().coerceAtLeast(1)
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeColor != null && strokeWidthDp > 0f) {
                setStroke(strokePx, strokeColor)
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }
}
