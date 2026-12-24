package br.com.songplus.companion.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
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
 * Unified Obsidian Graphite HMI modal/dropdown builder for BYD Song Plus DM-i headunit.
 * Replaces raw framework AlertDialog popups with Precision Chamfer automotive surfaces,
 * 48dp+ touch targets, clear visual hierarchy, and high-contrast tonal states.
 */
object ObsidianDialogs {

    private val TONAL_PRIMARY_BG = Color.parseColor("#162922")
    private val TONAL_DANGER_BG = Color.parseColor("#2C1618")

    data class Option(
        val title: String,
        val subtitle: String? = null,
        val badge: String? = null,
        val badgeColor: Int = ObsidianTokens.PRIMARY,
        val selected: Boolean = false,
        val destructive: Boolean = false
    )

    private fun Int.dp(ctx: Context): Int =
        (this * ctx.resources.displayMetrics.density).roundToInt()

    private fun Float.dpF(ctx: Context): Float =
        this * ctx.resources.displayMetrics.density

    private fun isContextUsable(context: Context): Boolean {
        if (context is Activity) {
            return !context.isFinishing && !context.isDestroyed
        }
        return true
    }

    private fun rippleSurface(
        ctx: Context,
        fillColor: Int,
        strokeColor: Int? = ObsidianTokens.OUTLINE_VARIANT,
        radiusDp: Float = ObsidianTokens.RADIUS_CONTROL_DP,
        strokeWidthDp: Float = 1f,
        rippleColor: Int = ObsidianTokens.withAlpha(ObsidianTokens.PRIMARY, 42)
    ): RippleDrawable {
        val strokePx = (strokeWidthDp * ctx.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp.dpF(ctx)
            setColor(fillColor)
            if (strokeColor != null) {
                setStroke(strokePx, strokeColor)
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp.dpF(ctx)
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    private fun createShellDialog(
        context: Context,
        title: String,
        subtitle: String? = null,
        widthFraction: Float = 0.62f,
        maxWidthDp: Int = 680
    ): Pair<Dialog, LinearLayout> {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = ObsidianTokens.surfaceDrawable(
                fillColor = ObsidianTokens.SURFACE_CARD,
                strokeColor = ObsidianTokens.OUTLINE_VARIANT,
                radiusPx = ObsidianTokens.RADIUS_CARD_DP.dpF(context),
                strokeWidthPx = 1.dp(context).coerceAtLeast(1)
            )
            setPadding(20.dp(context), 18.dp(context), 20.dp(context), 18.dp(context))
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
            setTextColor(ObsidianTokens.ON_SURFACE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })

        if (!subtitle.isNullOrBlank()) {
            titleCol.addView(TextView(context).apply {
                text = subtitle
                setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setPadding(0, 3.dp(context), 0, 0)
            })
        }

        val btnClose = ImageView(context).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(ObsidianTokens.ON_SURFACE_VARIANT)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(9.dp(context), 9.dp(context), 9.dp(context), 9.dp(context))
            background = rippleSurface(
                context,
                fillColor = ObsidianTokens.SURFACE_LOW,
                strokeColor = ObsidianTokens.OUTLINE_VARIANT,
                radiusDp = ObsidianTokens.RADIUS_CONTROL_DP,
                rippleColor = ObsidianTokens.withAlpha(ObsidianTokens.ON_SURFACE, 32)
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
            setBackgroundColor(ObsidianTokens.OUTLINE_VARIANT)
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
            attrs.dimAmount = 0.68f
            val dm = context.resources.displayMetrics
            val targetPx = min(
                (dm.widthPixels * widthFraction).roundToInt(),
                maxWidthDp.dp(context)
            ).coerceAtLeast(min(320.dp(context), dm.widthPixels - 32.dp(context)))
            attrs.width = targetPx
            attrs.height = ViewGroup.LayoutParams.WRAP_CONTENT
            win.attributes = attrs
        }

        return dialog to root
    }

    private fun addFooter(
        context: Context,
        dialog: Dialog,
        root: LinearLayout,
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
            setBackgroundColor(ObsidianTokens.OUTLINE_VARIANT)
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
            val btnNeutral = styledButton(
                context = context,
                text = neutralText,
                primary = false,
                danger = false
            ) {
                dialog.dismiss()
                onNeutral?.invoke()
            }
            footer.addView(btnNeutral)
        }

        // Spacer
        footer.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })

