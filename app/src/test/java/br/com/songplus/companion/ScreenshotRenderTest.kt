package br.com.songplus.companion

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.data.RoutePoint
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.ui.HmiNavDestination
import br.com.songplus.companion.ui.HmiNavigator
import br.com.songplus.companion.ui.MainActivity
import br.com.songplus.companion.ui.RouteMapActivity
import br.com.songplus.companion.ui.SentryActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [29], qualifiers = "w1280dp-h720dp-land-mdpi")
class ScreenshotRenderTest {

    private val outDir = File("build/test-screenshots").apply { mkdirs() }

    @Test
    fun renderLauncherV2AllContextsAndEditMode() {
        HmiNavigator.resetToRoot()
        val prefs = AppPrefs(ApplicationProvider.getApplicationContext())

        // 0. Default Ocean Translúcido spatial cockpit (Expanded Autonomy + Waze & YouTube widgets for P and D)
        prefs.cockpitTheme = CockpitTheme.OCEAN_SPATIAL.key
        prefs.oceanShowWazeWidget = true
        prefs.oceanShowYouTubeWidget = true
        val oceanActivity = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        renderAndSave(oceanActivity, 1280, 720, "launcher_ocean_default.png")
        assertTrue("launcher_ocean_default.png missing or tiny", File(outDir, "launcher_ocean_default.png").length() > 4096)

        oceanActivity.findViewById<View>(R.id.btnOceanSoc50).performClick()
        oceanActivity.findViewById<View>(R.id.btnOceanLkaToggle).performClick()
        oceanActivity.findViewById<View>(R.id.btnOceanSteerSport).performClick()
        oceanActivity.findViewById<View>(R.id.btnOceanWazeWork).performClick()
        oceanActivity.findViewById<View>(R.id.btnOceanYtPlayPause).performClick()
        renderAndSave(oceanActivity, 1280, 720, "launcher_ocean_autonomy_expanded.png")
        assertTrue("launcher_ocean_autonomy_expanded.png missing or tiny", File(outDir, "launcher_ocean_autonomy_expanded.png").length() > 4096)

        // Switch gear to D via DRIVING context -> verify D renders the exact same page and widgets
        oceanActivity.findViewById<View>(R.id.btnOceanNavWidgets).performClick()
        oceanActivity.findViewById<View>(R.id.tabDriving).performClick()
        oceanActivity.findViewById<View>(R.id.btnOceanNavCockpit).performClick()
        renderAndSave(oceanActivity, 1280, 720, "launcher_ocean_road_d.png")
        assertTrue("launcher_ocean_road_d.png missing or tiny", File(outDir, "launcher_ocean_road_d.png").length() > 4096)

        oceanActivity.findViewById<View>(R.id.btnOceanNavClimate).performClick()
        renderAndSave(oceanActivity, 1280, 720, "launcher_ocean_climate.png")
        assertTrue("launcher_ocean_climate.png missing or tiny", File(outDir, "launcher_ocean_climate.png").length() > 4096)

        oceanActivity.findViewById<View>(R.id.btnOceanNavWidgets).performClick()
        renderAndSave(oceanActivity, 1280, 720, "launcher_ocean_widgets.png")
        assertTrue("launcher_ocean_widgets.png missing or tiny", File(outDir, "launcher_ocean_widgets.png").length() > 4096)

        // Switch to secondary Obsidian Detailed theme for legacy/detailed views
        HmiNavigator.resetToRoot()
        prefs.cockpitTheme = CockpitTheme.OBSIDIAN_DETAILED.key
        val controller = Robolectric.buildActivity(LauncherActivity::class.java).setup()
        val activity = controller.get()

        // 1. Parked default cockpit (white 2024 BYD Song Plus DM-i hero + body shortcuts)
        renderAndSave(activity, 1280, 720, "launcher_v2_parked.png")

        // 2. Driving contextual layout
        activity.findViewById<TextView>(R.id.tabDriving).performClick()
        renderAndSave(activity, 1280, 720, "launcher_v2_driving.png")

        // 3. Charging contextual layout
        activity.findViewById<TextView>(R.id.tabCharging).performClick()
        renderAndSave(activity, 1280, 720, "launcher_v2_charging.png")

        // 4. Edit mode back on Parked layout
        activity.findViewById<TextView>(R.id.tabParked).performClick()
        activity.findViewById<TextView>(R.id.btnToggleEditMode).performClick()
        renderAndSave(activity, 1280, 720, "launcher_v2_edit_mode.png")

        // 5. Integrated Clima & Bancos screen
        activity.findViewById<TextView>(R.id.btnNavClimate).performClick()
        renderAndSave(activity, 1280, 720, "launcher_v2_climate.png")

        // 6. Integrated Widgets & Dock board (3-column grid)
        activity.findViewById<TextView>(R.id.btnToggleBoard).performClick()
        renderAndSave(activity, 1280, 720, "launcher_v2_widgets.png")

        listOf(
            "launcher_v2_parked.png",
            "launcher_v2_driving.png",
            "launcher_v2_charging.png",
            "launcher_v2_edit_mode.png",
            "launcher_v2_climate.png",
            "launcher_v2_widgets.png"
        ).forEach { name ->
            assertTrue("$name missing or tiny", File(outDir, name).length() > 4096)
        }
    }

