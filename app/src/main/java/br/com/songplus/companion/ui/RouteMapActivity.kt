package br.com.songplus.companion.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import br.com.songplus.companion.R
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.OpenMeteoElevationHelper
import br.com.songplus.companion.data.RouteColorMetric
import br.com.songplus.companion.data.RouteGeometry
import br.com.songplus.companion.data.RoutePoint
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.RouteSession
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.databinding.ActivityRouteMapBinding
import br.com.songplus.companion.extras.VoiceCommandResult
import br.com.songplus.companion.extras.VoiceCommandRouter
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.CompanionService
import br.com.songplus.companion.split.FreeformSplitManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.advancedpolyline.ColorMappingRanges
import org.osmdroid.views.overlay.advancedpolyline.PolychromaticPaintList
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TreeMap
import kotlin.math.abs

/**
 * Internal OpenStreetMap route viewer supporting both Oceano Translúcido (default) and
 * Obsidian Graphite templates via shared [HmiShellController] and [VehicleQuickDialogs].
 */
class RouteMapActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRouteMapBinding
    private lateinit var prefs: AppPrefs
    private lateinit var routeRepo: RouteRepository
    private lateinit var splitPresetRepo: SplitPresetRepository
    private lateinit var profileRepo: DriverProfileRepository

    private var companionService: CompanionService? = null
    private var bound = false
    private var autonomyPanel: AutonomyPanel? = null
    private var showingAutonomy = false
    private val localStateStore = VehicleStateStore()
    private var vehicleStateJob: Job? = null
    private val trackerJobs = mutableListOf<Job>()

    private var activeTheme: CockpitTheme = CockpitTheme.OCEAN_SPATIAL
    private var viewingLiveSession = true
    private var displayedSession: RouteSession? = null
    private var displayedPoints: List<RoutePoint> = emptyList()
    private var selectedPointIndex: Int = -1
    private var activeMetric: RouteColorMetric = RouteColorMetric.CONSUMPTION
    private var followCar = true
    private var darkTiles = true
    private var hasCenteredOnce = false
    private var sensorCalibratedThisSession = false
    private val ptBr = Locale("pt", "BR")

    private val routeOverlays = mutableListOf<org.osmdroid.views.overlay.Overlay>()
    private var selectedMarker: Marker? = null

    companion object {
        private val COLOR_STEEP_ROSE = Color.parseColor("#F43F5E")
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val fine = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarse = grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (fine || coarse) {
            startLiveTrackingInternal()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
            ) {
                ObsidianDialogs.showConfirm(
                    context = this,
                    title = "Rastreio com Waze / tela dividida",
                    message = "Para continuar gravando a rota e inclinação quando Waze ou YouTube estiverem em tela cheia, permita localização \"O tempo todo\" nas configurações do app.",
                    positiveText = "Entendi",
                    negativeText = null
                )
            }
        } else {
            AppToast.show(this, "Permissão de localização negada. Ative para traçar a rota.")
        }
    }

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            openGeminiLiveDialog()
        } else {
            AppToast.show(this, "Permissão de microfone negada — usando voz offline.")
            startVoiceCommand()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? CompanionService.LocalBinder ?: return
            companionService = binder.getService()
            bound = true
            companionService?.onActivityForeground()
            companionService?.routeTracker?.startSensorOnly()
            observeTracker()
            observeVehicleState()
            renderShellChrome(activeStateStore().current)
            syncInitialSession()
            autonomyPanel?.attachService(companionService)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            vehicleStateJob?.cancel()
            trackerJobs.forEach { it.cancel() }
            trackerJobs.clear()
            autonomyPanel?.attachService(null)
            companionService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val osmBase = File(filesDir, "osmdroid").apply { if (!exists()) mkdirs() }
        val osmTiles = File(osmBase, "tiles").apply { if (!exists()) mkdirs() }
        Configuration.getInstance().apply {
            userAgentValue = "SongPlusCompanion/${packageName}"
            osmdroidBasePath = osmBase
            osmdroidTileCache = osmTiles
            tileFileSystemCacheMaxBytes = 128L * 1024L * 1024L
            tileFileSystemCacheTrimBytes = 96L * 1024L * 1024L
        }

        binding = ActivityRouteMapBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        routeRepo = RouteRepository(this)
        splitPresetRepo = SplitPresetRepository(this)
        profileRepo = DriverProfileRepository(this)
        activeTheme = prefs.activeCockpitTheme
        activeMetric = RouteColorMetric.fromName(prefs.routeColorMetric)
        followCar = prefs.routeFollowCar
        darkTiles = prefs.routeDarkMapTiles

        setupMap()
        setupControls()
        setupViewSwitch()
        applyCockpitTheme()
        renderShellChrome(activeStateStore().current)
        updateFooterStatus()
        setViewMode(autonomy = intent?.getBooleanExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY, false) == true)

        val svcIntent = Intent(this, CompanionService::class.java).apply {
            action = CompanionService.ACTION_START
        }
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)

        loadLatestStoredRouteIfIdle()
    }

    override fun onResume() {
        super.onResume()
        SystemNavBarController.applyActivityBottomBarInsets(this, binding.root, prefs)
        val latestTheme = prefs.activeCockpitTheme
        if (latestTheme != activeTheme) {
            activeTheme = latestTheme
            applyCockpitTheme()
        }
        binding.osmMapView.onResume()
        if (showingAutonomy) autonomyPanel?.refresh()
        companionService?.onActivityForeground()
        companionService?.routeTracker?.startSensorOnly()
        renderShellChrome(activeStateStore().current)
        updateFooterStatus()
    }

    override fun onPause() {
        binding.osmMapView.onPause()
        companionService?.routeTracker?.stopSensorIfIdle()
        companionService?.onActivityBackground()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        setViewMode(autonomy = intent?.getBooleanExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY, false) == true)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (showingAutonomy) {
            setViewMode(autonomy = false)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        autonomyPanel?.release()
        vehicleStateJob?.cancel()
        trackerJobs.forEach { it.cancel() }
        trackerJobs.clear()
        if (bound) {
            runCatching { unbindService(connection) }
            bound = false
        }
        runCatching {
            binding.osmMapView.overlays.clear()
            binding.osmMapView.onDetach()
        }
        super.onDestroy()
    }

    private fun isOceanTheme(): Boolean = activeTheme == CockpitTheme.OCEAN_SPATIAL

    private fun activeStateStore(): VehicleStateStore = companionService?.stateStore ?: localStateStore

    private fun dp(value: Int): Int = HmiUiUtils.dp(this, value)

    private fun activeProfileCode(): String {
        val all = profileRepo.loadAll()
        val active = profileRepo.getActive(prefs)
        val idx = all.indexOfFirst { it.id == active.id }.coerceAtLeast(0)
        return "P${idx + 1}"
    }

    private fun applyCockpitTheme() {
        val isOcean = isOceanTheme()
        val p = ObsidianTokens.palette(activeTheme)

        binding.routeMapRoot.setBackgroundColor(p.stageBg)
        HmiNavigator.applyWindowBackground(this, p.stageBg)
        styleViewSwitch()
        binding.ivOceanMapBackdrop.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.vOceanMapScrim.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.oceanTopBar.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.oceanFooterBar.visibility = if (isOcean) View.VISIBLE else View.GONE

        binding.obsidianTopBar.root.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianTopDivider.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianProfileCard.visibility = View.VISIBLE
        binding.obsidianProfileCard.setBackgroundResource(p.cardDrawableRes)
        binding.obsidianFooterBar.root.visibility = if (isOcean) View.GONE else View.VISIBLE

        val mainPadH = if (isOcean) dp(20) else dp(16)
        binding.mapMainArea.setPadding(mainPadH, dp(12), mainPadH, dp(12))

        val radiusPx = HmiUiUtils.dpF(this, p.cardRadiusDp)
        binding.mapCardContainer.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        binding.mapCardContainer.clipToOutline = true
        binding.mapCardContainer.setBackgroundResource(p.cardDrawableRes)
        (binding.mapCardContainer.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.marginEnd = if (isOcean) dp(16) else dp(12)
            binding.mapCardContainer.layoutParams = lp
        }
        binding.vMapBorderOverlay.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_map_border_overlay else R.drawable.bg_card_border_overlay
        )

        val mapPillRes = if (isOcean) R.drawable.bg_ocean_deep_pill else R.drawable.bg_seg_container
        binding.metricChipContainer.setBackgroundResource(mapPillRes)
        binding.chipMetricSpeed.visibility = View.VISIBLE
        binding.btnMapTheme.visibility = View.VISIBLE
        binding.mapRightControlsContainer.orientation =
            if (isOcean) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL

        (binding.btnMapFollow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = if (isOcean) 0 else dp(6)
            binding.btnMapFollow.layoutParams = lp
        }
        (binding.btnMapFitRoute.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.marginStart = if (isOcean) dp(8) else 0
            lp.bottomMargin = if (isOcean) 0 else dp(6)
            binding.btnMapFitRoute.layoutParams = lp
        }
        (binding.btnMapTheme.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.marginStart = if (isOcean) dp(8) else 0
            binding.btnMapTheme.layoutParams = lp
        }

        binding.btnMapFitRoute.setBackgroundResource(mapPillRes)
        binding.btnMapFitRoute.setTextColor(p.onSurface)
        binding.btnMapFitRoute.typeface = HmiFonts.sans(!isOcean)

        binding.btnMapTheme.setBackgroundResource(mapPillRes)
        binding.btnMapTheme.setTextColor(p.onSurface)
        binding.btnMapTheme.typeface = HmiFonts.sans(!isOcean)

        binding.tvMapLegend.setBackgroundResource(mapPillRes)
        binding.tvMapLegend.setTextColor(p.onSurfaceVariant)
        (binding.tvMapLegend.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (isOcean) {
                lp.width = LinearLayout.LayoutParams.WRAP_CONTENT
                lp.weight = 0f
                binding.vMapBottomSpacer.visibility = View.VISIBLE
            } else {
                lp.width = 0
                lp.weight = 1f
                binding.vMapBottomSpacer.visibility = View.GONE
            }
            binding.tvMapLegend.layoutParams = lp
        }

        binding.tvLiveInclinometer.setBackgroundResource(mapPillRes)
        binding.tvLiveInclinometer.setTextColor(p.cyan)

        val cardPadH = if (isOcean) dp(16) else dp(14)
        val cardPadV = dp(11)
        binding.cardPointInspector.setBackgroundResource(p.cardDrawableRes)
        binding.cardPointInspector.setPadding(cardPadH, cardPadV, cardPadH, cardPadV)
        (binding.cardPointInspector.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = dp(8)
            binding.cardPointInspector.layoutParams = lp
        }
        binding.cardRouteSummary.setBackgroundResource(p.cardDrawableRes)
        binding.cardRouteSummary.setPadding(cardPadH, cardPadV, cardPadH, cardPadV)

        binding.tvPointHeader.setTextColor(p.cyan)
        binding.btnPrevPoint.setBackgroundResource(p.secondaryBtnDrawableRes)
        binding.btnPrevPoint.setTextColor(p.onSurface)
        binding.btnNextPoint.setBackgroundResource(p.secondaryBtnDrawableRes)
        binding.btnNextPoint.setTextColor(p.onSurface)

        binding.tvPointConsumptionBig.setTextColor(p.onSurface)
        binding.tvPointConsumptionBig.typeface = if (isOcean) HmiFonts.SANS_BOLD else HmiFonts.MONO_BOLD
        binding.tvPointConsumptionBig.textSize = if (isOcean) 26f else 24f
        binding.vPointDivider.setBackgroundColor(
            if (isOcean) ObsidianTokens.OCEAN_PILL_FILL else ObsidianTokens.OUTLINE_VARIANT
        )

        listOf(
            binding.tvLabelPointSpeed,
            binding.tvLabelPointPower,
            binding.tvLabelPointSoc,
            binding.tvLabelPointTime,
            binding.tvLabelSummaryDistance,
            binding.tvLabelSummaryDuration,
            binding.tvLabelSummaryElevation,
            binding.tvLabelSummaryRegen
        ).forEach { it.setTextColor(p.onSurfaceVariant) }

        binding.tvPointSpeed.setTextColor(p.onSurface)
        binding.tvPointTime.setTextColor(p.onSurface)
        binding.tvPointSoc.setTextColor(p.cyan)
        binding.tvSummaryCardTitle.setTextColor(p.onSurface)
        binding.tvSummaryDistance.setTextColor(p.onSurface)
        binding.tvSummaryDuration.setTextColor(p.onSurface)
        binding.tvSummaryElevation.setTextColor(p.mint)
        binding.tvSummaryRegen.setTextColor(p.cyan)

        binding.oceanRouteActionsGroup.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.obsidianExtraSummaryGroup.visibility = View.VISIBLE
        binding.oceanInlineProfileChart.visibility = View.GONE
        binding.routeProfileChart.setOceanMode(isOcean)

        applyMapThemeFilter()
        updateMetricChips()
        updateFollowAndThemeButtons()
        updateTrackingButtons(companionService?.routeTracker?.isRecording?.value == true)
        renderShellChrome(activeStateStore().current)
        redrawRoute()
    }

    private fun setupMap() {
        val map = binding.osmMapView
        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(true)
        map.controller.setZoom(15.5)
        map.controller.setCenter(GeoPoint(-23.5505, -46.6333))
        applyMapThemeFilter()

        val eventsOverlay = MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint?): Boolean {
                if (p == null || displayedPoints.isEmpty()) return false
                val closest = findClosestPointIndex(p)
                if (closest >= 0) {
                    selectPoint(closest, panToPoint = false)
                    return true
                }
                return false
            }

            override fun longPressHelper(p: GeoPoint?): Boolean = false
        })
        map.overlays.add(0, eventsOverlay)
    }

    private fun applyMapThemeFilter() {
        val tilesOverlay = binding.osmMapView.overlayManager.tilesOverlay
        if (isOceanTheme()) {
            val oceanMatrix = ColorMatrix(
                floatArrayOf(
                    -0.80f, 0f, 0f, 0f, 212f,
                    0f, -0.796f, 0f, 0f, 226f,
                    0f, 0f, -0.776f, 0f, 242f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            tilesOverlay.setColorFilter(ColorMatrixColorFilter(oceanMatrix))
            tilesOverlay.loadingBackgroundColor = Color.rgb(255, 255, 255)
            tilesOverlay.loadingLineColor = Color.rgb(236, 225, 206)
        } else if (darkTiles) {
            val matrix = ColorMatrix(
                floatArrayOf(
                    -0.88f, 0f, 0f, 0f, 222f,
                    0f, -0.88f, 0f, 0f, 232f,
                    0f, 0f, -0.82f, 0f, 240f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            tilesOverlay.setColorFilter(ColorMatrixColorFilter(matrix))
            tilesOverlay.loadingBackgroundColor = Color.rgb(239, 247, 255)
            tilesOverlay.loadingLineColor = Color.rgb(218, 226, 236)
        } else {
            tilesOverlay.setColorFilter(null)
            tilesOverlay.loadingBackgroundColor = ObsidianTokens.SURFACE_HIGH
            tilesOverlay.loadingLineColor = ObsidianTokens.OUTLINE_VARIANT
        }
        binding.osmMapView.invalidate()
    }

    private fun setupControls() {
        val navCallbacks = HmiShellController.NavCallbacks(
            onCockpit = { HmiNavigator.navigate(this, HmiNavDestination.COCKPIT) },
            onWidgets = { HmiNavigator.navigate(this, HmiNavDestination.WIDGETS) },
            onClimate = { HmiNavigator.navigate(this, HmiNavDestination.CLIMATE) },
            // Already on Mapa & Autonomia: tapping "Mapa" returns to the map view
            onMap = { setViewMode(autonomy = false) },
            onSentry = { HmiNavigator.navigate(this, HmiNavDestination.SENTRY) },
            onSettings = { HmiNavigator.navigate(this, HmiNavDestination.SETTINGS) },
            onCockpitLongPress = { showThemeSelectorDialog() },
            onCockpitLongPressAnchor = { anchor -> showThemeSelectorDialog(anchor) }
        )

        val topCallbacks = HmiShellController.TopBarCallbacks(
            nav = navCallbacks,
            onLeftPillClick = { showOceanQuickRouteMenu() },
            on12vSyncClick = { triggerLiveTelemetrySync() },
            onProfileClick = { showProfileSelectorDialog() },
            onProfileAnchorClick = { anchor -> showProfileSelectorDialog(anchor) },
            onVoiceClick = {
                if (prefs.geminiLiveEnabled && companionService != null) {
                    openGeminiLiveDialog()
                } else {
                    startVoiceCommand()
                }
            },
            onVoiceLongClick = { startVoiceCommand() }
        )

        val toggleBassEq = {
            val next = !prefs.eqEnabled
            prefs.eqEnabled = next
            companionService?.audioManager?.setEnabled(next)
            renderShellChrome(activeStateStore().current)
            AppToast.show(this, if (next) "Bass Booster & EQ ATIVO" else "Bass Booster & EQ DESATIVADO")
        }

        val dockCallbacks = HmiShellController.DockCallbacks(
            onWindows = { VehicleQuickDialogs.showWindowsDialog(this, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onWindowsAnchor = { anchor -> VehicleQuickDialogs.showWindowsDialog(this, anchorView = anchor, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onSunroof = { VehicleQuickDialogs.showSunroofDialog(this, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onSunroofAnchor = { anchor -> VehicleQuickDialogs.showSunroofDialog(this, anchorView = anchor, snapshot = activeStateStore().current, onAction = ::runVehicleAction) },
            onTrunk = { runVehicleAction(VehicleAction.TRUNK_TOGGLE) },
            onLocks = {
                val locked = activeStateStore().current.doorsLocked
                runVehicleAction(if (locked) VehicleAction.DOORS_UNLOCK else VehicleAction.DOORS_LOCK)
            },
            onWaze = { launchWaze() },
            onWazeLongClick = { openSplitComposer() },
            onYouTube = {
                HmiUiUtils.launchPackageWithYoutubeFallback(
                    this,
                    FreeformSplitManager.resolveBestYouTubePackage(this)
                ) { AppToast.show(this, "YouTube não instalado.") }
            },
            onToggleBassEq = toggleBassEq,
            onSplit = { openSplitComposer() }
        )

        // Configure Obsidian header icon & right route-action strip
        binding.obsidianTopBar.ivObsidianHeaderIcon.setImageResource(R.drawable.ic_map)
        binding.obsidianTopBar.tvGreeting.text = "Mapa de Rotas & Inclinação"
        binding.obsidianTopBar.tvLiveMotionStatus.text = "GPS desligado"
        binding.obsidianTopBar.tvLiveMotionStatus.setTextColor(ObsidianTokens.PRIMARY)
        binding.obsidianTopBar.obsidianTelemetryRightGroup.visibility = View.GONE
        binding.obsidianTopBar.obsidianRouteActionsGroup.visibility = View.VISIBLE

        HmiShellController.bindOceanTopBar(binding.oceanMapHeader, topCallbacks)
        HmiShellController.bindObsidianTopBar(this, binding.obsidianTopBar, topCallbacks)
        HmiShellController.bindOceanFloatingDock(binding.oceanBottomDock, dockCallbacks)
        HmiShellController.bindObsidianFooterBar(this, binding.obsidianFooterBar, dockCallbacks)
        binding.obsidianFooterBar.tvHeroBodyStatus.apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { calibrateInclinometerNow() }
        }

        // Route actions (both Obsidian top bar and Ocean summary capsule)
        binding.obsidianTopBar.btnToggleTracking.setOnClickListener { handleToggleTracking() }
        binding.btnOceanToggleTracking.setOnClickListener { handleToggleTracking() }

        binding.obsidianTopBar.btnSelectRoute.setOnClickListener { showRoutePickerDialog() }
        binding.btnOceanSelectRoute.setOnClickListener { showRoutePickerDialog() }

        binding.obsidianTopBar.btnExportRoute.setOnClickListener { showExportDialog() }
        binding.btnOceanExportRoute.setOnClickListener { showExportDialog() }

        // Map metric chips
        binding.chipMetricConsumption.setOnClickListener { setMetric(RouteColorMetric.CONSUMPTION) }
        binding.chipMetricSlope.setOnClickListener { setMetric(RouteColorMetric.SLOPE) }
        binding.chipMetricPower.setOnClickListener { setMetric(RouteColorMetric.POWER_KW) }
        binding.chipMetricSpeed.setOnClickListener { setMetric(RouteColorMetric.SPEED) }
        binding.chipMetricSoc.setOnClickListener { setMetric(RouteColorMetric.SOC) }

        // Floating map controls
        binding.btnMapFollow.setOnClickListener {
            followCar = !followCar
            prefs.routeFollowCar = followCar
            updateFollowAndThemeButtons()
            if (followCar && displayedPoints.isNotEmpty()) {
                val last = displayedPoints.last()
                binding.osmMapView.controller.animateTo(GeoPoint(last.latitude, last.longitude))
            }
        }

        binding.btnMapFitRoute.setOnClickListener {
            followCar = false
            prefs.routeFollowCar = false
            updateFollowAndThemeButtons()
            fitRouteBounds()
        }

        binding.btnMapTheme.setOnClickListener {
            darkTiles = !darkTiles
            prefs.routeDarkMapTiles = darkTiles
            applyMapThemeFilter()
            updateFollowAndThemeButtons()
        }

        binding.tvLiveInclinometer.setOnClickListener { calibrateInclinometerNow() }

        binding.btnPrevPoint.setOnClickListener {
            if (displayedPoints.isNotEmpty()) {
                val target = if (selectedPointIndex <= 0) 0 else selectedPointIndex - 1
                selectPoint(target, panToPoint = true)
            }
        }

        binding.btnNextPoint.setOnClickListener {
            if (displayedPoints.isNotEmpty()) {
                val target = if (selectedPointIndex < 0) 0 else (selectedPointIndex + 1).coerceAtMost(displayedPoints.lastIndex)
                selectPoint(target, panToPoint = true)
            }
        }

        binding.routeProfileChart.onPointSelected = { idx -> selectPoint(idx, panToPoint = true) }
        binding.oceanInlineProfileChart.onPointSelected = { idx -> selectPoint(idx, panToPoint = true) }
    }

    private fun renderShellChrome(snapshot: VehicleSnapshot) {
        val code = activeProfileCode()
        HmiShellController.renderOceanTopBar(
            binding.oceanMapHeader,
            HmiNavDestination.MAP,
            snapshot,
            code
        )
        HmiShellController.renderObsidianTopBar(
            binding.obsidianTopBar,
            HmiNavDestination.MAP,
            snapshot,
            code
        )
        HmiShellController.renderOceanFloatingDock(binding.oceanBottomDock, snapshot, prefs)
        HmiShellController.renderObsidianFooterBar(binding.obsidianFooterBar, prefs)
        renderAutonomyStrip(snapshot)
    }

    // ------------------------------------------------------------------
    // Unified "Mapa & Autonomia" screen
    // ------------------------------------------------------------------
    private fun setupViewSwitch() {
        binding.btnViewMap.setOnClickListener { setViewMode(autonomy = false) }
        binding.btnViewAutonomy.setOnClickListener { setViewMode(autonomy = true) }
        binding.tvAutonomyStrip.setOnClickListener { setViewMode(autonomy = true) }
    }

    private fun setViewMode(autonomy: Boolean) {
        if (autonomy && autonomyPanel == null) {
            val b = br.com.songplus.companion.databinding.ActivityAutonomyBinding.inflate(
                layoutInflater, binding.autonomyPanelHost, false
            )
            val scroll = androidx.core.widget.NestedScrollView(this).apply {
                isFillViewport = false
                clipToPadding = false
                setPadding(0, 0, 0, dp(12))
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(b.root, android.view.ViewGroup.LayoutParams(-1, -2))
            }
            binding.autonomyPanelHost.addView(scroll, android.view.ViewGroup.LayoutParams(-1, -1))
            autonomyPanel = AutonomyPanel(this, b, embedded = true).also { panel ->
                panel.attachService(companionService)
            }
        }
        if (autonomy != showingAutonomy) {
            HmiNavigator.fadeSections(binding.routeMapContentShell)
        }
        showingAutonomy = autonomy
        binding.mapMainArea.visibility = if (autonomy) View.GONE else View.VISIBLE
        binding.autonomyPanelHost.visibility = if (autonomy) View.VISIBLE else View.GONE
        binding.tvAutonomyStrip.visibility = if (autonomy) View.GONE else View.VISIBLE
        if (autonomy) autonomyPanel?.refresh()
        styleViewSwitch()
        renderShellChrome(activeStateStore().current)
    }

    private fun styleViewSwitch() {
        val isOcean = isOceanTheme()
        val p = ObsidianTokens.palette(activeTheme)
        binding.mapViewSwitchRow.setPadding(
            if (isOcean) dp(20) else dp(16), dp(8), if (isOcean) dp(20) else dp(16), 0
        )
        fun style(tv: TextView, selected: Boolean) {
            if (isOcean) {
                if (selected) {
                    tv.setBackgroundResource(R.drawable.bg_ocean_pill_cyan)
                    tv.setTextColor(ObsidianTokens.OCEAN_DEEP)
                    tv.typeface = HmiFonts.SANS_BOLD
                } else {
                    tv.setBackgroundResource(R.drawable.bg_ocean_glass_pill)
                    tv.setTextColor(ObsidianTokens.OCEAN_INK)
                    tv.typeface = HmiFonts.SANS_REGULAR
                }
            } else {
                tv.setBackgroundResource(if (selected) R.drawable.bg_seg_active else R.drawable.bg_seg_inactive)
                tv.setTextColor(if (selected) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
                tv.typeface = HmiFonts.SANS_BOLD
            }
        }
        style(binding.btnViewMap, !showingAutonomy)
        style(binding.btnViewAutonomy, showingAutonomy)
        binding.tvAutonomyStrip.setTextColor(p.onSurfaceVariant)
        binding.tvAutonomyStrip.typeface = HmiFonts.MONO_MEDIUM
    }

    /** Compact autonomy summary shown next to the switch while the map is visible. */
    private fun renderAutonomyStrip(s: VehicleSnapshot) {
        val total = if (s.totalRangeKm > 0) "${s.totalRangeKm} km" else "-- km"
        val ev = if (s.evRangeKm > 0) "EV ${s.evRangeKm} km" else "EV -- km"
        val fuel = if (s.fuelRangeKm > 0) "Comb ${s.fuelRangeKm} km" else "Comb -- km"
        val cons = if (s.consumptionKwhPer100 > 0.1f) " · ${"%.1f".format(ptBr, s.consumptionKwhPer100)} kWh/100km" else ""
        binding.tvAutonomyStrip.text = "⚡ $total  ·  $ev  ·  $fuel$cons  ▸ Autonomia"
    }

    private fun handleToggleTracking() {
        val tracker = companionService?.routeTracker
        if (tracker == null) {
            AppToast.show(this, "Serviço inicializando...")
            return
        }
        if (tracker.isRecording.value) {
            val saved = tracker.stopTracking(save = true)
            if (saved != null) {
                viewingLiveSession = false
                showStoredSession(saved)
                AppToast.show(
                    this,
                    "Rota salva (${saved.pointCount} pts · ${"%.2f".format(ptBr, saved.distanceKm)} km)"
                )
            } else {
                AppToast.show(this, "Rastreio encerrado (nenhum ponto GPS capturado).")
            }
        } else {
            requestStartLiveTracking()
        }
    }

    private fun calibrateInclinometerNow() {
        val ok = companionService?.routeTracker?.calibrateLevelNow() == true
        if (ok) {
            sensorCalibratedThisSession = true
            updateFooterStatus()
            AppToast.show(this, "Nível zero (pitch/roll) calibrado para a posição atual!")
        } else {
            AppToast.show(this, "Acelerômetro indisponível ou sem leitura na multimídia.")
        }
    }

    private fun launchWaze() {
        HmiUiUtils.launchPackageWithYoutubeFallback(this, "com.waze") {
            AppToast.show(this, "Waze não está instalado nesta multimídia.")
        }
    }

    private fun openSplitComposer() {
        SplitDialogs.showSplitComposerDialog(
            context = this,
            prefs = prefs,
            splitPresetRepo = splitPresetRepo
        ) { pkg1, pkg2, ratio, orientation ->
            prefs.app1Package = pkg1
            prefs.app2Package = pkg2
            prefs.splitRatioPercent = ratio
            prefs.splitOrientation = orientation
            renderShellChrome(activeStateStore().current)
            val svc = companionService ?: return@showSplitComposerDialog
            lifecycleScope.launch {
                val res = svc.splitManager.launchCustomSplit(
                    app1Pkg = pkg1,
                    app2Pkg = pkg2,
                    ratioPercent = ratio,
                    orientation = orientation,
                    customApp1Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp1CustomBounds else null,
                    customApp2Bounds = if (prefs.splitFreeformManualEnabled) prefs.splitApp2CustomBounds else null
                )
                AppToast.show(this@RouteMapActivity, res.message.lines().firstOrNull().orEmpty().ifBlank { "Split iniciado." })
            }
        }
    }

    private fun updateFooterStatus() {
        val hasCalibration = sensorCalibratedThisSession ||
            abs(prefs.routePitchZeroDeg) > 0.01f ||
            abs(prefs.routeRollZeroDeg) > 0.01f
        val recording = companionService?.routeTracker?.isRecording?.value == true
        val calibText = if (hasCalibration) "Inclinômetro calibrado" else "Toque para calibrar inclinômetro"
        val recText = if (recording) "Gravação local ativa" else "Rastreio local pronto"
        binding.obsidianFooterBar.tvHeroBodyStatus.text = "$calibText · $recText"
        binding.obsidianFooterBar.tvHeroBodyStatus.setTextColor(
            if (hasCalibration || recording) ObsidianTokens.ON_SURFACE_VARIANT else ObsidianTokens.OUTLINE
        )
    }

    private fun observeVehicleState() {
        val svc = companionService ?: return
        vehicleStateJob?.cancel()
        vehicleStateJob = lifecycleScope.launch {
            svc.stateStore.state.collectLatest { snapshot ->
                renderShellChrome(snapshot)
            }
        }
    }

    private fun requestStartLiveTracking() {
        val tracker = companionService?.routeTracker ?: return
        if (tracker.hasLocationPermission()) {
            startLiveTrackingInternal()
        } else {
            val perms = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                perms.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
            locationPermissionLauncher.launch(perms.toTypedArray())
        }
    }

    private fun startLiveTrackingInternal() {
        val tracker = companionService?.routeTracker ?: return
        val (ok, msg) = tracker.startTracking()
        AppToast.show(this, msg)
        if (ok) {
            viewingLiveSession = true
            hasCenteredOnce = false
            displayedSession = tracker.activeSession.value
            displayedPoints = tracker.activePoints.value
            selectedPointIndex = displayedPoints.lastIndex
            redrawRoute()
            updateFooterStatus()
        }
    }

    private fun updateTrackingButtons(recording: Boolean) {
        binding.obsidianTopBar.btnToggleTracking.text = if (recording) "■ Parar rota" else "● Rastrear"
        binding.obsidianTopBar.btnToggleTracking.setBackgroundResource(
            if (recording) R.drawable.bg_seg_warm_active else R.drawable.bg_btn_primary_obsidian
        )
        binding.obsidianTopBar.btnToggleTracking.setTextColor(
            if (recording) ObsidianTokens.ON_SECONDARY else ObsidianTokens.ON_PRIMARY
        )

        binding.btnOceanToggleTracking.text = if (recording) "■ Parar" else "● Rastrear"
        binding.btnOceanToggleTracking.setBackgroundResource(
            if (recording) R.drawable.bg_seg_warm_active else R.drawable.bg_ocean_pill_mint
        )
        binding.btnOceanToggleTracking.setTextColor(
            if (recording) ObsidianTokens.ON_SECONDARY else ObsidianTokens.OCEAN_DEEP
        )
    }

    private fun observeTracker() {
        val tracker = companionService?.routeTracker ?: return
        trackerJobs.forEach { it.cancel() }
        trackerJobs.clear()

        trackerJobs += lifecycleScope.launch {
            tracker.isRecording.collectLatest { recording ->
                updateTrackingButtons(recording)
                updateFooterStatus()
            }
        }

        trackerJobs += lifecycleScope.launch {
            tracker.gpsStatus.collectLatest { status ->
                binding.obsidianTopBar.tvLiveMotionStatus.text = status
            }
        }

        trackerJobs += lifecycleScope.launch {
            tracker.activeSession.collectLatest { session ->
                if (viewingLiveSession && session != null) {
                    displayedSession = session
                    renderTitleAndSummary(session)
                }
            }
        }

        trackerJobs += lifecycleScope.launch {
            tracker.activePoints.collectLatest { points ->
                if (viewingLiveSession && tracker.isRecording.value) {
                    displayedPoints = points
                    if (followCar || selectedPointIndex < 0) {
                        selectedPointIndex = points.lastIndex
                    }
                    redrawRoute()
                    if (followCar && points.isNotEmpty()) {
                        val last = points.last()
                        val gp = GeoPoint(last.latitude, last.longitude)
                        if (!hasCenteredOnce) {
                            binding.osmMapView.controller.setZoom(16.0)
                            binding.osmMapView.controller.setCenter(gp)
                            hasCenteredOnce = true
                        } else {
                            binding.osmMapView.controller.animateTo(gp)
                        }
                    }
                }
            }
        }

        trackerJobs += lifecycleScope.launch {
            tracker.livePitchDeg.collectLatest { updateLiveInclinometer() }
        }
        trackerJobs += lifecycleScope.launch {
            tracker.liveRollDeg.collectLatest { updateLiveInclinometer() }
        }
    }

    private fun updateLiveInclinometer() {
        val tracker = companionService?.routeTracker
        val selectedSlope = displayedPoints.getOrNull(selectedPointIndex)?.slopePercent
        val gpsSlope = tracker?.latestPoint?.value?.slopePercent ?: selectedSlope
        val pitch = tracker?.livePitchDeg?.value
        val roll = tracker?.liveRollDeg?.value

        if (isOceanTheme()) {
            val txt = when {
                gpsSlope != null -> {
                    val s = if (gpsSlope > 0.05f) "+" else ""
                    "Inclinação: $s${"%.1f".format(ptBr, gpsSlope)}%"
                }
                pitch != null -> {
                    val s = if (pitch > 0.05f) "+" else ""
                    "Inclinação: $s${"%.1f".format(ptBr, pitch)}°"
                }
                else -> "Inclinação: --"
            }
            binding.tvLiveInclinometer.text = txt
            return
        }

        val txt = buildString {
            when {
                gpsSlope != null -> {
                    val s = if (gpsSlope > 0.05f) "+" else ""
                    append("Inclinação: $s${"%.1f".format(ptBr, gpsSlope)}%")
                }
                else -> append("Inclinação: --")
            }
            if (pitch != null || roll != null) {
                append(" · P ${"%.1f".format(ptBr, pitch ?: 0f)}° / R ${"%.1f".format(ptBr, roll ?: 0f)}°")
            }
        }
        binding.tvLiveInclinometer.text = txt
    }

    private fun syncInitialSession() {
        val tracker = companionService?.routeTracker ?: return
        if (tracker.isRecording.value) {
            viewingLiveSession = true
            displayedSession = tracker.activeSession.value
            displayedPoints = tracker.activePoints.value
            selectedPointIndex = displayedPoints.lastIndex
            redrawRoute()
            if (displayedPoints.isNotEmpty()) {
                fitRouteBounds()
            }
        } else {
            loadLatestStoredRouteIfIdle()
        }
    }

    private fun loadLatestStoredRouteIfIdle() {
        val sessions = routeRepo.listSessions()
        val first = sessions.firstOrNull()
        if (first != null) {
            viewingLiveSession = first.isActive
            showStoredSession(first)
        } else {
            displayedSession = null
            displayedPoints = emptyList()
            selectedPointIndex = -1
            binding.obsidianTopBar.tvGreeting.text = "Mapa de Rotas & Inclinação"
            binding.tvSummaryDistance.text = "-- km"
            binding.tvSummaryDuration.text = "--"
            binding.tvSummaryElevation.text = "-- m"
            binding.tvSummaryRegen.text = "-- kWh"
            binding.tvSummaryConsumption.text = "--"
            binding.tvSummarySlope.text = "--"
            binding.tvSummaryHint.text = "Toque em \"● Rastrear\" para gravar localização, consumo e inclinação."
            binding.tvChartDistanceRange.text = "0 km — 0 km"
            redrawRoute()
        }
    }

    fun showStoredSession(session: RouteSession) {
        displayedSession = session
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { routeRepo.loadPoints(session.id) }
            if (displayedSession?.id != session.id) return@launch
            displayedPoints = loaded
            selectedPointIndex = loaded.lastIndex
            hasCenteredOnce = true
            redrawRoute()
            fitRouteBounds()
        }
    }

    private fun setMetric(metric: RouteColorMetric) {
        activeMetric = metric
        prefs.routeColorMetric = metric.name
        updateMetricChips()
        redrawRoute()
    }

    private fun updateMetricChips() {
        val isOcean = isOceanTheme()
        fun style(view: TextView, selected: Boolean) {
            if (isOcean) {
                if (selected) {
                    view.setBackgroundResource(R.drawable.bg_ocean_pill_cyan)
                    view.setTextColor(ObsidianTokens.OCEAN_DEEP)
                    view.typeface = HmiFonts.SANS_BOLD
                } else {
                    view.background = null
                    view.setTextColor(ObsidianTokens.OCEAN_MUTED)
                    view.typeface = HmiFonts.SANS_REGULAR
                }
            } else {
                view.setBackgroundResource(if (selected) R.drawable.bg_seg_active else R.drawable.bg_seg_inactive)
                view.setTextColor(if (selected) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
                view.typeface = HmiFonts.SANS_BOLD
            }
        }
        style(binding.chipMetricConsumption, activeMetric == RouteColorMetric.CONSUMPTION)
        style(binding.chipMetricSlope, activeMetric == RouteColorMetric.SLOPE)
        style(binding.chipMetricPower, activeMetric == RouteColorMetric.POWER_KW)
        style(binding.chipMetricSpeed, activeMetric == RouteColorMetric.SPEED)
        style(binding.chipMetricSoc, activeMetric == RouteColorMetric.SOC)

        binding.tvMapLegend.text = if (isOcean) {
            when (activeMetric) {
                RouteColorMetric.CONSUMPTION -> "Ciano: Regen · Verde: Econômico · Azul: Cruzeiro"
                RouteColorMetric.SLOPE -> "Ciano: Descida · Verde: Plano · Âmbar: Subida"
                RouteColorMetric.POWER_KW -> "Ciano: Regen · Verde: ≤18 kW · Azul: Cruzeiro"
                RouteColorMetric.SPEED -> "Ciano: Urbano · Verde: Fluido · Azul: Rodovia"
                RouteColorMetric.SOC -> "Verde: ≥55% · Ciano: ≥30% · Âmbar: Reserva"
            }
        } else {
            when (activeMetric) {
                RouteColorMetric.CONSUMPTION -> "Ciano: Regen · Verde: Econômico · Âmbar: Médio · Vermelho: Alto"
                RouteColorMetric.SLOPE -> "Ciano: Descida · Verde: Plano · Âmbar: Subida · Vermelho: Íngreme"
                RouteColorMetric.POWER_KW -> "Ciano: Regen (-kW) · Verde: ≤15 kW · Âmbar: ≤45 kW · Vermelho: >45 kW"
                RouteColorMetric.SPEED -> "Ciano: <25 · Verde: <60 · Âmbar: <95 · Vermelho: ≥95 km/h"
                RouteColorMetric.SOC -> "Verde: ≥60% · Lima: ≥35% · Âmbar: ≥20% · Vermelho: <20%"
            }
        }
    }

    private fun updateFollowAndThemeButtons() {
        if (isOceanTheme()) {
            binding.btnMapFollow.setBackgroundResource(
                if (followCar) R.drawable.bg_ocean_pill_mint else R.drawable.bg_ocean_deep_pill
            )
            binding.btnMapFollow.setTextColor(
                if (followCar) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK
            )
            binding.btnMapFollow.typeface = HmiFonts.sans(followCar)
        } else {
            binding.btnMapFollow.setBackgroundResource(
                if (followCar) R.drawable.bg_btn_primary_obsidian else R.drawable.bg_seg_container
            )
            binding.btnMapFollow.setTextColor(
                if (followCar) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT
            )
            binding.btnMapFollow.typeface = HmiFonts.SANS_BOLD
        }
        binding.btnMapTheme.text = if (darkTiles) "Mapa Escuro" else "Mapa Claro"
    }

    private fun pointColor(point: RoutePoint): Int =
        if (isOceanTheme()) RouteGeometry.colorForOceanPoint(point, activeMetric)
        else RouteGeometry.colorForPoint(point, activeMetric)

    private fun redrawRoute() {
        val map = binding.osmMapView
        for (ov in routeOverlays) {
            map.overlays.remove(ov)
        }
        routeOverlays.clear()
        selectedMarker = null

        val isOcean = isOceanTheme()
        val pts = displayedPoints
        if (pts.isNotEmpty()) {
            if (pts.size >= 2) {
                val drawPts = if (pts.size > 400) RouteGeometry.simplifyRdp(pts, 8.0) else pts
                val paletteBuckets = LinkedHashMap<Int, Float>()
                val rangeMap = TreeMap<Float, Int>()
                val colorMapping = ColorMappingRanges(rangeMap, false)
                val geoPoints = ArrayList<GeoPoint>(drawPts.size)
                for (i in drawPts.indices) {
                    val pt = drawPts[i]
                    geoPoints.add(GeoPoint(pt.latitude, pt.longitude))
                    val argb = pointColor(pt)
                    val bucket = paletteBuckets.getOrPut(argb) {
                        val idx = paletteBuckets.size.toFloat()
                        rangeMap[idx] = argb
                        idx
                    }
                    colorMapping.add(bucket)
                }
                val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    strokeWidth = if (isOcean) 11f else 9.5f
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val singleLine = Polyline(map).apply {
                    setPoints(geoPoints)
                    outlinePaintLists.add(PolychromaticPaintList(basePaint, colorMapping, false))
                    setOnClickListener { _, _, eventPos ->
                        val closest = findClosestPointIndex(eventPos)
                        if (closest >= 0) {
                            selectPoint(closest, panToPoint = false)
                            true
                        } else {
                            false
                        }
                    }
                }
                routeOverlays.add(singleLine)
                map.overlays.add(singleLine)
            }

            val markerStroke = if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.BG

            val start = pts.first()
            val startMarker = buildCircleMarker(
                map = map,
                point = GeoPoint(start.latitude, start.longitude),
                fillColor = if (isOcean) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.SUCCESS,
                strokeColor = markerStroke,
                sizePx = 20,
                title = "Início da rota"
            ) { selectPoint(0, panToPoint = false) }
            routeOverlays.add(startMarker)
            map.overlays.add(startMarker)

            val end = pts.last()
            val endMarker = buildCircleMarker(
                map = map,
                point = GeoPoint(end.latitude, end.longitude),
                fillColor = if (isOcean) ObsidianTokens.OCEAN_MINT else ObsidianTokens.EV_CYAN,
                strokeColor = markerStroke,
                sizePx = 24,
                title = if (viewingLiveSession) "Posição atual" else "Fim da rota"
            ) { selectPoint(pts.lastIndex, panToPoint = false) }
            routeOverlays.add(endMarker)
            map.overlays.add(endMarker)

            if (selectedPointIndex in pts.indices) {
                val sel = pts[selectedPointIndex]
                val marker = buildCircleMarker(
                    map = map,
                    point = GeoPoint(sel.latitude, sel.longitude),
                    fillColor = if (isOcean) ObsidianTokens.OCEAN_MINT else ObsidianTokens.ON_SURFACE,
                    strokeColor = if (isOcean) ObsidianTokens.OCEAN_DEEP else pointColor(sel),
                    sizePx = if (isOcean) 26 else 30,
                    strokeWidthPx = if (isOcean) 6 else 4,
                    title = "Ponto #${selectedPointIndex + 1}"
                ) {}
                selectedMarker = marker
                routeOverlays.add(marker)
                map.overlays.add(marker)
            }
        }

        map.invalidate()
        displayedSession?.let { renderTitleAndSummary(it) }
        renderSelectedPointPanel()
        binding.routeProfileChart.setData(pts, activeMetric, selectedPointIndex)
        binding.oceanInlineProfileChart.setData(pts, activeMetric, selectedPointIndex)
        updateLiveInclinometer()
    }

    private fun buildCircleMarker(
        map: org.osmdroid.views.MapView,
        point: GeoPoint,
        fillColor: Int,
        strokeColor: Int,
        sizePx: Int,
        strokeWidthPx: Int = 4,
        title: String,
        onTap: () -> Unit
    ): Marker {
        val drawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(sizePx, sizePx)
            setColor(fillColor)
            setStroke(strokeWidthPx, strokeColor)
        }
        return Marker(map).apply {
            position = point
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            icon = drawable
            this.title = title
            setOnMarkerClickListener { _, _ ->
                onTap()
                true
            }
        }
    }

    fun selectPoint(index: Int, panToPoint: Boolean) {
        if (index !in displayedPoints.indices) return
        selectedPointIndex = index
        val p = displayedPoints[index]
        val isOcean = isOceanTheme()

        val marker = selectedMarker
        if (marker != null) {
            marker.position = GeoPoint(p.latitude, p.longitude)
            marker.icon = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                val size = if (isOcean) 26 else 30
                setSize(size, size)
                setColor(if (isOcean) ObsidianTokens.OCEAN_MINT else ObsidianTokens.ON_SURFACE)
                setStroke(
                    if (isOcean) 6 else 5,
                    if (isOcean) ObsidianTokens.OCEAN_DEEP else pointColor(p)
                )
            }
            binding.osmMapView.invalidate()
        } else {
            redrawRoute()
        }

        if (panToPoint) {
            followCar = false
            prefs.routeFollowCar = false
            updateFollowAndThemeButtons()
            binding.osmMapView.controller.animateTo(GeoPoint(p.latitude, p.longitude))
        }

        renderSelectedPointPanel()
        binding.routeProfileChart.setSelectedIndex(index)
        binding.oceanInlineProfileChart.setSelectedIndex(index)
        updateLiveInclinometer()
    }

    private fun findClosestPointIndex(tap: GeoPoint): Int {
        var bestIdx = -1
        var bestDist = Double.MAX_VALUE
        for (i in displayedPoints.indices) {
            val p = displayedPoints[i]
            val d = RouteGeometry.haversineDistanceMeters(tap.latitude, tap.longitude, p.latitude, p.longitude)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return if (bestDist <= 400.0 || displayedPoints.size <= 50) bestIdx else -1
    }

    private fun fitRouteBounds() {
        val pts = displayedPoints
        if (pts.isEmpty()) return
        if (pts.size == 1) {
            binding.osmMapView.controller.setZoom(16.5)
            binding.osmMapView.controller.animateTo(GeoPoint(pts[0].latitude, pts[0].longitude))
            return
        }
        var minLat = Double.MAX_VALUE
        var maxLat = -Double.MAX_VALUE
        var minLon = Double.MAX_VALUE
        var maxLon = -Double.MAX_VALUE
        for (p in pts) {
            if (p.latitude < minLat) minLat = p.latitude
            if (p.latitude > maxLat) maxLat = p.latitude
            if (p.longitude < minLon) minLon = p.longitude
            if (p.longitude > maxLon) maxLon = p.longitude
        }
        val padLat = ((maxLat - minLat) * 0.15).coerceAtLeast(0.0012)
        val padLon = ((maxLon - minLon) * 0.15).coerceAtLeast(0.0012)
        val box = BoundingBox(maxLat + padLat, maxLon + padLon, minLat - padLat, minLon - padLon)
        binding.osmMapView.post {
            runCatching { binding.osmMapView.zoomToBoundingBox(box, true, 64) }
        }
    }

    private fun computeRegeneratedKwh(points: List<RoutePoint>): Float? {
        if (points.size < 2) return null
        var totalKwh = 0.0
        var hasPowerSample = false
        for (i in 1 until points.size) {
            val prev = points[i - 1]
            val curr = points[i]
            val p0 = prev.powerKw
            val p1 = curr.powerKw
            val dtHours = (curr.timestampMs - prev.timestampMs) / 3_600_000.0
            if (p0 != null || p1 != null) hasPowerSample = true
            if (dtHours in 0.0..0.05) {
                val r0 = if (p0 != null && p0 < 0f) -p0.toDouble() else 0.0
                val r1 = if (p1 != null && p1 < 0f) -p1.toDouble() else 0.0
                if (r0 > 0.0 || r1 > 0.0) {
                    totalKwh += ((r0 + r1) * 0.5) * dtHours
                }
            }
        }
        return if (hasPowerSample) totalKwh.toFloat() else null
    }

    private fun renderTitleAndSummary(s: RouteSession) {
        val badge = if (s.isActive) "● AO VIVO · " else ""
        binding.obsidianTopBar.tvGreeting.text = "$badge${s.name}"

        binding.tvSummaryDistance.text = "${"%.1f".format(ptBr, s.distanceKm)} km"
        binding.tvSummaryDuration.text = s.formattedDuration()
        binding.tvSummaryElevation.text = "+${"%.0f".format(ptBr, s.elevationGainM)} m"

        val regenKwh = computeRegeneratedKwh(displayedPoints)
        binding.tvSummaryRegen.text = when {
            regenKwh != null -> "${"%.2f".format(ptBr, regenKwh)} kWh"
            s.maxRegenKw != null -> "pico -${"%.1f".format(ptBr, s.maxRegenKw)} kW"
            else -> "-- kWh"
        }

        val consText = when {
            s.avgKmPerL != null -> "${"%.1f".format(ptBr, s.avgKmPerL)} km/L"
            s.avgKwhPer100Km != null -> "${"%.1f".format(ptBr, s.avgKwhPer100Km)} kWh/100"
            else -> "--"
        }
        binding.tvSummaryConsumption.text = consText

        val up = s.maxUphillSlopePercent?.let { "+${"%.1f".format(ptBr, it)}%" } ?: "--"
        val down = s.maxDownhillSlopePercent?.let { "${"%.1f".format(ptBr, it)}%" } ?: "--"
        binding.tvSummarySlope.text = "$up / $down"

        val socInfo = if (s.startSocPercent != null || s.endSocPercent != null) {
            "SoC ${s.startSocPercent?.let { "${"%.0f".format(ptBr, it)}%" } ?: "--"} → ${s.endSocPercent?.let { "${"%.0f".format(ptBr, it)}%" } ?: "--"}"
        } else null
        val spdInfo = "Méd ${"%.0f".format(ptBr, s.avgSpeedKmh)} / máx ${"%.0f".format(ptBr, s.maxSpeedKmh)} km/h"
        binding.tvSummaryHint.text = listOfNotNull(socInfo, spdInfo, "${s.pointCount} pts").joinToString(" · ")

        binding.tvChartDistanceRange.text = "0 km — ${"%.1f".format(ptBr, s.distanceKm)} km"
    }

    private fun renderSelectedPointPanel() {
        val isOcean = isOceanTheme()
        val pPal = ObsidianTokens.palette(activeTheme)
        val pts = displayedPoints
        if (pts.isEmpty() || selectedPointIndex !in pts.indices) {
            binding.tvPointHeader.text = "PONTO SELECIONADO"
            binding.tvPointConsumptionBig.text = "--"
            binding.tvPointSlopeBig.text = if (isOcean) "Toque em ● Rastrear para iniciar" else "Inclinação: --"
            binding.tvPointSlopeBig.setTextColor(pPal.onSurfaceVariant)
            binding.tvPointSpeed.text = "-- km/h"
            binding.tvPointPower.text = "-- kW"
            binding.tvPointPower.setTextColor(if (isOcean) pPal.onSurfaceVariant else pPal.onSurface)
            binding.tvPointSoc.text = "--%"
            binding.tvPointTime.text = "--:--"
            return
        }

        val p = pts[selectedPointIndex]
        val timeShort = SimpleDateFormat("HH:mm", ptBr).format(Date(p.timestampMs))

        binding.tvPointHeader.text =
            if (isOcean) "PONTO #${selectedPointIndex + 1}" else "PONTO SELECIONADO #${selectedPointIndex + 1}"
        binding.tvPointConsumptionBig.text = p.formattedConsumption(prefs.showKmPerLiter, ptBr)

        val altSuffix = p.altitudeM?.let { " · ${"%.0f".format(ptBr, it)} m alt." }.orEmpty()
        val slopeLabel = if (isOcean) p.formattedSlopeCompact(ptBr) else p.formattedSlope(ptBr)
        binding.tvPointSlopeBig.text = "${p.slopeCategoryPt()} · $slopeLabel$altSuffix"
        binding.tvPointSlopeBig.setTextColor(
            if (isOcean) {
                when {
                    p.slopePercent == null -> ObsidianTokens.OCEAN_MUTED
                    p.slopePercent <= -1.5f -> ObsidianTokens.OCEAN_CYAN
                    p.slopePercent >= 6f -> ObsidianTokens.SECONDARY
                    else -> ObsidianTokens.OCEAN_MINT
                }
            } else {
                when {
                    p.slopePercent == null -> ObsidianTokens.ON_SURFACE_VARIANT
                    p.slopePercent >= 6f -> COLOR_STEEP_ROSE
                    p.slopePercent >= 2.5f -> ObsidianTokens.SECONDARY
                    p.slopePercent <= -2.5f -> ObsidianTokens.EV_CYAN
                    else -> ObsidianTokens.PRIMARY
                }
            }
        )

        binding.tvPointSpeed.text = "${"%.0f".format(ptBr, p.speedKmh)} km/h"

        val kw = p.powerKw
        if (kw != null) {
            val sign = if (kw > 0.05f) "+" else ""
            binding.tvPointPower.text = "$sign${"%.1f".format(ptBr, kw)} kW"
            binding.tvPointPower.setTextColor(
                when {
                    kw < -0.5f -> pPal.cyan
                    kw > 40f -> pPal.secondary
                    else -> pPal.mint
                }
            )
        } else {
            binding.tvPointPower.text = "-- kW"
            binding.tvPointPower.setTextColor(pPal.onSurfaceVariant)
        }

        binding.tvPointSoc.text = p.socExactPercent?.let { "${"%.0f".format(ptBr, it)}%" } ?: "--%"
        binding.tvPointTime.text = timeShort
    }

    private fun showOceanQuickRouteMenu() {
        val recording = companionService?.routeTracker?.isRecording?.value == true
        val p = ObsidianTokens.palette(this)
        val options = listOf(
            ObsidianDialogs.Option(
                title = if (recording) "Parar gravação da rota" else "Iniciar rastreio GPS & inclinação",
                subtitle = "Grava posição, altitude, inclinação (%), potência kW, SoC e consumo",
                badge = if (recording) "AO VIVO" else "GPS",
                badgeColor = if (recording) p.secondary else p.mint
            ),
            ObsidianDialogs.Option(
                title = "Selecionar rota gravada",
                subtitle = "Abrir ou excluir sessões salvas localmente",
                badge = "${routeRepo.listSessions().size}",
                badgeColor = p.cyan
            ),
            ObsidianDialogs.Option(
                title = "Exportar rota atual (GPX / GeoJSON / JSON)",
                subtitle = "Compartilhar trilha com telemetria DM-i",
                badge = "EXP",
                badgeColor = p.cyan
            ),
            ObsidianDialogs.Option(
                title = "Corrigir altitude (DEM Open-Meteo)",
                subtitle = "Substitui altitude GPS ruidosa por Copernicus GLO-90 (online, cache local)",
                badge = "DEM",
                badgeColor = p.mint
            ),
            ObsidianDialogs.Option(
                title = "Calibrar nível zero do inclinômetro",
                subtitle = "Define a posição atual do veículo como 0,0° pitch/roll",
                badge = "0,0°",
                badgeColor = p.mint
            )
        )
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Mapa de Rotas — Song Plus DM-i",
            subtitle = displayedSession?.name ?: "Nenhuma sessão aberta",
            options = options,
            cancelText = "Fechar"
        ) { which ->
            when (which) {
                0 -> handleToggleTracking()
                1 -> showRoutePickerDialog()
                2 -> showExportDialog()
                3 -> enrichDisplayedRouteWithDem()
                4 -> calibrateInclinometerNow()
            }
        }
    }

    private fun enrichDisplayedRouteWithDem() {
        val session = displayedSession
        val pts = displayedPoints
        if (session == null || session.isActive || pts.size < 2) {
            AppToast.show(this, "Abra uma rota encerrada com ≥2 pontos para corrigir a altitude via DEM.")
            return
        }
        AppToast.show(this, "Consultando elevação DEM (Open-Meteo GLO-90)...")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                OpenMeteoElevationHelper.enrichPointsBlocking(pts, routeRepo.elevationCacheFile).map { enriched ->
                    val updatedSession = routeRepo.replaceSessionPoints(session.id, enriched) ?: session
                    updatedSession to enriched
                }
            }
            result.fold(
                onSuccess = { (updatedSession, enriched) ->
                    if (displayedSession?.id == updatedSession.id) {
                        displayedSession = updatedSession
                        displayedPoints = enriched
                        redrawRoute()
                    }
                    AppToast.show(
                        this@RouteMapActivity,
                        "Altitude DEM aplicada! Ganho +${"%.0f".format(ptBr, updatedSession.elevationGainM)} m"
                    )
                },
                onFailure = { err ->
                    AppToast.show(this@RouteMapActivity, "DEM indisponível offline: ${err.message}")
                }
            )
        }
    }

    private fun showThemeSelectorDialog(anchorView: View? = null) {
        VehicleQuickDialogs.showCockpitThemeDialog(
            context = this,
            prefs = prefs,
            anchorView = anchorView,
            onThemeSelected = { chosen ->
                activeTheme = chosen
                applyCockpitTheme()
                AppToast.show(this, "Tema ativado: ${chosen.titlePt}")
            }
        )
    }

    private fun triggerLiveTelemetrySync() {
        val svc = companionService ?: return
        lifecycleScope.launch {
            val r = svc.refreshLiveTelemetryNow(priority = true)
            renderShellChrome(svc.stateStore.current)
            AppToast.show(
                this@RouteMapActivity,
                "Live: SoC ${r.socPercent ?: "--"}% · 12V ${r.battery12vVolts?.let { "%.1fV".format(ptBr, it) } ?: "--"} · ${r.gear ?: "--"}"
            )
        }
    }

    private fun showProfileSelectorDialog(anchorView: View? = null) {
        VehicleQuickDialogs.showDriverProfileDialog(
            context = this,
            scope = lifecycleScope,
            prefs = prefs,
            profileRepo = profileRepo,
            companionService = companionService,
            anchorView = anchorView
        ) { _, summary ->
            renderShellChrome(activeStateStore().current)
            summary?.let { AppToast.show(this, it) }
        }
    }

    private fun runVehicleAction(action: VehicleAction) {
        val svc = companionService
        if (svc == null) {
            AppToast.show(this, "Serviço inicializando...")
            return
        }
        lifecycleScope.launch {
            val report = svc.vehicleController.executeAction(action)
            renderShellChrome(svc.stateStore.current)
            AppToast.show(this@RouteMapActivity, report.summary)
        }
    }

    private fun openGeminiLiveDialog() {
        val svc = companionService
        if (svc == null) {
            startVoiceCommand()
            return
        }
        if (!svc.geminiLiveManager.hasAudioPermission()) {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        GeminiLiveDialog.show(
            activity = this,
            manager = svc.geminiLiveManager,
            vehicleState = svc.stateStore.state,
            onFallbackOffline = { reason ->
                AppToast.show(this, "Gemini Live indisponível ($reason). Abrindo voz offline.")
                startVoiceCommand()
            }
        )
    }

    private fun startVoiceCommand() {
        VoiceCommandRouter.startListening(
            context = this,
            onResult = { spoken ->
                when (val result = VoiceCommandRouter.route(spoken)) {
                    is VoiceCommandResult.Action -> {
                        AppToast.show(this, result.spokenConfirmation)
                        runVehicleAction(result.action)
                    }
                    is VoiceCommandResult.Climate -> {
                        AppToast.show(this, result.spokenConfirmation)
                        val svc = companionService
                        if (svc != null) {
                            lifecycleScope.launch {
                                val report = svc.vehicleController.executeClimateCommand(result.command)
                                renderShellChrome(svc.stateStore.current)
                                AppToast.show(this@RouteMapActivity, report.summary)
                            }
                        }
                    }
                    is VoiceCommandResult.Split -> {
                        AppToast.show(this, result.spokenConfirmation)
                        companionService?.ttsManager?.speakIfEnabled(result.spokenConfirmation)
                        val preset = splitPresetRepo.loadAll().firstOrNull()
                        val svc = companionService
                        if (svc != null) {
                            lifecycleScope.launch {
                                val res = if (preset != null) svc.splitManager.launchPreset(preset) else svc.splitManager.launchCustomSplit()
                                AppToast.show(this@RouteMapActivity, res.message)
                            }
                        }
                    }
                    is VoiceCommandResult.BassToggle -> {
                        prefs.eqEnabled = result.enabled
                        companionService?.audioManager?.setEnabled(result.enabled)
                        renderShellChrome(activeStateStore().current)
                        AppToast.show(this, result.spokenConfirmation)
                        companionService?.ttsManager?.speakIfEnabled(result.spokenConfirmation)
                    }
                    is VoiceCommandResult.SentryToggle -> {
                        prefs.sentryEnabled = result.enabled
                        activeStateStore().update { it.copy(sentryArmed = result.enabled) }
                        AppToast.show(this, result.spokenConfirmation)
                        companionService?.ttsManager?.speakIfEnabled(result.spokenConfirmation)
                    }
                    is VoiceCommandResult.Unknown -> AppToast.show(this, "Comando não reconhecido: '${result.rawText}'")
                }
            },
            onError = { msg -> AppToast.show(this, msg) }
        )
    }

    private fun showRoutePickerDialog() {
        val p = ObsidianTokens.palette(this)
        val sessions = routeRepo.listSessions()
        if (sessions.isEmpty()) {
            AppToast.show(this, "Nenhuma rota gravada ainda. Toque em '● Rastrear' para iniciar.")
            return
        }

        val dtFmt = SimpleDateFormat("dd/MM HH:mm", ptBr)
        val options = buildList {
            if (companionService?.routeTracker?.isRecording?.value == true) {
                add(
                    ObsidianDialogs.Option(
                        title = "● Sessão ao vivo atual",
                        subtitle = "Voltar ao rastreamento em tempo real",
                        badge = "AO VIVO",
                        badgeColor = p.mint,
                        selected = viewingLiveSession
                    )
                )
            }
            sessions.forEach { s ->
                val cons = s.avgKmPerL?.let { "${"%.1f".format(ptBr, it)} km/L" }
                    ?: s.avgKwhPer100Km?.let { "${"%.1f".format(ptBr, it)} kWh/100" }
                    ?: "--"
                add(
                    ObsidianDialogs.Option(
                        title = s.name,
                        subtitle = "${dtFmt.format(Date(s.startedAtMs))} · ${"%.1f".format(ptBr, s.distanceKm)} km · $cons · ${s.pointCount} pts",
                        badge = if (s.isActive) "ATIVA" else s.formattedDuration(),
                        badgeColor = if (s.isActive) p.mint else p.cyan,
                        selected = !viewingLiveSession && displayedSession?.id == s.id
                    )
                )
            }
        }

        val hasLiveTop = companionService?.routeTracker?.isRecording?.value == true
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Rotas Gravadas (${sessions.size})",
            subtitle = "Toque para abrir no mapa ou limpar histórico",
            options = options,
            cancelText = "Fechar",
            neutralText = "Excluir rota atual",
            onNeutral = {
                val cur = displayedSession
                if (cur != null && !cur.isActive) {
                    routeRepo.deleteSession(cur.id)
                    AppToast.show(this, "Rota excluída.")
                    loadLatestStoredRouteIfIdle()
                } else {
                    AppToast.show(this, "Pare a gravação ao vivo antes de excluir.")
                }
            }
        ) { which ->
            if (hasLiveTop && which == 0) {
                viewingLiveSession = true
                val tracker = companionService?.routeTracker
                displayedSession = tracker?.activeSession?.value
                displayedPoints = tracker?.activePoints?.value.orEmpty()
                selectedPointIndex = displayedPoints.lastIndex
                redrawRoute()
            } else {
                val idx = if (hasLiveTop) which - 1 else which
                val chosen = sessions.getOrNull(idx) ?: return@showOptionList
                viewingLiveSession = chosen.isActive
                showStoredSession(chosen)
            }
        }
    }

    private fun showExportDialog() {
        val session = displayedSession
        if (session == null || displayedPoints.isEmpty()) {
            AppToast.show(this, "Selecione ou grave uma rota com pontos GPS antes de exportar.")
            return
        }

        val p = ObsidianTokens.palette(this)
        val options = listOf(
            ObsidianDialogs.Option(
                title = "Compartilhar GPX (GPS Exchange)",
                subtitle = "Compatível com Google Earth, Strava, Wikiloc e OsmAnd",
                badge = "GPX",
                badgeColor = p.mint
            ),
            ObsidianDialogs.Option(
                title = "Compartilhar GeoJSON (LineString + segmentos)",
                subtitle = "Compatível com QGIS, MapLibre e geojson.io",
                badge = "GEO",
                badgeColor = p.mint
            ),
            ObsidianDialogs.Option(
                title = "Compartilhar JSON com Telemetria BYD",
                subtitle = "Inclui inclinação (%), potência kW, SoC, km/L e kWh/100km ponto a ponto",
                badge = "JSON",
                badgeColor = p.cyan
            ),
            ObsidianDialogs.Option(
                title = "Corrigir altitude via DEM (Open-Meteo)",
                subtitle = "Reprocessa inclinação ≥50 m com elevação Copernicus GLO-90",
                badge = "DEM",
                badgeColor = p.secondary
            ),
            ObsidianDialogs.Option(
                title = "Copiar resumo da rota",
                subtitle = "Copia estatísticas de consumo e inclinação para a área de transferência",
                badge = "TXT",
                badgeColor = p.secondary
            )
        )

        ObsidianDialogs.showOptionList(
            context = this,
            title = "Exportar Rota",
            subtitle = "${session.name} · ${displayedPoints.size} pontos",
            options = options,
            cancelText = "Cancelar"
        ) { which ->
            when (which) {
                0 -> shareExportedFile(routeRepo.exportGpxFile(session.id), "application/gpx+xml", "Exportar GPX")
                1 -> shareExportedFile(routeRepo.exportGeoJsonFile(session.id), "application/geo+json", "Exportar GeoJSON")
                2 -> shareExportedFile(routeRepo.exportJsonFile(session.id), "application/json", "Exportar JSON")
                3 -> enrichDisplayedRouteWithDem()
                4 -> {
                    val summary = buildString {
                        appendLine("Rota BYD Song Plus DM-i: ${session.name}")
                        appendLine("Distância: ${"%.1f".format(ptBr, session.distanceKm)} km · Duração: ${session.formattedDuration()}")
                        appendLine("Elevação: +${"%.0f".format(ptBr, session.elevationGainM)}m / -${"%.0f".format(ptBr, session.elevationLossM)}m")
                        session.avgKmPerL?.let { appendLine("Consumo médio: ${"%.1f".format(ptBr, it)} km/L") }
                        session.maxUphillSlopePercent?.let {
                            appendLine("Inclinação máx: +${"%.1f".format(ptBr, it)}% / ${"%.1f".format(ptBr, session.maxDownhillSlopePercent ?: 0f)}%")
                        }
                    }.trim()
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Resumo de Rota BYD", summary))
                    AppToast.show(this, "Resumo da rota copiado!")
                }
            }
        }
    }

    private fun shareExportedFile(file: File?, mimeType: String, chooserTitle: String) {
        if (file == null || !file.exists()) {
            AppToast.show(this, "Falha ao gerar arquivo de rota.")
            return
        }
        val uri = runCatching {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        }.getOrNull()
        if (uri == null) {
            AppToast.show(this, "Salvo em: ${file.absolutePath}")
            return
        }
        val share = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(share, chooserTitle))
        }.onFailure {
            AppToast.show(this, "Salvo em: ${file.absolutePath}")
        }
    }
}
