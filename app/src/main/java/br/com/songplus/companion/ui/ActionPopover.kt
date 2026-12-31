package br.com.songplus.companion.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.annotation.DrawableRes
import br.com.songplus.companion.R
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * Anchored glass dropdown/popover controller inspired by the Oceano Translúcido reference.
 *
 * Replaces blocking centered dialogs for quick button actions (Vidros, Teto, Perfil, Tema,
 * Overlays) with sleek floating popovers anchored right above bottom-dock buttons or below
 * top-bar buttons.
 */
object ActionPopover {

    private var currentPopup: WeakReference<PopupWindow>? = null
    private var currentAnchor: WeakReference<View>? = null

    fun dismissActive() {
        currentPopup?.get()?.dismiss()
        currentPopup = null
        currentAnchor = null
    }

    /**
     * Toggles a popover anchored to [anchorView].
     * If a popover is already open on the exact same [anchorView], it simply closes it.
     */
    fun toggle(
        context: Context,
        anchorView: View,
        widthDp: Int = 296,
        preferAbove: Boolean? = null,
        highlightAnchor: Boolean = true,
        buildContent: (popup: PopupWindow, container: LinearLayout, palette: HmiPalette) -> Unit
    ): PopupWindow? {
        val existingAnchor = currentAnchor?.get()
        val existingPopup = currentPopup?.get()
        if (existingPopup != null && existingPopup.isShowing && existingAnchor === anchorView) {
            existingPopup.dismiss()
            return null
        }
        existingPopup?.dismiss()

        val palette = ObsidianTokens.palette(context)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).roundToInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val panelBg = if (palette.isOcean && !ObsidianTokens.isHighContrastDay(context)) {
                context.getDrawable(R.drawable.bg_ocean_dropdown_panel)
            } else {
                ObsidianTokens.surfaceDrawable(
                    fillColor = ObsidianTokens.withAlpha(palette.modalBg, 245),
                    strokeColor = palette.outlineVariant,
                    radiusPx = palette.cardRadiusDp * density,
                    strokeWidthPx = dp(1).coerceAtLeast(1)
                )
            }
            background = panelBg
            elevation = dp(18).toFloat()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val popupWidth = dp(widthDp).coerceAtMost(context.resources.displayMetrics.widthPixels - dp(24))
        val popup = PopupWindow(
            root,
            popupWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            isFocusable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(18).toFloat()
        }

        buildContent(popup, root, palette)

        // Restore anchor visual state on dismiss
        val savedAnchorState = if (highlightAnchor && palette.isOcean) {
            captureAnchorState(anchorView)
        } else null

        popup.setOnDismissListener {
            savedAnchorState?.restore(anchorView)
            if (currentPopup?.get() === popup) {
                currentPopup = null
                currentAnchor = null
            }
        }

        if (savedAnchorState != null) {
            applyOceanAnchorActive(anchorView, palette)
        }

        // Measure content to position accurately above/below anchor
        root.measure(
            View.MeasureSpec.makeMeasureSpec(popupWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val contentHeight = root.measuredHeight

        val loc = IntArray(2)
        anchorView.getLocationOnScreen(loc)
        val screenW = context.resources.displayMetrics.widthPixels
        val screenH = context.resources.displayMetrics.heightPixels

        val gapPx = dp(12)
        val marginPx = dp(12)
        val openAbove = preferAbove ?: (loc[1] > screenH / 2)

        val x = loc[0].coerceIn(marginPx, (screenW - popupWidth - marginPx).coerceAtLeast(marginPx))
        val y = if (openAbove) {
            (loc[1] - contentHeight - gapPx).coerceAtLeast(marginPx)
        } else {
            (loc[1] + anchorView.height + gapPx).coerceAtMost((screenH - contentHeight - marginPx).coerceAtLeast(marginPx))
        }

        root.alpha = 0f
        root.scaleX = 0.96f
        root.scaleY = 0.96f
        root.translationY = if (openAbove) dp(10).toFloat() else -dp(10).toFloat()

        currentPopup = WeakReference(popup)
        currentAnchor = WeakReference(anchorView)

        popup.showAtLocation(anchorView, Gravity.TOP or Gravity.START, x, y)

        root.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(170L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        return popup
    }

    fun addHeaderRow(
        context: Context,
        container: LinearLayout,
        palette: HmiPalette,
        title: String,
        statusText: String? = null,
        statusColor: Int? = null
    ): TextView? {
        val density = context.resources.displayMetrics.density
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (10 * density).roundToInt()
            }
        }
        val titleView = TextView(context).apply {
            text = title.uppercase()
            setTextColor(palette.cyan)
            textSize = 12f
            letterSpacing = 0.08f
            typeface = HmiFonts.SANS_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(titleView)

        val statusView = if (statusText != null) {
            TextView(context).apply {
                text = statusText
                setTextColor(statusColor ?: palette.mint)
                textSize = 12f
                typeface = HmiFonts.MONO_MEDIUM
                fontFeatureSettings = "tnum"
            }.also { row.addView(it) }
        } else null

        container.addView(row)
        return statusView
    }

    fun addDivider(context: Context, container: LinearLayout) {
        val density = context.resources.displayMetrics.density
        val palette = ObsidianTokens.palette(context)
        container.addView(
            View(context).apply {
                setBackgroundColor(ObsidianTokens.withAlpha(palette.outlineVariant, 170))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (1 * density).roundToInt().coerceAtLeast(1)
                ).apply {
                    topMargin = (10 * density).roundToInt()
                    bottomMargin = (10 * density).roundToInt()
                }
            }
        )
    }

