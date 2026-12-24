package br.com.songplus.companion.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import br.com.songplus.companion.R
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Unified Dual-Template (Oceano Translúcido & Obsidian Graphite) modal and dropdown builder
 * for BYD Song Plus DM-i headunit.
 *
 * Automatically resolves [HmiPalette] from [ObsidianTokens.palette] so every option list,
 * confirmation modal, custom dialog, form input, and button harmonizes with the active
 * CockpitTheme without duplicate dialog implementations.
 */
object ObsidianDialogs {

    data class Option(
        val title: String,
        val subtitle: String? = null,
        val badge: String? = null,
        val badgeColor: Int = ObsidianTokens.PRIMARY,
        val selected: Boolean = false,
        val destructive: Boolean = false
    )

    private fun Int.dp(ctx: Context): Int = HmiUiUtils.dp(ctx, this)
    private fun Float.dpF(ctx: Context): Float = HmiUiUtils.dpF(ctx, this)

    private fun isContextUsable(context: Context): Boolean {
        if (context is Activity) {
            return !context.isFinishing && !context.isDestroyed
        }
        return true
    }

    fun rippleSurface(
        ctx: Context,
        fillColor: Int,
        strokeColor: Int? = ObsidianTokens.palette(ctx).outlineVariant,
        radiusDp: Float = ObsidianTokens.palette(ctx).controlRadiusDp,
        strokeWidthDp: Float = 1f,
        rippleColor: Int = ObsidianTokens.withAlpha(ObsidianTokens.palette(ctx).primary, 42)
    ): RippleDrawable = ObsidianTokens.rippleSurface(
        context = ctx,
        fillColor = fillColor,
        strokeColor = strokeColor,
        radiusDp = radiusDp,
        strokeWidthDp = strokeWidthDp,
        rippleColor = rippleColor
    )

    fun cardSurface(
        context: Context,
        elevated: Boolean = false
    ): GradientDrawable {
        val p = ObsidianTokens.palette(context)
        val fill = if (elevated) p.surfaceCard else p.surfaceLow
        return ObsidianTokens.surfaceDrawable(
            fillColor = fill,
            strokeColor = p.outlineVariant,
            radiusPx = p.rowRadiusDp.dpF(context),
            strokeWidthPx = 1.dp(context).coerceAtLeast(1)
        )
    }

    fun pillSurface(
        context: Context,
        active: Boolean,
        accentMint: Boolean = false
    ): GradientDrawable {
        val p = ObsidianTokens.palette(context)
        val activeFill = if (accentMint) p.mint else p.primary
        return ObsidianTokens.surfaceDrawable(
            fillColor = if (active) activeFill else p.surfaceLow,
            strokeColor = if (active) null else p.outlineVariant,
            radiusPx = ObsidianTokens.RADIUS_FULL_DP.dpF(context),
            strokeWidthPx = if (active) 0 else 1.dp(context).coerceAtLeast(1)
        )
    }

    private fun resolveOptionBadgeColor(palette: HmiPalette, rawColor: Int): Int {
        if (!palette.isOcean) return rawColor
        return when (rawColor) {
            ObsidianTokens.PRIMARY -> palette.mint
            ObsidianTokens.EV_CYAN -> palette.cyan
            ObsidianTokens.ON_SURFACE_VARIANT, ObsidianTokens.OUTLINE -> palette.onSurfaceVariant
            else -> rawColor
        }
    }

    private fun createShellDialog(
        context: Context,
        title: String,
        subtitle: String? = null,
        widthFraction: Float = 0.62f,
        maxWidthDp: Int = 680
    ): Triple<Dialog, LinearLayout, HmiPalette> {
        val palette = ObsidianTokens.palette(context)
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = ObsidianTokens.surfaceDrawable(
                fillColor = palette.modalBg,
                strokeColor = palette.outlineVariant,
                radiusPx = palette.cardRadiusDp.dpF(context),
                strokeWidthPx = 1.dp(context).coerceAtLeast(1)
            )
            val padH = (if (palette.isOcean) 22 else 20).dp(context)
            val padV = (if (palette.isOcean) 20 else 18).dp(context)
            setPadding(padH, padV, padH, padV)
        }

