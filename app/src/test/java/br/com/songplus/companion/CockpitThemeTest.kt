package br.com.songplus.companion

import android.content.Context
import android.content.Intent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h720dp-land-mdpi")
class CockpitThemeTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        prefs = AppPrefs(context)
    }

    @Test
    fun defaultThemeIsOceanSpatialAndFromKeyNormalizes() {
        assertEquals(CockpitTheme.OCEAN_SPATIAL, prefs.activeCockpitTheme)
        assertEquals(CockpitTheme.OCEAN_SPATIAL.key, prefs.cockpitTheme)

        assertEquals(CockpitTheme.OCEAN_SPATIAL, CockpitTheme.fromKey(null))
        assertEquals(CockpitTheme.OCEAN_SPATIAL, CockpitTheme.fromKey(""))
        assertEquals(CockpitTheme.OCEAN_SPATIAL, CockpitTheme.fromKey("UNKNOWN"))
        assertEquals(CockpitTheme.OBSIDIAN_DETAILED, CockpitTheme.fromKey("OBSIDIAN_DETAILED"))
        assertEquals(CockpitTheme.OBSIDIAN_DETAILED, CockpitTheme.fromKey("obsidian"))
        assertEquals(CockpitTheme.OBSIDIAN_DETAILED, CockpitTheme.fromKey("detailed"))
        assertEquals(CockpitTheme.OBSIDIAN_DETAILED, CockpitTheme.fromKey("Detalhado"))
    }

    @Test
    fun backupExportImportPreservesCockpitTheme() {
        prefs.cockpitTheme = CockpitTheme.OBSIDIAN_DETAILED.key
        val exported = prefs.exportRawMap()

        prefs.cockpitTheme = CockpitTheme.OCEAN_SPATIAL.key
        assertEquals(CockpitTheme.OCEAN_SPATIAL, prefs.activeCockpitTheme)

        prefs.importRawMap(exported)
        assertEquals(CockpitTheme.OBSIDIAN_DETAILED, prefs.activeCockpitTheme)
    }

    @Test
    fun launcherShowsCorrectContainerForEachTheme() {
        // Default: Ocean Spatial
        val oceanActivity = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        assertEquals(View.VISIBLE, oceanActivity.findViewById<View>(R.id.oceanSpatialCockpitContainer).visibility)
        assertEquals(View.GONE, oceanActivity.findViewById<View>(R.id.luxuryCockpitContainer).visibility)
        assertEquals(View.GONE, oceanActivity.findViewById<View>(R.id.obsidianTopBar).visibility)
        assertEquals(View.GONE, oceanActivity.findViewById<View>(R.id.cockpitFooterContainer).visibility)

        // Secondary: Obsidian Detailed
        prefs.cockpitTheme = CockpitTheme.OBSIDIAN_DETAILED.key
        val obsidianActivity = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        assertEquals(View.GONE, obsidianActivity.findViewById<View>(R.id.oceanSpatialCockpitContainer).visibility)
        assertEquals(View.VISIBLE, obsidianActivity.findViewById<View>(R.id.luxuryCockpitContainer).visibility)
        assertEquals(View.VISIBLE, obsidianActivity.findViewById<View>(R.id.obsidianTopBar).visibility)
        assertEquals(View.VISIBLE, obsidianActivity.findViewById<View>(R.id.cockpitFooterContainer).visibility)
    }

    @Test
    fun mainActivityThemeCardsPersistSelection() {
        val mainActivity = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        val cardOcean = mainActivity.findViewById<View>(R.id.cardThemeOcean)
        val cardObsidian = mainActivity.findViewById<View>(R.id.cardThemeObsidian)

        assertEquals(CockpitTheme.OCEAN_SPATIAL, prefs.activeCockpitTheme)

        cardObsidian.performClick()
        assertEquals(CockpitTheme.OBSIDIAN_DETAILED, prefs.activeCockpitTheme)

        cardOcean.performClick()
        assertEquals(CockpitTheme.OCEAN_SPATIAL, prefs.activeCockpitTheme)
    }

    @Test
    fun oceanThemeSwitchesBetweenParkedAndRoadModeOnGearD() {
        val oceanActivity = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        val parkedOverlay = oceanActivity.findViewById<View>(R.id.oceanParkedOverlay)
        val roadOverlay = oceanActivity.findViewById<View>(R.id.oceanRoadOverlay)

        // Starts in P -> Parked overlay visible, Road overlay hidden
        assertEquals(View.VISIBLE, parkedOverlay.visibility)
        assertEquals(View.GONE, roadOverlay.visibility)

        // Shift/toggle to D -> Road Mode overlay visible, Parked overlay hidden
        oceanActivity.findViewById<View>(R.id.btnOceanParkedGearStatus).performClick()
        assertEquals(View.GONE, parkedOverlay.visibility)
        assertEquals(View.VISIBLE, roadOverlay.visibility)

        // Toggle back to P via Road gear badge -> Parked overlay restored
        oceanActivity.findViewById<View>(R.id.btnOceanRoadGearBadge).performClick()
        assertEquals(View.VISIBLE, parkedOverlay.visibility)
        assertEquals(View.GONE, roadOverlay.visibility)
    }
}