    /**
     * Builds a rounded pill/button tile matching the 3-column quick-action row in the reference.
     */
    fun createActionTile(
        context: Context,
        palette: HmiPalette,
        label: String,
        @DrawableRes iconRes: Int? = null,
        active: Boolean = false,
        activeBgColor: Int = palette.mint,
        activeFgColor: Int = palette.onMint,
        onClick: () -> Unit
    ): LinearLayout {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).roundToInt()

        val tile = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            minimumHeight = dp(46)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            applyActionTileStyle(this, palette, active, activeBgColor, activeFgColor)
            setOnClickListener { onClick() }
        }

        if (iconRes != null) {
            tile.addView(
                ImageView(context).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(if (active) activeFgColor else palette.cyan)
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                        marginEnd = dp(4)
                    }
                }
            )
        }

        tile.addView(
            TextView(context).apply {
                text = label
                textSize = 12.5f
                maxLines = 1
                setTextColor(if (active) activeFgColor else palette.onSurface)
                typeface = HmiFonts.sans(active)
            }
        )

        return tile
    }

    fun applyActionTileStyle(
        tile: LinearLayout,
        palette: HmiPalette,
        active: Boolean,
        activeBgColor: Int = palette.mint,
        activeFgColor: Int = palette.onMint
    ) {
        val context = tile.context
        val fill = if (active) activeBgColor else palette.surfaceHigh
        val ripple = ObsidianTokens.withAlpha(if (active) activeFgColor else palette.cyan, 40)
        tile.background = ObsidianTokens.rippleSurface(
            context = context,
            fillColor = fill,
            strokeColor = if (active) null else ObsidianTokens.withAlpha(palette.outlineVariant, 120),
            radiusDp = if (palette.isOcean) 14f else 8f,
            strokeWidthDp = if (active) 0f else 1f,
            rippleColor = ripple
        )
        for (i in 0 until tile.childCount) {
            val child = tile.getChildAt(i)
            if (child is ImageView) {
                child.imageTintList = ColorStateList.valueOf(if (active) activeFgColor else palette.cyan)
            } else if (child is TextView) {
                child.setTextColor(if (active) activeFgColor else palette.onSurface)
                child.typeface = HmiFonts.sans(active)
            }
        }
    }

    /**
     * Builds a compact 2-column individual unit cell (e.g., "Diant. Esq." | "0%").
     */
    fun createUnitCell(
        context: Context,
        palette: HmiPalette,
        label: String,
        valueText: String,
        onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).roundToInt()

        val cell = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(44)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = ObsidianTokens.rippleSurface(
                context = context,
                fillColor = palette.surfaceLow,
                strokeColor = ObsidianTokens.withAlpha(palette.outlineVariant, 110),
                radiusDp = if (palette.isOcean) 14f else 8f,
                strokeWidthDp = 1f,
                rippleColor = ObsidianTokens.withAlpha(palette.cyan, 35)
            )
            setOnClickListener { onClick() }
        }

        cell.addView(
            TextView(context).apply {
                text = label
                textSize = 12.5f
                maxLines = 1
                setTextColor(palette.onSurface)
                typeface = HmiFonts.SANS_REGULAR
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )

        val valueView = TextView(context).apply {
            text = valueText
            textSize = 12.5f
            setTextColor(palette.mint)
            typeface = HmiFonts.MONO_MEDIUM
            fontFeatureSettings = "tnum"
        }
        cell.addView(valueView)

        return cell to valueView
    }

    /**
     * Builds a compact selectable list row inside a popover (for Perfil, Tema, Overlays).
     */
    fun createOptionRow(
        context: Context,
        palette: HmiPalette,
        title: String,
        subtitle: String? = null,
        badge: String? = null,
        badgeColor: Int = palette.mint,
        selected: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).roundToInt()

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            val fill = if (selected) palette.tonalActiveBg else palette.surfaceLow
            val stroke = if (selected) ObsidianTokens.withAlpha(palette.cyan, 140) else null
            background = ObsidianTokens.rippleSurface(
                context = context,
                fillColor = fill,
                strokeColor = stroke,
                radiusDp = if (palette.isOcean) 14f else 8f,
                strokeWidthDp = if (selected) 1f else 0f,
                rippleColor = ObsidianTokens.withAlpha(palette.cyan, 40)
            )
            setOnClickListener { onClick() }
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        textCol.addView(
            TextView(context).apply {
                text = title
                textSize = 13f
                setTextColor(palette.onSurface)
                typeface = HmiFonts.sans(selected)
                maxLines = 1
            }
        )

        if (!subtitle.isNullOrBlank()) {
            textCol.addView(
                TextView(context).apply {
                    text = subtitle
                    textSize = 11.5f
                    setTextColor(palette.onSurfaceVariant)
                    typeface = HmiFonts.SANS_REGULAR
                    maxLines = 2
                    setPadding(0, dp(2), dp(8), 0)
                }
            )
        }

        row.addView(textCol)

        if (!badge.isNullOrBlank()) {
            row.addView(
                TextView(context).apply {
                    text = badge
                    textSize = 11f
                    typeface = HmiFonts.MONO_MEDIUM
                    fontFeatureSettings = "tnum"
                    setTextColor(badgeColor)
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                    background = ObsidianTokens.surfaceDrawable(
                        fillColor = ObsidianTokens.withAlpha(badgeColor, 34),
                        strokeColor = null,
                        radiusPx = dp(999).toFloat(),
                        strokeWidthPx = 0
                    )
                }
            )
        }

        return row
    }

    private class AnchorVisualState(
        val background: Drawable?,
        val textColors: List<Pair<TextView, ColorStateList>>,
        val imageTints: List<Pair<ImageView, ColorStateList?>>
    ) {
        fun restore(view: View) {
            view.background = background
            textColors.forEach { (tv, csl) -> tv.setTextColor(csl) }
            imageTints.forEach { (iv, tint) -> iv.imageTintList = tint }
        }
    }

    private fun captureAnchorState(view: View): AnchorVisualState {
        val textColors = mutableListOf<Pair<TextView, ColorStateList>>()
        val imageTints = mutableListOf<Pair<ImageView, ColorStateList?>>()
        fun walk(v: View) {
            when (v) {
                is TextView -> textColors.add(v to v.textColors)
                is ImageView -> imageTints.add(v to v.imageTintList)
                is ViewGroup -> {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
        }
        walk(view)
        return AnchorVisualState(
            background = view.background?.constantState?.newDrawable(view.resources)?.mutate() ?: view.background,
            textColors = textColors,
            imageTints = imageTints
        )
    }

    private fun applyOceanAnchorActive(view: View, palette: HmiPalette) {
        view.background = ObsidianTokens.surfaceDrawable(
            fillColor = palette.primary,
            strokeColor = null,
            radiusPx = ObsidianTokens.RADIUS_FULL_DP * view.resources.displayMetrics.density,
            strokeWidthPx = 0
        )
        fun walk(v: View) {
            when (v) {
                is TextView -> v.setTextColor(palette.onPrimary)
                is ImageView -> v.imageTintList = ColorStateList.valueOf(palette.onPrimary)
                is ViewGroup -> {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
        }
        walk(view)
    }
}