        // Header row
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 14.dp(context)
            }
        }

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 12.dp(context)
            }
        }

        titleCol.addView(TextView(context).apply {
            text = title
            setTextColor(palette.onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = HmiFonts.SANS_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })

        if (!subtitle.isNullOrBlank()) {
            titleCol.addView(TextView(context).apply {
                text = subtitle
                setTextColor(palette.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = HmiFonts.SANS_REGULAR
                fontFeatureSettings = "tnum"
                setPadding(0, 3.dp(context), 0, 0)
            })
        }

        val closeRadius = if (palette.isOcean) ObsidianTokens.RADIUS_FULL_DP else ObsidianTokens.RADIUS_CONTROL_DP
        val btnClose = ImageView(context).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(palette.onSurfaceVariant)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(9.dp(context), 9.dp(context), 9.dp(context), 9.dp(context))
            background = rippleSurface(
                context,
                fillColor = palette.surfaceLow,
                strokeColor = palette.outlineVariant,
                radiusDp = closeRadius,
                rippleColor = ObsidianTokens.withAlpha(palette.onSurface, 32)
            )
            layoutParams = LinearLayout.LayoutParams(36.dp(context), 36.dp(context))
            contentDescription = "Fechar"
            setOnClickListener { dialog.dismiss() }
        }

        header.addView(titleCol)
        header.addView(btnClose)
        root.addView(header)

        // Subtle divider
        root.addView(View(context).apply {
            setBackgroundColor(palette.outlineVariant)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1.dp(context).coerceAtLeast(1)
            ).apply {
                bottomMargin = 14.dp(context)
            }
        })

        dialog.setContentView(root)
        dialog.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val attrs = win.attributes
            attrs.dimAmount = if (palette.isOcean) 0.74f else 0.68f
            val dm = context.resources.displayMetrics
            val targetPx = min(
                (dm.widthPixels * widthFraction).roundToInt(),
                maxWidthDp.dp(context)
            ).coerceAtLeast(min(320.dp(context), dm.widthPixels - 32.dp(context)))
            attrs.width = targetPx
            attrs.height = ViewGroup.LayoutParams.WRAP_CONTENT
            win.attributes = attrs
        }

        return Triple(dialog, root, palette)
    }

    private fun addFooter(
        context: Context,
        dialog: Dialog,
        root: LinearLayout,
        palette: HmiPalette,
        neutralText: String? = null,
        onNeutral: (() -> Unit)? = null,
        negativeText: String? = "Fechar",
        onNegative: (() -> Unit)? = null,
        positiveText: String? = null,
        destructivePositive: Boolean = false,
        dismissOnPositive: Boolean = true,
        onPositive: (() -> Unit)? = null
    ) {
        if (neutralText == null && negativeText == null && positiveText == null) return

        root.addView(View(context).apply {
            setBackgroundColor(palette.outlineVariant)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1.dp(context).coerceAtLeast(1)
            ).apply {
                topMargin = 14.dp(context)
                bottomMargin = 12.dp(context)
            }
        })

        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        if (!neutralText.isNullOrBlank()) {
            footer.addView(
                styledButton(
                    context = context,
                    text = neutralText,
                    primary = false,
                    danger = false
                ) {
                    dialog.dismiss()
                    onNeutral?.invoke()
                }
            )
        }

        footer.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })

        if (!negativeText.isNullOrBlank()) {
            footer.addView(
                styledButton(
                    context = context,
                    text = negativeText,
                    primary = false,
                    danger = false
                ) {
                    dialog.dismiss()
                    onNegative?.invoke()
                }
            )
        }

        if (!positiveText.isNullOrBlank()) {
            val btnPos = styledButton(
                context = context,
                text = positiveText,
                primary = !destructivePositive,
                danger = destructivePositive
            ) {
                if (dismissOnPositive) dialog.dismiss()
                onPositive?.invoke()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    42.dp(context)
                ).apply {
                    marginStart = 8.dp(context)
                }
            }
            footer.addView(btnPos)
        }

        root.addView(footer)
    }

    /**
     * Scrollable option list modal (dropdown replacement) with 52dp+ touch rows,
     * active tonal highlight, optional status badge, and right chevron — styled
     * automatically for either Oceano Translúcido or Obsidian Graphite.
     */
    fun showOptionList(
        context: Context,
        title: String,
        subtitle: String? = null,
        options: List<Option>,
        cancelText: String = "Fechar",
        neutralText: String? = null,
        onNeutral: (() -> Unit)? = null,
        widthFraction: Float = 0.56f,
        maxWidthDp: Int = 620,
        onSelect: (index: Int) -> Unit
    ): Dialog? {
        if (!isContextUsable(context)) return null
        val (dialog, root, palette) = createShellDialog(
            context = context,
            title = title,
            subtitle = subtitle,
            widthFraction = widthFraction,
            maxWidthDp = maxWidthDp
        )

        val maxListHeightPx = (context.resources.displayMetrics.heightPixels * 0.56f).roundToInt()
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        if (options.isEmpty()) {
            listContainer.addView(TextView(context).apply {
                text = "Nenhuma opção disponível."
                setTextColor(palette.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = HmiFonts.SANS_REGULAR
                gravity = Gravity.CENTER
                setPadding(12.dp(context), 20.dp(context), 12.dp(context), 20.dp(context))
            })
        } else {
            options.forEachIndexed { index, option ->
                val fillColor = when {
                    option.destructive -> palette.tonalDangerBg
                    option.selected -> palette.tonalActiveBg
                    else -> palette.surfaceLow
                }
                val strokeColor = when {
                    option.destructive -> ObsidianTokens.withAlpha(palette.error, 140)
                    option.selected -> palette.primary
                    else -> palette.outlineVariant
                }
                val strokeW = if (option.selected) 1.5f else 1f
                val ripple = when {
                    option.destructive -> ObsidianTokens.withAlpha(palette.error, 45)
                    else -> ObsidianTokens.withAlpha(palette.primary, 42)
                }

                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = 52.dp(context)
                    setPadding(15.dp(context), 10.dp(context), 13.dp(context), 10.dp(context))
                    background = rippleSurface(
                        context,
                        fillColor,
                        strokeColor,
                        palette.rowRadiusDp,
                        strokeW,
                        ripple
                    )
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (index > 0) topMargin = 8.dp(context)
                    }
                    setOnClickListener {
                        dialog.dismiss()
                        onSelect(index)
                    }
                }

                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = 10.dp(context)
                    }
                }

                textCol.addView(TextView(context).apply {
                    text = option.title
                    setTextColor(
                        when {
                            option.destructive -> palette.error
                            option.selected -> palette.primary
                            else -> palette.onSurface
                        }
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = HmiFonts.SANS_BOLD
                })

                if (!option.subtitle.isNullOrBlank()) {
                    textCol.addView(TextView(context).apply {
                        text = option.subtitle
                        setTextColor(palette.onSurfaceVariant)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = HmiFonts.SANS_REGULAR
                        fontFeatureSettings = "tnum"
                        setPadding(0, 2.dp(context), 0, 0)
                    })
                }

                row.addView(textCol)

                if (!option.badge.isNullOrBlank()) {
                    val badgeTone = resolveOptionBadgeColor(palette, option.badgeColor)
                    row.addView(TextView(context).apply {
                        text = option.badge
                        setTextColor(badgeTone)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        typeface = HmiFonts.MONO_BOLD
                        fontFeatureSettings = "tnum"
                        setPadding(9.dp(context), 4.dp(context), 9.dp(context), 4.dp(context))
                        background = ObsidianTokens.surfaceDrawable(
                            fillColor = ObsidianTokens.withAlpha(badgeTone, 30),
                            strokeColor = ObsidianTokens.withAlpha(badgeTone, 100),
                            radiusPx = ObsidianTokens.RADIUS_FULL_DP.dpF(context),
                            strokeWidthPx = 1.dp(context).coerceAtLeast(1)
                        )
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            marginEnd = 6.dp(context)
                        }
                    })
                }

                row.addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_chevron_right)
                    imageTintList = ColorStateList.valueOf(
                        when {
                            option.destructive -> palette.error
                            option.selected -> palette.primary
                            else -> palette.outline
                        }
                    )
                    layoutParams = LinearLayout.LayoutParams(18.dp(context), 18.dp(context))
                })

                listContainer.addView(row)
            }
        }

        scroll.addView(listContainer)
        root.addView(scroll)

        scroll.post {
            if (listContainer.height > maxListHeightPx && maxListHeightPx > 0) {
                scroll.layoutParams = scroll.layoutParams.apply { height = maxListHeightPx }
                scroll.requestLayout()
            }
        }

        addFooter(
            context = context,
            dialog = dialog,
            root = root,
            palette = palette,
            neutralText = neutralText,
            onNeutral = onNeutral,
            negativeText = cancelText,
            positiveText = null
        )

        dialog.show()
        return dialog
    }

    /**
     * Clean confirmation / informational modal matching active Oceano or Obsidian template.
     */
    fun showConfirm(
        context: Context,
        title: String,
        message: String,
        subtitle: String? = null,
        positiveText: String = "Confirmar",
        negativeText: String? = "Cancelar",
        destructive: Boolean = false,
        widthFraction: Float = 0.50f,
        maxWidthDp: Int = 540,
        onNegative: (() -> Unit)? = null,
        onPositive: (() -> Unit)? = null
    ): Dialog? {
        if (!isContextUsable(context)) return null
        val (dialog, root, palette) = createShellDialog(
            context = context,
            title = title,
            subtitle = subtitle,
            widthFraction = widthFraction,
            maxWidthDp = maxWidthDp
        )

        val maxBodyPx = (context.resources.displayMetrics.heightPixels * 0.52f).roundToInt()
        val scroll = ScrollView(context)
        val body = TextView(context).apply {
            text = message
            setTextColor(palette.onSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(3f.dpF(context), 1.05f)
            typeface = HmiFonts.SANS_REGULAR
        }
        scroll.addView(body)
        root.addView(scroll)

        scroll.post {
            if (body.height > maxBodyPx && maxBodyPx > 0) {
                scroll.layoutParams = scroll.layoutParams.apply { height = maxBodyPx }
                scroll.requestLayout()
            }
        }

        addFooter(
            context = context,
            dialog = dialog,
            root = root,
            palette = palette,
            negativeText = negativeText,
            onNegative = onNegative,
            positiveText = positiveText,
            destructivePositive = destructive,
            onPositive = onPositive
        )

        dialog.show()
        return dialog
    }

    /**
     * Custom-content modal wrapped in unified Oceano Translúcido or Obsidian Graphite chrome.
     */
    fun showCustom(
        context: Context,
        title: String,
        subtitle: String? = null,
        content: View,
        positiveText: String? = null,
        negativeText: String? = "Fechar",
        neutralText: String? = null,
        destructivePositive: Boolean = false,
        dismissOnPositive: Boolean = true,
        widthFraction: Float = 0.62f,
        maxWidthDp: Int = 680,
        onNeutral: (() -> Unit)? = null,
        onNegative: (() -> Unit)? = null,
        onPositive: (() -> Unit)? = null
    ): Dialog? {
        if (!isContextUsable(context)) return null
        val (dialog, root, palette) = createShellDialog(
            context = context,
            title = title,
            subtitle = subtitle,
            widthFraction = widthFraction,
            maxWidthDp = maxWidthDp
        )

        val maxContentPx = (context.resources.displayMetrics.heightPixels * 0.60f).roundToInt()
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(content)
        root.addView(scroll)

        scroll.post {
            if (content.height > maxContentPx && maxContentPx > 0) {
                scroll.layoutParams = scroll.layoutParams.apply { height = maxContentPx }
                scroll.requestLayout()
            }
        }

        addFooter(
            context = context,
            dialog = dialog,
            root = root,
            palette = palette,
            neutralText = neutralText,
            onNeutral = onNeutral,
            negativeText = negativeText,
            onNegative = onNegative,
            positiveText = positiveText,
            destructivePositive = destructivePositive,
            dismissOnPositive = dismissOnPositive,
            onPositive = onPositive
        )

        dialog.show()
        return dialog
    }

    /**
     * Styled form input matching active Oceano (`16dp` translucent input) or Obsidian (`8dp` chamfer).
     */
    fun styledInput(
        context: Context,
        hint: String,
        initialText: String = "",
        inputType: Int = InputType.TYPE_CLASS_TEXT
    ): EditText {
        val palette = ObsidianTokens.palette(context)
        return EditText(context).apply {
            this.hint = hint
            setText(initialText)
            this.inputType = inputType
            minimumHeight = 46.dp(context)
            setBackgroundResource(palette.inputDrawableRes)
            setTextColor(palette.onSurface)
            setHintTextColor(palette.outline)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = HmiFonts.SANS_REGULAR
            fontFeatureSettings = "tnum"
            setPadding(14.dp(context), 10.dp(context), 14.dp(context), 10.dp(context))
            isSingleLine = (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    /**
     * Styled uppercase/muted form label matching active Oceano or Obsidian template.
     */
    fun styledLabel(context: Context, text: String): TextView {
        val palette = ObsidianTokens.palette(context)
        return TextView(context).apply {
            this.text = text
            setTextColor(if (palette.isOcean) palette.cyan else palette.onSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.05f
            typeface = HmiFonts.SANS_BOLD
            setPadding(0, 6.dp(context), 0, 5.dp(context))
        }
    }

    /**
     * Styled 42dp action button (secondary / primary / danger) matching active template:
     * pill capsule (`999dp`) in Oceano Translúcido, `8dp` Precision Chamfer in Obsidian Graphite.
     */
    fun styledButton(
        context: Context,
        text: String,
        primary: Boolean = false,
        danger: Boolean = false,
        onClick: () -> Unit
    ): TextView {
        val palette = ObsidianTokens.palette(context)
        val btnRadiusDp = if (palette.isOcean) ObsidianTokens.RADIUS_FULL_DP else ObsidianTokens.RADIUS_CONTROL_DP
        return TextView(context).apply {
            this.text = text
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = if (primary || danger || !palette.isOcean) HmiFonts.SANS_BOLD else HmiFonts.SANS_MEDIUM
            val padH = (if (palette.isOcean) 18 else 16).dp(context)
            setPadding(padH, 0, padH, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                42.dp(context)
            )

            val (bgFill, stroke, fg, ripple) = when {
                danger -> arrayOf(
                    palette.errorContainer,
                    ObsidianTokens.withAlpha(palette.error, 160),
                    palette.error,
                    ObsidianTokens.withAlpha(palette.error, 60)
                )
                primary -> arrayOf(
                    palette.primary,
                    palette.primary,
                    palette.onPrimary,
                    ObsidianTokens.withAlpha(palette.onPrimary, 45)
                )
                else -> arrayOf(
                    if (palette.isOcean) ObsidianTokens.OCEAN_PILL_FILL else palette.surfaceHigh,
                    palette.outlineVariant,
                    palette.onSurface,
                    ObsidianTokens.withAlpha(palette.primary, 36)
                )
            }
            setTextColor(fg)
            background = rippleSurface(
                ctx = context,
                fillColor = bgFill,
                strokeColor = stroke,
                radiusDp = btnRadiusDp,
                strokeWidthDp = 1f,
                rippleColor = ripple
            )
            setOnClickListener { onClick() }
        }
    }
}
