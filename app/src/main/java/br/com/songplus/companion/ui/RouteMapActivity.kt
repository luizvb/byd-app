package br.com.songplus.companion.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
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
import br.com.songplus.companion.data.RouteColorMetric
import br.com.songplus.companion.data.RouteGeometry
import br.com.songplus.companion.data.RoutePoint
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.RouteSession
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.SunroofState
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.data.WindowState
import br.com.songplus.companion.databinding.ActivityRouteMapBinding
import br.com.songplus.companion.extras.VoiceCommandResult
import br.com.songplus.companion.extras.VoiceCommandRouter
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.service.CompanionService
import br.com.songplus.companion.split.FreeformSplitManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Internal OpenStreetMap route viewer supporting both Ocean Spatial (default) and
 * Obsidian Detailed themes. Displays live or recorded vehicle routes color-coded by
 * consumption, slope/inclination (%), power (kW), speed, or SoC, with interactive
 * point inspection, inline elevation sparkline, and canonical vehicle dock controls.
 */
class RouteMapActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRouteMapBinding
    private lateinit var prefs: AppPrefs
    private lateinit var routeRepo: RouteRepository
    private lateinit var splitPresetRepo: SplitPresetRepository
    private lateinit var profileRepo: DriverProfileRepository

    private var companionService: CompanionService? = null
    private var bound = false
    private val localStateStore = VehicleStateStore()
    private var vehicleStateJob: Job? = null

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
            refreshProfilePill()
            syncInitialSession()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            vehicleStateJob?.cancel()
            companionService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Configure OSMDroid cache inside private app storage (no external storage permission needed)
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
        applyCockpitTheme()
        refreshProfilePill()
        renderVehicleSnapshot(activeStateStore().current)
        updateSplitButtonLabel()
        updateFooterStatus()

        val svcIntent = Intent(this, CompanionService::class.java).apply {
            action = CompanionService.ACTION_START
        }
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)

        // Load latest saved route immediately before service finishes binding
        loadLatestStoredRouteIfIdle()
    }

    override fun onResume() {
        super.onResume()
        br.com.songplus.companion.overlay.SystemNavBarController.applyActivityBottomBarInsets(
            this,
            binding.root,
            prefs
        )
        val latestTheme = prefs.activeCockpitTheme
        if (latestTheme != activeTheme) {
            activeTheme = latestTheme
            applyCockpitTheme()
        }
        binding.osmMapView.onResume()
        companionService?.onActivityForeground()
        companionService?.routeTracker?.startSensorOnly()
        refreshProfilePill()
        renderVehicleSnapshot(activeStateStore().current)
        updateSplitButtonLabel()
        updateFooterStatus()
    }

    override fun onPause() {
        binding.osmMapView.onPause()
        companionService?.routeTracker?.stopSensorIfIdle()
        companionService?.onActivityBackground()
        super.onPause()
    }

    override fun onDestroy() {
        vehicleStateJob?.cancel()
        if (bound) {
            unbindService(connection)
            bound = false
        }
        binding.osmMapView.onDetach()
        super.onDestroy()
    }

    private fun isOceanTheme(): Boolean = activeTheme == CockpitTheme.OCEAN_SPATIAL

    private fun activeStateStore(): VehicleStateStore = companionService?.stateStore ?: localStateStore

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    private fun applyCockpitTheme() {
        val isOcean = isOceanTheme()
        if (isOcean && activeMetric == RouteColorMetric.SPEED) {
            activeMetric = RouteColorMetric.CONSUMPTION
        }

        // Backdrop & shell bars
        binding.routeMapRoot.setBackgroundColor(if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.SURFACE)
        binding.ivOceanMapBackdrop.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.vOceanMapScrim.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.oceanTopBar.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.oceanFooterBar.visibility = if (isOcean) View.VISIBLE else View.GONE

        binding.obsidianTopBar.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianTopDivider.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianProfileCard.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianFooterDivider.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianFooterBar.visibility = if (isOcean) View.GONE else View.VISIBLE

        // Main container margins & paddings
        val mainPadH = if (isOcean) dp(20f) else dp(16f)
        binding.mapMainArea.setPadding(mainPadH, dp(12f), mainPadH, dp(12f))

        // Map card clipping & chrome (24dp rounded-3xl in Ocean vs 12dp chamfer in Obsidian)
        val radiusPx = (if (isOcean) 24f else ObsidianTokens.RADIUS_CARD_DP) * resources.displayMetrics.density
        binding.mapCardContainer.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        binding.mapCardContainer.clipToOutline = true
        binding.mapCardContainer.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_glass_card else R.drawable.bg_luxury_card
        )
        (binding.mapCardContainer.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.marginEnd = if (isOcean) dp(16f) else dp(12f)
            binding.mapCardContainer.layoutParams = lp
        }
        binding.vMapBorderOverlay.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_map_border_overlay else R.drawable.bg_card_border_overlay
        )

        // Map floating controls layout
        binding.metricChipContainer.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_deep_pill else R.drawable.bg_seg_container
        )
        binding.chipMetricSpeed.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.btnMapTheme.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.mapRightControlsContainer.orientation =
            if (isOcean) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL

        (binding.btnMapFollow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = if (isOcean) 0 else dp(6f)
            binding.btnMapFollow.layoutParams = lp
        }
        (binding.btnMapFitRoute.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.marginStart = if (isOcean) dp(8f) else 0
            lp.bottomMargin = if (isOcean) 0 else dp(6f)
            binding.btnMapFitRoute.layoutParams = lp
        }
        (binding.btnMapTheme.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.marginStart = 0
            binding.btnMapTheme.layoutParams = lp
        }

        binding.btnMapFitRoute.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_deep_pill else R.drawable.bg_seg_container
        )
        binding.btnMapFitRoute.setTextColor(
            if (isOcean) ObsidianTokens.OCEAN_INK else ObsidianTokens.ON_SURFACE
        )
        binding.btnMapFitRoute.setTypeface(null, if (isOcean) Typeface.NORMAL else Typeface.BOLD)

        binding.tvMapLegend.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_deep_pill else R.drawable.bg_seg_container
        )
        binding.tvMapLegend.setTextColor(
            if (isOcean) ObsidianTokens.OCEAN_MUTED else ObsidianTokens.ON_SURFACE_VARIANT
        )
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

        binding.tvLiveInclinometer.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_deep_pill else R.drawable.bg_seg_container
        )
        binding.tvLiveInclinometer.setTextColor(
            if (isOcean) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.EV_CYAN
        )

        // Right Inspector & Summary cards
        val cardBg = if (isOcean) R.drawable.bg_ocean_glass_card else R.drawable.bg_luxury_card
        val cardPad = if (isOcean) dp(18f) else dp(14f)
        binding.cardPointInspector.setBackgroundResource(cardBg)
        binding.cardPointInspector.setPadding(cardPad, cardPad, cardPad, cardPad)
        binding.cardRouteSummary.setBackgroundResource(cardBg)
        binding.cardRouteSummary.setPadding(cardPad, cardPad, cardPad, cardPad)

        val primaryText = if (isOcean) ObsidianTokens.OCEAN_INK else ObsidianTokens.ON_SURFACE
        val mutedText = if (isOcean) ObsidianTokens.OCEAN_MUTED else ObsidianTokens.ON_SURFACE_VARIANT
        val cyanAccent = if (isOcean) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.EV_CYAN
        val mintAccent = if (isOcean) ObsidianTokens.OCEAN_MINT else ObsidianTokens.PRIMARY

        binding.tvPointHeader.setTextColor(cyanAccent)
        val stepBg = if (isOcean) R.drawable.bg_ocean_pill_ghost else R.drawable.bg_btn_secondary_obsidian
        binding.btnPrevPoint.setBackgroundResource(stepBg)
        binding.btnPrevPoint.setTextColor(primaryText)
        binding.btnNextPoint.setBackgroundResource(stepBg)
        binding.btnNextPoint.setTextColor(primaryText)

        binding.tvPointConsumptionBig.setTextColor(primaryText)
        binding.tvPointConsumptionBig.typeface =
            Typeface.create(if (isOcean) "sans-serif" else "monospace", Typeface.BOLD)
        binding.tvPointConsumptionBig.textSize = if (isOcean) 30f else 26f
        binding.vPointDivider.setBackgroundColor(
            if (isOcean) Color.parseColor("#1AFFFFFF") else ObsidianTokens.OUTLINE_VARIANT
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
        ).forEach { it.setTextColor(mutedText) }

        binding.tvPointSpeed.setTextColor(primaryText)
        binding.tvPointTime.setTextColor(primaryText)
        binding.tvPointSoc.setTextColor(cyanAccent)
        binding.tvSummaryCardTitle.setTextColor(primaryText)
        binding.tvSummaryDistance.setTextColor(primaryText)
        binding.tvSummaryDuration.setTextColor(primaryText)
        binding.tvSummaryElevation.setTextColor(mintAccent)
        binding.tvSummaryRegen.setTextColor(cyanAccent)

        binding.oceanRouteActionsGroup.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.obsidianExtraSummaryGroup.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.oceanInlineProfileChart.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.oceanInlineProfileChart.setOceanMode(true)
        binding.routeProfileChart.setOceanMode(false)

        applyMapThemeFilter()
        updateMetricChips()
        updateFollowAndThemeButtons()
        updateTrackingButtons(companionService?.routeTracker?.isRecording?.value == true)
        redrawRoute()
    }

    private fun setupMap() {
        val map = binding.osmMapView
        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(true)
        map.controller.setZoom(15.5)
        // Default center (São Paulo) until first GPS fix or route point arrives
        map.controller.setCenter(GeoPoint(-23.5505, -46.6333))
        applyMapThemeFilter()

        // Tap anywhere near the route to inspect the closest point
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
            // Ocean Spatial night filter: maps white street tiles -> deep ocean #08172C
            // Note: OSMDroid draws loading grid tiles through this ColorFilter, so loading
            // colors are set in pre-filter RGB space to render as #08172C + #172F52 grid lines.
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
            // Dark Obsidian color inversion matrix (pre-filter loading colors avoid light-gray inversion)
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
        val openCockpit = {
            startActivity(Intent(this, LauncherActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            })
        }
        val openWidgets = {
            startActivity(Intent(this, LauncherActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(CompanionService.EXTRA_OPEN_WIDGETS, true)
            })
        }
        val openClimate = {
            startActivity(Intent(this, LauncherActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(CompanionService.EXTRA_OPEN_CLIMATE, true)
            })
        }
        val openConfig = {
            startActivity(Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            })
        }

        // Obsidian 5-tab top navigation rail
        binding.btnNavCockpit.setOnClickListener { openCockpit() }
        binding.btnNavCockpit.setOnLongClickListener {
            showThemeSelectorDialog()
            true
        }
        binding.btnNavWidgets.setOnClickListener { openWidgets() }
        binding.btnNavClimate.setOnClickListener { openClimate() }
        binding.btnNavMap.setOnClickListener { /* Already on Mapa */ }
        binding.btnNavConfig.setOnClickListener { openConfig() }

        // Ocean 5-tab spatial pill navigation
        binding.btnOceanNavCockpit.setOnClickListener { openCockpit() }
        binding.btnOceanNavCockpit.setOnLongClickListener {
            showThemeSelectorDialog()
            true
        }
        binding.btnOceanNavWidgets.setOnClickListener { openWidgets() }
        binding.btnOceanNavClimate.setOnClickListener { openClimate() }
        binding.btnOceanNavMap.setOnClickListener { /* Already on Mapa */ }
        binding.btnOceanNavConfig.setOnClickListener { openConfig() }

        // Ocean top capsules quick actions
        binding.oceanHeaderLeftPill.setOnClickListener { showOceanQuickRouteMenu() }
        binding.tvOcean12v.setOnClickListener { triggerLiveTelemetrySync() }
        binding.btnOceanProfilePill.setOnClickListener { showProfileSelectorDialog() }
        binding.btnOceanVoice.setOnClickListener {
            if (prefs.geminiLiveEnabled && companionService != null) {
                openGeminiLiveDialog()
            } else {
                startVoiceCommand()
            }
        }
        binding.btnOceanVoice.setOnLongClickListener {
            startVoiceCommand()
            true
        }

        // Route actions (both Obsidian top bar and Ocean summary capsule)
        val toggleTracking = { handleToggleTracking() }
        binding.btnToggleTracking.setOnClickListener { toggleTracking() }
        binding.btnOceanToggleTracking.setOnClickListener { toggleTracking() }

        binding.btnSelectRoute.setOnClickListener { showRoutePickerDialog() }
        binding.btnOceanSelectRoute.setOnClickListener { showRoutePickerDialog() }

        binding.btnExportRoute.setOnClickListener { showExportDialog() }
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

        // Inspector prev/next point stepping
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

        binding.routeProfileChart.onPointSelected = { idx ->
            selectPoint(idx, panToPoint = true)
        }
        binding.oceanInlineProfileChart.onPointSelected = { idx ->
            selectPoint(idx, panToPoint = true)
        }

        // Ocean Canonical Bottom Floating Dock (7 actions)
        binding.btnOceanWindows.setOnClickListener { showWindowsDialog() }
        binding.btnOceanSunroof.setOnClickListener { showSunroofDialog() }
        binding.btnOceanTrunk.setOnClickListener { runVehicleAction(VehicleAction.TRUNK_TOGGLE) }
        binding.btnOceanLocks.setOnClickListener {
            val locked = activeStateStore().current.doorsLocked
            runVehicleAction(if (locked) VehicleAction.DOORS_UNLOCK else VehicleAction.DOORS_LOCK)
        }
        binding.btnOceanWaze.setOnClickListener { launchWaze() }
        binding.btnOceanWaze.setOnLongClickListener {
            openSplitComposer()
            true
        }
        binding.btnOceanEq.setOnClickListener {
            val next = !prefs.eqEnabled
            prefs.eqEnabled = next
            companionService?.audioManager?.setEnabled(next)
            renderVehicleSnapshot(activeStateStore().current)
            AppToast.show(this, if (next) "Bass Booster & EQ ATIVO" else "Bass Booster & EQ DESATIVADO")
        }
        binding.btnOceanSplit.setOnClickListener { openSplitComposer() }

        // Obsidian Persistent 52dp bottom footer controls
        binding.btnFooterWaze.setOnClickListener { launchWaze() }
        binding.btnFooterSplit.setOnClickListener { openSplitComposer() }
        binding.tvFooterStatus.setOnClickListener { calibrateInclinometerNow() }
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
        val intent = packageManager.getLaunchIntentForPackage("com.waze")
        if (intent != null) {
            startActivity(intent)
        } else {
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
            updateSplitButtonLabel()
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

    private fun updateSplitButtonLabel() {
        val label = when {
            prefs.splitFreeformManualEnabled -> "Split Livre"
            prefs.splitOrientation == FreeformSplitManager.ORIENTATION_VERTICAL ->
                "Split ↕ ${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}"
            else -> "Split ${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}"
        }
        binding.btnFooterSplit.text = label
        binding.tvOceanSplit.text = label
    }

    private fun updateFooterStatus() {
        val hasCalibration = sensorCalibratedThisSession ||
            abs(prefs.routePitchZeroDeg) > 0.01f ||
            abs(prefs.routeRollZeroDeg) > 0.01f
        val recording = companionService?.routeTracker?.isRecording?.value == true
        val calibText = if (hasCalibration) "Inclinômetro calibrado" else "Toque para calibrar inclinômetro"
        val recText = if (recording) "Gravação local ativa" else "Rastreio local pronto"
        binding.tvFooterStatus.text = "$calibText · $recText"
        binding.tvFooterStatus.setTextColor(
            if (hasCalibration || recording) ObsidianTokens.ON_SURFACE_VARIANT else ObsidianTokens.OUTLINE
        )
    }

    private fun observeVehicleState() {
        val svc = companionService ?: return
        vehicleStateJob?.cancel()
        vehicleStateJob = lifecycleScope.launch {
            svc.stateStore.state.collectLatest { snapshot ->
                renderVehicleSnapshot(snapshot)
            }
        }
    }

    private fun renderVehicleSnapshot(s: VehicleSnapshot) {
        binding.tvOceanStatusTelemetry.text = "${s.gear} · ${s.outsideTempC}°C · "
        binding.btnOceanNavClimate.text = if (s.acOn) "Clima ${s.acTargetTempC}°C" else "Clima OFF"
        binding.tvOcean12v.text = "12V ${"%.1f".format(ptBr, s.battery12vVolts)}V"

        val windowsOpen = s.windowsState != WindowState.CLOSED
        binding.btnOceanWindows.setBackgroundResource(
            if (windowsOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        binding.tvOceanWindows.text = if (windowsOpen) s.windowsState.labelPt else "Vidros"

        val sunroofOpen = s.sunroofState != SunroofState.CLOSED
        binding.btnOceanSunroof.setBackgroundResource(
            if (sunroofOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        binding.tvOceanSunroof.text = if (sunroofOpen) s.sunroofState.labelPt else "Teto"

        binding.btnOceanTrunk.setBackgroundResource(
            if (s.trunkOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        binding.tvOceanTrunk.text = if (s.trunkOpen) "Aberto" else "Malas"

        binding.btnOceanLocks.setBackgroundResource(
            if (s.doorsLocked) R.drawable.bg_ocean_pill_mint else R.drawable.bg_ocean_pill_ghost
        )
        val lockFg = if (s.doorsLocked) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK
        binding.tvOceanLocks.text = if (s.doorsLocked) "Travado" else "Aberto"
        binding.tvOceanLocks.setTextColor(lockFg)
        binding.tvOceanLocks.setTypeface(null, if (s.doorsLocked) Typeface.BOLD else Typeface.NORMAL)
        binding.ivOceanLocks.imageTintList = ColorStateList.valueOf(lockFg)

        binding.btnOceanEq.setBackgroundResource(
            if (prefs.eqEnabled) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        val eqTextFg = if (prefs.eqEnabled) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.OCEAN_INK
        val eqIconFg = if (prefs.eqEnabled) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.OCEAN_MINT
        binding.tvOceanEq.setTextColor(eqTextFg)
        binding.ivOceanEq.imageTintList = ColorStateList.valueOf(eqIconFg)
    }

    private fun refreshProfilePill() {
        val all = profileRepo.loadAll()
        val active = profileRepo.getActive(prefs)
        val idx = all.indexOfFirst { it.id == active.id }.coerceAtLeast(0)
        binding.btnOceanProfilePill.text = "P${idx + 1}"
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
        binding.btnToggleTracking.text = if (recording) "■ Parar rota" else "● Rastrear"
        binding.btnToggleTracking.setBackgroundResource(
            if (recording) R.drawable.bg_seg_warm_active else R.drawable.bg_btn_primary_obsidian
        )
        binding.btnToggleTracking.setTextColor(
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

        lifecycleScope.launch {
            tracker.isRecording.collectLatest { recording ->
                updateTrackingButtons(recording)
                updateFooterStatus()
            }
        }

        lifecycleScope.launch {
            tracker.gpsStatus.collectLatest { status ->
                binding.tvMapGpsStatus.text = status
            }
        }

        lifecycleScope.launch {
            tracker.activeSession.collectLatest { session ->
                if (viewingLiveSession && session != null) {
                    displayedSession = session
                    renderTitleAndSummary(session)
                }
            }
        }

        lifecycleScope.launch {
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

        lifecycleScope.launch {
            tracker.livePitchDeg.collectLatest { updateLiveInclinometer() }
        }
        lifecycleScope.launch {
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
            binding.tvMapRouteTitle.text = "Mapa de Rotas & Inclinação"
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
        displayedPoints = routeRepo.loadPoints(session.id)
        selectedPointIndex = displayedPoints.lastIndex
        hasCenteredOnce = true
        redrawRoute()
        fitRouteBounds()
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
                    view.setTypeface(null, Typeface.BOLD)
                } else {
                    view.background = null
                    view.setTextColor(ObsidianTokens.OCEAN_MUTED)
                    view.setTypeface(null, Typeface.NORMAL)
                }
            } else {
                view.setBackgroundResource(if (selected) R.drawable.bg_seg_active else R.drawable.bg_seg_inactive)
                view.setTextColor(if (selected) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
                view.setTypeface(null, Typeface.BOLD)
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
            binding.btnMapFollow.setTypeface(null, if (followCar) Typeface.BOLD else Typeface.NORMAL)
        } else {
            binding.btnMapFollow.setBackgroundResource(
                if (followCar) R.drawable.bg_btn_primary_obsidian else R.drawable.bg_seg_container
            )
            binding.btnMapFollow.setTextColor(
                if (followCar) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT
            )
            binding.btnMapFollow.setTypeface(null, Typeface.BOLD)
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
            for (i in 1 until pts.size) {
                val p0 = pts[i - 1]
                val p1 = pts[i]
                val seg = Polyline(map).apply {
                    addPoint(GeoPoint(p0.latitude, p0.longitude))
                    addPoint(GeoPoint(p1.latitude, p1.longitude))
                    outlinePaint.apply {
                        color = pointColor(p1)
                        strokeWidth = if (isOcean) 11f else 9.5f
                        strokeCap = Paint.Cap.ROUND
                        strokeJoin = Paint.Join.ROUND
                        isAntiAlias = true
                    }
                    setOnClickListener { _, _, _ ->
                        selectPoint(i, panToPoint = false)
                        true
                    }
                }
                routeOverlays.add(seg)
                map.overlays.add(seg)
            }

            val markerStroke = if (isOcean) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.BG

            // Start marker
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

            // Current / End marker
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

            // Selected point marker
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
            val drawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                val size = if (isOcean) 26 else 30
                setSize(size, size)
                setColor(if (isOcean) ObsidianTokens.OCEAN_MINT else ObsidianTokens.ON_SURFACE)
                setStroke(
                    if (isOcean) 6 else 5,
                    if (isOcean) ObsidianTokens.OCEAN_DEEP else pointColor(p)
                )
            }
            marker.icon = drawable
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
        val isOcean = isOceanTheme()
        val badge = if (s.isActive) "● AO VIVO · " else ""
        binding.tvMapRouteTitle.text = "$badge${s.name}"

        val distFmt = if (isOcean) "%.1f" else "%.2f"
        binding.tvSummaryDistance.text = "${distFmt.format(ptBr, s.distanceKm)} km"
        binding.tvSummaryDuration.text = if (isOcean && s.durationSec in 60 until 3600 && s.durationSec % 60 == 0) {
            "${s.durationSec / 60} min"
        } else {
            s.formattedDuration()
        }
        binding.tvSummaryElevation.text = "+${"%.0f".format(ptBr, s.elevationGainM)} m"

        val regenKwh = computeRegeneratedKwh(displayedPoints)
        val regenFmt = if (isOcean) "%.1f" else "%.2f"
        binding.tvSummaryRegen.text = when {
            regenKwh != null -> "${regenFmt.format(ptBr, regenKwh)} kWh"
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
        val pts = displayedPoints
        if (pts.isEmpty() || selectedPointIndex !in pts.indices) {
            binding.tvPointHeader.text = "PONTO SELECIONADO"
            binding.tvPointConsumptionBig.text = "--"
            binding.tvPointSlopeBig.text = if (isOcean) "Toque em ● Rastrear para iniciar" else "Inclinação: --"
            binding.tvPointSlopeBig.setTextColor(
                if (isOcean) ObsidianTokens.OCEAN_MUTED else ObsidianTokens.ON_SURFACE_VARIANT
            )
            binding.tvPointSpeed.text = "-- km/h"
            binding.tvPointPower.text = "-- kW"
            binding.tvPointPower.setTextColor(
                if (isOcean) ObsidianTokens.OCEAN_MUTED else ObsidianTokens.ON_SURFACE
            )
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
                    p.slopePercent >= 6f -> Color.parseColor("#F43F5E")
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
                if (isOcean) {
                    when {
                        kw < -0.5f -> ObsidianTokens.OCEAN_CYAN
                        kw > 40f -> ObsidianTokens.SECONDARY
                        else -> ObsidianTokens.OCEAN_MINT
                    }
                } else {
                    when {
                        kw < -0.5f -> ObsidianTokens.EV_CYAN
                        kw > 40f -> ObsidianTokens.SECONDARY
                        else -> ObsidianTokens.PRIMARY
                    }
                }
            )
        } else {
            binding.tvPointPower.text = "-- kW"
            binding.tvPointPower.setTextColor(
                if (isOcean) ObsidianTokens.OCEAN_MUTED else ObsidianTokens.ON_SURFACE_VARIANT
            )
        }

        binding.tvPointSoc.text = p.socExactPercent?.let { "${"%.0f".format(ptBr, it)}%" } ?: "--%"
        binding.tvPointTime.text = timeShort
    }

    private fun showOceanQuickRouteMenu() {
        val recording = companionService?.routeTracker?.isRecording?.value == true
        val options = listOf(
            ObsidianDialogs.Option(
                title = if (recording) "Parar gravação da rota" else "Iniciar rastreio GPS & inclinação",
                subtitle = "Grava posição, altitude, inclinação (%), potência kW, SoC e consumo",
                badge = if (recording) "AO VIVO" else "GPS",
                badgeColor = if (recording) ObsidianTokens.SECONDARY else ObsidianTokens.OCEAN_MINT
            ),
            ObsidianDialogs.Option(
                title = "Selecionar rota gravada",
                subtitle = "Abrir ou excluir sessões salvas localmente",
                badge = "${routeRepo.listSessions().size}",
                badgeColor = ObsidianTokens.OCEAN_CYAN
            ),
            ObsidianDialogs.Option(
                title = "Exportar rota atual (GPX / JSON)",
                subtitle = "Compartilhar trilha com telemetria DM-i",
                badge = "GPX",
                badgeColor = ObsidianTokens.OCEAN_CYAN
            ),
            ObsidianDialogs.Option(
                title = "Calibrar nível zero do inclinômetro",
                subtitle = "Define a posição atual do veículo como 0,0° pitch/roll",
                badge = "0,0°",
                badgeColor = ObsidianTokens.OCEAN_MINT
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
                3 -> calibrateInclinometerNow()
            }
        }
    }

    private fun showThemeSelectorDialog() {
        val current = prefs.activeCockpitTheme
        val themes = CockpitTheme.entries
        val options = themes.map { theme ->
            val selected = theme == current
            ObsidianDialogs.Option(
                title = theme.titlePt,
                subtitle = theme.descriptionPt,
                badge = if (selected) "ATIVO" else theme.badgePt,
                badgeColor = if (theme == CockpitTheme.OCEAN_SPATIAL) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.PRIMARY,
                selected = selected
            )
        }
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Tema do Cockpit",
            subtitle = "Alterne entre o palco espacial padrão e o painel detalhado",
            options = options,
            cancelText = "Fechar"
        ) { which ->
            val chosen = themes[which]
            prefs.cockpitTheme = chosen.key
            activeTheme = chosen
            applyCockpitTheme()
            AppToast.show(this, "Tema ativado: ${chosen.titlePt}")
        }
    }

    private fun triggerLiveTelemetrySync() {
        val svc = companionService ?: return
        lifecycleScope.launch {
            val r = svc.refreshLiveTelemetryNow(priority = true)
            renderVehicleSnapshot(svc.stateStore.current)
            AppToast.show(
                this@RouteMapActivity,
                "Live: SoC ${r.socPercent ?: "--"}% · 12V ${r.battery12vVolts?.let { "%.1fV".format(ptBr, it) } ?: "--"} · ${r.gear ?: "--"}"
            )
        }
    }

    private fun showProfileSelectorDialog() {
        val profiles = profileRepo.loadAll()
        val activeId = profileRepo.getActive(prefs).id
        val options = profiles.mapIndexed { idx, p ->
            val regenLabel = if (p.highRegen) "Regen Alto" else "Regen Padrão"
            val isSelected = p.id == activeId
            ObsidianDialogs.Option(
                title = p.name,
                subtitle = "${p.driveMode} · $regenLabel · EQ ${p.eqPreset}",
                badge = if (isSelected) "P${idx + 1} · ATIVO" else "P${idx + 1}",
                badgeColor = if (isSelected) ObsidianTokens.OCEAN_MINT else ObsidianTokens.ON_SURFACE_VARIANT,
                selected = isSelected
            )
        }
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Selecionar Perfil de Motorista",
            subtitle = "Aplica modo de condução, regen, EQ e Bass Boost",
            options = options,
            cancelText = "Cancelar"
        ) { which ->
            val chosen = profiles[which]
            profileRepo.setActive(chosen.id, prefs)
            refreshProfilePill()
            val svc = companionService
            if (svc != null) {
                lifecycleScope.launch {
                    val report = svc.vehicleController.applyDriverProfile(chosen)
                    svc.audioManager.applyPreset(chosen.eqPreset)
                    svc.audioManager.setBassStrength(chosen.bassBoostStrength)
                    AppToast.show(this@RouteMapActivity, report.summary)
                }
            }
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
            renderVehicleSnapshot(svc.stateStore.current)
            AppToast.show(this@RouteMapActivity, report.summary)
        }
    }

    private fun showWindowsDialog() {
        val items = listOf(
            ObsidianDialogs.Option("Fresta 15% (Ventilar)", "Abre levemente os 4 vidros para circulação", "15%", ObsidianTokens.OCEAN_CYAN) to VehicleAction.WINDOWS_VENT,
            ObsidianDialogs.Option("Abrir Todos os Vidros", "Abertura completa das 4 janelas", "ABRIR", ObsidianTokens.OCEAN_MINT) to VehicleAction.WINDOWS_OPEN_ALL,
            ObsidianDialogs.Option("Fechar Todos os Vidros", "Fechamento completo das 4 janelas", "FECHAR", ObsidianTokens.SECONDARY) to VehicleAction.WINDOWS_CLOSE_ALL,
            ObsidianDialogs.Option("Dianteiro Esquerdo", "Alterna abertura do vidro do motorista", "DE", ObsidianTokens.ON_SURFACE_VARIANT) to VehicleAction.WINDOW_FL_TOGGLE,
            ObsidianDialogs.Option("Dianteiro Direito", "Alterna abertura do vidro do passageiro", "DD", ObsidianTokens.ON_SURFACE_VARIANT) to VehicleAction.WINDOW_FR_TOGGLE,
            ObsidianDialogs.Option("Traseiro Esquerdo", "Alterna abertura do vidro traseiro esquerdo", "TE", ObsidianTokens.ON_SURFACE_VARIANT) to VehicleAction.WINDOW_RL_TOGGLE,
            ObsidianDialogs.Option("Traseiro Direito", "Alterna abertura do vidro traseiro direito", "TD", ObsidianTokens.ON_SURFACE_VARIANT) to VehicleAction.WINDOW_RR_TOGGLE
        )
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Controle de Vidros",
            subtitle = "Song Plus DM-i 2024 · Acionamento via autoservice BYD",
            options = items.map { it.first },
            cancelText = "Fechar"
        ) { which ->
            runVehicleAction(items[which].second)
        }
    }

    private fun showSunroofDialog() {
        val items = listOf(
            ObsidianDialogs.Option("Abrir Teto Solar (Sky Window)", "Desliza o vidro panorâmico totalmente", "ABRIR", ObsidianTokens.OCEAN_MINT) to VehicleAction.SUNROOF_OPEN,
            ObsidianDialogs.Option("Bascular Teto Solar (Tilt 25%)", "Eleva a traseira do vidro para ventilação", "25%", ObsidianTokens.OCEAN_CYAN) to VehicleAction.SUNROOF_TILT,
            ObsidianDialogs.Option("Fechar Teto Solar", "Fecha completamente o vidro panorâmico", "FECHAR", ObsidianTokens.SECONDARY) to VehicleAction.SUNROOF_CLOSE,
            ObsidianDialogs.Option("Abrir Cortina do Teto", "Recolhe a cortina elétrica solar", "ABRIR", ObsidianTokens.OCEAN_MINT) to VehicleAction.SUNSHADE_OPEN,
            ObsidianDialogs.Option("Fechar Cortina do Teto", "Fecha a cortina elétrica solar", "FECHAR", ObsidianTokens.SECONDARY) to VehicleAction.SUNSHADE_CLOSE
        )
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Teto Solar Panorâmico",
            subtitle = "Sky Window & Cortina elétrica",
            options = items.map { it.first },
            cancelText = "Fechar"
        ) { which ->
            runVehicleAction(items[which].second)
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
                                renderVehicleSnapshot(svc.stateStore.current)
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
                        renderVehicleSnapshot(activeStateStore().current)
                        AppToast.show(this, result.spokenConfirmation)
                        companionService?.ttsManager?.speakIfEnabled(result.spokenConfirmation)
                    }
                    is VoiceCommandResult.SentryToggle -> {
                        prefs.sentryEnabled = result.enabled
                        activeStateStore().update { it.copy(sentryArmed = result.enabled) }
                        renderVehicleSnapshot(activeStateStore().current)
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
        val sessions = routeRepo.listSessions()
        if (sessions.isEmpty()) {
            AppToast.show(this, "Nenhuma rota gravada ainda.")
            return
        }
        val options = sessions.map { s ->
            val up = s.maxUphillSlopePercent?.let { " · máx +${"%.0f".format(ptBr, it)}%" }.orEmpty()
            val subtitle = "${"%.1f".format(ptBr, s.distanceKm)} km · ${s.formattedDuration()} · ${s.pointCount} pts$up"
            val isCurrent = displayedSession?.id == s.id
            ObsidianDialogs.Option(
                title = s.name,
                subtitle = subtitle,
                badge = if (s.isActive) "AO VIVO" else if (isCurrent) "ABERTA" else null,
                badgeColor = if (s.isActive) ObsidianTokens.SECONDARY else ObsidianTokens.OCEAN_MINT,
                selected = isCurrent
            )
        }

        val currentDeletable = displayedSession?.let { !it.isActive } == true
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Selecionar Rota",
            subtitle = "${sessions.size} rota(s) armazenada(s) localmente",
            options = options,
            cancelText = "Fechar",
            neutralText = if (currentDeletable) "Excluir rota" else null,
            onNeutral = { confirmDeleteCurrentRoute() }
        ) { which ->
            val chosen = sessions[which]
            viewingLiveSession = chosen.isActive && companionService?.routeTracker?.isRecording?.value == true
            if (viewingLiveSession) {
                displayedSession = companionService?.routeTracker?.activeSession?.value ?: chosen
                displayedPoints = companionService?.routeTracker?.activePoints?.value ?: routeRepo.loadPoints(chosen.id)
                selectedPointIndex = displayedPoints.lastIndex
                redrawRoute()
                fitRouteBounds()
            } else {
                showStoredSession(chosen)
            }
        }
    }

    private fun showExportDialog() {
        val session = displayedSession
        if (session == null || displayedPoints.isEmpty()) {
            AppToast.show(this, "Selecione uma rota com pontos para exportar.")
            return
        }
        val options = listOf(
            ObsidianDialogs.Option(
                title = "Exportar GPX",
                subtitle = "Inclui inclinação (%), potência (kW), SoC e consumo por ponto",
                badge = "GPX",
                badgeColor = ObsidianTokens.OCEAN_CYAN
            ),
            ObsidianDialogs.Option(
                title = "Exportar JSON completo",
                subtitle = "Todos os pontos, sensores pitch/roll e resumo da sessão",
                badge = "JSON",
                badgeColor = ObsidianTokens.OCEAN_MINT
            )
        )
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Exportar ${session.name}",
            subtitle = "${session.pointCount} pontos · ${"%.2f".format(ptBr, session.distanceKm)} km",
            options = options,
            cancelText = "Cancelar"
        ) { which ->
            val file = if (which == 0) routeRepo.exportGpxFile(session.id) else routeRepo.exportJsonFile(session.id)
            val mime = if (which == 0) "application/gpx+xml" else "application/json"
            if (file == null) {
                AppToast.show(this, "Erro ao gerar arquivo de exportação.")
                return@showOptionList
            }
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, session.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { startActivity(Intent.createChooser(share, "Compartilhar rota")) }.onFailure {
                AppToast.show(this, "Salvo em: ${file.absolutePath}")
            }
        }
    }

    private fun confirmDeleteCurrentRoute() {
        val session = displayedSession ?: return
        if (session.isActive) {
            AppToast.show(this, "Pare o rastreio antes de excluir a rota ativa.")
            return
        }
        ObsidianDialogs.showConfirm(
            context = this,
            title = "Excluir rota?",
            message = "Deseja remover permanentemente \"${session.name}\" (${session.pointCount} pontos)? Esta ação não pode ser desfeita.",
            positiveText = "Excluir",
            negativeText = "Cancelar",
            destructive = true
        ) {
            routeRepo.deleteSession(session.id)
            loadLatestStoredRouteIfIdle()
            AppToast.show(this, "Rota excluída.")
        }
    }
}
