package br.com.songplus.mobile.ui

import android.graphics.Color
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
import java.util.Locale

class MobileRouteDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROUTE_ID = "extra_route_id"
        const val EXTRA_ROUTE_NAME = "extra_route_name"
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
        Configuration.getInstance().userAgentValue = packageName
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

    private fun renderMapAndChart() {
        val s = session ?: return
        val ptBr = Locale("pt", "BR")
        binding.tvRouteTitle.text = s.name
        binding.tvRouteStats.text =
            "${"%.1f".format(ptBr, s.distanceKm)} km · ${s.formattedDuration()} · Ganho +${"%.0f".format(ptBr, s.elevationGainM)} m · ${points.size} pts"

        binding.mobileRouteChart.setData(points, metric, selectedIndex)
        updateSelectedPointInfo()

        val map = binding.mobileRouteMap
        map.overlays.clear()
        if (points.size >= 2) {
            for (i in 1 until points.size) {
                val p1 = points[i - 1]
                val p2 = points[i]
                val line = Polyline().apply {
                    setPoints(listOf(GeoPoint(p1.latitude, p1.longitude), GeoPoint(p2.latitude, p2.longitude)))
                    outlinePaint.color = RoutePointItem.colorForPoint(p2, metric)
                    outlinePaint.strokeWidth = 9f
                }
                map.overlays.add(line)
            }
            val marker = Marker(map).apply {
                title = "Ponto selecionado"
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            }
            selectedMarker = marker
            map.overlays.add(marker)
            updateMarkerPosition()

            val minLat = points.minOf { it.latitude }
            val maxLat = points.maxOf { it.latitude }
            val minLon = points.minOf { it.longitude }
            val maxLon = points.maxOf { it.longitude }
            val box = BoundingBox(maxLat + 0.002, maxLon + 0.002, minLat - 0.002, minLon - 0.002)
            map.post { runCatching { map.zoomToBoundingBox(box, false, 48) } }
        }
        map.invalidate()
    }

    private fun updateMarkerPosition() {
        val p = points.getOrNull(selectedIndex) ?: return
        selectedMarker?.position = GeoPoint(p.latitude, p.longitude)
        binding.mobileRouteMap.invalidate()
    }

    private fun updateSelectedPointInfo() {
        val p = points.getOrNull(selectedIndex) ?: return
        val ptBr = Locale("pt", "BR")
        val alt = p.altitudeM?.let { "${"%.0f".format(ptBr, it)} m" } ?: "--"
        val kw = p.powerKw?.let { "${"%.1f".format(ptBr, it)} kW" } ?: "--"
        val soc = p.socExactPercent?.let { "${"%.1f".format(ptBr, it)}%" } ?: "--"
        binding.tvRoutePointInfo.text =
            "Vel ${"%.0f".format(ptBr, p.speedKmh)} km/h · Incl. ${formatSlopeSimple(p.slopePercent)} · Alt $alt · $kw · SoC $soc"
    }

    override fun onResume() {
        super.onResume()
        binding.mobileRouteMap.onResume()
    }

    override fun onPause() {
        binding.mobileRouteMap.onPause()
        super.onPause()
    }
}
