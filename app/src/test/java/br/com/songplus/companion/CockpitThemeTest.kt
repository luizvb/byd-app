package br.com.songplus.companion

import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.ui.MainActivity
import br.com.songplus.companion.ui.RouteMapActivity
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

        // Default landing panel on Ocean Spatial Settings is Split (tabPanelDriving)
        assertEquals(View.VISIBLE, mainActivity.findViewById<View>(R.id.tabPanelDriving).visibility)
        assertEquals(View.GONE, mainActivity.findViewById<View>(R.id.tabPanelAudio).visibility)
        assertEquals(View.GONE, mainActivity.findViewById<View>(R.id.tabPanelAdvanced).visibility)
        assertEquals(View.GONE, mainActivity.findViewById<View>(R.id.tabPanelDiag).visibility)

        // Switch across all Ocean Settings category tabs
        mainActivity.findViewById<View>(R.id.tabConfigAudio).performClick()
        assertEquals(View.VISIBLE, mainActivity.findViewById<View>(R.id.tabPanelAudio).visibility)

        mainActivity.findViewById<View>(R.id.tabConfigAdvanced).performClick()
        assertEquals(View.VISIBLE, mainActivity.findViewById<View>(R.id.tabPanelAdvanced).visibility)

        mainActivity.findViewById<View>(R.id.tabConfigDiag).performClick()
        assertEquals(View.VISIBLE, mainActivity.findViewById<View>(R.id.tabPanelDiag).visibility)

        mainActivity.findViewById<View>(R.id.tabConfigGeneral).performClick()
        assertEquals(View.VISIBLE, mainActivity.findViewById<View>(R.id.tabPanelGeneral).visibility)

        assertEquals(CockpitTheme.OCEAN_SPATIAL, prefs.activeCockpitTheme)
        assertEquals(View.VISIBLE, mainActivity.findViewById<View>(R.id.oceanTopBar).visibility)
        assertEquals(View.VISIBLE, mainActivity.findViewById<View>(R.id.oceanBottomDockContainer).visibility)
        assertEquals(View.GONE, mainActivity.findViewById<View>(R.id.obsidianTopBar).visibility)
        assertEquals(View.GONE, mainActivity.findViewById<View>(R.id.obsidianFooterBar).visibility)

        cardObsidian.performClick()
        assertEquals(CockpitTheme.OBSIDIAN_DETAILED, prefs.activeCockpitTheme)
        assertEquals(View.GONE, mainActivity.findViewById<View>(R.id.oceanTopBar).visibility)
        assertEquals(View.GONE, mainActivity.findViewById<View>(R.id.oceanBottomDockContainer).visibility)
        assertEquals(View.VISIBLE, mainActivity.findViewById<View>(R.id.obsidianTopBar).visibility)
        assertEquals(View.VISIBLE, mainActivity.findViewById<View>(R.id.obsidianFooterBar).visibility)

        cardOcean.performClick()
        assertEquals(CockpitTheme.OCEAN_SPATIAL, prefs.activeCockpitTheme)
        assertEquals(View.VISIBLE, mainActivity.findViewById<View>(R.id.oceanTopBar).visibility)
        assertEquals(View.GONE, mainActivity.findViewById<View>(R.id.obsidianTopBar).visibility)
    }

    @Test
    fun oceanThemeShowsOfflineStatusAndDoesNotMutateGearOnWidgetContextSwitch() {
        val oceanActivity = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        val parkedOverlay = oceanActivity.findViewById<View>(R.id.oceanParkedOverlay)
        val roadOverlay = oceanActivity.findViewById<View>(R.id.oceanRoadOverlay)
        val wazeCard = oceanActivity.findViewById<View>(R.id.cardOceanWazeWidget)
        val ytCard = oceanActivity.findViewById<View>(R.id.cardOceanYouTubeWidget)
        val gearBadge = oceanActivity.findViewById<TextView>(R.id.btnOceanParkedGearStatus)

        // Starts in P without live telemetry -> parked cockpit visible, road overlay hidden, honest Offline badge
        assertEquals(View.VISIBLE, parkedOverlay.visibility)
        assertEquals(View.GONE, roadOverlay.visibility)
        assertEquals(View.VISIBLE, wazeCard.visibility)
        assertEquals(View.VISIBLE, ytCard.visibility)
        assertEquals("P · Offline", gearBadge.text.toString())

        // Switching to DRIVING widget context must NOT fabricate D gear in activeStateStore
        oceanActivity.findViewById<View>(R.id.btnOceanNavWidgets).performClick()
        oceanActivity.findViewById<View>(R.id.tabDriving).performClick()
        oceanActivity.findViewById<View>(R.id.btnOceanNavCockpit).performClick()

        assertEquals(View.VISIBLE, parkedOverlay.visibility)
        assertEquals(View.GONE, roadOverlay.visibility)
        assertEquals(View.VISIBLE, wazeCard.visibility)
        assertEquals(View.VISIBLE, ytCard.visibility)
        assertEquals("P · Offline", gearBadge.text.toString())

        // Hiding widgets persists and updates visibility immediately on resume
        prefs.oceanShowWazeWidget = false
        prefs.oceanShowYouTubeWidget = false
        val hiddenActivity = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        assertEquals(View.GONE, hiddenActivity.findViewById<View>(R.id.cardOceanWazeWidget).visibility)
        assertEquals(View.GONE, hiddenActivity.findViewById<View>(R.id.cardOceanYouTubeWidget).visibility)

        // Only Waze enabled
        prefs.oceanShowWazeWidget = true
        val wazeOnlyActivity = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        assertEquals(View.VISIBLE, wazeOnlyActivity.findViewById<View>(R.id.cardOceanWazeWidget).visibility)
        assertEquals(View.GONE, wazeOnlyActivity.findViewById<View>(R.id.cardOceanYouTubeWidget).visibility)
    }

    @Test
    fun backupExportImportPreservesOceanHomeWidgets() {
        prefs.oceanShowWazeWidget = false
        prefs.oceanShowYouTubeWidget = true
        val exported = prefs.exportRawMap()

        prefs.oceanShowWazeWidget = true
        prefs.oceanShowYouTubeWidget = false
        prefs.importRawMap(exported)

        assertEquals(false, prefs.oceanShowWazeWidget)
        assertEquals(true, prefs.oceanShowYouTubeWidget)
    }

    @Test
    fun oceanClimateScreenRendersFullSpatialStageWithIndividualSeatUnderEachZone() {
        val activity = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.btnOceanNavClimate).performClick()

        val oceanClimate = activity.findViewById<View>(R.id.oceanClimateBoardContainer)
        assertEquals(View.VISIBLE, oceanClimate.visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.oceanSpatialCockpitContainer).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.climateBoardContainer).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.obsidianTopBar).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.cockpitFooterContainer).visibility)

        // Verify individual seat controls live inside each respective Zone card
        val driverZone = activity.findViewById<ViewGroup>(R.id.cardOcDriverZone)
        val passZone = activity.findViewById<ViewGroup>(R.id.cardOcPassZone)
        val driverVent = driverZone.findViewById<LinearLayout>(R.id.rowOcDriverVent)
        val driverHeat = driverZone.findViewById<LinearLayout>(R.id.rowOcDriverHeat)
        val passVent = passZone.findViewById<LinearLayout>(R.id.rowOcPassVent)
        val passHeat = passZone.findViewById<LinearLayout>(R.id.rowOcPassHeat)

        assertEquals(3, driverVent.childCount)
        assertEquals("V2", (driverVent.getChildAt(2) as TextView).text.toString())
        assertEquals(3, driverHeat.childCount)
        assertEquals("A2", (driverHeat.getChildAt(2) as TextView).text.toString())

        assertEquals(3, passVent.childCount)
        assertEquals("V1", (passVent.getChildAt(1) as TextView).text.toString())
        assertEquals(3, passHeat.childCount)
        assertEquals("A1", (passHeat.getChildAt(1) as TextView).text.toString())

        // Stepping passenger temp enables DUAL independently
        activity.findViewById<View>(R.id.btnOcPassTempPlus).performClick()
        assertEquals("23°C", activity.findViewById<TextView>(R.id.tvOcPassTempVal).text.toString())
        assertEquals("DUAL", activity.findViewById<TextView>(R.id.tvOcPassZoneBadge).text.toString())
        assertEquals("DUAL Ativo", activity.findViewById<TextView>(R.id.tvOcSyncLabel).text.toString())

        // Individual seat controls update each zone's seat independently
        driverVent.getChildAt(2).performClick() // Driver V2
        passHeat.getChildAt(1).performClick()   // Passenger A1
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("Vent. V2", activity.findViewById<TextView>(R.id.tvOcDriverSeatBadge).text.toString())
        assertEquals("Aquec. A1", activity.findViewById<TextView>(R.id.tvOcPassSeatBadge).text.toString())

        // Navigating back to Cockpit via the shared Ocean Top Bar restores Ocean Spatial Cockpit
        oceanClimate.findViewById<View>(R.id.btnOceanNavCockpit).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.oceanSpatialCockpitContainer).visibility)
        assertEquals(View.GONE, oceanClimate.visibility)
    }

    @Test
    fun routeMapShowsOceanSpatialByDefaultAndSwitchesToObsidian() {
        // Default: Ocean Spatial with clean full-size map (layers OFF by default, no unrelated footers)
        val oceanMap = Robolectric.buildActivity(RouteMapActivity::class.java).setup().get()
        assertEquals(View.VISIBLE, oceanMap.findViewById<View>(R.id.oceanTopBar).visibility)
        assertEquals(View.VISIBLE, oceanMap.findViewById<View>(R.id.btnOceanNavBack).visibility)
        assertEquals(View.GONE, oceanMap.findViewById<View>(R.id.oceanFooterBar).visibility)
        assertEquals(View.GONE, oceanMap.findViewById<View>(R.id.oceanInlineProfileChart).visibility)
        assertEquals(View.GONE, oceanMap.findViewById<View>(R.id.obsidianTopBar).visibility)
        assertEquals(View.GONE, oceanMap.findViewById<View>(R.id.obsidianProfileCard).visibility)
        assertEquals(View.GONE, oceanMap.findViewById<View>(R.id.mapInspectorColumn).visibility)
        assertEquals(View.VISIBLE, oceanMap.findViewById<View>(R.id.btnMapLayers).visibility)
        assertEquals(View.VISIBLE, oceanMap.findViewById<View>(R.id.btnMapTheme).visibility)
        assertEquals(View.GONE, oceanMap.findViewById<View>(R.id.obsidianFooterBar).visibility)

        // Enabling optional layers reveals inspector, profile chart and metric chips
        oceanMap.findViewById<View>(R.id.btnMapLayers).performClick()
        oceanMap.findViewById<android.widget.Switch>(R.id.switchMapLayersMaster).isChecked = true
        assertEquals(View.VISIBLE, oceanMap.findViewById<View>(R.id.obsidianProfileCard).visibility)
        assertEquals(View.VISIBLE, oceanMap.findViewById<View>(R.id.mapInspectorColumn).visibility)
        assertEquals(View.VISIBLE, oceanMap.findViewById<View>(R.id.chipMetricSpeed).visibility)

        // Secondary: Obsidian Detailed (layers persist while footers remain hidden)
        prefs.cockpitTheme = CockpitTheme.OBSIDIAN_DETAILED.key
        val obsidianMap = Robolectric.buildActivity(RouteMapActivity::class.java).setup().get()
        assertEquals(View.GONE, obsidianMap.findViewById<View>(R.id.oceanTopBar).visibility)
        assertEquals(View.GONE, obsidianMap.findViewById<View>(R.id.oceanFooterBar).visibility)
        assertEquals(View.GONE, obsidianMap.findViewById<View>(R.id.oceanInlineProfileChart).visibility)
        assertEquals(View.VISIBLE, obsidianMap.findViewById<View>(R.id.obsidianTopBar).visibility)
        assertEquals(View.VISIBLE, obsidianMap.findViewById<View>(R.id.btnObsidianNavBack).visibility)
        assertEquals(View.VISIBLE, obsidianMap.findViewById<View>(R.id.obsidianProfileCard).visibility)
        assertEquals(View.GONE, obsidianMap.findViewById<View>(R.id.obsidianFooterBar).visibility)
    }
}
