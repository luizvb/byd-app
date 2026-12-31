package br.com.songplus.mobile.ui

import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import br.com.songplus.mobile.data.MobileCacheRepository
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.data.RouteColorMetric
import br.com.songplus.mobile.data.RoutePointItem
import br.com.songplus.mobile.data.RouteSessionItem
import br.com.songplus.mobile.data.formatSlopeSimple
import br.com.songplus.mobile.databinding.ActivityMobileRouteDetailBinding
import br.com.songplus.mobile.export.MobileExportManager
import br.com.songplus.mobile.net.CarRemoteClient
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.advancedpolyline.ColorMappingRanges
import org.osmdroid.views.overlay.advancedpolyline.PolychromaticPaintList
import java.io.File
import java.util.Locale
import java.util.TreeMap
import kotlin.math.cos
import kotlin.math.sqrt

class MobileRouteDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROUTE_ID = "extra_route_id"
        const val EXTRA_ROUTE_NAME = "extra_route_name"
        private const val RDP_EPSILON_METERS = 8.0
    }

    private lateinit var binding: ActivityMobileRouteDetailBinding
    private lateinit var prefs: MobilePrefs
    private lateinit var cacheRepo: MobileCacheRepository
    private lateinit var remoteClient: CarRemoteClient
    private lateinit var exportManager: MobileExportManager

    private var session: RouteSessionItem? = null
    private var points: List<RoutePointItem> = emptyList()
    private var metric: RouteColorMetric = RouteColorMetric.CONSUMPTION
    private var selectedIndex: Int = 0
    private var selectedMarker: Marker? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val osmBase = File(filesDir, "osmdroid").apply { if (!exists()) mkdirs() }
        val osmTiles = File(osmBase, "tiles").apply { if (!exists()) mkdirs() }
        Configuration.getInstance().apply {
            userAgentValue = "SongPlusMobile/$packageName"
            osmdroidBasePath = osmBase
            osmdroidTileCache = osmTiles
            tileFileSystemCacheMaxBytes = 64L * 1024L * 1024L
            tileFileSystemCacheTrimBytes = 48L * 1024L * 1024L
        }
        binding = ActivityMobileRouteDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = MobilePrefs(this)
        cacheRepo = MobileCacheRepository(this)
        remoteClient = CarRemoteClient(prefs)
        exportManager = MobileExportManager(this)

        binding.mobileRouteMap.setTileSource(TileSourceFactory.MAPNIK)
        binding.mobileRouteMap.setMultiTouchControls(true)

        val routeId = intent.getStringExtra(EXTRA_ROUTE_ID).orEmpty()
        binding.tvRouteTitle.text = intent.getStringExtra(EXTRA_ROUTE_NAME) ?: "Detalhes da Rota"

        binding.btnRouteBack.setOnClickListener { finish() }
        binding.tvRouteStats.setOnClickListener { fitRouteBounds() }

        listOf(
            binding.pillRouteCons to RouteColorMetric.CONSUMPTION,
            binding.pillRouteSlope to RouteColorMetric.SLOPE,
            binding.pillRoutePower to RouteColorMetric.POWER_KW,
            binding.pillRouteSpeed to RouteColorMetric.SPEED,
            binding.pillRouteSoc to RouteColorMetric.SOC
        ).forEach { (pill, m) ->
            pill.setOnClickListener {
                metric = m
                updateMetricPills()
                renderMapAndChart()
            }
        }

        binding.mobileRouteChart.onPointSelected = { idx ->
            selectedIndex = idx
            updateSelectedPointInfo()
            updateMarkerPosition()
        }

        binding.btnRouteExportGpx.setOnClickListener {
            val s = session ?: return@setOnClickListener
            val gpx = RoutePointItem.exportToGpx(s, points)
            val file = exportManager.exportFile("rota_${s.id.take(8)}.gpx", gpx)
            runCatching {
                exportManager.shareFile(this, file, "application/gpx+xml", "Exportar GPX")
            }.onFailure {
                Toast.makeText(this, "Salvo em ${file.absolutePath}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnRouteExportJson.setOnClickListener {
            val s = session ?: return@setOnClickListener
            val json = RoutePointItem.exportToJson(s, points)
            val file = exportManager.exportFile("rota_${s.id.take(8)}.json", json)
            runCatching {
                exportManager.shareFile(this, file, "application/json", "Exportar JSON")
            }.onFailure {
                Toast.makeText(this, "Salvo em ${file.absolutePath}", Toast.LENGTH_SHORT).show()
            }
        }

        loadRoute(routeId)
    }

    private fun loadRoute(routeId: String) {
        lifecycleScope.launch {
            val res = remoteClient.fetchRouteDetail(routeId)
            res.fold(
                onSuccess = { (s, pts) ->
                    session = s
                    points = pts
                    cacheRepo.saveRouteDetail(routeId, RoutePointItem.exportToJson(s, pts))
                    renderMapAndChart()
                },
                onFailure = { err ->
                    val cached = cacheRepo.loadRouteDetail(routeId)
                    if (cached != null) {
                        val (s, pts) = CarRemoteClient.parseRouteDetailJson(cached)
                        session = s
                        points = pts
                        renderMapAndChart()
                    } else {
                        Toast.makeText(this@MobileRouteDetailActivity, "Erro: ${err.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        }
    }

    private fun updateMetricPills() {
        MobileUiUtils.stylePill(binding.pillRouteCons, metric == RouteColorMetric.CONSUMPTION)
        MobileUiUtils.stylePill(binding.pillRouteSlope, metric == RouteColorMetric.SLOPE)
        MobileUiUtils.stylePill(binding.pillRoutePower, metric == RouteColorMetric.POWER_KW)
        MobileUiUtils.stylePill(binding.pillRouteSpeed, metric == RouteColorMetric.SPEED)
        MobileUiUtils.stylePill(binding.pillRouteSoc, metric == RouteColorMetric.SOC)
    }

    private fun simplifyRdp(input: List<RoutePointItem>, epsilonMeters: Double): List<RoutePointItem> {
        if (input.size <= 2 || epsilonMeters <= 0.0) return input
        val keep = BooleanArray(input.size)
        keep[0] = true
        keep[input.lastIndex] = true
        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.addLast(0 to input.lastIndex)
        while (stack.isNotEmpty()) {
            val (start, end) = stack.removeLast()
            if (end - start <= 1) continue
            val a = input[start]
            val b = input[end]
            val midLatRad = Math.toRadians((a.latitude + b.latitude) * 0.5)
            val mLat = 111_132.92
            val mLon = 111_412.84 * cos(midLatRad)
            val ax = a.longitude * mLon; val ay = a.latitude * mLat
            val dx = b.longitude * mLon - ax; val dy = b.latitude * mLat - ay
            val lenSq = dx * dx + dy * dy
            var maxDist = -1.0; var splitIdx = -1
            for (i in (start + 1) until end) {
                val p = input[i]
                val px = p.longitude * mLon; val py = p.latitude * mLat
                val d = if (lenSq < 1e-6) {
                    sqrt((px - ax) * (px - ax) + (py - ay) * (py - ay))
                } else {
                    val t = (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0.0, 1.0)
                    val qx = ax + t * dx; val qy = ay + t * dy
                    sqrt((px - qx) * (px - qx) + (py - qy) * (py - qy))
                }
                if (d > maxDist) { maxDist = d; splitIdx = i }
            }
            if (maxDist > epsilonMeters && splitIdx in (start + 1) until end) {
                keep[splitIdx] = true
                stack.addLast(start to splitIdx)
                stack.addLast(splitIdx to end)
            }
        }
        return input.filterIndexed { idx, _ -> keep[idx] }
    }

    private fun renderMapAndChart() {
        val s = session ?: return
        val ptBr = Locale("pt", "BR")
        binding.tvRouteTitle.text = s.name
        binding.tvRouteStats.text =
            "${"%.1f".format(ptBr, s.distanceKm)}\u00A0km · ${s.formattedDuration()} · +${"%.0f".format(ptBr, s.elevationGainM)}\u00A0m · ${points.size}\u00A0pts (toque p/ ajustar)"

        binding.mobileRouteChart.setData(points, metric, selectedIndex)
        updateSelectedPointInfo()

        val map = binding.mobileRouteMap
        map.overlays.clear()
        if (points.size >= 2) {
            val drawPts = if (points.size > 400) simplifyRdp(points, RDP_EPSILON_METERS) else points
            val colorPalette = LinkedHashMap<Int, Float>()
            val rangeMap = TreeMap<Float, Int>()
            val colorMapping = ColorMappingRanges(rangeMap, false)
            val geoPoints = ArrayList<GeoPoint>(drawPts.size)
            for (i in drawPts.indices) {
                val p = drawPts[i]
                geoPoints.add(GeoPoint(p.latitude, p.longitude))
                val argb = RoutePointItem.colorForPoint(p, metric)
                val bucket = colorPalette.getOrPut(argb) {
                    val idx = colorPalette.size.toFloat()
                    rangeMap[idx] = argb
                    idx
                }
                colorMapping.add(bucket)
            }
            val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeWidth = 9f
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val singleLine = Polyline(map).apply {
                setPoints(geoPoints)
                outlinePaintLists.add(PolychromaticPaintList(basePaint, colorMapping, false))
            }
            map.overlays.add(singleLine)

            val marker = Marker(map).apply {
                title = "Ponto selecionado"
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            }
            selectedMarker = marker
            map.overlays.add(marker)
            updateMarkerPosition()
            fitRouteBounds()
        }
        map.invalidate()
    }

    private fun fitRouteBounds() {
        if (points.isEmpty()) return
        val map = binding.mobileRouteMap
        if (points.size == 1) {
            map.controller.setZoom(16.0)
            map.controller.animateTo(GeoPoint(points[0].latitude, points[0].longitude))
            return
        }
        val minLat = points.minOf { it.latitude }
        val maxLat = points.maxOf { it.latitude }
        val minLon = points.minOf { it.longitude }
        val maxLon = points.maxOf { it.longitude }
        val box = BoundingBox(maxLat + 0.002, maxLon + 0.002, minLat - 0.002, minLon - 0.002)
        map.post { runCatching { map.zoomToBoundingBox(box, false, 48) } }
    }

    private fun updateMarkerPosition() {
        val p = points.getOrNull(selectedIndex) ?: return
        selectedMarker?.position = GeoPoint(p.latitude, p.longitude)
        binding.mobileRouteMap.invalidate()
    }

    private fun updateSelectedPointInfo() {
        val p = points.getOrNull(selectedIndex) ?: return
        val ptBr = Locale("pt", "BR")
        val alt = p.altitudeM?.let { "${"%.0f".format(ptBr, it)}\u00A0m" } ?: "--"
        val kw = p.powerKw?.let { "${"%.1f".format(ptBr, it)}\u00A0kW" } ?: "--"
        val soc = p.socExactPercent?.let { "${"%.1f".format(ptBr, it)}%" } ?: "--"
        binding.tvRoutePointInfo.text =
            "Vel ${"%.0f".format(ptBr, p.speedKmh)}\u00A0km/h · Incl. ${formatSlopeSimple(p.slopePercent)} · Alt $alt · $kw · SoC $soc"
    }

    override fun onResume() {
        super.onResume()
        binding.mobileRouteMap.onResume()
    }

    override fun onPause() {
        binding.mobileRouteMap.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        runCatching {
            binding.mobileRouteMap.overlays.clear()
            binding.mobileRouteMap.onDetach()
        }
        super.onDestroy()
    }
}

