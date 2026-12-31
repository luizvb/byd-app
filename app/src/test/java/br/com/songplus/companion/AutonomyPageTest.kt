package br.com.songplus.companion

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.AutonomyHistoryRepository
import br.com.songplus.companion.data.AutonomySample
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.TripRecord
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.ui.HmiNavigator
import br.com.songplus.companion.ui.RouteMapActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [29], qualifiers = "w1280dp-h720dp-land-mdpi")
class AutonomyPageTest {

    private val outDir = File("build/test-screenshots").apply { mkdirs() }

    private fun autonomyIntent() = Intent(
        ApplicationProvider.getApplicationContext<android.content.Context>(),
        RouteMapActivity::class.java
    ).putExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY, true)

    @Test
    fun clickingConsumoWidgetOpensUnifiedMapAndAutonomyScreen() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)

        // Default Ocean Spatial theme autonomy card
        prefs.cockpitTheme = br.com.songplus.companion.data.CockpitTheme.OCEAN_SPATIAL.key
        val oceanLauncher = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        assertTrue(!oceanLauncher.findViewById<View>(R.id.cardOceanAutonomy).isClickable)
        oceanLauncher.findViewById<View>(R.id.oceanAutonomyKpiTap).performClick()
        val oceanIntent = shadowOf(oceanLauncher).nextStartedActivity
        assertEquals(RouteMapActivity::class.java.name, oceanIntent?.component?.className)
        assertTrue(oceanIntent?.getBooleanExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY, false) == true)

        // Secondary Obsidian Detailed theme autonomy cards
        prefs.cockpitTheme = br.com.songplus.companion.data.CockpitTheme.OBSIDIAN_DETAILED.key
        val controller = Robolectric.buildActivity(LauncherActivity::class.java).setup()
        val launcher = controller.get()

        launcher.findViewById<View>(R.id.cardConsumption).performClick()
        val started = shadowOf(launcher).nextStartedActivity
        assertEquals(RouteMapActivity::class.java.name, started?.component?.className)

        launcher.findViewById<View>(R.id.cardAutonomyHero).performClick()
        val startedHero = shadowOf(launcher).nextStartedActivity
        assertEquals(RouteMapActivity::class.java.name, startedHero?.component?.className)

        launcher.findViewById<View>(R.id.btnOpenAutonomyCenter).performClick()
        val startedBtn = shadowOf(launcher).nextStartedActivity
        assertEquals(RouteMapActivity::class.java.name, startedBtn?.component?.className)
    }

    @Test
    fun renderAutonomyStudioScreenshotsAndVerifyInteractions() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. Default launch (clean session fallback)
        val emptyCtrl = Robolectric.buildActivity(RouteMapActivity::class.java, autonomyIntent()).setup()
        val emptyActivity = emptyCtrl.get()
        renderAndSave(emptyActivity, 1280, 720, "autonomy_page_empty.png")
        assertTrue(File(outDir, "autonomy_page_empty.png").length() > 4096)

        // Seed realistic autonomy samples, trips and AC charge session
        val prefs = AppPrefs(ctx)
        val tripRepo = TripAndBatteryRepository(ctx, prefs)
        val autoRepo = AutonomyHistoryRepository(ctx)
        val now = System.currentTimeMillis()
        val series = listOf(
            Triple(62, 74, 18.8f),
            Triple(56, 67, 19.4f),
            Triple(49, 58, 20.6f),
            Triple(42, 49, 21.1f),
            Triple(35, 41, 19.9f),
            Triple(28, 33, 18.7f),
            Triple(78, 92, 20.3f),
            Triple(71, 84, 21.8f),
            Triple(64, 76, 22.4f),
            Triple(58, 68, 21.5f)
        )
        series.forEachIndexed { idx, (soc, evKm, kmL) ->
            val ts = now - ((series.size - 1 - idx) * 4L * 3600_000L)
            autoRepo.recordSample(
                AutonomySample(
                    timestampMs = ts,
                    socPercent = soc,
                    socExactPercent = soc + 0.4f,
                    evRangeKm = evKm,
                    fuelRangeKm = 820 - idx * 14,
                    fuelPercent = (90 - idx * 2).coerceIn(20, 98),
                    totalRangeKm = evKm + (820 - idx * 14),
                    battery12vVolts = 13.5f + (idx % 3) * 0.1f,
                    powerKw = if (idx % 2 == 0) 12.4f else -4.2f,
                    instantKmPerL = kmL,
                    avg50KmPerL = kmL - 0.3f,
                    consumptionKwhPer100 = 13.4f + (idx % 4) * 0.5f,
                    outsideTempC = 27 + (idx % 4),
                    gear = if (idx == series.lastIndex) "P" else "D",
                    isCharging = false,
                    chargingPowerKw = 0f,
                    evHevMode = if (soc > 50) "EV" else "HEV",
                    driveMode = "Eco"
                )
            )
        }

        tripRepo.logTrip(
            distanceKm = 42.6f,
            durationMin = 54,
            electricKwh = 3.2f,
            fuelLiters = 1.92f,
            source = TripRecord.SOURCE_AUTO_GEAR,
            startedAtMs = now - 5L * 3600_000L,
            endedAtMs = now - 4L * 3600_000L,
            startSocPercent = 72,
            endSocPercent = 58,
            startEvRangeKm = 84,
            endEvRangeKm = 68,
            startTotalRangeKm = 890,
            endTotalRangeKm = 842,
            driveMode = "Eco",
            evHevMode = "HEV"
        )
        tripRepo.logTrip(
            distanceKm = 18.4f,
            durationMin = 28,
            electricKwh = 2.6f,
            fuelLiters = 0f,
            source = TripRecord.SOURCE_AUTO_GEAR,
            startedAtMs = now - 26L * 3600_000L,
            endedAtMs = now - 25L * 3600_000L,
            driveMode = "Eco",
            evHevMode = "EV"
        )
        tripRepo.logCharge(type = "AC", startSoc = 28, endSoc = 95, kwhAdded = 12.1f)

        // 2. Populated Autonomy Studio (km/L + Atividade)
        val ctrl = Robolectric.buildActivity(RouteMapActivity::class.java, autonomyIntent()).setup()
        val activity = ctrl.get()
        renderAndSave(activity, 1280, 720, "autonomy_page_activity_data.png")
        assertTrue(File(outDir, "autonomy_page_activity_data.png").length() > 4096)

        // 3. Projeção & Custo tab + EV km chart metric
        activity.findViewById<TextView>(R.id.tabSideProjection).performClick()
        activity.findViewById<TextView>(R.id.chipMetricEv).performClick()
        renderAndSave(activity, 1280, 720, "autonomy_page_projection.png")
        assertTrue(File(outDir, "autonomy_page_projection.png").length() > 4096)

        // 4. Verify unit toggle flips km/L -> L/100
        val nowBefore = activity.findViewById<TextView>(R.id.tvKpiNowValue).text.toString()
        assertTrue("Expected km/L initially, got: $nowBefore", nowBefore.contains("km/L"))
        activity.findViewById<TextView>(R.id.btnAutonomyUnitToggle).performClick()
        val nowAfter = activity.findViewById<TextView>(R.id.tvKpiNowValue).text.toString()
        assertTrue("Expected L/100 after toggle, got: $nowAfter", nowAfter.contains("L/100"))

        // 5. Secondary Obsidian Detailed Autonomy Studio
        prefs.cockpitTheme = br.com.songplus.companion.data.CockpitTheme.OBSIDIAN_DETAILED.key
        prefs.showKmPerLiter = true
        val obsidianAutonomy = Robolectric.buildActivity(RouteMapActivity::class.java, autonomyIntent()).setup().get()
        renderAndSave(obsidianAutonomy, 1280, 720, "autonomy_page_obsidian.png")
        assertTrue(File(outDir, "autonomy_page_obsidian.png").length() > 4096)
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
