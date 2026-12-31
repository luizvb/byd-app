package br.com.songplus.companion.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import br.com.songplus.companion.split.ActiveSplitSession
import br.com.songplus.companion.split.FreeformSplitManager
import br.com.songplus.companion.split.InstalledAppEntry
import br.com.songplus.companion.split.InstalledAppsCatalog
import br.com.songplus.companion.split.WindowRect
import br.com.songplus.companion.ui.HmiFonts
import br.com.songplus.companion.ui.ObsidianTokens
import kotlin.math.abs

/**
 * Interactive floating drag handle & quick-resize toolbar drawn directly over the active
 * Freeform split screen on BYD DiLink 3.0.
 *
 * - Dragging the handle shows a live 60fps preview guide line + pixel/percent badge.
 * - Releasing snaps both apps live in place via `AdbWindowTool resize` (no relaunch).
 * - Tapping the handle opens a floating toolbar harmonized with the active Cockpit theme.
 */
class SplitResizeOverlay(private val context: Context) {

    interface Callbacks {
        fun onResizeRatio(newRatio: Int)
        fun onResizeFreeform(app1Rect: WindowRect, app2Rect: WindowRect)
        fun onToggleOrientation()
        fun onSwapSides()
        fun onReplaceApp(slot: Int, packageName: String)
        fun onFullscreen(packageName: String)
        fun onExitSplit()
        fun onDismissHandle()
    }

    private val windowManager: WindowManager? =
        runCatching { context.getSystemService(Context.WINDOW_SERVICE) as WindowManager }.getOrNull()

    private var currentSession: ActiveSplitSession? = null
    private var callbacks: Callbacks? = null

    private var handleView: View? = null
    private var handleParams: WindowManager.LayoutParams? = null
    private var guideLineView: View? = null
    private var previewBadgeView: TextView? = null
    private var toolbarView: View? = null
    private var panelView: View? = null // inline app picker or exact bounds editor

