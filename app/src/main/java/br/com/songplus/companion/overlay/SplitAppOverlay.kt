package br.com.songplus.companion.overlay

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.GeolocationPermissions
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import br.com.songplus.companion.split.ActiveSplitSession
import br.com.songplus.companion.split.InstalledAppsCatalog
import br.com.songplus.companion.ui.HmiFonts
import br.com.songplus.companion.ui.ObsidianTokens
import java.net.URI
import kotlin.math.abs

/**
 * Draw-over-apps (`TYPE_APPLICATION_OVERLAY`) floating split panel used by the `OVERLAY` split mode.
 *
 * Keeps App 1 running natively fullscreen underneath (100% touchable outside `session.overlayRect`)
 * while rendering App 2 on top inside a draggable, live-resizable overlay window harmonized with
 * the active Cockpit theme:
 *  - For media/web apps (YouTube, ReVanced, YT Music, Spotify, Netflix, etc.), embeds a
 *    hardware-accelerated WebView directly inside the overlay — zero ADB or Freeform required.
 *  - Navigation apps (Waze, Google Maps) are NEVER silently replaced with limited web live-maps;
 *    they stay native fullscreen underneath (or show honest native controls + opt-in Web fallback).
 */
class SplitAppOverlay(private val context: Context) {

    interface Callbacks {
        fun onSwapApps()
        fun onOpenAppNative(packageName: String)
        fun onFullscreenApp(packageName: String)
        fun onTryPip(packageName: String)
        fun onSwitchToNativeSplit()
        fun onSwitchToFreeformSplit() {}
        fun onCloseOverlay()
    }

    companion object {
        private val NATIVE_PREFERRED_PACKAGES = setOf(
            "com.waze",
            "com.google.android.apps.maps"
        )

        private val WEB_URL_BY_PACKAGE = mapOf(
            "com.google.android.youtube" to "https://m.youtube.com",
            "app.revanced.android.youtube" to "https://m.youtube.com",
            "app.rvx.android.youtube" to "https://m.youtube.com",
            "app.morphe.android.youtube" to "https://m.youtube.com",
            "com.vanced.android.youtube" to "https://m.youtube.com",
            "com.google.android.apps.youtube.music" to "https://music.youtube.com",
            "app.revanced.android.apps.youtube.music" to "https://music.youtube.com",
            "app.rvx.android.apps.youtube.music" to "https://music.youtube.com",
            "app.morphe.android.apps.youtube.music" to "https://music.youtube.com",
            "com.spotify.music" to "https://open.spotify.com",
            "com.spotify.lite" to "https://open.spotify.com",
            "com.netflix.mediaclient" to "https://www.netflix.com",
            "com.amazon.avod.thirdpartyclient" to "https://www.primevideo.com",
            "com.globo.globotv" to "https://globoplay.globo.com",
            "deezer.android.app" to "https://www.deezer.com",
            "com.soundcloud.android" to "https://m.soundcloud.com",
            "com.whatsapp" to "https://web.whatsapp.com",
            "com.whatsapp.w4b" to "https://web.whatsapp.com",
            "org.telegram.messenger" to "https://web.telegram.org",
            "com.android.chrome" to "https://www.google.com",
            "org.mozilla.firefox" to "https://www.google.com",
            "com.opera.browser" to "https://www.google.com",
            "com.microsoft.emmx" to "https://www.google.com",
            "com.brave.browser" to "https://www.google.com"
        )

        fun isNativePreferredPackage(packageName: String): Boolean =
            packageName.trim().lowercase() in NATIVE_PREFERRED_PACKAGES

        fun isTrustedGeolocationOrigin(origin: String?): Boolean {
            if (origin.isNullOrBlank()) return false
            val host = runCatching { URI(origin).host?.lowercase() }.getOrNull().orEmpty()
            return host == "waze.com" || host.endsWith(".waze.com") ||
                host == "maps.google.com" || host == "google.com" || host.endsWith(".google.com")
        }

        fun resolveOverlayWebUrl(packageName: String): String? {
            val pkg = packageName.trim().lowercase()
            if (pkg in NATIVE_PREFERRED_PACKAGES) return null
            WEB_URL_BY_PACKAGE[pkg]?.let { return it }
            return when {
                pkg.contains("youtube") && pkg.contains("music") -> "https://music.youtube.com"
                pkg.contains("youtube") -> "https://m.youtube.com"
                pkg.contains("spotify") -> "https://open.spotify.com"
                pkg.contains("browser") || pkg.contains("chrome") -> "https://www.google.com"
                else -> null
            }
        }
    }

