package br.com.songplus.companion

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.ui.MainActivity
import br.com.songplus.companion.ui.RouteMapActivity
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
        val prefs = AppPrefs(ApplicationProvider.getApplicationContext())

        // 0. Default Ocean Translúcido spatial cockpit (Parked P + Road Mode D)
        prefs.cockpitTheme = CockpitTheme.OCEAN_SPATIAL.key
        val oceanActivity = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        renderAndSave(oceanActivity, 1280, 720, "launcher_ocean_default.png")
        assertTrue("launcher_ocean_default.png missing or tiny", File(outDir, "launcher_ocean_default.png").length() > 4096)

        oceanActivity.findViewById<View>(R.id.btnOceanParkedGearStatus).performClick()
        renderAndSave(oceanActivity, 1280, 720, "launcher_ocean_road_d.png")
        assertTrue("launcher_ocean_road_d.png missing or tiny", File(outDir, "launcher_ocean_road_d.png").length() > 4096)

        // Switch to secondary Obsidian Detailed theme for legacy/detailed views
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
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup()
        val activity = controller.get()

        renderAndSave(activity, 1280, 720, "settings_v2_panel.png")
        assertTrue(File(outDir, "settings_v2_panel.png").length() > 4096)

        activity.findViewById<TextView>(R.id.tabConfigDriving).performClick()
        renderAndSave(activity, 1280, 720, "settings_v2_driving_split.png")
        assertTrue(File(outDir, "settings_v2_driving_split.png").length() > 4096)
    }

    @Test
    fun renderRouteMapV2() {
        val controller = Robolectric.buildActivity(RouteMapActivity::class.java, Intent()).setup()
        val activity = controller.get()

        renderAndSave(activity, 1280, 720, "route_map_v2.png")
        assertTrue(File(outDir, "route_map_v2.png").length() > 4096)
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
