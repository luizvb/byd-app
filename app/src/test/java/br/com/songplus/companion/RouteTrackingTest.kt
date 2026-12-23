package br.com.songplus.companion

import br.com.songplus.companion.data.RouteColorMetric
import br.com.songplus.companion.data.RouteGeometry
import br.com.songplus.companion.data.RoutePoint
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.RouteSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
class RouteTrackingTest {

    @Test
    fun haversineDistanceAndBearingAreAccurate() {
        // ~111 m north per 0.001 degree latitude
        val d = RouteGeometry.haversineDistanceMeters(-23.5500, -46.6330, -23.5510, -46.6330)
        assertTrue("Expected ~111m, got $d", d in 108.0..114.0)

        val bearingSouth = RouteGeometry.bearingDegrees(-23.5500, -46.6330, -23.5510, -46.6330)
        assertTrue("Expected ~180 deg, got $bearingSouth", abs(bearingSouth - 180f) < 1f)

        val bearingEast = RouteGeometry.bearingDegrees(0.0, 0.0, 0.0, 0.01)
        assertTrue("Expected ~90 deg, got $bearingEast", abs(bearingEast - 90f) < 1f)
    }

    @Test
    fun slopeCalculationFiltersNoiseAndComputesPercentAndDegrees() {
        // Short distance ignored to prevent GPS jitter spikes
        assertNull(RouteGeometry.computeSlope(deltaAltM = 5.0, horizontalDistM = 4.0))

        // 10m rise over 100m -> +10% (~5.71 deg)
        val up = RouteGeometry.computeSlope(deltaAltM = 10.0, horizontalDistM = 100.0)
        assertNotNull(up)
        assertEquals(10.0f, up!!.first, 0.01f)
        assertEquals(5.71f, up.second, 0.05f)

        // 8m drop over 100m -> -8%
        val down = RouteGeometry.computeSlope(deltaAltM = -8.0, horizontalDistM = 100.0)
        assertNotNull(down)
        assertEquals(-8.0f, down!!.first, 0.01f)
        assertTrue(down.second < 0f)

        // Extreme spike gets clamped to +-45%
        val extreme = RouteGeometry.computeSlope(deltaAltM = 50.0, horizontalDistM = 20.0)
        assertEquals(45.0f, extreme!!.first, 0.01f)
    }

    @Test
    fun altitudeSmoothingReducesSuddenSpike() {
        val prev = 750.0
        val spike = 770.0
        val smoothed = RouteGeometry.smoothAltitude(prev, spike, alpha = 0.25)
        assertEquals(755.0, smoothed, 0.01)
    }

    @Test
    fun electricalConsumptionEstimationCoversTractionAndRegen() {
        // 15 kW at 60 km/h -> 25 kWh/100km
        val driving = RouteGeometry.estimateElecKwhPer100Km(powerKw = 15f, speedKmh = 60f)
        assertNotNull(driving)
        assertEquals(25.0f, driving!!, 0.1f)

        // -12 kW regen at 60 km/h -> -20 kWh/100km
        val regen = RouteGeometry.estimateElecKwhPer100Km(powerKw = -12f, speedKmh = 60f)
        assertNotNull(regen)
        assertEquals(-20.0f, regen!!, 0.1f)

        // Below 5 km/h returns null to avoid divide-by-near-zero spikes
        assertNull(RouteGeometry.estimateElecKwhPer100Km(powerKw = 5f, speedKmh = 2f))

        // SoC drop: 10% of 18.3 kWh = 1.83 kWh over 10 km -> 18.3 kWh/100km
        val deltaSoc = RouteGeometry.computeDeltaKwhPer100Km(80f, 70f, 18.3f, 10f)
        assertNotNull(deltaSoc)
        assertEquals(18.3f, deltaSoc!!, 0.1f)
    }