    private val windowManager: WindowManager? =
        runCatching { context.getSystemService(Context.WINDOW_SERVICE) as WindowManager }.getOrNull()

    private var currentSession: ActiveSplitSession? = null
    private var callbacks: Callbacks? = null

    private var rootView: View? = null
    private var rootParams: WindowManager.LayoutParams? = null
    private var minimizedPillView: View? = null
    private var bodyContainer: FrameLayout? = null
    private var activeWebView: WebView? = null
    private var keyboardButton: TextView? = null
    private var titleLabel: TextView? = null
    private var activeApp2Pkg: String = ""
    private var keyboardEnabled: Boolean = false
    private var minimized: Boolean = false

    private val density: Float get() = context.resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density).toInt()
    private fun palette() = ObsidianTokens.palette(context)

    fun canDrawOverlays(): Boolean = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    fun isVisible(): Boolean = rootView != null || minimizedPillView != null

    private fun windowType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    private fun buildFlags(focusable: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (!focusable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        return flags
    }

    fun showOrUpdate(session: ActiveSplitSession, callbacks: Callbacks): Boolean {
        if (!canDrawOverlays() || windowManager == null) return false
        this.currentSession = session
        this.callbacks = callbacks

        // Live resize / reposition without reloading an already-playing WebView
        if (rootView != null && rootParams != null && activeApp2Pkg == session.app2Pkg && !minimized) {
            updateBoundsInPlace(session)
            return true
        }

        hide()
        this.currentSession = session
        this.callbacks = callbacks
        this.activeApp2Pkg = session.app2Pkg
        this.keyboardEnabled = false
        this.minimized = false
        return createAndAttachOverlay(session)
    }

    private fun updateBoundsInPlace(session: ActiveSplitSession) {
        val wm = windowManager ?: return
        val v = rootView ?: return
        val p = rootParams ?: return
        val rect = session.overlayRect
        p.x = rect.left
        p.y = rect.top
        p.width = rect.width.coerceAtLeast(dp(220))
        p.height = rect.height.coerceAtLeast(dp(180))
        runCatching { wm.updateViewLayout(v, p) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createAndAttachOverlay(session: ActiveSplitSession): Boolean {
        val wm = windowManager ?: return false
        val rect = session.overlayRect
        val pal = palette()
        val app2Label = InstalledAppsCatalog.getAppLabel(context, session.app2Pkg)
        val initialWebUrl = resolveOverlayWebUrl(session.app2Pkg)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ObsidianTokens.withAlpha(pal.modalBg, 246))
                cornerRadius = dp(if (pal.isOcean) 16 else 12).toFloat()
                setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(pal.cyan, 160))
            }
            clipToOutline = true
        }

        val params = WindowManager.LayoutParams(
            rect.width.coerceAtLeast(dp(220)),
            rect.height.coerceAtLeast(dp(180)),
            windowType(),
            buildFlags(focusable = false),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = rect.left
            y = rect.top
        }

        // Top draggable header bar
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(8), dp(6))
            setBackgroundColor(pal.chromeBg)
        }

        val iconView = ImageView(context).apply {
            val icon = runCatching { context.packageManager.getApplicationIcon(session.app2Pkg) }.getOrNull()
            if (icon != null) setImageDrawable(icon) else setImageResource(android.R.drawable.sym_def_app_icon)
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(8) }
        }
        header.addView(iconView)

        val tvTitle = TextView(context).apply {
            val badge = if (initialWebUrl != null) "Overlay Web" else "Sobrepor"
            text = "${app2Label.take(16)} · $badge"
            setTextColor(pal.onSurface)
            textSize = 12.5f
            typeface = HmiFonts.SANS_BOLD
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleLabel = tvTitle
        header.addView(tvTitle)

        fun headerChip(label: String, bg: Int = pal.surfaceHigh, fg: Int = pal.onSurface, onClick: () -> Unit): TextView {
            return TextView(context).apply {
                text = label
                textSize = 12f
                typeface = HmiFonts.SANS_BOLD
                setTextColor(fg)
                gravity = Gravity.CENTER
                minWidth = dp(36)
                minHeight = dp(34)
                setPadding(dp(9), dp(5), dp(9), dp(5))
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(8).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(4) }
                setOnClickListener {
                    it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    onClick()
                }
            }
        }

        val btnKb = headerChip("⌨") { toggleKeyboardFocus() }
        keyboardButton = btnKb
        header.addView(btnKb)
        header.addView(headerChip("⇄") { callbacks?.onSwapApps() })
        header.addView(headerChip("—") { minimizeToPill() })
        header.addView(headerChip("⤢") {
            val pkg = currentSession?.app2Pkg ?: session.app2Pkg
            hide()
            callbacks?.onFullscreenApp(pkg)
        })
        header.addView(headerChip("✕", bg = pal.tonalDangerBg, fg = pal.error) {
            hide()
            callbacks?.onCloseOverlay()
        })

        // Dragging the header moves the floating window freely
        var downX = 0f
        var downY = 0f
        var initX = 0
        var initY = 0
        header.setOnTouchListener { _, event ->
            val v = rootView ?: return@setOnTouchListener false
            val p = rootParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    initX = p.x
                    initY = p.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val s = currentSession
                    val maxX = ((s?.layout?.screenW ?: 1920) - p.width).coerceAtLeast(0)
                    val maxY = ((s?.layout?.screenH ?: 1080) - p.height).coerceAtLeast(0)
                    p.x = (initX + (event.rawX - downX).toInt()).coerceIn(0, maxX)
                    p.y = (initY + (event.rawY - downY).toInt()).coerceIn(0, maxY)
                    runCatching { wm.updateViewLayout(v, p) }
                    true
                }
                else -> false
            }
        }

        container.addView(header)

        val body = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        bodyContainer = body
        container.addView(body)

        if (initialWebUrl != null) {
            mountWebBody(body, initialWebUrl, session.app2Pkg)
        } else {
            mountNativeCompanionBody(body, session)
        }

        return runCatching {
            wm.addView(container, params)
            rootView = container
            rootParams = params
            true
        }.getOrDefault(false)
    }

    private fun toggleKeyboardFocus() {
        val wm = windowManager ?: return
        val v = rootView ?: return
        val p = rootParams ?: return
        val pal = palette()
        keyboardEnabled = !keyboardEnabled
        p.flags = buildFlags(focusable = keyboardEnabled)
        keyboardButton?.apply {
            background = GradientDrawable().apply {
                setColor(if (keyboardEnabled) pal.primary else pal.surfaceHigh)
                cornerRadius = dp(8).toFloat()
            }
            setTextColor(if (keyboardEnabled) pal.onPrimary else pal.onSurface)
        }
        runCatching { wm.updateViewLayout(v, p) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun mountWebBody(body: FrameLayout, url: String, app2Pkg: String) {
        destroyActiveWebView()
        body.removeAllViews()

        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val pal = palette()
        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor(pal.chromeBg)
        }

        fun navChip(label: String, accent: Boolean = false, onClick: () -> Unit): TextView = TextView(context).apply {
            text = label
            textSize = 11.5f
            typeface = HmiFonts.SANS_BOLD
            setTextColor(if (accent) pal.cyan else pal.onSurfaceVariant)
            minHeight = dp(34)
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = GradientDrawable().apply {
                setColor(if (accent) pal.tonalActiveBg else pal.surfaceLow)
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(4) }
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }

        val webView = runCatching {
            WebView(context).apply {
                setBackgroundColor(pal.surfaceLow)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    setGeolocationEnabled(hasLocationPermission())
                    mediaPlaybackRequiresUserGesture = false
                    loadWithOverviewMode = true
                    useWideViewPort = true
                    builtInZoomControls = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onGeolocationPermissionsShowPrompt(
                        origin: String?,
                        callback: GeolocationPermissions.Callback?
                    ) {
                        val allow = hasLocationPermission() && isTrustedGeolocationOrigin(origin)
                        callback?.invoke(origin, allow, false)
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val target = request?.url?.toString().orEmpty()
                        return !(target.startsWith("http://") || target.startsWith("https://"))
                    }
                }
                loadUrl(url)
            }
        }.getOrNull()

        navBar.addView(navChip("◀") { if (webView?.canGoBack() == true) webView.goBack() })
        navBar.addView(navChip("⟳") { webView?.reload() })
        navBar.addView(navChip("YT") { webView?.loadUrl("https://m.youtube.com") })
        navBar.addView(navChip("Music") { webView?.loadUrl("https://music.youtube.com") })
        navBar.addView(navChip("Spotify") { webView?.loadUrl("https://open.spotify.com") })
        navBar.addView(navChip("App Nativo", accent = true) {
            minimizeToPill()
            callbacks?.onOpenAppNative(app2Pkg)
        })
        wrapper.addView(navBar)

        if (webView != null) {
            activeWebView = webView
            wrapper.addView(
                webView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )
        } else {
            wrapper.addView(TextView(context).apply {
                text = "WebView indisponível nesta central. Toque em 'App Nativo' acima."
                setTextColor(pal.onSurfaceVariant)
                textSize = 12.5f
                typeface = HmiFonts.SANS_REGULAR
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(24), dp(16), dp(24))
            })
        }

        body.addView(wrapper)
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun mountNativeCompanionBody(body: FrameLayout, session: ActiveSplitSession) {
        destroyActiveWebView()
        body.removeAllViews()
        val pal = palette()

        val app1Label = InstalledAppsCatalog.getAppLabel(context, session.app1Pkg).take(16)
        val app2Label = InstalledAppsCatalog.getAppLabel(context, session.app2Pkg).take(16)
        val isNavApp = isNativePreferredPackage(session.app2Pkg)
        val app1HasWeb = resolveOverlayWebUrl(session.app1Pkg) != null

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        content.addView(TextView(context).apply {
            text = if (isNavApp) "App Nativo · $app2Label" else "Janela Sobreposta · $app2Label"
            setTextColor(pal.onSurface)
            textSize = 14f
            typeface = HmiFonts.SANS_BOLD
            gravity = Gravity.CENTER
        })

        content.addView(TextView(context).apply {
            text = if (isNavApp) {
                "O Android não permite embutir o $app2Label real dentro de um overlay (e a versão Web não tem navegação GPS real). Mantenha o $app2Label em tela cheia como base ou use Split Nativo / Freeform para ter os 2 apps reais juntos."
            } else {
                "O Android não permite embutir apps nativos dentro de um overlay. Use troca em 1 toque, tente PiP, abra versão Web aqui ou mude para Split Nativo / Freeform."
            }
            setTextColor(pal.onSurfaceVariant)
            textSize = 12f
            typeface = HmiFonts.SANS_REGULAR
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(12))
        })

        fun cardBtn(label: String, primary: Boolean = false, accent: Boolean = false, onClick: () -> Unit): TextView {
            val bg = when {
                primary -> pal.primary
                accent -> pal.tonalActiveBg
                else -> pal.surfaceHigh
            }
            val fg = when {
                primary -> pal.onPrimary
                accent -> pal.cyan
                else -> pal.onSurface
            }
            return TextView(context).apply {
                text = label
                textSize = 12.5f
                typeface = HmiFonts.SANS_BOLD
                setTextColor(fg)
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(10).toFloat()
                    if (accent) setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(pal.cyan, 140))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    onClick()
                }
            }
        }

        if (app1HasWeb) {
            content.addView(cardBtn("Manter $app2Label nativo + flutuar $app1Label", primary = true) {
                callbacks?.onSwapApps()
            })
        }
        content.addView(cardBtn("Abrir $app2Label real agora", primary = !app1HasWeb) {
            minimizeToPill()
            callbacks?.onOpenAppNative(session.app2Pkg)
        })
        content.addView(cardBtn("Voltar para $app1Label") {
            callbacks?.onOpenAppNative(session.app1Pkg)
        })
        content.addView(cardBtn("Split Nativo (2 apps reais lado a lado)", accent = true) {
            hide()
            callbacks?.onSwitchToNativeSplit()
        })
        content.addView(cardBtn("Freeform via ADB (janelas reais flutuantes)") {
            hide()
            callbacks?.onSwitchToFreeformSplit()
        })
        content.addView(cardBtn("Tentar PiP (Mini-player nativo)") {
            callbacks?.onTryPip(session.app2Pkg)
        })

        content.addView(TextView(context).apply {
            text = "Atalhos Web opcionais (versão limitada no navegador):"
            setTextColor(pal.onSurfaceVariant)
            textSize = 11.5f
            setPadding(0, dp(6), 0, dp(6))
        })

        val webRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        listOf(
            "YouTube" to "https://m.youtube.com",
            "Spotify" to "https://open.spotify.com",
            "Waze Web" to "https://www.waze.com/live-map",
            "Maps Web" to "https://maps.google.com"
        ).forEachIndexed { idx, (label, url) ->
            webRow.addView(TextView(context).apply {
                text = label
                textSize = 11f
                typeface = HmiFonts.SANS_BOLD
                setTextColor(pal.cyan)
                minHeight = dp(38)
                gravity = Gravity.CENTER
                setPadding(dp(9), dp(7), dp(9), dp(7))
                background = GradientDrawable().apply {
                    setColor(pal.tonalActiveBg)
                    cornerRadius = dp(8).toFloat()
                    setStroke(dp(1).coerceAtLeast(1), ObsidianTokens.withAlpha(pal.cyan, 140))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) marginStart = dp(5) }
                setOnClickListener {
                    it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    titleLabel?.text = "$label · Overlay Web"
                    mountWebBody(body, url, session.app2Pkg)
                }
            })
        }
        content.addView(webRow)

        body.addView(ScrollView(context).apply { addView(content) })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun minimizeToPill() {
        val wm = windowManager ?: return
        val session = currentSession ?: return
        val pal = palette()
        rootView?.visibility = View.GONE
        minimized = true
        if (minimizedPillView != null) return

        val label = InstalledAppsCatalog.getAppLabel(context, session.app2Pkg).take(12)
        val pill = TextView(context).apply {
            text = "▣ $label"
            textSize = 12.5f
            typeface = HmiFonts.SANS_BOLD
            setTextColor(pal.onSurface)
            minHeight = dp(44)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(ObsidianTokens.withAlpha(pal.modalBg, 240))
                cornerRadius = dp(99).toFloat()
                setStroke(dp(1).coerceAtLeast(1), pal.cyan)
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(20)
            y = (session.layout.topBound + dp(20)).coerceAtLeast(dp(80))
        }

        var downX = 0f
        var downY = 0f
        var initX = 0
        var initY = 0
        var moved = false
        pill.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    initX = params.x
                    initY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                    if (moved) {
                        params.x = (initX - dx.toInt()).coerceAtLeast(0)
                        params.y = (initY + dy.toInt()).coerceAtLeast(0)
                        runCatching { wm.updateViewLayout(v, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) restoreFromPill()
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(pill, params)
            minimizedPillView = pill
        }
    }

    private fun restoreFromPill() {
        val wm = windowManager ?: return
        minimizedPillView?.let { runCatching { wm.removeView(it) }; minimizedPillView = null }
        minimized = false
        rootView?.visibility = View.VISIBLE
        currentSession?.let { updateBoundsInPlace(it) }
    }

    private fun destroyActiveWebView() {
        activeWebView?.let { wv ->
            runCatching {
                wv.onPause()
                wv.loadUrl("about:blank")
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            }
            activeWebView = null
        }
    }

    fun loadUrl(url: String): Boolean {
        val clean = url.trim()
        val wv = activeWebView ?: return false
        if (clean.isEmpty() || rootView == null) return false
        val action = Runnable {
            if (minimized) restoreFromPill()
            runCatching { wv.loadUrl(clean) }
        }
        return if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            action.run()
            true
        } else {
            wv.post(action)
        }
    }

    fun hide() {
        val wm = windowManager
        destroyActiveWebView()
        minimizedPillView?.let { v ->
            if (wm != null) runCatching { wm.removeView(v) }
            minimizedPillView = null
        }
        rootView?.let { v ->
            if (wm != null) runCatching { wm.removeView(v) }
            rootView = null
        }
        rootParams = null
        bodyContainer = null
        keyboardButton = null
        titleLabel = null
        activeApp2Pkg = ""
        keyboardEnabled = false
        minimized = false
    }
}
