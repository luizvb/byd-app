package br.com.songplus.companion.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import br.com.songplus.companion.R
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SplitPreset
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.split.FreeformSplitManager
import br.com.songplus.companion.split.InstalledAppsCatalog
import br.com.songplus.companion.split.SplitLayout
import br.com.songplus.companion.split.WindowRect

/**
 * Lightweight proportional screen preview showing how App 1 and App 2 will be placed
 * inside the BYD DiLink 3.0 display (e.g. 1920x1080 with top/bottom safe bars).
 */
class SplitPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var layout: SplitLayout? = null
        set(value) {
            field = value
            invalidate()
        }

    var app1Label: String = "App 1"
        set(value) {
            field = value
            invalidate()
        }

    var app2Label: String = "App 2"
        set(value) {
            field = value
            invalidate()
        }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#191C21") }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E3036")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val safePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#191C21") }
    private val app1Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1E3A5F") }
    private val app1Stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val app2Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1D3B31") }
    private val app2Stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4EDEA3")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E1E2E9")
        textAlign = Paint.Align.CENTER
        textSize = 24f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A9ABB2")
        textAlign = Paint.Align.CENTER
        textSize = 18f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val l = layout ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || l.screenW <= 0 || l.screenH <= 0) return

        val screenRect = RectF(2f, 2f, w - 2f, h - 2f)
        canvas.drawRoundRect(screenRect, 14f, 14f, bgPaint)
        canvas.drawRoundRect(screenRect, 14f, 14f, borderPaint)

        val sx = w / l.screenW.toFloat()
        val sy = h / l.screenH.toFloat()

        // BYD top & bottom safe area indicators
        if (l.topBound > 0) {
            canvas.drawRect(2f, 2f, w - 2f, l.topBound * sy, safePaint)
        }
        if (l.bottomBound < l.screenH) {
            canvas.drawRect(2f, l.bottomBound * sy, w - 2f, h - 2f, safePaint)
        }

        drawAppRect(canvas, l.app1Rect, sx, sy, app1Paint, app1Stroke, app1Label)
        drawAppRect(canvas, l.app2Rect, sx, sy, app2Paint, app2Stroke, app2Label)
    }

    private fun drawAppRect(
        canvas: Canvas,
        r: WindowRect,
        sx: Float,
        sy: Float,
        fill: Paint,
        stroke: Paint,
        label: String
    ) {
        val rf = RectF(r.left * sx + 2f, r.top * sy + 2f, r.right * sx - 2f, r.bottom * sy - 2f)
        canvas.drawRoundRect(rf, 10f, 10f, fill)
        canvas.drawRoundRect(rf, 10f, 10f, stroke)
        if (rf.width() > 60f && rf.height() > 36f) {
            val cx = rf.centerX()
            val cy = rf.centerY()
            val short = if (label.length > 14) label.take(13) + "…" else label
            textPaint.textSize = (rf.height() * 0.19f).coerceIn(14f, 24f)
            subPaint.textSize = (rf.height() * 0.14f).coerceIn(11f, 18f)
            canvas.drawText(short, cx, cy - 2f, textPaint)
            canvas.drawText("${r.width}×${r.height}", cx, cy + subPaint.textSize + 4f, subPaint)
        }
    }
}

object SplitDialogs {