    @Test
    fun sessionStatsAggregateElevationSlopeConsumptionAndPower() {
        val t0 = 1_700_000_000_000L
        val pts = listOf(
            RoutePoint(
                timestampMs = t0, latitude = -23.55, longitude = -46.63,
                altitudeM = 750.0, distanceKm = 0f, speedKmh = 40f,
                slopePercent = 0f, slopeDegrees = 0f, pitchDegrees = 0.5f, rollDegrees = 0.2f,
                powerKw = 10f, socExactPercent = 80f, kmPerL = 22f, elecKwhPer100Km = 14f
            ),
            RoutePoint(
                timestampMs = t0 + 30_000L, latitude = -23.551, longitude = -46.63,
                altitudeM = 762.0, distanceKm = 0.2f, speedKmh = 60f,
                slopePercent = 6.0f, slopeDegrees = 3.43f, pitchDegrees = 3.8f, rollDegrees = 1.1f,
                powerKw = 42f, socExactPercent = 79f, kmPerL = 12f, elecKwhPer100Km = 24f
            ),
            RoutePoint(
                timestampMs = t0 + 60_000L, latitude = -23.552, longitude = -46.63,
                altitudeM = 754.0, distanceKm = 0.4f, speedKmh = 50f,
                slopePercent = -4.0f, slopeDegrees = -2.29f, pitchDegrees = -2.4f, rollDegrees = 0.4f,
                powerKw = -18f, socExactPercent = 79.5f, kmPerL = 28f, elecKwhPer100Km = -10f
            )
        )

        val stats = RouteGeometry.computeSessionStats(
            RouteSession(name = "Serra Teste", startedAtMs = t0, endedAtMs = t0 + 60_000L, isActive = false),
            pts
        )

        assertEquals(3, stats.pointCount)
        assertEquals(0.4f, stats.distanceKm, 0.01f)
        assertEquals(60, stats.durationSec)
        assertEquals(12.0f, stats.elevationGainM, 0.1f)
        assertEquals(8.0f, stats.elevationLossM, 0.1f)
        assertEquals(6.0f, stats.maxUphillSlopePercent!!, 0.01f)
        assertEquals(-4.0f, stats.maxDownhillSlopePercent!!, 0.01f)
        assertEquals(42f, stats.maxPowerKw!!, 0.01f)
        assertEquals(18f, stats.maxRegenKw!!, 0.01f)
        assertEquals(3.8f, stats.maxPitchDeg!!, 0.01f)
        assertEquals(80f, stats.startSocPercent!!, 0.01f)
        assertEquals(79.5f, stats.endSocPercent!!, 0.01f)
    }

    @Test
    fun repositoryPersistsLoadsExportsAndDeletesRoute() {
        val tempDir: File = createTempDirectory("route_repo_test").toFile()
        try {
            val repo = RouteRepository(tempDir)
            val session = repo.createSession(name = "Casa -> Trabalho", startedAtMs = 1_700_000_000_000L)

            val p1 = RoutePoint(
                timestampMs = 1_700_000_000_000L,
                latitude = -23.5505,
                longitude = -46.6333,
                altitudeM = 760.0,
                distanceKm = 0f,
                speedKmh = 35f,
                slopePercent = 2.5f,
                slopeDegrees = 1.43f,
                powerKw = 12.5f,
                socExactPercent = 72.5f,
                kmPerL = 19.8f,
                driveMode = "Eco",
                evHevMode = "HEV"
            )
            val p2 = RoutePoint(
                timestampMs = 1_700_000_010_000L,
                latitude = -23.5515,
                longitude = -46.6340,
                altitudeM = 768.0,
                distanceKm = 0.13f,
                speedKmh = 52f,
                slopePercent = 6.2f,
                slopeDegrees = 3.55f,
                powerKw = 30.0f,
                socExactPercent = 72.0f,
                kmPerL = 14.2f,
                driveMode = "Normal",
                evHevMode = "HEV"
            )

            repo.appendPoint(session.id, p1)
            repo.appendPoint(session.id, p2)
            val finished = repo.finishSession(session.id, endedAtMs = 1_700_000_010_000L)
            assertNotNull(finished)
            assertEquals(2, finished!!.pointCount)

            val loaded = repo.loadPoints(session.id)
            assertEquals(2, loaded.size)
            assertEquals(6.2f, loaded[1].slopePercent!!, 0.01f)
            assertEquals(14.2f, loaded[1].kmPerL!!, 0.01f)

            val gpx = repo.exportGpxFile(session.id)
            assertNotNull(gpx)
            val gpxText = gpx!!.readText(Charsets.UTF_8)
            assertTrue(gpxText.contains("<gpx version=\"1.1\""))
            assertTrue(gpxText.contains("<byd:slopePercent>6.20</byd:slopePercent>"))
            assertTrue(gpxText.contains("<byd:kmPerL>14.20</byd:kmPerL>"))

            val jsonFile = repo.exportJsonFile(session.id)
            assertNotNull(jsonFile)
            assertTrue(jsonFile!!.readText(Charsets.UTF_8).contains("Casa -> Trabalho"))

            // Distinct colors for slope categories
            val flatColor = RouteGeometry.colorForPoint(p1.copy(slopePercent = 0.5f), RouteColorMetric.SLOPE)
            val steepColor = RouteGeometry.colorForPoint(p2.copy(slopePercent = 12f), RouteColorMetric.SLOPE)
            assertTrue(flatColor != steepColor)

            assertTrue(repo.deleteSession(session.id))
            assertTrue(repo.listSessions().isEmpty())
            assertTrue(repo.loadPoints(session.id).isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
