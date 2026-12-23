package br.com.songplus.companion

import android.content.Context
import android.view.LayoutInflater
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.automation.SeatPosition
import br.com.songplus.companion.automation.SongPlus2024Capabilities
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.TripAndBatteryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SongPlus2024CapabilitiesTest {

    @Test
    fun everyVehicleAction_isRegisteredInCanonicalCapabilities() {
        val orphans = VehicleAction.entries.filterNot { SongPlus2024Capabilities.isSupported(it) }
        assertTrue("Orphan VehicleAction(s) not in SongPlus2024Capabilities: $orphans", orphans.isEmpty())
        assertEquals(VehicleAction.entries.toSet(), SongPlus2024Capabilities.supportedActions)
    }

    @Test
    fun seatPositions_includeOnlyFrontSeats() {
        assertEquals(listOf(SeatPosition.DRIVER, SeatPosition.PASSENGER), SeatPosition.entries)
    }

    @Test
    fun removedVehicleActionsAndClimateCommands_areRejected() {
        val removedActions = listOf(
            "SEAT_MEMORY_1",
            "SEAT_MEMORY_2",
            "AC_ANION_TOGGLE",
            "FATIGUE_ALERT_OFF",
            "CHILD_PRESENCE_OFF"
        )
        removedActions.forEach { key ->
            assertNull("Removed action '$key' must not exist", VehicleAction.fromKey(key))
        }

        val removedClimate = listOf(
            "AC_WIND_FACE",
            "AC_WIND_FOOT_DEFROST",
            "AC_ECO_ON",
            "AC_ECO_OFF",
            "AC_ANION_ON",
            "AC_ANION_OFF",
            "SEAT_HEAT_REAR_LEFT_1",
            "SEAT_HEAT_REAR_RIGHT_2"
        )
        removedClimate.forEach { key ->
            assertNull("Removed climate command '$key' must not parse", ClimateCommand.fromCommandKey(key))
        }
    }

    @Test
    fun charging_normalizesToAcOnlyOnSongPlus2024Brazil() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("song_plus_trips_battery", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = AppPrefs(context)
        prefs.acTariffBrl = 1.0f
        val repo = TripAndBatteryRepository(context, prefs)

        val session = repo.logCharge(type = "DC", startSoc = 20, endSoc = 80, kwhAdded = 10f)
        assertEquals("AC", session.type)
        assertEquals(10.0f, session.costBrl, 0.01f)
    }

    @Test
    fun unsupportedFeaturesRegistry_andReport_areComplete() {
        assertEquals(9, SongPlus2024Capabilities.unsupportedFeatures.size)
        val report = SongPlus2024Capabilities.formatReport()
        assertTrue(report.contains("BYD Song Plus DM-i 2024"))
        assertTrue(report.contains("Direção do fluxo de ar"))
        assertTrue(report.contains("Memórias de posição dos bancos"))
        assertFalse(report.isBlank())
    }

    @Test
    fun layouts_excludeRemovedControlsAndRetainSupportedOnes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val inflater = LayoutInflater.from(context)

        val climateRoot = inflater.inflate(R.layout.dialog_climate_seats, null)
        // Removed IDs must not exist in R.id / inflated layout
        val res = context.resources
        val pkg = context.packageName
        listOf(
            "btnAcEco",
            "windModeRow",
            "btnAnion",
            "btnSeatMem1",
            "btnSeatMem2",
            "rowRearLeftHeat",
            "rowRearRightHeat",
            "btnDetectCluster"
        ).forEach { idName ->
            assertEquals("Removed view id '$idName' should not exist", 0, res.getIdentifier(idName, "id", pkg))
        }

        // Supported controls must remain present
        assertNotNull(climateRoot.findViewById(R.id.btnAcPower))
        assertNotNull(climateRoot.findViewById(R.id.btnAirPurifier))
        assertNotNull(climateRoot.findViewById(R.id.rowDriverVent))
        assertNotNull(climateRoot.findViewById(R.id.rowPassHeat))
        assertNotNull(climateRoot.findViewById(R.id.btnSeatsAllOff))
    }
}