    /**
     * Full custom dimensions dialog: independent X, Y, Width, Height for App 1 and App 2,
     * plus BYD safe-area top/bottom margins and gap between apps, with live visual preview.
     */
    fun showCustomDimensionsDialog(
        context: Context,
        prefs: AppPrefs,
        screenW: Int = 1920,
        screenH: Int = 1080,
        app1Pkg: String = prefs.app1Package,
        app2Pkg: String = prefs.app2Package,
        onSaved: (SplitLayout) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * density).toInt() }

        val initialLayout = FreeformSplitManager.computeSplitLayout(
            screenW = screenW,
            screenH = screenH,
            ratioPercent = prefs.splitRatioPercent,
            gapPx = prefs.splitDividerGapPx,
            orientation = prefs.splitOrientation,
            topMarginPref = prefs.splitTopMarginPx,
            bottomMarginPref = prefs.splitBottomMarginPx,
            customApp1Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp1CustomBounds else null,
            customApp2Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp2CustomBounds else null
        )

        val preview = SplitPreviewView(context).apply {
            layout = initialLayout
            app1Label = InstalledAppsCatalog.getAppLabel(context, app1Pkg)
            app2Label = InstalledAppsCatalog.getAppLabel(context, app2Pkg)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        root.addView(preview, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(128)
        ).apply { bottomMargin = dp(10) })

        val cbManual = CheckBox(context).apply {
            text = "Modo livre (posição X/Y e tamanho independentes para cada app)"
            isChecked = prefs.splitFreeformManualEnabled
            setTextColor(ObsidianTokens.ON_SURFACE)
            textSize = 12.5f
            minimumHeight = dp(48)
        }
        root.addView(cbManual)

        fun numField(value: Int): EditText = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(value.toString())
            setTextColor(ObsidianTokens.ON_SURFACE)
            setHintTextColor(ObsidianTokens.OUTLINE)
            textSize = 13f
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            minimumHeight = dp(46)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundResource(R.drawable.bg_input_obsidian)
        }

        fun makeBoundsRow(title: String, colorHex: String, rect: WindowRect): Triple<LinearLayout, List<EditText>, View> {
            val etX = numField(rect.left)
            val etY = numField(rect.top)
            val etW = numField(rect.width)
            val etH = numField(rect.height)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, 0)
                addView(TextView(context).apply {
                    text = title
                    setTextColor(Color.parseColor(colorHex))
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                })
                val grid = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(4), 0, 0)
                    listOf("X (px)" to etX, "Y (px)" to etY, "Largura" to etW, "Altura" to etH).forEachIndexed { idx, (lbl, et) ->
                        addView(LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                if (idx > 0) marginStart = dp(6)
                            }
                            addView(TextView(context).apply {
                                text = lbl
                                setTextColor(Color.parseColor("#A9ABB2"))
                                textSize = 10.5f
                            })
                            addView(et)
                        })
                    }
                }
                addView(grid)
            }
            return Triple(row, listOf(etX, etY, etW, etH), row)
        }

        val (row1, f1, _) = makeBoundsRow("App 1 · ${preview.app1Label}", "#38BDF8", initialLayout.app1Rect)
        val (row2, f2, _) = makeBoundsRow("App 2 · ${preview.app2Label}", "#4EDEA3", initialLayout.app2Rect)
        root.addView(row1)
        root.addView(row2)

        // Margins & divider gap
        val etTop = numField(prefs.splitTopMarginPx)
        val etBottom = numField(prefs.splitBottomMarginPx)
        val etGap = numField(prefs.splitDividerGapPx)
        root.addView(TextView(context).apply {
            text = "Margens da tela & divisória (-1 = padrão seguro BYD 80/90px)"
            setTextColor(Color.parseColor("#A9ABB2"))
            textSize = 11.5f
            setPadding(0, dp(12), 0, dp(4))
        })
        root.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf("Topo (px)" to etTop, "Inferior (px)" to etBottom, "Espaço (gap)" to etGap).forEachIndexed { idx, (lbl, et) ->
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(6)
                    }
                    addView(TextView(context).apply {
                        text = lbl
                        setTextColor(Color.parseColor("#A9ABB2"))
                        textSize = 10.5f
                    })
                    addView(et)
                })
            }
        })

        fun currentRects(): Pair<WindowRect, WindowRect> {
            val r1 = WindowRect(
                f1[0].text.toString().toIntOrNull() ?: initialLayout.app1Rect.left,
                f1[1].text.toString().toIntOrNull() ?: initialLayout.app1Rect.top,
                (f1[0].text.toString().toIntOrNull() ?: initialLayout.app1Rect.left) +
                    (f1[2].text.toString().toIntOrNull() ?: initialLayout.app1Rect.width),
                (f1[1].text.toString().toIntOrNull() ?: initialLayout.app1Rect.top) +
                    (f1[3].text.toString().toIntOrNull() ?: initialLayout.app1Rect.height)
            ).clamped(screenW, screenH)
            val r2 = WindowRect(
                f2[0].text.toString().toIntOrNull() ?: initialLayout.app2Rect.left,
                f2[1].text.toString().toIntOrNull() ?: initialLayout.app2Rect.top,
                (f2[0].text.toString().toIntOrNull() ?: initialLayout.app2Rect.left) +
                    (f2[2].text.toString().toIntOrNull() ?: initialLayout.app2Rect.width),
                (f2[1].text.toString().toIntOrNull() ?: initialLayout.app2Rect.top) +
                    (f2[3].text.toString().toIntOrNull() ?: initialLayout.app2Rect.height)
            ).clamped(screenW, screenH)
            return r1 to r2
        }

        fun updatePreview() {
            val topPref = (etTop.text.toString().toIntOrNull() ?: -1).coerceIn(-1, 400)
            val botPref = (etBottom.text.toString().toIntOrNull() ?: -1).coerceIn(-1, 400)
            val gapPref = (etGap.text.toString().toIntOrNull() ?: 8).coerceIn(0, 48)
            val (r1, r2) = currentRects()
            preview.layout = FreeformSplitManager.computeSplitLayout(
                screenW = screenW,
                screenH = screenH,
                ratioPercent = prefs.splitRatioPercent,
                gapPx = gapPref,
                orientation = prefs.splitOrientation,
                topMarginPref = topPref,
                bottomMarginPref = botPref,
                customApp1Bounds = if (cbManual.isChecked) r1.toCsv() else null,
                customApp2Bounds = if (cbManual.isChecked) r2.toCsv() else null
            )
            val alpha = if (cbManual.isChecked) 1f else 0.55f
            row1.alpha = alpha
            row2.alpha = alpha
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = updatePreview()
        }
        (f1 + f2 + listOf(etTop, etBottom, etGap)).forEach { it.addTextChangedListener(watcher) }
        cbManual.setOnCheckedChangeListener { _, _ -> updatePreview() }
        updatePreview()

        ObsidianDialogs.showCustom(
            context = context,
            title = "Dimensões livres do Split",
            subtitle = "Tela ${screenW}×${screenH} · ajuste posição, tamanho e margens",
            content = root,
            neutralText = "Resetar padrão",
            onNeutral = {
                prefs.splitFreeformManualEnabled = false
                prefs.splitApp1CustomBounds = ""
                prefs.splitApp2CustomBounds = ""
                prefs.splitTopMarginPx = -1
                prefs.splitBottomMarginPx = -1
                prefs.splitDividerGapPx = 8
                val def = FreeformSplitManager.computeSplitLayout(
                    screenW = screenW,
                    screenH = screenH,
                    ratioPercent = prefs.splitRatioPercent,
                    gapPx = 8,
                    orientation = prefs.splitOrientation
                )
                onSaved(def)
            },
            positiveText = "Salvar",
            onPositive = {
                val topPref = (etTop.text.toString().toIntOrNull() ?: -1).coerceIn(-1, 400)
                val botPref = (etBottom.text.toString().toIntOrNull() ?: -1).coerceIn(-1, 400)
                val gapPref = (etGap.text.toString().toIntOrNull() ?: 8).coerceIn(0, 48)
                prefs.splitTopMarginPx = topPref
                prefs.splitBottomMarginPx = botPref
                prefs.splitDividerGapPx = gapPref
                prefs.splitFreeformManualEnabled = cbManual.isChecked
                val (r1, r2) = currentRects()
                if (cbManual.isChecked) {
                    prefs.splitApp1CustomBounds = r1.toCsv()
                    prefs.splitApp2CustomBounds = r2.toCsv()
                }
                val finalLayout = FreeformSplitManager.computeSplitLayout(
                    screenW = screenW,
                    screenH = screenH,
                    ratioPercent = prefs.splitRatioPercent,
                    gapPx = gapPref,
                    orientation = prefs.splitOrientation,
                    topMarginPref = topPref,
                    bottomMarginPref = botPref,
                    customApp1Bounds = if (cbManual.isChecked) r1.toCsv() else null,
                    customApp2Bounds = if (cbManual.isChecked) r2.toCsv() else null
                )
                onSaved(finalLayout)
            },
            negativeText = "Cancelar",
            widthFraction = 0.68f,
            maxWidthDp = 760
        )
    }

    /**
     * Interactive split composer accessible directly from the Launcher: pick ANY 2 installed apps,
     * choose orientation (Horizontal / Vertical), adjust ratio (15..85%), preview live, save preset,
     * and launch immediately.
     */
    fun showSplitComposerDialog(
        context: Context,
        prefs: AppPrefs,
        splitPresetRepo: SplitPresetRepository,
        onLaunch: (pkg1: String, pkg2: String, ratio: Int, orientation: String) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * density).toInt() }

        var pkg1 = prefs.app1Package
        var pkg2 = prefs.app2Package
        var ratio = prefs.splitRatioPercent
        var selectedOrientation = prefs.splitOrientation
        var useManualBounds = prefs.splitFreeformManualEnabled
        var selectedMode = prefs.splitMode

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(4))
        }

        val preview = SplitPreviewView(context)
        root.addView(preview, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(124)
        ).apply { bottomMargin = dp(10) })

        fun makeBtn(label: String): TextView = TextView(context).apply {
            text = label
            setTextColor(ObsidianTokens.ON_SURFACE)
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumHeight = dp(44)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(ObsidianTokens.SURFACE_LOW)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), ObsidianTokens.OUTLINE_VARIANT)
            }
        }

        // Split engine mode selector (3 modes: Native / Overlay / Freeform)
        val btnModeNative = makeBtn("Split Nativo").apply { textSize = 11.5f; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val btnModeOverlay = makeBtn("Sobrepor Apps").apply { textSize = 11.5f; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val btnModeFreeform = makeBtn("Freeform (ADB)").apply { textSize = 11.5f; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
            addView(btnModeNative, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnModeOverlay, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
            addView(btnModeFreeform, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        }
        root.addView(modeRow)

        val btnApp1 = makeBtn("")
        val btnSwap = makeBtn("⇄")
        val btnApp2 = makeBtn("")
        val appsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(btnApp1, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnSwap, LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
            })
            addView(btnApp2, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(appsRow)

        val tvRatio = TextView(context).apply {
            setTextColor(ObsidianTokens.ON_SURFACE)
            textSize = 13f
            fontFeatureSettings = "tnum"
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(4))
        }
        root.addView(tvRatio)

        val seek = SeekBar(context).apply {
            max = FreeformSplitManager.MAX_RATIO - FreeformSplitManager.MIN_RATIO
            progress = ratio - FreeformSplitManager.MIN_RATIO
        }
        root.addView(seek)

        val ratioButtons = mutableListOf<Pair<Int, TextView>>()
        val quickRatiosRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
            listOf(25, 35, 50, 65, 70, 80).forEachIndexed { idx, r ->
                val b = makeBtn("$r/${100 - r}").apply {
                    textSize = 11f
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                }
                ratioButtons.add(r to b)
                addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(5)
                })
            }
        }
        root.addView(quickRatiosRow)

        val btnHoriz = makeBtn("⬌ Lado a lado")
        val btnVert = makeBtn("⬍ Empilhado")
        val btnManual = makeBtn("Livre (px)")
        val orientRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
            addView(btnHoriz, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnVert, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
            addView(btnManual, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f).apply { marginStart = dp(6) })
        }
        root.addView(orientRow)

        val cbHandle = CheckBox(context).apply {
            text = "Mostrar alça arrastável ao vivo sobre o split"
            isChecked = prefs.splitResizeHandleEnabled
            setTextColor(Color.parseColor("#A9ABB2"))
            textSize = 12f
        }
        root.addView(cbHandle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        fun styleSeg(btn: TextView, active: Boolean) {
            btn.background = GradientDrawable().apply {
                setColor(if (active) ObsidianTokens.PRIMARY else ObsidianTokens.SURFACE_LOW)
                cornerRadius = dp(8).toFloat()
                if (!active) setStroke(dp(1), ObsidianTokens.OUTLINE_VARIANT)
            }
            btn.setTextColor(if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
        }

        fun refresh() {
            val l1 = InstalledAppsCatalog.getAppLabel(context, pkg1)
            val l2 = InstalledAppsCatalog.getAppLabel(context, pkg2)
            btnApp1.text = "App 1: ${l1.take(16)}"
            btnApp2.text = "App 2: ${l2.take(16)}"
            val layout = FreeformSplitManager.computeSplitLayout(
                screenW = 1920,
                screenH = 1080,
                ratioPercent = ratio,
                gapPx = prefs.splitDividerGapPx,
                orientation = selectedOrientation,
                topMarginPref = prefs.splitTopMarginPx,
                bottomMarginPref = prefs.splitBottomMarginPx,
                customApp1Bounds = if (useManualBounds) prefs.splitApp1CustomBounds else null,
                customApp2Bounds = if (useManualBounds) prefs.splitApp2CustomBounds else null
            )
            val modeShort = FreeformSplitManager.splitModeShortLabel(selectedMode)
            tvRatio.text = if (layout.isManualBounds) {
                "$modeShort · Livre: ${layout.app1Rect.width}×${layout.app1Rect.height}px | ${layout.app2Rect.width}×${layout.app2Rect.height}px"
            } else {
                "$modeShort · ${ratio}% ${l1.take(12)} / ${100 - ratio}% ${l2.take(12)}"
            }
            styleSeg(btnModeNative, selectedMode == FreeformSplitManager.MODE_NATIVE)
            styleSeg(btnModeOverlay, selectedMode == FreeformSplitManager.MODE_OVERLAY)
            styleSeg(btnModeFreeform, selectedMode == FreeformSplitManager.MODE_FREEFORM)
            styleSeg(btnHoriz, !useManualBounds && selectedOrientation == FreeformSplitManager.ORIENTATION_HORIZONTAL)
            styleSeg(btnVert, !useManualBounds && selectedOrientation == FreeformSplitManager.ORIENTATION_VERTICAL)
            styleSeg(btnManual, useManualBounds)
            ratioButtons.forEach { (r, b) -> styleSeg(b, !useManualBounds && ratio == r) }
            preview.app1Label = l1
            preview.app2Label = l2
            preview.layout = layout
        }

        btnModeNative.setOnClickListener {
            selectedMode = FreeformSplitManager.MODE_NATIVE
            prefs.splitMode = selectedMode
            refresh()
        }
        btnModeOverlay.setOnClickListener {
            selectedMode = FreeformSplitManager.MODE_OVERLAY
            prefs.splitMode = selectedMode
            refresh()
        }
        btnModeFreeform.setOnClickListener {
            selectedMode = FreeformSplitManager.MODE_FREEFORM
            prefs.splitMode = selectedMode
            refresh()
        }

        btnApp1.setOnClickListener {
            InstalledAppsCatalog.showPickerDialog(context, "Escolher App 1 (qualquer app instalado)") { picked ->
                pkg1 = picked
                refresh()
            }
        }
        btnSwap.setOnClickListener {
            val tmp = pkg1
            pkg1 = pkg2
            pkg2 = tmp
            refresh()
        }
        btnApp2.setOnClickListener {
            InstalledAppsCatalog.showPickerDialog(context, "Escolher App 2 (qualquer app instalado)") { picked ->
                pkg2 = picked
                refresh()
            }
        }
        btnHoriz.setOnClickListener {
            useManualBounds = false
            selectedOrientation = FreeformSplitManager.ORIENTATION_HORIZONTAL
            refresh()
        }
        btnVert.setOnClickListener {
            useManualBounds = false
            selectedOrientation = FreeformSplitManager.ORIENTATION_VERTICAL
            refresh()
        }
        btnManual.setOnClickListener {
            showCustomDimensionsDialog(
                context = context,
                prefs = prefs,
                app1Pkg = pkg1,
                app2Pkg = pkg2
            ) {
                useManualBounds = prefs.splitFreeformManualEnabled
                refresh()
            }
        }
        ratioButtons.forEach { (r, b) ->
            b.setOnClickListener {
                useManualBounds = false
                ratio = r
                seek.progress = (r - FreeformSplitManager.MIN_RATIO)
                    .coerceIn(0, FreeformSplitManager.MAX_RATIO - FreeformSplitManager.MIN_RATIO)
                refresh()
            }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) useManualBounds = false
                ratio = FreeformSplitManager.MIN_RATIO + progress
                refresh()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        cbHandle.setOnCheckedChangeListener { _, checked ->
            prefs.splitResizeHandleEnabled = checked
        }

        refresh()

        ObsidianDialogs.showCustom(
            context = context,
            title = "Split · Escolha Modo e Apps",
            subtitle = "Combine 2 apps instalados, proporção e orientação",
            content = root,
            neutralText = "Salvar preset",
            onNeutral = {
                prefs.splitMode = selectedMode
                prefs.splitResizeHandleEnabled = cbHandle.isChecked
                prefs.splitFreeformManualEnabled = useManualBounds
                val l1 = InstalledAppsCatalog.getAppLabel(context, pkg1).take(12)
                val l2 = InstalledAppsCatalog.getAppLabel(context, pkg2).take(12)
                val name = "$l1 + $l2"
                splitPresetRepo.addOrUpdate(
                    SplitPreset(
                        name = name,
                        app1Pkg = pkg1,
                        app2Pkg = pkg2,
                        ratioPercent = ratio,
                        orientation = selectedOrientation,
                        app1Bounds = if (useManualBounds) prefs.splitApp1CustomBounds else "",
                        app2Bounds = if (useManualBounds) prefs.splitApp2CustomBounds else ""
                    )
                )
                onLaunch(pkg1, pkg2, ratio, selectedOrientation)
            },
            positiveText = "Abrir agora",
            onPositive = {
                prefs.splitMode = selectedMode
                prefs.splitResizeHandleEnabled = cbHandle.isChecked
                prefs.splitFreeformManualEnabled = useManualBounds
                onLaunch(pkg1, pkg2, ratio, selectedOrientation)
            },
            negativeText = "Cancelar",
            widthFraction = 0.68f,
            maxWidthDp = 760
        )
    }
}