        if (!negativeText.isNullOrBlank()) {
            val btnNeg = styledButton(
                context = context,
                text = negativeText,
                primary = false,
                danger = false
            ) {
                dialog.dismiss()
                onNegative?.invoke()
            }
            footer.addView(btnNeg)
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
     * Scrollable option list modal (dropdown replacement) with 48dp+ touch rows,
     * active tonal highlight, optional status badge, and right chevron.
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
        val (dialog, root) = createShellDialog(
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
                setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                gravity = Gravity.CENTER
                setPadding(12.dp(context), 20.dp(context), 12.dp(context), 20.dp(context))
            })
        } else {
            options.forEachIndexed { index, option ->
                val fillColor = when {
                    option.destructive -> TONAL_DANGER_BG
                    option.selected -> TONAL_PRIMARY_BG
                    else -> ObsidianTokens.SURFACE_LOW
                }
                val strokeColor = when {
                    option.destructive -> ObsidianTokens.withAlpha(ObsidianTokens.ERROR, 140)
                    option.selected -> ObsidianTokens.PRIMARY
                    else -> ObsidianTokens.OUTLINE_VARIANT
                }
                val strokeW = if (option.selected) 1.5f else 1f
                val ripple = when {
                    option.destructive -> ObsidianTokens.withAlpha(ObsidianTokens.ERROR, 45)
                    else -> ObsidianTokens.withAlpha(ObsidianTokens.PRIMARY, 42)
                }

                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = 52.dp(context)
                    setPadding(14.dp(context), 10.dp(context), 12.dp(context), 10.dp(context))
                    background = rippleSurface(context, fillColor, strokeColor, 8f, strokeW, ripple)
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
                            option.destructive -> ObsidianTokens.ERROR
                            option.selected -> ObsidianTokens.PRIMARY
                            else -> ObsidianTokens.ON_SURFACE
                        }
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                })

                if (!option.subtitle.isNullOrBlank()) {
                    textCol.addView(TextView(context).apply {
                        text = option.subtitle
                        setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        setPadding(0, 2.dp(context), 0, 0)
                    })
                }

                row.addView(textCol)

                if (!option.badge.isNullOrBlank()) {
                    row.addView(TextView(context).apply {
                        text = option.badge
                        setTextColor(option.badgeColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        typeface = Typeface.create("sans-serif", Typeface.BOLD)
                        setPadding(8.dp(context), 4.dp(context), 8.dp(context), 4.dp(context))
                        background = ObsidianTokens.surfaceDrawable(
                            fillColor = ObsidianTokens.withAlpha(option.badgeColor, 28),
                            strokeColor = ObsidianTokens.withAlpha(option.badgeColor, 95),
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
                            option.destructive -> ObsidianTokens.ERROR
                            option.selected -> ObsidianTokens.PRIMARY
                            else -> ObsidianTokens.OUTLINE
                        }
                    )
                    layoutParams = LinearLayout.LayoutParams(18.dp(context), 18.dp(context))
                })

                listContainer.addView(row)
            }
        }

        scroll.addView(listContainer)
        root.addView(scroll)

        // Cap scroll height so dialog never overflows short landscape headunit screens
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
            neutralText = neutralText,
            onNeutral = onNeutral,
            negativeText = cancelText,
            positiveText = null
        )

        dialog.show()
        return dialog
    }

    /**
     * Clean confirmation / informational modal.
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
        val (dialog, root) = createShellDialog(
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
            setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(3f.dpF(context), 1.05f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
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
     * Custom-content modal wrapped in the unified Obsidian Graphite HMI chrome.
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
        val (dialog, root) = createShellDialog(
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
     * Styled Obsidian EditText with 46dp minHeight and Precision Chamfer border.
     */
    fun styledInput(
        context: Context,
        hint: String,
        initialText: String = "",
        inputType: Int = InputType.TYPE_CLASS_TEXT
    ): EditText = EditText(context).apply {
        this.hint = hint
        setText(initialText)
        this.inputType = inputType
        minimumHeight = 46.dp(context)
        setBackgroundResource(R.drawable.bg_input_obsidian)
        setTextColor(ObsidianTokens.ON_SURFACE)
        setHintTextColor(ObsidianTokens.OUTLINE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(14.dp(context), 10.dp(context), 14.dp(context), 10.dp(context))
        isSingleLine = (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    /**
     * Styled uppercase/muted form label.
     */
    fun styledLabel(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        setPadding(0, 6.dp(context), 0, 5.dp(context))
    }

    /**
     * Styled 42dp Obsidian action button (secondary / primary / danger).
     */
    fun styledButton(
        context: Context,
        text: String,
        primary: Boolean = false,
        danger: Boolean = false,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        this.text = text
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        setPadding(16.dp(context), 0, 16.dp(context), 0)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            42.dp(context)
        )

        val (bgFill, stroke, fg, ripple) = when {
            danger -> arrayOf(
                ObsidianTokens.ERROR_CONTAINER,
                ObsidianTokens.withAlpha(ObsidianTokens.ERROR, 160),
                ObsidianTokens.ERROR,
                ObsidianTokens.withAlpha(ObsidianTokens.ERROR, 60)
            )
            primary -> arrayOf(
                ObsidianTokens.PRIMARY,
                ObsidianTokens.PRIMARY,
                ObsidianTokens.ON_PRIMARY,
                ObsidianTokens.withAlpha(ObsidianTokens.ON_PRIMARY, 45)
            )
            else -> arrayOf(
                ObsidianTokens.SURFACE_HIGH,
                ObsidianTokens.OUTLINE_VARIANT,
                ObsidianTokens.ON_SURFACE,
                ObsidianTokens.withAlpha(ObsidianTokens.PRIMARY, 36)
            )
        }
        setTextColor(fg)
        background = rippleSurface(
            ctx = context,
            fillColor = bgFill,
            strokeColor = stroke,
            radiusDp = ObsidianTokens.RADIUS_CONTROL_DP,
            strokeWidthDp = 1f,
            rippleColor = ripple
        )
        setOnClickListener { onClick() }
    }
}
