package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.ai.AutonomyMarginStatus
import br.com.songplus.companion.ai.EvCoverageStatus
import br.com.songplus.companion.ai.GeminiLivePromptBuilder
import br.com.songplus.companion.ai.GeminiLiveProtocol
import br.com.songplus.companion.ai.ProactiveTripAdvisor
import br.com.songplus.companion.ai.ProactiveUpdateSnapshot
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.mcp.SongPlusMcpTools
import br.com.songplus.companion.mcp.VehicleMcpServer
import br.com.songplus.companion.service.WazeRouteInfo
import br.com.songplus.companion.service.WazeRouteMonitor
import br.com.songplus.companion.service.WazeRouteParser
import kotlinx.coroutines.test.runTest
import org.junit.After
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
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ProactiveTripModeTest {

    private val baseNowMs: Long = Calendar.getInstance().apply {
        set(2026, Calendar.DECEMBER, 25, 19, 30, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    @Before
    fun setUp() {
        WazeRouteMonitor.clear()
    }

    @After
    fun tearDown() {
        WazeRouteMonitor.clear()
    }

    @Test
    fun wazeParser_extractsPtBrDurationDistanceEtaAndDestination_andIgnoresSpeed() {
        val info = WazeRouteParser.parseTexts(
            texts = listOf(
                "60 km/h",
                "Para Aeroporto de Guarulhos",
                "1 h 25 min",
                "42,5 km",
                "Chegada 20:55"
            ),
            nowMs = baseNowMs,
            source = WazeRouteInfo.SOURCE_ACCESSIBILITY
        )
        assertNotNull(info)
        assertEquals("Aeroporto de Guarulhos", info!!.destination)
        assertEquals(85, info.remainingMinutes)
        assertEquals(42.5f, info.remainingDistanceKm!!, 0.05f)
        assertEquals("20:55", info.etaClockText)
        assertTrue(info.hasRouteData)
    }

    @Test
    fun wazeParser_ignoresSpeedOnlyAndHandlesMetersAndCrossFillsEta() {
        // Pure speed + chrome must NOT produce a fake route
        assertNull(WazeRouteParser.parseTexts(listOf("80 km/h", "Relatar", "Waze"), nowMs = baseNowMs))

        val shortTrip = WazeRouteParser.parseTexts(
            texts = listOf("Destino: Shopping Iguatemi", "6 min", "850 m"),
            nowMs = baseNowMs,
            source = WazeRouteInfo.SOURCE_NOTIFICATION
        )
        assertNotNull(shortTrip)
        assertEquals("Shopping Iguatemi", shortTrip!!.destination)
        assertEquals(6, shortTrip.remainingMinutes)
        assertEquals(0.85f, shortTrip.remainingDistanceKm!!, 0.01f)
        assertEquals("19:36", shortTrip.etaClockText)
    }

    @Test
    fun wazeParser_wrapsOvernightEtaToNextDay() {
        val lateNightMs = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 25, 23, 45, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val info = WazeRouteParser.parseTexts(
            texts = listOf("Chegada 00:15", "18 km"),
            nowMs = lateNightMs
        )
        assertNotNull(info)
        assertEquals("00:15", info!!.etaClockText)
        assertEquals(30, info.remainingMinutes)
    }

    @Test
    fun wazeMonitor_mergesPartialUpdatesAndFallsBackToRequestedDestination() {
        WazeRouteMonitor.recordRequestedDestination("Google Office Vila Olímpia", baseNowMs)

        // Before live Waze text arrives, fallback carries the requested destination without ETA
        val fallback = WazeRouteMonitor.getEffectiveRoute(baseNowMs + 5_000L)
        assertNotNull(fallback)
        assertEquals("Google Office Vila Olímpia", fallback!!.destination)
        assertEquals(WazeRouteInfo.SOURCE_INTENT_HISTORY, fallback.source)
        assertFalse(fallback.hasRouteData)

        // Partial live update with ETA + distance keeps fallback destination
        val live1 = WazeRouteMonitor.updateFromTexts(
            texts = listOf("22 min", "11,2 km"),
            source = WazeRouteInfo.SOURCE_ACCESSIBILITY,
            nowMs = baseNowMs + 10_000L
        )
        assertNotNull(live1)
        assertEquals("Google Office Vila Olímpia", live1!!.destination)
        assertEquals(11.2f, live1.remainingDistanceKm!!, 0.05f)

        // Follow-up notification update with only new ETA keeps previous distance & destination
        val live2 = WazeRouteMonitor.updateFromTexts(
            texts = listOf("28 min"),
            source = WazeRouteInfo.SOURCE_NOTIFICATION,
            nowMs = baseNowMs + 25_000L
        )
        assertNotNull(live2)
        assertEquals("Google Office Vila Olímpia", live2!!.destination)
        assertEquals(28, live2.remainingMinutes)
        assertEquals(11.2f, live2.remainingDistanceKm!!, 0.05f)
    }

    @Test
    fun advisor_computesEvOnlyHybridTightAndInsufficientForecasts() {
        val routeShort = WazeRouteInfo(
            destination = "Parque Ibirapuera",
            etaClockText = "19:50",
            remainingMinutes = 20,
            remainingDistanceKm = 12f,
            source = WazeRouteInfo.SOURCE_ACCESSIBILITY,
            capturedAtMs = baseNowMs
        )
        val snapEvOk = VehicleSnapshot(evRangeKm = 40, fuelRangeKm = 600, totalRangeKm = 640, socPercent = 65, fuelPercent = 70)
        val bEv = ProactiveTripAdvisor.buildBriefing(snapEvOk, routeShort, baseNowMs)
        assertEquals(EvCoverageStatus.EV_ONLY_SUFFICIENT, bEv.evCoverageStatus)
        assertEquals(AutonomyMarginStatus.COMFORTABLE, bEv.autonomyMarginStatus)
        assertEquals("waze_eta", bEv.predictionBasis)
        assertTrue(bEv.spokenSummaryPt.contains("Parque Ibirapuera"))
        assertTrue(bEv.spokenSummaryPt.contains("40 km no elétrico"))
        assertTrue(bEv.spokenSummaryPt.contains("600 km no combustível"))
        assertTrue(bEv.spokenSummaryPt.contains("19:50"))
        assertTrue(bEv.spokenSummaryPt.contains("só no elétrico"))

        // Hybrid needed with comfortable margin
        val snapHybrid = VehicleSnapshot(evRangeKm = 6, fuelRangeKm = 420, totalRangeKm = 426, socPercent = 18, fuelPercent = 50)
        val routeLong = routeShort.copy(destination = "Campinas", remainingDistanceKm = 95f, remainingMinutes = 75, etaClockText = "20:45")
        val bHybrid = ProactiveTripAdvisor.buildBriefing(snapHybrid, routeLong, baseNowMs)
        assertEquals(EvCoverageStatus.HYBRID_NEEDED, bHybrid.evCoverageStatus)
        assertEquals(AutonomyMarginStatus.COMFORTABLE, bHybrid.autonomyMarginStatus)
        assertTrue(bHybrid.spokenSummaryPt.contains("modo híbrido"))

        // Tight margin
        val snapTight = VehicleSnapshot(evRangeKm = 5, fuelRangeKm = 100, totalRangeKm = 105, socPercent = 12, fuelPercent = 14)
        val bTight = ProactiveTripAdvisor.buildBriefing(snapTight, routeLong, baseNowMs)
        assertEquals(AutonomyMarginStatus.TIGHT, bTight.autonomyMarginStatus)
        assertTrue(bTight.spokenSummaryPt.contains("margem está curta"))

        // Insufficient total autonomy
        val snapLow = VehicleSnapshot(evRangeKm = 0, fuelRangeKm = 40, totalRangeKm = 40, socPercent = 5, fuelPercent = 6)
        val bLow = ProactiveTripAdvisor.buildBriefing(snapLow, routeLong, baseNowMs)
        assertEquals(EvCoverageStatus.INSUFFICIENT_TOTAL, bLow.evCoverageStatus)
        assertEquals(AutonomyMarginStatus.INSUFFICIENT, bLow.autonomyMarginStatus)
        assertTrue(bLow.spokenSummaryPt.contains("atenção"))
    }

    @Test
    fun advisor_predictsEtaFromDistanceAndSpeed_andHandlesMissingWazeRouteHonestly() {
        val routeDistOnly = WazeRouteInfo(
            destination = "Santos",
            remainingDistanceKm = 60f,
            source = WazeRouteInfo.SOURCE_ACCESSIBILITY,
            capturedAtMs = baseNowMs
        )
        val snapMoving = VehicleSnapshot(speedKmh = 95f, evRangeKm = 20, fuelRangeKm = 500, totalRangeKm = 520, socPercent = 32, fuelPercent = 60)
        val bDist = ProactiveTripAdvisor.buildBriefing(snapMoving, routeDistOnly, baseNowMs)
        assertEquals("distance_and_speed", bDist.predictionBasis)
        assertNotNull(bDist.etaClockText)
        assertNotNull(bDist.remainingMinutes)
        assertTrue(bDist.remainingMinutes!! in 40..60)

        // No Waze route at all -> must NOT invent ETA
        val bNone = ProactiveTripAdvisor.buildBriefing(snapMoving, null, baseNowMs)
        assertFalse(bNone.hasActiveWazeRoute)
        assertEquals("none", bNone.predictionBasis)
        assertNull(bNone.etaClockText)
        assertTrue(bNone.spokenSummaryPt.contains("Nenhuma rota ativa do Waze"))
        assertTrue(bNone.spokenSummaryPt.contains("20 km no elétrico"))
        assertTrue(bNone.spokenSummaryPt.contains("500 km no combustível"))
    }

    @Test
    fun advisor_shouldEmitProactiveUpdate_respectsTriggersAndCooldown() {
        val route = WazeRouteInfo(
            destination = "Escritório",
            etaClockText = "07:10",
            etaEpochMs = baseNowMs + 30 * 60_000L,
            remainingMinutes = 30,
            remainingDistanceKm = 18f,
            source = WazeRouteInfo.SOURCE_ACCESSIBILITY,
            capturedAtMs = baseNowMs
        )
        val snap = VehicleSnapshot(evRangeKm = 30, fuelRangeKm = 500, totalRangeKm = 530, socPercent = 50, fuelPercent = 65)
        val briefing = ProactiveTripAdvisor.buildBriefing(snap, route, baseNowMs)

        // First call -> initial
        assertEquals("initial", ProactiveTripAdvisor.shouldEmitProactiveUpdate(null, briefing, route.etaEpochMs, 300, baseNowMs))

        val emitted = ProactiveUpdateSnapshot.fromBriefing(briefing, route, baseNowMs)

        // Same state within cooldown -> null
        assertNull(ProactiveTripAdvisor.shouldEmitProactiveUpdate(emitted, briefing, route.etaEpochMs, 300, baseNowMs + 10_000L))

        // New destination bypasses cooldown
        val newDestRoute = route.copy(destination = "Casa", capturedAtMs = baseNowMs + 5_000L)
        val newDestBriefing = ProactiveTripAdvisor.buildBriefing(snap, newDestRoute, baseNowMs + 5_000L)
        assertEquals(
            "new_destination",
            ProactiveTripAdvisor.shouldEmitProactiveUpdate(emitted, newDestBriefing, newDestRoute.etaEpochMs, 300, baseNowMs + 5_000L)
        )

        // ETA shift >= 5 min after cooldown
        val shiftedRoute = route.copy(etaEpochMs = route.etaEpochMs!! + 8 * 60_000L, remainingMinutes = 38)
        val shiftedBriefing = ProactiveTripAdvisor.buildBriefing(snap, shiftedRoute, baseNowMs + 60_000L)
        assertEquals(
            "eta_shift",
            ProactiveTripAdvisor.shouldEmitProactiveUpdate(emitted, shiftedBriefing, shiftedRoute.etaEpochMs, 300, baseNowMs + 60_000L)
        )

        // Periodic interval elapsed
        assertEquals(
            "periodic",
            ProactiveTripAdvisor.shouldEmitProactiveUpdate(emitted, briefing, route.etaEpochMs, 300, baseNowMs + 305_000L)
        )

        // Autonomy risk escalation
        val lowSnap = VehicleSnapshot(evRangeKm = 0, fuelRangeKm = 12, totalRangeKm = 12, socPercent = 2, fuelPercent = 2)
        val lowBriefing = ProactiveTripAdvisor.buildBriefing(lowSnap, route, baseNowMs + 40_000L)
        assertEquals(
            "autonomy_alert",
            ProactiveTripAdvisor.shouldEmitProactiveUpdate(emitted, lowBriefing, route.etaEpochMs, 300, baseNowMs + 40_000L)
        )
    }

    @Test
    fun mcpTool_wazeGetTripBriefing_andSystemPrompt_exposeProactiveMode() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = AppPrefs(ctx)
        val store = VehicleStateStore(VehicleSnapshot(evRangeKm = 18, fuelRangeKm = 480, totalRangeKm = 498, socPercent = 29, fuelPercent = 58))
        val controller = BydVehicleController(br.com.songplus.companion.adb.LocalAdbClient(ctx), prefs, store)
        val server = VehicleMcpServer("3.1.1")
        val fakeRoute = WazeRouteInfo(
            destination = "Aeroporto de Congonhas",
            etaClockText = "20:05",
            remainingMinutes = 35,
            remainingDistanceKm = 15.5f,
            source = WazeRouteInfo.SOURCE_ACCESSIBILITY,
            capturedAtMs = System.currentTimeMillis()
        )
        SongPlusMcpTools.registerAll(
            server = server,
            stateStore = store,
            vehicleController = controller,
            routeInfoProvider = { fakeRoute }
        )

        val res = server.callTool("waze_get_trip_briefing", org.json.JSONObject(), source = "gemini_live")
        assertFalse(res.isError)
        assertEquals("Aeroporto de Congonhas", res.contentJson.getString("destination"))
        assertEquals(18, res.contentJson.getInt("evRangeKm"))
        assertEquals(480, res.contentJson.getInt("fuelRangeKm"))
        assertEquals("20:05", res.contentJson.getString("etaClockText"))
        assertEquals("EV_ONLY_SUFFICIENT", res.contentJson.getString("evCoverageStatus"))

        val sysPrompt = GeminiLivePromptBuilder.buildSystemInstruction()
        assertTrue(sysPrompt.contains(GeminiLiveProtocol.PROACTIVE_TRIP_MODE_TOOL_NAME))
    }
}