    @Test
    fun renderSettingsPanelV2() {
        HmiNavigator.resetToRoot()
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup()
        val activity = controller.get()

        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnOceanNavBack).visibility)

        // Default Oceano Settings landing panel: Tela Dividida (Split)
        renderAndSave(activity, 1280, 720, "settings_v2_driving_split.png")
        assertTrue(File(outDir, "settings_v2_driving_split.png").length() > 4096)

        // Áudio & Equalizador
        activity.findViewById<TextView>(R.id.tabConfigAudio).performClick()
        val clearGeminiBtn = activity.findViewById<View>(R.id.btnClearGeminiKey)
        assertTrue("btnClearGeminiKey missing or disabled", clearGeminiBtn != null && clearGeminiBtn.isEnabled)
        renderAndSave(activity, 1280, 720, "settings_ocean_audio.png")
        assertTrue(File(outDir, "settings_ocean_audio.png").length() > 4096)

        // Conectividade & Parear
        activity.findViewById<TextView>(R.id.tabConfigAdvanced).performClick()
        assertTrue(activity.findViewById<View>(R.id.btnDeleteAllVideos).isEnabled)
        renderAndSave(activity, 1280, 720, "settings_ocean_conn.png")
        assertTrue(File(outDir, "settings_ocean_conn.png").length() > 4096)

        // Diagnóstico & OTA
        activity.findViewById<TextView>(R.id.tabConfigDiag).performClick()
        renderAndSave(activity, 1280, 720, "settings_ocean_diag.png")
        assertTrue(File(outDir, "settings_ocean_diag.png").length() > 4096)

        // Cockpit & Geral (Oceano)
        activity.findViewById<TextView>(R.id.tabConfigGeneral).performClick()
        renderAndSave(activity, 1280, 720, "settings_v2_panel.png")
        assertTrue(File(outDir, "settings_v2_panel.png").length() > 4096)

        // Live toggle to Obsidian Detailed inside Settings
        activity.findViewById<View>(R.id.cardThemeObsidian).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnObsidianNavBack).visibility)
        renderAndSave(activity, 1280, 720, "settings_obsidian_panel.png")
        assertTrue(File(outDir, "settings_obsidian_panel.png").length() > 4096)

        // Restore default Ocean theme
        activity.findViewById<View>(R.id.cardThemeOcean).performClick()
    }

    @Test
    fun renderRouteMapV2() {
        HmiNavigator.resetToRoot()
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)
        val routeRepo = RouteRepository(ctx)
        routeRepo.listSessions().forEach { routeRepo.deleteSession(it.id) }

        // Seed realistic 48-point route session so Ocean & Obsidian route maps render complete telemetry
        val baseTs = 1_735_083_600_000L // ~20:40 local
        val session = routeRepo.createSession(name = "Píer Noturno · Orla", startedAtMs = baseTs)
        for (i in 0 until 48) {
            val frac = i / 47f
            val lat = -23.5620 + frac * 0.0240
            val lon = -46.6580 + frac * 0.0310 + kotlin.math.sin(frac * 4.2) * 0.0025
            val alt = 620.0 + frac * 165.0 + kotlin.math.sin(frac * 5.0) * 18.0
            val isPoint42 = (i == 41)
            val slope = when {
                isPoint42 -> 2.4f
                i in 12..22 -> -3.2f
                i in 28..38 -> 2.6f
                else -> 0.8f
            }
            val kw = when {
                isPoint42 -> 14.2f
                i in 12..22 -> -11.5f
                else -> 12.8f
            }
            val kmL = if (isPoint42) 21.8f else if (i in 12..22) 28.4f else 19.6f
            routeRepo.appendPoint(
                session.id,
                RoutePoint(
                    timestampMs = baseTs + i * 33_000L,
                    latitude = lat,
                    longitude = lon,
                    altitudeM = if (isPoint42) 742.0 else alt,
                    distanceKm = frac * 14.8f,
                    speedKmh = if (isPoint42) 58f else 52f,
                    slopePercent = slope,
                    powerKw = kw,
                    socExactPercent = if (isPoint42) 44f else (52f - frac * 9f),
                    kmPerL = kmL,
                    elecKwhPer100Km = if (kw < 0f) -8.5f else 13.8f
                )
            )
        }
        routeRepo.finishSession(session.id, endedAtMs = baseTs + 26 * 60_000L)

        // 1. Default Ocean Spatial Route Map (clean map with layers OFF by default)
        prefs.cockpitTheme = CockpitTheme.OCEAN_SPATIAL.key
        prefs.routeMapLayersEnabled = false
        val oceanActivity = Robolectric.buildActivity(RouteMapActivity::class.java, Intent()).setup().get()
        oceanActivity.selectPoint(41, panToPoint = false)
        assertEquals(View.GONE, oceanActivity.findViewById<View>(R.id.mapInspectorColumn).visibility)
        assertEquals(View.GONE, oceanActivity.findViewById<View>(R.id.obsidianProfileCard).visibility)
        assertEquals(View.GONE, oceanActivity.findViewById<View>(R.id.oceanFooterBar).visibility)
        assertEquals(View.GONE, oceanActivity.findViewById<View>(R.id.obsidianFooterBar).visibility)
        assertEquals(View.VISIBLE, oceanActivity.findViewById<View>(R.id.btnMapLayers).visibility)
        assertEquals(View.VISIBLE, oceanActivity.findViewById<View>(R.id.btnOceanNavBack).visibility)
        renderAndSave(oceanActivity, 1280, 720, "route_map_ocean_default.png")
        assertTrue(File(outDir, "route_map_ocean_default.png").length() > 4096)

        // 2. Ocean Spatial Route Map with optional telemetry/inspector layers enabled
        HmiNavigator.resetToRoot()
        prefs.cockpitTheme = CockpitTheme.OCEAN_SPATIAL.key
        prefs.routeMapLayersEnabled = true
        prefs.routeLayerInspector = true
        val oceanLayersActivity = Robolectric.buildActivity(RouteMapActivity::class.java, Intent()).setup().get()
        oceanLayersActivity.selectPoint(41, panToPoint = false)
        assertEquals(View.VISIBLE, oceanLayersActivity.findViewById<View>(R.id.mapInspectorColumn).visibility)
        assertEquals(View.VISIBLE, oceanLayersActivity.findViewById<View>(R.id.obsidianProfileCard).visibility)
        renderAndSave(oceanLayersActivity, 1280, 720, "route_map_ocean_layers_on.png")
        assertTrue(File(outDir, "route_map_ocean_layers_on.png").length() > 4096)

        // 3. Ocean Spatial pure informational Autonomy view (controls & write buttons hidden)
        HmiNavigator.resetToRoot()
        prefs.cockpitTheme = CockpitTheme.OCEAN_SPATIAL.key
        prefs.routeMapLayersEnabled = false
        val autonomyIntent = Intent().putExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY, true)
        val oceanAutonomy = Robolectric.buildActivity(RouteMapActivity::class.java, autonomyIntent).setup().get()
        assertEquals(View.GONE, oceanAutonomy.findViewById<View>(R.id.cardAutoStudioControls).visibility)
        assertEquals(View.GONE, oceanAutonomy.findViewById<View>(R.id.btnResetActiveTrip).visibility)
        assertEquals(View.GONE, oceanAutonomy.findViewById<View>(R.id.btnAutonomyCalibrate).visibility)
        assertEquals(View.GONE, oceanAutonomy.findViewById<View>(R.id.btnLogFuelTrip).visibility)
        renderAndSave(oceanAutonomy, 1280, 720, "route_map_ocean_autonomy.png")
        assertTrue(File(outDir, "route_map_ocean_autonomy.png").length() > 4096)

        // 4. Secondary Obsidian Detailed clean Route Map
        HmiNavigator.resetToRoot()
        prefs.cockpitTheme = CockpitTheme.OBSIDIAN_DETAILED.key
        prefs.routeMapLayersEnabled = false
        val controller = Robolectric.buildActivity(RouteMapActivity::class.java, Intent()).setup()
        val activity = controller.get()
        activity.selectPoint(41, panToPoint = false)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnObsidianNavBack).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.obsidianFooterBar).visibility)

        renderAndSave(activity, 1280, 720, "route_map_v2.png")
        assertTrue(File(outDir, "route_map_v2.png").length() > 4096)
    }

    @Test
    fun renderSentryLiveAndRecordingsInBothThemes() {
        HmiNavigator.resetToRoot()
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)
        val mgr = DashcamSentryManager(ctx, prefs)
        val loopClip = mgr.createClip(isSentry = false, label = "avm", payloadBytes = ByteArray(1024 * 64) { 1 })
        val sentryClip = mgr.createClip(isSentry = true, label = "avm_motion", payloadBytes = ByteArray(1024 * 128) { 2 })

        // Verify HmiNavigator routes SENTRY directly to SentryActivity
        assertEquals(
            SentryActivity::class.java.name,
            HmiNavigator.intentFor(ctx, HmiNavDestination.SENTRY).component?.className
        )

        try {
            // 1. Ocean Translúcido — Live 2×2 cameras grid + analyzer
            prefs.cockpitTheme = CockpitTheme.OCEAN_SPATIAL.key
            val oceanSentry = Robolectric.buildActivity(SentryActivity::class.java, Intent()).setup().get()
            assertEquals(View.VISIBLE, oceanSentry.findViewById<View>(R.id.oceanTopBar).visibility)
            assertEquals(View.VISIBLE, oceanSentry.findViewById<View>(R.id.btnOceanNavBack).visibility)
            assertEquals(View.GONE, oceanSentry.findViewById<View>(R.id.btnSegmentMinutes).visibility)
            renderAndSave(oceanSentry, 1280, 720, "sentry_ocean_live.png")
            assertTrue(File(outDir, "sentry_ocean_live.png").length() > 4096)

            // 2. Ocean Translúcido — Live with collapsible Dashcam & Mic settings drawer open
            oceanSentry.findViewById<View>(R.id.btnToggleDrawer).performClick()
            assertEquals(View.GONE, oceanSentry.findViewById<View>(R.id.btnSegmentMinutes).visibility)
            renderAndSave(oceanSentry, 1280, 720, "sentry_ocean_settings_drawer.png")
            assertTrue(File(outDir, "sentry_ocean_settings_drawer.png").length() > 4096)

            // 3. Ocean Translúcido — Recordings library drawer overlaid on maximized player
            oceanSentry.findViewById<View>(R.id.btnViewRecordings).performClick()
            renderAndSave(oceanSentry, 1280, 720, "sentry_ocean_recordings.png")
            assertTrue(File(outDir, "sentry_ocean_recordings.png").length() > 4096)

            // 4. Obsidian Graphite — Live 2×2 full-bleed cameras grid
            HmiNavigator.resetToRoot()
            prefs.cockpitTheme = CockpitTheme.OBSIDIAN_DETAILED.key
            val obsidianSentry = Robolectric.buildActivity(SentryActivity::class.java, Intent()).setup().get()
            assertEquals(View.VISIBLE, obsidianSentry.findViewById<View>(R.id.obsidianTopBar).visibility)
            assertEquals(View.VISIBLE, obsidianSentry.findViewById<View>(R.id.btnObsidianNavBack).visibility)
            renderAndSave(obsidianSentry, 1280, 720, "sentry_obsidian_live.png")
            assertTrue(File(outDir, "sentry_obsidian_live.png").length() > 4096)

            // 5. Obsidian Graphite — Single camera focus view
            obsidianSentry.findViewById<View>(R.id.btnCamModeFront).performClick()
            renderAndSave(obsidianSentry, 1280, 720, "sentry_obsidian_focus.png")
            assertTrue(File(outDir, "sentry_obsidian_focus.png").length() > 4096)

            // Confirm live GPU view, mic toggle, scale toggle, telemetry HUD, D->P switch, and delete-all controls
            assertTrue(oceanSentry.findViewById<View>(R.id.avmLivePreview) != null)
            assertTrue(oceanSentry.findViewById<View>(R.id.tvClipPlayer) != null)
            assertTrue(oceanSentry.findViewById<View>(R.id.btnMicToggle).isEnabled)
            assertTrue(oceanSentry.findViewById<View>(R.id.btnScaleMode).isEnabled)
            assertTrue(oceanSentry.findViewById<View>(R.id.switchDashcamAudio).isEnabled)
            assertTrue(oceanSentry.findViewById<View>(R.id.switchDashcamLoop).isEnabled)
            assertTrue(oceanSentry.findViewById<View>(R.id.btnSentrySaveEvent).isEnabled)
            assertTrue(oceanSentry.findViewById<View>(R.id.btnDeleteAllClipsLive).isEnabled)
            assertTrue(oceanSentry.findViewById<View>(R.id.btnDeleteAllClipsLibrary).isEnabled)
            val hudText = obsidianSentry.findViewById<TextView>(R.id.tvTelemetryHud).text.toString()
            assertTrue("Expected GAS/EV/BAT in live telemetry HUD, got: $hudText", hudText.contains("GAS:") && hudText.contains("EV:") && hudText.contains("BAT:"))
            assertTrue(
                oceanSentry.findViewById<TextView>(R.id.tvGearUnrestrictedBadge).text.toString()
                    .contains("Livre em qualquer marcha")
            )
        } finally {
            loopClip.delete()
            sentryClip.delete()
        }
    }

    private fun renderAndSave(activity: Activity, width: Int, height: Int, filename: String) {
        val root = activity.findViewById<View>(android.R.id.content)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        root.measure(widthSpec, heightSpec)
        root.layout(0, 0, width, height)

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        root.draw(canvas)

        val file = File(outDir, filename)
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }
}