    private val density: Float get() = context.resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density).toInt()
    private fun palette() = ObsidianTokens.palette(context)

    private fun canDrawOverlays(): Boolean = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    private fun windowType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    fun isVisible(): Boolean = handleView != null

    fun toggleToolbar() {
        if (toolbarView != null) {
            hideToolbar()
        } else {
            showToolbar()
        }
    }

    fun showOrUpdate(session: ActiveSplitSession, callbacks: Callbacks): Boolean {
        if (!canDrawOverlays() || windowManager == null) return false
        this.currentSession = session
        this.callbacks = callbacks

        // Recreate handle cleanly when orientation changes; otherwise reposition seamlessly
        val existing = handleView
        val oldTag = existing?.tag as? String
        if (existing != null && oldTag == session.layout.orientation) {
            repositionHandle(session)
            if (toolbarView != null) {
                hideToolbar()
                showToolbar()
            }
            return true
        }

        hideAll()
        this.currentSession = session
        this.callbacks = callbacks
        return addHandle(session)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addHandle(session: ActiveSplitSession): Boolean {
        val wm = windowManager ?: return false
        val layout = session.layout
        val pal = palette()
        val isVertical = layout.orientation == FreeformSplitManager.ORIENTATION_VERTICAL

        val touchW = if (isVertical) dp(128) else dp(40)
        val touchH = if (isVertical) dp(40) else dp(128)

        val pill = View(context).apply {
            background = GradientDrawable().apply {
                setColor(ObsidianTokens.withAlpha(pal.onSurface, 230))
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(pal.cyan, 160))
            }
        }
        val root = FrameLayout(context).apply {
            tag = layout.orientation
            background = GradientDrawable().apply {
                setColor(ObsidianTokens.withAlpha(pal.modalBg, 195))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(pal.cyan, 140))
            }
            addView(
                pill,
                FrameLayout.LayoutParams(
                    if (isVertical) dp(64) else dp(6),
                    if (isVertical) dp(6) else dp(64),
                    Gravity.CENTER
                )
            )
        }

        val (hx, hy) = computeHandleTopLeft(session, touchW, touchH)
        val params = WindowManager.LayoutParams(
            touchW,
            touchH,
            windowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = hx
            y = hy
        }

        var downRawX = 0f
        var downRawY = 0f
        var initX = 0
        var initY = 0
        var moved = false
        var pendingRatio = layout.ratioPercent

        root.setOnTouchListener { v, event ->
            val s = currentSession ?: return@setOnTouchListener false
            val l = s.layout
            val vert = l.orientation == FreeformSplitManager.ORIENTATION_VERTICAL
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    initX = params.x
                    initY = params.y
                    moved = false
                    pendingRatio = l.ratioPercent
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                    if (!moved) return@setOnTouchListener true

                    if (vert) {
                        val usableH = (l.bottomBound - l.topBound - l.gapPx).coerceAtLeast(200)
                        val minY = l.topBound + (usableH * FreeformSplitManager.MIN_RATIO) / 100
                        val maxY = l.topBound + (usableH * FreeformSplitManager.MAX_RATIO) / 100
                        val seamY = (initY + touchH / 2 + dy.toInt()).coerceIn(minY, maxY)
                        params.y = seamY - touchH / 2
                        pendingRatio = (((seamY - l.topBound).toFloat() / usableH) * 100f)
                            .toInt()
                            .coerceIn(FreeformSplitManager.MIN_RATIO, FreeformSplitManager.MAX_RATIO)
                        val h1 = (usableH * pendingRatio) / 100
                        val h2 = usableH - h1
                        showDragPreview(l, seamPos = seamY, text = "$pendingRatio% · ${h1}px  /  ${100 - pendingRatio}% · ${h2}px")
                    } else {
                        val usableW = (l.screenW - l.gapPx).coerceAtLeast(200)
                        val minX = (usableW * FreeformSplitManager.MIN_RATIO) / 100
                        val maxX = (usableW * FreeformSplitManager.MAX_RATIO) / 100
                        val seamX = (initX + touchW / 2 + dx.toInt()).coerceIn(minX, maxX)
                        params.x = seamX - touchW / 2
                        pendingRatio = ((seamX.toFloat() / usableW) * 100f)
                            .toInt()
                            .coerceIn(FreeformSplitManager.MIN_RATIO, FreeformSplitManager.MAX_RATIO)
                        val w1 = (usableW * pendingRatio) / 100
                        val w2 = usableW - w1
                        showDragPreview(l, seamPos = seamX, text = "$pendingRatio% · ${w1}px  |  ${100 - pendingRatio}% · ${w2}px")
                    }
                    runCatching { wm.updateViewLayout(v, params) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    hideDragPreview()
                    if (moved) {
                        callbacks?.onResizeRatio(pendingRatio)
                    } else {
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                        toggleToolbar()
                    }
                    true
                }
                else -> false
            }
        }

        return runCatching {
            wm.addView(root, params)
            handleView = root
            handleParams = params
            true
        }.getOrDefault(false)
    }

    private fun computeHandleTopLeft(session: ActiveSplitSession, touchW: Int, touchH: Int): Pair<Int, Int> {
        val l = session.layout
        return if (l.orientation == FreeformSplitManager.ORIENTATION_VERTICAL) {
            val seamY = l.app1Rect.bottom + l.gapPx / 2
            val centerX = l.screenW / 2
            (centerX - touchW / 2) to (seamY - touchH / 2)
        } else {
            val seamX = l.app1Rect.right + l.gapPx / 2
            val centerY = (l.topBound + l.bottomBound) / 2
            (seamX - touchW / 2) to (centerY - touchH / 2)
        }
    }

    private fun repositionHandle(session: ActiveSplitSession) {
        val wm = windowManager ?: return
        val v = handleView ?: return
        val p = handleParams ?: return
        val (nx, ny) = computeHandleTopLeft(session, p.width, p.height)
        p.x = nx
        p.y = ny
        runCatching { wm.updateViewLayout(v, p) }
    }

    private fun showDragPreview(layout: br.com.songplus.companion.split.SplitLayout, seamPos: Int, text: String) {
        val wm = windowManager ?: return
        val pal = palette()
        val isVert = layout.orientation == FreeformSplitManager.ORIENTATION_VERTICAL

        val line = guideLineView ?: View(context).apply {
            setBackgroundColor(ObsidianTokens.withAlpha(pal.cyan, 204))
        }
        val lineParams = WindowManager.LayoutParams(
            if (isVert) layout.screenW else dp(3),
            if (isVert) dp(3) else (layout.bottomBound - layout.topBound).coerceAtLeast(200),
            windowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (isVert) 0 else seamPos - dp(1)
            y = if (isVert) seamPos - dp(1) else layout.topBound
        }
        if (guideLineView == null) {
            runCatching { wm.addView(line, lineParams); guideLineView = line }
        } else {
            runCatching { wm.updateViewLayout(line, lineParams) }
        }

        val badge = previewBadgeView ?: TextView(context).apply {
            setTextColor(pal.onSurface)
            textSize = 14f
            typeface = HmiFonts.MONO_BOLD
            fontFeatureSettings = "tnum"
            setPadding(dp(18), dp(9), dp(18), dp(9))
            background = GradientDrawable().apply {
                setColor(ObsidianTokens.withAlpha(pal.modalBg, 240))
                cornerRadius = dp(99).toFloat()
                setStroke(dp(1).coerceAtLeast(1), pal.cyan)
            }
        }
        badge.text = text
        val badgeParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (layout.topBound + dp(20)).coerceAtLeast(dp(24))
        }
        if (previewBadgeView == null) {
            runCatching { wm.addView(badge, badgeParams); previewBadgeView = badge }
        } else {
            runCatching { wm.updateViewLayout(badge, badgeParams) }
        }
    }

    private fun hideDragPreview() {
        val wm = windowManager ?: return
        guideLineView?.let { runCatching { wm.removeView(it) }; guideLineView = null }
        previewBadgeView?.let { runCatching { wm.removeView(it) }; previewBadgeView = null }
    }

    private fun makeChip(text: String, active: Boolean = false, accent: Boolean = false, onClick: () -> Unit): TextView {
        val pal = palette()
        val isDanger = accent && text.startsWith("✕")
        val bg = when {
            active -> pal.primary
            isDanger -> pal.tonalDangerBg
            accent -> pal.tonalActiveBg
            else -> pal.surfaceHigh
        }
        val fg = when {
            active -> pal.onPrimary
            isDanger -> pal.error
            accent -> pal.cyan
            else -> pal.onSurface
        }
        return TextView(context).apply {
            this.text = text
            textSize = 12.5f
            typeface = HmiFonts.SANS_BOLD
            setTextColor(fg)
            gravity = Gravity.CENTER
            minHeight = dp(40)
            setPadding(dp(13), dp(9), dp(13), dp(9))
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(10).toFloat()
                if (isDanger) setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(pal.error, 140))
                else if (accent) setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(pal.cyan, 140))
            }
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
    }

    private fun showToolbar() {
        val wm = windowManager ?: return
        val s = currentSession ?: return
        val l = s.layout
        val pal = palette()
        val label1 = InstalledAppsCatalog.getAppLabel(context, s.app1Pkg).take(14)
        val label2 = InstalledAppsCatalog.getAppLabel(context, s.app2Pkg).take(14)
        val isVert = l.orientation == FreeformSplitManager.ORIENTATION_VERTICAL

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(ObsidianTokens.withAlpha(pal.modalBg, 245))
                cornerRadius = dp(if (pal.isOcean) 20 else 14).toFloat()
                setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(pal.cyan, 160))
            }
        }

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = "$label1  ${l.app1Rect.width}×${l.app1Rect.height}  |  $label2  ${l.app2Rect.width}×${l.app2Rect.height}"
                setTextColor(pal.onSurface)
                textSize = 12.5f
                typeface = HmiFonts.MONO_BOLD
                fontFeatureSettings = "tnum"
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(
                makeChip("✕ Sair do split", accent = true) {
                    hideAll()
                    callbacks?.onExitSplit()
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            )
            addView(makeChip("Ocultar") { hideToolbar() })
        }
        card.addView(header)

        // Ratio quick pills row
        val ratiosRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        listOf(25, 35, 50, 65, 75, 85).forEachIndexed { idx, r ->
            val chip = makeChip("$r/${100 - r}", active = !l.isManualBounds && l.ratioPercent == r) {
                hideToolbar()
                callbacks?.onResizeRatio(r)
            }
            ratiosRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (idx > 0) marginStart = dp(6) })
        }
        card.addView(ratiosRow)

        // Fine step & mode actions
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        fun addAction(label: String, accent: Boolean = false, onClick: () -> Unit) {
            actionsRow.addView(
                makeChip(label, accent = accent, onClick = onClick),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { if (actionsRow.childCount > 0) marginStart = dp(6) }
            )
        }
        addAction("−5%") {
            val next = (l.ratioPercent - 5).coerceIn(FreeformSplitManager.MIN_RATIO, FreeformSplitManager.MAX_RATIO)
            hideToolbar()
            callbacks?.onResizeRatio(next)
        }
        addAction("+5%") {
            val next = (l.ratioPercent + 5).coerceIn(FreeformSplitManager.MIN_RATIO, FreeformSplitManager.MAX_RATIO)
            hideToolbar()
            callbacks?.onResizeRatio(next)
        }
        addAction("⇄ Inverter") {
            hideToolbar()
            callbacks?.onSwapSides()
        }
        addAction(if (isVert) "⬌ Lado a lado" else "⬍ Empilhado") {
            hideToolbar()
            callbacks?.onToggleOrientation()
        }
        addAction("Ajuste px", accent = true) {
            hideToolbar()
            showExactBoundsOverlay(s)
        }
        card.addView(actionsRow)

        // App replacement / fullscreen / hide handle
        val appsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        fun addAppAction(label: String, onClick: () -> Unit) {
            appsRow.addView(
                makeChip(label, onClick = onClick),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { if (appsRow.childCount > 0) marginStart = dp(6) }
            )
        }
        addAppAction("Trocar App 1") {
            hideToolbar()
            showOverlayAppPicker(slot = 1)
        }
        addAppAction("Trocar App 2") {
            hideToolbar()
            showOverlayAppPicker(slot = 2)
        }
        addAppAction("⤢ Tela cheia 1") {
            hideAll()
            callbacks?.onFullscreen(s.app1Pkg)
        }
        addAppAction("⤢ Tela cheia 2") {
            hideAll()
            callbacks?.onFullscreen(s.app2Pkg)
        }
        addAppAction("Ocultar alça") {
            hideAll()
            callbacks?.onDismissHandle()
        }
        card.addView(appsRow)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        runCatching {
            wm.addView(card, params)
            toolbarView = card
        }
    }

    private fun hideToolbar() {
        val wm = windowManager ?: return
        toolbarView?.let { runCatching { wm.removeView(it) }; toolbarView = null }
    }

    private fun showOverlayAppPicker(slot: Int) {
        val wm = windowManager ?: return
        hidePanel()
        val pal = palette()

        val pm = context.packageManager
        var currentList: List<InstalledAppEntry> = InstalledAppsCatalog.loadApps(context, includeAllInstalled = false)
        var filteredList: List<InstalledAppEntry> = currentList

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(ObsidianTokens.withAlpha(pal.modalBg, 246))
                cornerRadius = dp(if (pal.isOcean) 20 else 14).toFloat()
                setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(pal.cyan, 160))
            }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = "Escolher App $slot (qualquer app instalado)"
                setTextColor(pal.onSurface)
                textSize = 14f
                typeface = HmiFonts.SANS_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(makeChip("Fechar") { hidePanel() })
        }
        card.addView(header)

        val etSearch = EditText(context).apply {
            hint = "Buscar por nome ou pacote..."
            setHintTextColor(pal.onSurfaceVariant)
            setTextColor(pal.onSurface)
            textSize = 13f
            isSingleLine = true
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(pal.surfaceLow)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1).coerceAtLeast(1), pal.outlineVariant)
            }
        }
        card.addView(etSearch, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val cbAll = CheckBox(context).apply {
            text = "Mostrar todos os pacotes (incl. sistema / BYD)"
            setTextColor(pal.onSurfaceVariant)
            textSize = 12f
        }
        card.addView(cbAll)

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = filteredList.size
            override fun getItem(position: Int): InstalledAppEntry = filteredList[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val entry = filteredList[position]
                val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(48)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    addView(ImageView(context).apply {
                        tag = "icon"
                        layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) }
                    })
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        addView(TextView(context).apply {
                            tag = "label"
                            setTextColor(pal.onSurface)
                            textSize = 13f
                            typeface = HmiFonts.SANS_BOLD
                        })
                        addView(TextView(context).apply {
                            tag = "pkg"
                            setTextColor(pal.onSurfaceVariant)
                            textSize = 11f
                        })
                    })
                }
                val icon = runCatching { pm.getApplicationIcon(entry.packageName) }.getOrNull()
                val iv = row.findViewWithTag<ImageView>("icon")
                if (icon != null) iv.setImageDrawable(icon) else iv.setImageResource(android.R.drawable.sym_def_app_icon)
                row.findViewWithTag<TextView>("label").text = entry.label
                row.findViewWithTag<TextView>("pkg").text = entry.packageName
                return row
            }
        }

        val listView = ListView(context).apply {
            this.adapter = adapter
            dividerHeight = dp(1)
            setOnItemClickListener { _, _, position, _ ->
                val picked = filteredList.getOrNull(position) ?: return@setOnItemClickListener
                hidePanel()
                callbacks?.onReplaceApp(slot, picked.packageName)
            }
        }
        card.addView(listView, LinearLayout.LayoutParams(dp(460), dp(260)))

        fun filter() {
            val q = etSearch.text?.toString()?.trim()?.lowercase().orEmpty()
            filteredList = if (q.isBlank()) currentList else currentList.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
            adapter.notifyDataSetChanged()
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = filter()
        })
        cbAll.setOnCheckedChangeListener { _, checked ->
            currentList = InstalledAppsCatalog.loadApps(context, includeAllInstalled = checked)
            filter()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        runCatching { wm.addView(card, params); panelView = card }
    }

    private fun showExactBoundsOverlay(session: ActiveSplitSession) {
        val wm = windowManager ?: return
        hidePanel()
        val pal = palette()
        val l = session.layout

        fun numInput(value: Int): EditText = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(value.toString())
            setTextColor(pal.onSurface)
            textSize = 13f
            typeface = HmiFonts.MONO_MEDIUM
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            minimumHeight = dp(40)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(pal.surfaceLow)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1).coerceAtLeast(1), pal.outlineVariant)
            }
        }

        fun labeledRow(title: String, r: WindowRect): Pair<LinearLayout, List<EditText>> {
            val etX = numInput(r.left)
            val etY = numInput(r.top)
            val etW = numInput(r.width)
            val etH = numInput(r.height)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, 0)
                addView(TextView(context).apply {
                    text = title
                    setTextColor(pal.cyan)
                    textSize = 12.5f
                    typeface = HmiFonts.SANS_BOLD
                })
                val inputs = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(4), 0, 0)
                    listOf("X" to etX, "Y" to etY, "Larg" to etW, "Alt" to etH).forEachIndexed { idx, (lbl, et) ->
                        addView(LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(dp(92), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                if (idx > 0) marginStart = dp(8)
                            }
                            addView(TextView(context).apply {
                                text = lbl
                                setTextColor(pal.onSurfaceVariant)
                                textSize = 11f
                            })
                            addView(et)
                        })
                    }
                }
                addView(inputs)
            }
            return row to listOf(etX, etY, etW, etH)
        }

        val (row1, fields1) = labeledRow("App 1 · ${InstalledAppsCatalog.getAppLabel(context, session.app1Pkg)}", l.app1Rect)
        val (row2, fields2) = labeledRow("App 2 · ${InstalledAppsCatalog.getAppLabel(context, session.app2Pkg)}", l.app2Rect)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = GradientDrawable().apply {
                setColor(ObsidianTokens.withAlpha(pal.modalBg, 246))
                cornerRadius = dp(if (pal.isOcean) 20 else 14).toFloat()
                setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(pal.cyan, 160))
            }
            addView(TextView(context).apply {
                text = "Dimensões livres (${l.screenW}×${l.screenH} px)"
                setTextColor(pal.onSurface)
                textSize = 14f
                typeface = HmiFonts.SANS_BOLD
            })
            addView(row1)
            addView(row2)
        }

        val btns = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
            addView(makeChip("Cancelar") { hidePanel() })
            addView(
                makeChip("Aplicar dimensões", active = true) {
                    val x1 = fields1[0].text.toString().toIntOrNull() ?: l.app1Rect.left
                    val y1 = fields1[1].text.toString().toIntOrNull() ?: l.app1Rect.top
                    val w1 = fields1[2].text.toString().toIntOrNull() ?: l.app1Rect.width
                    val h1 = fields1[3].text.toString().toIntOrNull() ?: l.app1Rect.height

                    val x2 = fields2[0].text.toString().toIntOrNull() ?: l.app2Rect.left
                    val y2 = fields2[1].text.toString().toIntOrNull() ?: l.app2Rect.top
                    val w2 = fields2[2].text.toString().toIntOrNull() ?: l.app2Rect.width
                    val h2 = fields2[3].text.toString().toIntOrNull() ?: l.app2Rect.height

                    val r1 = WindowRect(x1, y1, x1 + w1, y1 + h1).clamped(l.screenW, l.screenH)
                    val r2 = WindowRect(x2, y2, x2 + w2, y2 + h2).clamped(l.screenW, l.screenH)
                    hidePanel()
                    callbacks?.onResizeFreeform(r1, r2)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(8) }
            )
        }
        card.addView(btns)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        runCatching { wm.addView(ScrollView(context).apply { addView(card) }, params); panelView = card.parent as? View ?: card }
    }

    private fun hidePanel() {
        val wm = windowManager ?: return
        panelView?.let { runCatching { wm.removeView(it) }; panelView = null }
    }

    fun hideAll() {
        val wm = windowManager ?: return
        hideDragPreview()
        hideToolbar()
        hidePanel()
        handleView?.let { runCatching { wm.removeView(it) }; handleView = null; handleParams = null }
    }
}
