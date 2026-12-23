package br.com.songplus.companion.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import br.com.songplus.companion.R
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.RouteColorMetric
import br.com.songplus.companion.data.RouteGeometry
import br.com.songplus.companion.data.RoutePoint
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.RouteSession
import br.com.songplus.companion.databinding.ActivityRouteMapBinding
import br.com.songplus.companion.service.CompanionService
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
 * Internal OpenStreetMap route viewer showing the vehicle's live or historical path,
 * color-coded per segment by consumption, slope/inclination (%), power (kW), speed, or SoC.
 * Tap any point on the map or scrub the bottom profile chart to inspect full telemetry.
 */
class RouteMapActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRouteMapBinding
    private lateinit var prefs: AppPrefs
    private lateinit var routeRepo: RouteRepository

    private var companionService: CompanionService? = null
    private var bound = false

    private var viewingLiveSession = true
    private var displayedSession: RouteSession? = null
    private var displayedPoints: List<RoutePoint> = emptyList()
    private var selectedPointIndex: Int = -1
    private var activeMetric: RouteColorMetric = RouteColorMetric.CONSUMPTION
    private var followCar = true
    private var darkTiles = true
    private var hasCenteredOnce = false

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
                AlertDialog.Builder(this)
                    .setTitle("Rastreio com Waze / tela dividida")
                    .setMessage("Para continuar gravando a rota e inclinação quando Waze ou YouTube estiverem em tela cheia, permita localização \"O tempo todo\" nas configurações do app.")
                    .setPositiveButton("Entendi", null)
                    .show()
            }
        } else {
            AppToast.show(this, "Permissão de localização negada. Ative para traçar a rota.")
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
            syncInitialSession()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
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
        activeMetric = RouteColorMetric.fromName(prefs.routeColorMetric)
        followCar = prefs.routeFollowCar
        darkTiles = prefs.routeDarkMapTiles

        setupMap()
        setupControls()
        updateMetricChips()
        updateFollowAndThemeButtons()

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
        binding.osmMapView.onResume()
        companionService?.onActivityForeground()
        companionService?.routeTracker?.startSensorOnly()
    }

    override fun onPause() {
        binding.osmMapView.onPause()
        companionService?.routeTracker?.stopSensorIfIdle()
        companionService?.onActivityBackground()
        super.onPause()
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        binding.osmMapView.onDetach()
        super.onDestroy()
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
        if (darkTiles) {
            // Subtle dark Obsidian color inversion matrix for comfortable night driving
            val matrix = ColorMatrix(
                floatArrayOf(
                    -0.88f, 0f, 0f, 0f, 222f,
                    0f, -0.88f, 0f, 0f, 232f,
                    0f, 0f, -0.82f, 0f, 240f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            tilesOverlay.setColorFilter(ColorMatrixColorFilter(matrix))
            tilesOverlay.loadingBackgroundColor = Color.parseColor("#070B12")
            tilesOverlay.loadingLineColor = Color.parseColor("#1E293B")
        } else {
            tilesOverlay.setColorFilter(null)
            tilesOverlay.loadingBackgroundColor = Color.parseColor("#1E293B")
            tilesOverlay.loadingLineColor = Color.parseColor("#334155")
        }
        binding.osmMapView.invalidate()
    }

    private fun setupControls() {
        binding.btnBackMap.setOnClickListener { finish() }

        binding.btnToggleTracking.setOnClickListener {
            val tracker = companionService?.routeTracker
            if (tracker == null) {
                AppToast.show(this, "Serviço inicializando...")
                return@setOnClickListener
            }
            if (tracker.isRecording.value) {
                val saved = tracker.stopTracking(save = true)
                if (saved != null) {
                    viewingLiveSession = false
                    showStoredSession(saved)
                    AppToast.show(
                        this,
                        "Rota salva (${saved.pointCount} pts · ${"%.2f".format(Locale("pt", "BR"), saved.distanceKm)} km)"
                    )
                } else {
                    AppToast.show(this, "Rastreio encerrado (nenhum ponto GPS capturado).")
                }
            } else {
                requestStartLiveTracking()
            }
        }

        binding.btnSelectRoute.setOnClickListener { showRoutePickerDialog() }

        binding.btnCalibrateLevel.setOnClickListener {
            val ok = companionService?.routeTracker?.calibrateLevelNow() == true
            if (ok) {
                AppToast.show(this, "Nível zero (pitch/roll) calibrado para a posição atual!")
            } else {
                AppToast.show(this, "Acelerômetro indisponível ou sem leitura na multimídia.")
            }
        }

        binding.btnExportRoute.setOnClickListener { showExportDialog() }
        binding.btnDeleteRoute.setOnClickListener { confirmDeleteCurrentRoute() }

        binding.chipMetricConsumption.setOnClickListener { setMetric(RouteColorMetric.CONSUMPTION) }
        binding.chipMetricSlope.setOnClickListener { setMetric(RouteColorMetric.SLOPE) }
        binding.chipMetricPower.setOnClickListener { setMetric(RouteColorMetric.POWER_KW) }
        binding.chipMetricSpeed.setOnClickListener { setMetric(RouteColorMetric.SPEED) }
        binding.chipMetricSoc.setOnClickListener { setMetric(RouteColorMetric.SOC) }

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
        }
    }

    private fun observeTracker() {
        val tracker = companionService?.routeTracker ?: return

        lifecycleScope.launch {
            tracker.isRecording.collectLatest { recording ->
                binding.btnToggleTracking.text = if (recording) "■ Parar rota" else "● Rastrear"
                binding.btnToggleTracking.setBackgroundResource(
                    if (recording) R.drawable.bg_seg_warm_active else R.drawable.bg_seg_active
                )
                binding.btnToggleTracking.setTextColor(Color.parseColor("#0B0F17"))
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
        val ptBr = Locale("pt", "BR")
        val gpsSlope = tracker?.latestPoint?.value?.slopePercent
        val pitch = tracker?.livePitchDeg?.value
        val roll = tracker?.liveRollDeg?.value

        val txt = buildString {
            when {
                gpsSlope != null -> {
                    val deg = RouteGeometry.slopePercentToDegrees(gpsSlope)
                    val s = if (gpsSlope > 0.05f) "+" else ""
                    append("Via $s${"%.1f".format(ptBr, gpsSlope)}% ($s${"%.1f".format(ptBr, deg)}°)")
                }
                else -> append("Via: --")
            }
            if (pitch != null || roll != null) {
                append(" · Sensor P ${"%.1f".format(ptBr, pitch ?: 0f)}° / R ${"%.1f".format(ptBr, roll ?: 0f)}°")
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
            binding.tvMapRouteTitle.text = "Mapa de Rotas · Consumo & Inclinação"
            binding.tvRouteSummaryStats.text =
                "Nenhuma rota gravada ainda.\n\nToque em \"● Rastrear\" para começar a gravar localização em tempo real, consumo por ponto e inclinação da pista."
            redrawRoute()
        }
    }

    private fun showStoredSession(session: RouteSession) {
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
        fun style(view: TextView, selected: Boolean) {
            view.setBackgroundResource(if (selected) R.drawable.bg_seg_active else R.drawable.bg_seg_inactive)
            view.setTextColor(if (selected) Color.parseColor("#0B0F17") else Color.parseColor("#CBD5E1"))
        }
        style(binding.chipMetricConsumption, activeMetric == RouteColorMetric.CONSUMPTION)
        style(binding.chipMetricSlope, activeMetric == RouteColorMetric.SLOPE)
        style(binding.chipMetricPower, activeMetric == RouteColorMetric.POWER_KW)
        style(binding.chipMetricSpeed, activeMetric == RouteColorMetric.SPEED)
        style(binding.chipMetricSoc, activeMetric == RouteColorMetric.SOC)

        binding.tvMapLegend.text = when (activeMetric) {
            RouteColorMetric.CONSUMPTION -> "● Ciano: Regen  ● Verde: Econômico  ● Âmbar: Médio  ● Vermelho: Alto"
            RouteColorMetric.SLOPE -> "● Ciano: Descida  ● Verde: Plano  ● Âmbar: Subida  ● Vermelho: Íngreme"
            RouteColorMetric.POWER_KW -> "● Ciano: Regen (-kW)  ● Verde: ≤15 kW  ● Âmbar: ≤45 kW  ● Vermelho: >45 kW"
            RouteColorMetric.SPEED -> "● Ciano: <25  ● Verde: <60  ● Âmbar: <95  ● Vermelho: ≥95 km/h"
            RouteColorMetric.SOC -> "● Verde: ≥60%  ● Lima: ≥35%  ● Âmbar: ≥20%  ● Vermelho: <20%"
        }
    }

    private fun updateFollowAndThemeButtons() {
        binding.btnMapFollow.setBackgroundResource(if (followCar) R.drawable.bg_seg_active else R.drawable.bg_seg_container)
        binding.btnMapFollow.setTextColor(if (followCar) Color.parseColor("#0B0F17") else Color.parseColor("#CBD5E1"))
        binding.btnMapTheme.text = if (darkTiles) "Mapa Escuro" else "Mapa Claro"
    }

    private fun redrawRoute() {
        val map = binding.osmMapView
        // Remove previous dynamic overlays
        for (ov in routeOverlays) {
            map.overlays.remove(ov)
        }
        routeOverlays.clear()
        selectedMarker = null

        val pts = displayedPoints
        if (pts.isNotEmpty()) {
            // Draw colored route segments
            for (i in 1 until pts.size) {
                val p0 = pts[i - 1]
                val p1 = pts[i]
                val seg = Polyline(map).apply {
                    addPoint(GeoPoint(p0.latitude, p0.longitude))
                    addPoint(GeoPoint(p1.latitude, p1.longitude))
                    outlinePaint.apply {
                        color = RouteGeometry.colorForPoint(p1, activeMetric)
                        strokeWidth = 9.5f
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

            // Start marker (green)
            val start = pts.first()
            val startMarker = buildCircleMarker(
                map = map,
                point = GeoPoint(start.latitude, start.longitude),
                fillColor = Color.parseColor("#22C55E"),
                strokeColor = Color.WHITE,
                sizePx = 22,
                title = "Início da rota"
            ) { selectPoint(0, panToPoint = false) }
            routeOverlays.add(startMarker)
            map.overlays.add(startMarker)

            // Current / End marker (cyan)
            val end = pts.last()
            val endMarker = buildCircleMarker(
                map = map,
                point = GeoPoint(end.latitude, end.longitude),
                fillColor = Color.parseColor("#00D4FF"),
                strokeColor = Color.WHITE,
                sizePx = 26,
                title = if (viewingLiveSession) "Posição atual" else "Fim da rota"
            ) { selectPoint(pts.lastIndex, panToPoint = false) }
            routeOverlays.add(endMarker)
            map.overlays.add(endMarker)

            // Selected marker
            if (selectedPointIndex in pts.indices) {
                val sel = pts[selectedPointIndex]
                val marker = buildCircleMarker(
                    map = map,
                    point = GeoPoint(sel.latitude, sel.longitude),
                    fillColor = Color.WHITE,
                    strokeColor = RouteGeometry.colorForPoint(sel, activeMetric),
                    sizePx = 30,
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
        updateLiveInclinometer()
    }

    private fun buildCircleMarker(
        map: org.osmdroid.views.MapView,
        point: GeoPoint,
        fillColor: Int,
        strokeColor: Int,
        sizePx: Int,
        title: String,
        onTap: () -> Unit
    ): Marker {
        val drawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(sizePx, sizePx)
            setColor(fillColor)
            setStroke(4, strokeColor)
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

    private fun selectPoint(index: Int, panToPoint: Boolean) {
        if (index !in displayedPoints.indices) return
        selectedPointIndex = index
        val p = displayedPoints[index]

        val marker = selectedMarker
        if (marker != null) {
            marker.position = GeoPoint(p.latitude, p.longitude)
            val drawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setSize(30, 30)
                setColor(Color.WHITE)
                setStroke(5, RouteGeometry.colorForPoint(p, activeMetric))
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

    private fun renderTitleAndSummary(s: RouteSession) {
        val ptBr = Locale("pt", "BR")
        val badge = if (s.isActive) "● AO VIVO · " else ""
        binding.tvMapRouteTitle.text = "$badge${s.name} (${s.pointCount} pts)"

        val socLine = if (s.startSocPercent != null || s.endSocPercent != null) {
            "${s.startSocPercent?.let { "${"%.1f".format(ptBr, it)}%" } ?: "--"} → ${s.endSocPercent?.let { "${"%.1f".format(ptBr, it)}%" } ?: "--"}"
        } else "--"

        val consParts = mutableListOf<String>()
        s.avgKmPerL?.let { consParts.add("${"%.1f".format(ptBr, it)} km/L") }
        s.avgKwhPer100Km?.let { consParts.add("${"%.1f".format(ptBr, it)} kWh/100km") }
        val consLine = if (consParts.isEmpty()) "-- (conecte ADB)" else consParts.joinToString(" · ")

        val altLine = if (s.minAltitudeM != null && s.maxAltitudeM != null) {
            "${"%.0f".format(ptBr, s.minAltitudeM)} m → ${"%.0f".format(ptBr, s.maxAltitudeM)} m"
        } else "--"

        val maxUp = s.maxUphillSlopePercent?.let { "+${"%.1f".format(ptBr, it)}% (${"%.1f".format(ptBr, RouteGeometry.slopePercentToDegrees(it))}°)" } ?: "--"
        val maxDown = s.maxDownhillSlopePercent?.let { "${"%.1f".format(ptBr, it)}% (${"%.1f".format(ptBr, RouteGeometry.slopePercentToDegrees(it))}°)" } ?: "--"

        val sensorLine = if (s.maxPitchDeg != null || s.maxRollDeg != null) {
            "\n• Sensor máx: Pitch ${"%.1f".format(ptBr, s.maxPitchDeg ?: 0f)}° · Roll ${"%.1f".format(ptBr, s.maxRollDeg ?: 0f)}°"
        } else ""

        val pwrLine = if (s.maxPowerKw != null || s.maxRegenKw != null) {
            "\n• Potência máx: ${s.maxPowerKw?.let { "${"%.1f".format(ptBr, it)} kW" } ?: "--"} · Regen máx: ${s.maxRegenKw?.let { "-${"%.1f".format(ptBr, it)} kW" } ?: "--"}"
        } else ""

        binding.tvRouteSummaryStats.text = buildString {
            append("• Distância: ${"%.2f".format(ptBr, s.distanceKm)} km · Duração: ${s.formattedDuration()}\n")
            append("• Consumo médio: $consLine\n")
            append("• Bateria SoC: $socLine\n")
            append("• Elevação: +${"%.0f".format(ptBr, s.elevationGainM)} m / -${"%.0f".format(ptBr, s.elevationLossM)} m ($altLine)\n")
            append("• Subida máx: $maxUp\n")
            append("• Descida máx: $maxDown\n")
            append("• Velocidade: méd ${"%.0f".format(ptBr, s.avgSpeedKmh)} / máx ${"%.0f".format(ptBr, s.maxSpeedKmh)} km/h")
            append(pwrLine)
            append(sensorLine)
        }
    }

    private fun renderSelectedPointPanel() {
        val pts = displayedPoints
        if (pts.isEmpty() || selectedPointIndex !in pts.indices) {
            binding.tvPointHeader.text = "Ponto selecionado"
            binding.tvPointConsumptionBig.text = "--"
            binding.tvPointSlopeBig.text = "Inclinação: --"
            binding.tvPointSlopeBig.setTextColor(Color.parseColor("#94A3B8"))
            binding.tvPointDetails.text =
                "Ative \"● Rastrear\" para coletar localização GPS, altitude, inclinação e consumo em tempo real."
            return
        }

        val p = pts[selectedPointIndex]
        val ptBr = Locale("pt", "BR")
        val timeStr = SimpleDateFormat("HH:mm:ss", ptBr).format(Date(p.timestampMs))

        binding.tvPointHeader.text = "Ponto ${selectedPointIndex + 1}/${pts.size} · $timeStr"
        binding.tvPointConsumptionBig.text = p.formattedConsumption(prefs.showKmPerLiter, ptBr)

        val slopeTxt = "Inclinação: ${p.formattedSlope(ptBr)} · ${p.slopeCategoryPt()}"
        binding.tvPointSlopeBig.text = slopeTxt
        binding.tvPointSlopeBig.setTextColor(
            when {
                p.slopePercent == null -> Color.parseColor("#94A3B8")
                p.slopePercent >= 6f -> Color.parseColor("#F43F5E")
                p.slopePercent >= 2.5f -> Color.parseColor("#F59E0B")
                p.slopePercent <= -2.5f -> Color.parseColor("#38BDF8")
                else -> Color.parseColor("#34D399")
            }
        )

        val lines = mutableListOf<String>()
        lines.add("Velocidade: ${"%.1f".format(ptBr, p.speedKmh)} km/h · Distância: ${"%.2f".format(ptBr, p.distanceKm)} km")
        p.altitudeM?.let { alt ->
            val dAltTxt = p.elevationDeltaM?.let {
                " (${if (it >= 0f) "+" else ""}${"%.1f".format(ptBr, it)} m)"
            }.orEmpty()
            val vSpdTxt = p.verticalSpeedMps?.let {
                " · ${if (it >= 0f) "+" else ""}${"%.1f".format(ptBr, it)} m/s"
            }.orEmpty()
            lines.add("Altitude: ${"%.1f".format(ptBr, alt)} m$dAltTxt$vSpdTxt")
        }
        if (p.pitchDegrees != null || p.rollDegrees != null) {
            lines.add("Sensor: Pitch ${"%.1f".format(ptBr, p.pitchDegrees ?: 0f)}° · Roll ${"%.1f".format(ptBr, p.rollDegrees ?: 0f)}°")
        }
        p.powerKw?.let { kw ->
            val label = if (kw < -0.5f) "Regen ${"%.1f".format(ptBr, abs(kw))} kW" else "${"%.1f".format(ptBr, kw)} kW"
            lines.add("Potência: $label")
        }
        if (p.socExactPercent != null || p.evHevMode != null || p.gear != null) {
            val parts = mutableListOf<String>()
            p.socExactPercent?.let { parts.add("SoC ${"%.1f".format(ptBr, it)}%") }
            p.evHevMode?.let { parts.add(it) }
            p.driveMode?.let { parts.add(it) }
            p.gear?.let { parts.add("Marcha $it") }
            lines.add(parts.joinToString(" · "))
        }
        if (p.evRangeKm != null || p.fuelRangeKm != null) {
            lines.add("Autonomia: EV ${p.evRangeKm ?: "--"} km · Comb ${p.fuelRangeKm ?: "--"} km")
        }
        if (p.outsideTempC != null || p.battery12vVolts != null) {
            val parts = mutableListOf<String>()
            p.outsideTempC?.let { parts.add("Ext. ${it}°C") }
            p.acOn?.let { parts.add(if (it) "A/C ON" else "A/C OFF") }
            p.battery12vVolts?.let { parts.add("${"%.1f".format(ptBr, it)}V") }
            lines.add(parts.joinToString(" · "))
        }
        val accTxt = p.accuracyM?.let { "±${it.toInt()}m" } ?: "--"
        lines.add("GPS: ${"%.5f".format(Locale.US, p.latitude)}, ${"%.5f".format(Locale.US, p.longitude)} ($accTxt)")

        binding.tvPointDetails.text = lines.joinToString("\n")
    }

    private fun showRoutePickerDialog() {
        val sessions = routeRepo.listSessions()
        if (sessions.isEmpty()) {
            AppToast.show(this, "Nenhuma rota gravada ainda.")
            return
        }
        val ptBr = Locale("pt", "BR")
        val labels = sessions.map { s ->
            val live = if (s.isActive) "● AO VIVO · " else ""
            val up = s.maxUphillSlopePercent?.let { " · máx +${"%.0f".format(ptBr, it)}%" }.orEmpty()
            "$live${s.name} — ${"%.1f".format(ptBr, s.distanceKm)} km (${s.pointCount} pts$up)"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Selecionar Rota")
            .setItems(labels) { _, which ->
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
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showExportDialog() {
        val session = displayedSession
        if (session == null || displayedPoints.isEmpty()) {
            AppToast.show(this, "Selecione uma rota com pontos para exportar.")
            return
        }
        val options = arrayOf("Exportar GPX (com inclinação, kW e consumo)", "Exportar JSON completo")
        AlertDialog.Builder(this)
            .setTitle("Exportar ${session.name}")
            .setItems(options) { _, which ->
                val file = if (which == 0) routeRepo.exportGpxFile(session.id) else routeRepo.exportJsonFile(session.id)
                val mime = if (which == 0) "application/gpx+xml" else "application/json"
                if (file == null) {
                    AppToast.show(this, "Erro ao gerar arquivo de exportação.")
                    return@setItems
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
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmDeleteCurrentRoute() {
        val session = displayedSession ?: return
        if (session.isActive) {
            AppToast.show(this, "Pare o rastreio antes de excluir a rota ativa.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Excluir rota?")
            .setMessage("Deseja remover permanentemente \"${session.name}\" (${session.pointCount} pontos)?")
            .setPositiveButton("Excluir") { _, _ ->
                routeRepo.deleteSession(session.id)
                loadLatestStoredRouteIfIdle()
                AppToast.show(this, "Rota excluída.")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
