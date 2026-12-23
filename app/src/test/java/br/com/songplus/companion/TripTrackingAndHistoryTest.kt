package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.automation.LiveTelemetryReading
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.connected.WebDashboardServer
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.TripRecord
import br.com.songplus.companion.data.TripSessionTracker
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.ui.ConsumptionExportFormat
import br.com.songplus.companion.ui.TripDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TripTrackingAndHistoryTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs
    private lateinit var tripRepo: TripAndBatteryRepository
    private lateinit var stateStore: VehicleStateStore

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("song_plus_trips_battery", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = AppPrefs(context)
        tripRepo = TripAndBatteryRepository(context, prefs)
        stateStore = VehicleStateStore()
    }

    @Test
    fun tripTracker_startsOnD_keepsAliveThroughRN_andFinishesOnPWithConsumptionAndAutonomy() {
        val tracker = TripSessionTracker(tripRepo, stateStore, prefs)
        val t0 = 1_766_500_000_000L

        // Already parked on boot -> must not create any trip or summary
        tracker.onLiveTelemetry(
            LiveTelemetryReading(gear = "P", socPercent = 80, evRangeKm = 68, fuelRangeKm = 820, fuelPercent = 85),
            t0
        )
        assertNull(tracker.activeTrip.value)
        assertNull(tracker.pendingSummary.value)

        // Shift to D -> auto-starts trip
        tracker.onLiveTelemetry(
            LiveTelemetryReading(
                gear = "D",
                socPercent = 80,
                socExactPercent = 80.0f,
                evRangeKm = 68,
                fuelRangeKm = 820,
                fuelPercent = 85,
                speedKmh = 36f,
                driveMode = "Eco",
                evHevMode = "HEV"
            ),
            t0 + 5_000L
        )
        assertNotNull(tracker.activeTrip.value)
        assertTrue(stateStore.current.tripActive)

        // Driving sample after 60s at 60 km/h (1.0 km) + fuel rate 5.0 L/100km (0.05 L)
        tracker.onLiveTelemetry(
            LiveTelemetryReading(
                gear = "D",
                socPercent = 76,
                socExactPercent = 76.0f,
                evRangeKm = 64,
                fuelRangeKm = 815,
                fuelPercent = 85,
                speedKmh = 60f,
                instantFuelLPer100Km = 5.0f,
                instantElecKwhPer100Km = 14.0f,
                driveMode = "Eco",
                evHevMode = "HEV"
            ),
            t0 + 65_000L
        )

        // Maneuver briefly in R and N -> must keep same trip alive!
        tracker.onLiveTelemetry(
            LiveTelemetryReading(gear = "R", speedKmh = 5f, socPercent = 75, evRangeKm = 63, fuelRangeKm = 814),
            t0 + 80_000L
        )
        tracker.onLiveTelemetry(
            LiveTelemetryReading(gear = "N", speedKmh = 0f, socPercent = 75, evRangeKm = 63, fuelRangeKm = 814),
            t0 + 85_000L
        )
        assertNotNull(tracker.activeTrip.value)
        assertEquals(0, tripRepo.loadTrips().size)

        // Continue in D with odometer jump (total odometer says 12.5 km traveled)
        tracker.onLiveTelemetry(
            LiveTelemetryReading(
                gear = "D",
                odometerKm = 10_000.0f,
                socPercent = 70,
                socExactPercent = 70.0f,
                evRangeKm = 58,
                fuelRangeKm = 808,
                fuelPercent = 84,
                speedKmh = 72f,
                instantFuelLPer100Km = 4.8f
            ),
            t0 + 145_000L
        )

        // Shift to P -> auto-closes trip, saves record, sets pending summary
        tracker.onLiveTelemetry(
            LiveTelemetryReading(
                gear = "P",
                odometerKm = 10_012.5f,
                socPercent = 68,
                socExactPercent = 68.0f,
                evRangeKm = 56,
                fuelRangeKm = 806,
                fuelPercent = 84,
                speedKmh = 0f,
                instantFuelLPer100Km = 4.8f
            ),
            t0 + 745_000L
        )

        assertNull(tracker.activeTrip.value)
        assertFalse(stateStore.current.tripActive)

        val summary = tracker.consumePendingSummary()
        assertNotNull(summary)
        summary!!
        assertEquals(TripRecord.SOURCE_AUTO_GEAR, summary.source)
        assertEquals(12.5f, summary.distanceKm, 0.05f)
        assertEquals(80, summary.startSocPercent)
        assertEquals(68, summary.endSocPercent)
        assertEquals(68, summary.startEvRangeKm)
        assertEquals(56, summary.endEvRangeKm)
        assertEquals(-12, summary.evRangeDeltaKm)
        assertEquals(888, summary.startTotalRangeKm)
        assertEquals(862, summary.endTotalRangeKm)
        assertEquals(-26, summary.totalRangeDeltaKm)
        assertEquals("Eco", summary.driveMode)
        assertEquals("HEV", summary.evHevMode)
        assertTrue(summary.electricKwh > 1.5f)
        assertTrue(summary.fuelLiters > 0.5f)
        assertEquals(1, tripRepo.loadTrips().size)
        assertNull(tripRepo.loadActiveTrip())
    }

    @Test
    fun tripTracker_persistsActiveTripAcrossRestartAndRespectsPrefs() {
        val t0 = 1_766_500_000_000L
        val tracker1 = TripSessionTracker(tripRepo, stateStore, prefs)
        tracker1.onLiveTelemetry(
            LiveTelemetryReading(gear = "D", odometerKm = 5000f, socPercent = 50, evRangeKm = 40, fuelRangeKm = 600),
            t0
        )
        assertNotNull(tripRepo.loadActiveTrip())

        // Simulate app/service restart: new tracker instance restores active trip
        val store2 = VehicleStateStore()
        val tracker2 = TripSessionTracker(tripRepo, store2, prefs)
        assertNotNull(tracker2.activeTrip.value)
        assertTrue(store2.current.tripActive)

        // Turn off dialog popup on P, still saves trip to history!
        prefs.showTripSummaryOnPark = false
        tracker2.onLiveTelemetry(
            LiveTelemetryReading(gear = "P", odometerKm = 5010f, socPercent = 42, evRangeKm = 32, fuelRangeKm = 598),
            t0 + 600_000L
        )
        assertNull(tracker2.pendingSummary.value)
        assertEquals(1, tripRepo.loadTrips().size)
        assertEquals(10.0f, tripRepo.loadTrips().first().distanceKm, 0.05f)

        // Disable auto trip tracking -> shifting to D should NOT start a new trip
        prefs.autoTripTrackingEnabled = false
        tracker2.onLiveTelemetry(LiveTelemetryReading(gear = "D", socPercent = 42), t0 + 700_000L)
        assertNull(tracker2.activeTrip.value)
    }

    @Test
    fun historyExport_csvJsonAndWebEndpointsContainAllRecords() = runTest {
        val savedTrip = tripRepo.logTrip(
            distanceKm = 35.4f,
            durationMin = 42,
            electricKwh = 3.2f,
            fuelLiters = 1.5f,
            source = TripRecord.SOURCE_AUTO_GEAR,
            startSocPercent = 60,
            endSocPercent = 42,
            startEvRangeKm = 50,
            endEvRangeKm = 34,
            startFuelRangeKm = 700,
            endFuelRangeKm = 670,
            startTotalRangeKm = 750,
            endTotalRangeKm = 704,
            driveMode = "Eco",
            evHevMode = "HEV"
        )
        val savedCharge = tripRepo.logCharge("AC", startSoc = 20, endSoc = 100, kwhAdded = 14.5f)

        // CSV contains UTF-8 BOM, headers, trip & charge rows
        val csv = tripRepo.exportHistoryCsv()
        assertTrue(csv.startsWith("\uFEFF"))
        assertTrue(csv.contains("tipo,id,data_hora_inicio"))
        assertTrue(csv.contains("VIAGEM,${savedTrip.id}"))
        assertTrue(csv.contains("AUTO_GEAR"))
        assertTrue(csv.contains("35.40"))
        assertTrue(csv.contains("750,704"))
        assertTrue(csv.contains("RECARGA,${savedCharge.id}"))

        // JSON contains schemaVersion, totals, trips & charges
        val json = JSONObject(tripRepo.exportHistoryJson())
        assertEquals(2, json.getInt("schemaVersion"))
        assertEquals(1, json.getJSONObject("totals").getInt("tripCount"))
        assertEquals(1, json.getJSONObject("totals").getInt("autoTripCount"))
        assertEquals(1, json.getJSONObject("totals").getInt("chargeCount"))
        assertEquals(1, json.getJSONArray("trips").length())
        assertEquals(1, json.getJSONArray("charges").length())

        // File export writes readable file
        val exportCsv = TripDialogs.exportConsumptionFile(context, tripRepo, ConsumptionExportFormat.CSV).getOrThrow()
        assertTrue(exportCsv.file.exists())
        assertTrue(exportCsv.file.readText(Charsets.UTF_8).contains(savedTrip.id))
        exportCsv.file.delete()

        // WebDashboardServer serves /api/history and /api/history/export?format=csv|json
        val tempDir = File(context.cacheDir, "hist_clips_${System.nanoTime()}").apply { mkdirs() }
        val dashcam = DashcamSentryManager(context, prefs, tempDir)
        val server = WebDashboardServer(stateStore, dashcam, tripRepo) { "ok" }
        try {
            val port = server.start(0).getOrThrow()
            val (csvCode, csvBody, csvDisp) = httpGetWithMeta("http://127.0.0.1:$port/api/history/export?format=csv")
            assertEquals(200, csvCode)
            assertTrue(csvDisp.contains("song_plus_consumo.csv"))
            assertTrue(csvBody.contains("VIAGEM,${savedTrip.id}"))

            val (jsonCode, jsonBody, _) = httpGetWithMeta("http://127.0.0.1:$port/api/history")
            assertEquals(200, jsonCode)
            assertEquals(1, JSONObject(jsonBody).getJSONArray("trips").length())
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }

        // Deletion works cleanly
        assertTrue(tripRepo.deleteTrip(savedTrip.id))
        assertTrue(tripRepo.deleteCharge(savedCharge.id))
        assertEquals(0, tripRepo.loadTrips().size)
        assertEquals(0, tripRepo.loadCharges().size)
    }

    private suspend fun httpGetWithMeta(url: String): Triple<Int, String, String> = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
        }
        try {
            val code = conn.responseCode
            val disp = conn.getHeaderField("Content-Disposition").orEmpty()
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            Triple(code, body, disp)
        } finally {
            conn.disconnect()
        }
    }
}
