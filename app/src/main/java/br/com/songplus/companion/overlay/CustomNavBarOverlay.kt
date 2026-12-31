package br.com.songplus.companion.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import br.com.songplus.companion.R
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.NavBarButton
import br.com.songplus.companion.data.NavBarButtonType
import br.com.songplus.companion.data.NavBarRepository
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.service.SongPlusAccessibilityService
import br.com.songplus.companion.split.InstalledAppsCatalog
import br.com.songplus.companion.ui.HmiFonts
import br.com.songplus.companion.ui.HmiPalette
import br.com.songplus.companion.ui.ObsidianTokens

/**
 * Persistent Dual-Template (Oceano Translúcido & Obsidian Graphite) replacement
 * for the Android bottom navigation bar on BYD DiLink 3.0.
 */
class CustomNavBarOverlay(
    private val context: Context,
    private val prefs: AppPrefs,
    private val navBarRepo: NavBarRepository
) {

    interface Callbacks {
        fun onBack()
        fun onHome()
        fun onHomeLongPress()
        fun onRecents()
        fun onSplit()
        fun onClimate()
        fun onNotifications()
        fun onVoice()
        fun onBydHome()
        fun onVolumeDown()
        fun onVolumeUp()
        fun onMediaPlayPause()
        fun onLaunchApp(packageName: String)
    }

    private var callbacks: Callbacks? = null
    private var attachedWindowManager: WindowManager? = null
    private var attachedWindowType: Int = -1
    private var barView: View? = null
    private var collapsedPillView: View? = null
    private var appDrawerView: View? = null
    private var appDrawerWm: WindowManager? = null

    private var isCollapsed: Boolean = false
    private var isHomeForeground: Boolean = false
    private var isSplitActive: Boolean = false
    private var latestSnapshot: VehicleSnapshot = VehicleSnapshot()

    private var climateLabelView: TextView? = null
    private var climateIconView: ImageView? = null
    private var homeContainerView: View? = null
    private var homeIconView: ImageView? = null
    private var splitContainerView: View? = null
    private var splitIconView: ImageView? = null

    private val density: Float get() = context.resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density).toInt()
    private fun palette(): HmiPalette = ObsidianTokens.palette(prefs.activeCockpitTheme)

    private data class Host(val wm: WindowManager, val type: Int)

    private fun resolveHost(): Host? {
        val a11yWm = SongPlusAccessibilityService.getOverlayWindowManager()
        if (a11yWm != null) {
            return Host(a11yWm, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        }
        val canOverlay = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        if (canOverlay) {
            val appWm = runCatching {
                context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            }.getOrNull() ?: return null
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            return Host(appWm, type)
        }
        return null
    }

    fun isVisible(): Boolean = barView != null || collapsedPillView != null

    fun isUsingAccessibilityOverlay(): Boolean =
        isVisible() && attachedWindowType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY

    fun canHostOverlay(): Boolean = resolveHost() != null

    fun getStatusLabel(): String = when {
        !prefs.customNavBarEnabled -> "Desativada"
        isUsingAccessibilityOverlay() -> "Ativa (Sobre Barra do Sistema)"
        isVisible() -> "Ativa (Overlay)"
        canHostOverlay() -> "Pronta (aguardando ativação)"
        else -> "Sem permissão (ative Acessibilidade ou Sobrepor)"
    }

    fun showOrUpdate(callbacks: Callbacks): Boolean {
        this.callbacks = callbacks
        val host = resolveHost() ?: run {
            hide()
            return false
        }

        val wasCollapsed = isCollapsed
        val wasDrawerOpen = appDrawerView != null
        hideBarAndPillOnly()
        hideAppDrawer()

        isCollapsed = wasCollapsed
        attachedWindowManager = host.wm
        attachedWindowType = host.type

        val ok = if (isCollapsed) {
            addCollapsedPill(host)
        } else {
            addFullBar(host)
        }
        if (ok && wasDrawerOpen && !isCollapsed) {
            showAppDrawer()
        }
        return ok
    }

    fun hide() {
        hideAppDrawer()
        hideBarAndPillOnly()
        attachedWindowManager = null
        attachedWindowType = -1
    }

    private fun hideBarAndPillOnly() {
        val wm = attachedWindowManager
        barView?.let { v ->
            runCatching { wm?.removeView(v) }
            barView = null
        }
        collapsedPillView?.let { v ->
            runCatching { wm?.removeView(v) }
            collapsedPillView = null
        }
        climateLabelView = null
        climateIconView = null
        homeContainerView = null
        homeIconView = null
        splitContainerView = null
        splitIconView = null
    }

    fun updateVehicleSnapshot(snapshot: VehicleSnapshot) {
        val changed = latestSnapshot.acOn != snapshot.acOn ||
            latestSnapshot.acTargetTempC != snapshot.acTargetTempC
        latestSnapshot = snapshot
        if (changed) applyClimateVisuals()
    }

    fun updateActiveIndicators(isHomeForeground: Boolean, isSplitActive: Boolean) {
        this.isHomeForeground = isHomeForeground
        this.isSplitActive = isSplitActive
        applyIndicatorVisuals()
    }

    private fun applyClimateVisuals() {
        val p = palette()
        val label = climateLabelView
        val icon = climateIconView
        if (latestSnapshot.acOn) {
            label?.text = "${latestSnapshot.acTargetTempC}°C"
            label?.setTextColor(p.cyan)
            icon?.setColorFilter(p.cyan)
        } else {
            label?.text = "A/C OFF"
            label?.setTextColor(p.onSurfaceVariant)
            icon?.setColorFilter(p.onSurfaceVariant)
        }
    }

    private fun applyIndicatorVisuals() {
        val p = palette()
        val homeActiveBg = GradientDrawable().apply {
            setColor(if (isHomeForeground) ObsidianTokens.withAlpha(p.cyan, 40) else Color.TRANSPARENT)
            cornerRadius = dp(12).toFloat()
        }
        homeContainerView?.background = homeActiveBg
        homeIconView?.setColorFilter(if (isHomeForeground) p.cyan else p.onSurface)

        val splitActiveBg = GradientDrawable().apply {
            setColor(if (isSplitActive) ObsidianTokens.withAlpha(p.mint, 40) else Color.TRANSPARENT)
            cornerRadius = dp(12).toFloat()
        }
        splitContainerView?.background = splitActiveBg
        splitIconView?.setColorFilter(if (isSplitActive) p.mint else p.onSurface)
    }

    private fun barLayoutParams(host: Host): WindowManager.LayoutParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        dp(prefs.customNavBarHeightDp),
        host.type,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.BOTTOM or Gravity.FILL_HORIZONTAL
        x = 0
        y = 0
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addFullBar(host: Host): Boolean {
        val p = palette()
        val buttons = navBarRepo.loadAll()
        val showLabels = prefs.customNavBarShowLabels

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(2), dp(6), dp(2))
            if (p.isOcean) {
                background = GradientDrawable().apply {
                    setColor(ObsidianTokens.OCEAN_MODAL_BG)
                    setStroke(dp(1).coerceAtLeast(1), p.outlineVariant)
                }
            } else {
                setBackgroundResource(R.drawable.bg_custom_navbar)
            }
        }

        val systemTypes = setOf(NavBarButtonType.BACK, NavBarButtonType.HOME, NavBarButtonType.RECENTS)
        var dividerInserted = false

        buttons.forEachIndexed { index, btn ->
            if (!dividerInserted && index > 0 &&
                btn.type !in systemTypes &&
                buttons[index - 1].type in systemTypes
            ) {
                dividerInserted = true
                bar.addView(
                    View(context).apply {
                        setBackgroundColor(p.outlineVariant)
                    },
                    LinearLayout.LayoutParams(dp(1), dp(24)).apply {
                        marginStart = dp(4)
                        marginEnd = dp(4)
                    }
                )
            }

            val itemView = buildNavButtonView(p, btn, showLabels)
            bar.addView(
                itemView,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = dp(1)
                    marginEnd = dp(1)
                }
            )
        }

        val collapseBtn = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.VERTICAL
            minimumWidth = dp(48)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_nav_collapse)
                setColorFilter(p.onSurfaceVariant)
            }, LinearLayout.LayoutParams(dp(20), dp(20)))
            attachPressFeedback(this)
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                hideAppDrawer()
                isCollapsed = true
                val cb = callbacks ?: return@setOnClickListener
                showOrUpdate(cb)
            }
        }
        bar.addView(
            collapseBtn,
            LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                marginStart = dp(2)
            }
        )

        applyClimateVisuals()
        applyIndicatorVisuals()

        return runCatching {
            host.wm.addView(bar, barLayoutParams(host))
            barView = bar
            true
        }.getOrDefault(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addCollapsedPill(host: Host): Boolean {
        val p = palette()
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(40)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(p.modalBg)
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), p.outlineVariant)
            }
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_nav_expand)
                setColorFilter(p.cyan)
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(TextView(context).apply {
                text = "Barra"
                setTextColor(p.onSurface)
                textSize = 12f
                typeface = HmiFonts.SANS_BOLD
                setPadding(dp(5), 0, 0, 0)
            })
            attachPressFeedback(this)
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                isCollapsed = false
                val cb = callbacks ?: return@setOnClickListener
                showOrUpdate(cb)
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            host.type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = dp(16)
            y = dp(8)
        }

        return runCatching {
            host.wm.addView(pill, params)
            collapsedPillView = pill
            true
        }.getOrDefault(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildNavButtonView(p: HmiPalette, btn: NavBarButton, showLabels: Boolean): View {
        val iconRes = iconForType(btn.type)
        val iconSize = if (showLabels) dp(22) else dp(24)

        val iconView = ImageView(context).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(p.onSurface)
        }

        val labelView = if (showLabels) {
            TextView(context).apply {
                text = btn.label.ifBlank { btn.type.defaultLabel }
                textSize = 11f
                typeface = HmiFonts.SANS_MEDIUM
                fontFeatureSettings = "tnum"
                setTextColor(p.onSurfaceVariant)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
        } else null

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            setPadding(dp(4), dp(3), dp(4), dp(3))
            addView(iconView, LinearLayout.LayoutParams(iconSize, iconSize))
            if (labelView != null) {
                addView(
                    labelView,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2) }
                )
            }
            attachPressFeedback(this)
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                dispatchButtonClick(btn)
            }
            if (btn.type == NavBarButtonType.HOME) {
                setOnLongClickListener {
                    it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    callbacks?.onHomeLongPress()
                    true
                }
            }
        }

        when (btn.type) {
            NavBarButtonType.CLIMATE -> {
                climateLabelView = labelView
                climateIconView = iconView
            }
            NavBarButtonType.HOME -> {
                homeContainerView = container
                homeIconView = iconView
            }
            NavBarButtonType.SPLIT -> {
                splitContainerView = container
                splitIconView = iconView
            }
            else -> Unit
        }

        return container
    }

    private fun dispatchButtonClick(btn: NavBarButton) {
        val cb = callbacks ?: return
        if (btn.type != NavBarButtonType.APPS) {
            hideAppDrawer()
        }
        when (btn.type) {
            NavBarButtonType.BACK -> cb.onBack()
            NavBarButtonType.HOME -> cb.onHome()
            NavBarButtonType.RECENTS -> cb.onRecents()
            NavBarButtonType.SPLIT -> cb.onSplit()
            NavBarButtonType.CLIMATE -> cb.onClimate()
            NavBarButtonType.APPS -> toggleAppDrawer()
            NavBarButtonType.VOLUME_DOWN -> cb.onVolumeDown()
            NavBarButtonType.VOLUME_UP -> cb.onVolumeUp()
            NavBarButtonType.MEDIA_PLAY_PAUSE -> cb.onMediaPlayPause()
            NavBarButtonType.NOTIFICATIONS -> cb.onNotifications()
            NavBarButtonType.VOICE -> cb.onVoice()
            NavBarButtonType.BYD_HOME -> cb.onBydHome()
            NavBarButtonType.LAUNCH_APP -> {
                if (btn.targetPackage.isNotBlank()) {
                    cb.onLaunchApp(btn.targetPackage)
                }
            }
        }
    }

    private fun toggleAppDrawer() {
        if (appDrawerView != null) {
            hideAppDrawer()
        } else {
            showAppDrawer()
        }
    }

    private fun showAppDrawer() {
        val host = resolveHost() ?: return
        val p = palette()
        hideAppDrawer()

        val apps = runCatching { InstalledAppsCatalog.loadApps(context) }.getOrDefault(emptyList())
        val drawer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(p.modalBg)
                cornerRadius = dp(p.cardRadiusDp.toInt()).toFloat()
                setStroke(dp(1), p.outlineVariant)
            }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
            addView(
                TextView(context).apply {
                    text = "Todos os Aplicativos (${apps.size})"
                    setTextColor(p.onSurface)
                    textSize = 14f
                    typeface = HmiFonts.SANS_BOLD
                    fontFeatureSettings = "tnum"
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(TextView(context).apply {
                text = "Fechar ✕"
                setTextColor(p.onSurfaceVariant)
                textSize = 12f
                typeface = HmiFonts.SANS_BOLD
                setPadding(dp(10), dp(4), dp(4), dp(4))
                setOnClickListener { hideAppDrawer() }
            })
        }
        drawer.addView(header)

        val grid = GridLayout(context).apply {
            columnCount = 6
            useDefaultMargins = false
        }
        val pm = context.packageManager
        apps.forEach { app ->
            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(8), dp(8), dp(8))
                val icon = runCatching { pm.getApplicationIcon(app.packageName) }.getOrNull()
                addView(ImageView(context).apply {
                    if (icon != null) setImageDrawable(icon)
                    else setImageResource(R.drawable.ic_apps)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, LinearLayout.LayoutParams(dp(34), dp(34)))
                addView(TextView(context).apply {
                    text = app.label
                    setTextColor(p.onSurface)
                    textSize = 10.5f
                    typeface = HmiFonts.SANS_MEDIUM
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                })
                setOnClickListener {
                    hideAppDrawer()
                    callbacks?.onLaunchApp(app.packageName)
                }
            }
            val glp = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
            grid.addView(cell, glp)
        }

        val scroll = ScrollView(context).apply {
            addView(grid)
        }
        drawer.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240))
        )

        val params = WindowManager.LayoutParams(
            dp(680),
            WindowManager.LayoutParams.WRAP_CONTENT,
            host.type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(prefs.customNavBarHeightDp + 10)
        }

        runCatching {
            host.wm.addView(drawer, params)
            appDrawerView = drawer
            appDrawerWm = host.wm
        }
    }

    fun hideAppDrawer() {
        appDrawerView?.let { v ->
            runCatching { appDrawerWm?.removeView(v) }
            appDrawerView = null
            appDrawerWm = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPressFeedback(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.alpha = 0.55f
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.alpha = 1f
            }
            false
        }
    }

    private fun iconForType(type: NavBarButtonType): Int = when (type) {
        NavBarButtonType.BACK -> R.drawable.ic_nav_back
        NavBarButtonType.HOME -> R.drawable.ic_nav_home
        NavBarButtonType.RECENTS -> R.drawable.ic_nav_recents
        NavBarButtonType.SPLIT -> R.drawable.ic_split
        NavBarButtonType.CLIMATE -> R.drawable.ic_climate
        NavBarButtonType.APPS -> R.drawable.ic_apps
        NavBarButtonType.VOLUME_DOWN -> R.drawable.ic_nav_vol_down
        NavBarButtonType.VOLUME_UP -> R.drawable.ic_nav_vol_up
        NavBarButtonType.MEDIA_PLAY_PAUSE -> R.drawable.ic_nav_play_pause
        NavBarButtonType.NOTIFICATIONS -> R.drawable.ic_nav_notif
        NavBarButtonType.VOICE -> R.drawable.ic_mic
        NavBarButtonType.LAUNCH_APP -> R.drawable.ic_apps
        NavBarButtonType.BYD_HOME -> R.drawable.ic_settings
    }
}
