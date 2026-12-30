package br.com.songplus.mobile

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import br.com.songplus.mobile.ui.MobileMainActivity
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
@Config(sdk = [34], qualifiers = "w412dp-h915dp-port-xxhdpi")
class MobileScreenshotRenderTest {

    private val outDir = File("build/test-screenshots").apply { mkdirs() }

    @Test
    fun renderAllFiveMobileTabs() {
        val activity = Robolectric.buildActivity(MobileMainActivity::class.java).setup().get()

        renderAndSave(activity, 1080, 2340, "mobile_tab_home.png")

        activity.selectTab(R.id.nav_battery)
        renderAndSave(activity, 1080, 2340, "mobile_tab_battery.png")

        activity.selectTab(R.id.nav_cameras)
        renderAndSave(activity, 1080, 2340, "mobile_tab_cameras.png")

        activity.selectTab(R.id.nav_controls)
        renderAndSave(activity, 1080, 2340, "mobile_tab_controls.png")

        activity.selectTab(R.id.nav_options)
        renderAndSave(activity, 1080, 2340, "mobile_tab_options.png")

        listOf(
            "mobile_tab_home.png",
            "mobile_tab_battery.png",
            "mobile_tab_cameras.png",
            "mobile_tab_controls.png",
            "mobile_tab_options.png"
        ).forEach { name ->
            assertTrue("$name missing or tiny", File(outDir, name).length() > 4096)
        }
    }

    @Test
    fun renderClipPlayerScreen() {
        val intent = android.content.Intent().apply {
            putExtra(br.com.songplus.mobile.ui.ClipPlayerActivity.EXTRA_CLIP_NAME, "SENTRY_20261230_184512.mp4")
            putExtra(br.com.songplus.mobile.ui.ClipPlayerActivity.EXTRA_CLIP_PATH, "/nonexistent/clip.mp4")
        }
        val player = Robolectric.buildActivity(br.com.songplus.mobile.ui.ClipPlayerActivity::class.java, intent)
            .setup()
            .get()
        renderAndSave(player, 1080, 2340, "mobile_clip_player.png")
        assertTrue("mobile_clip_player.png missing or tiny", File(outDir, "mobile_clip_player.png").length() > 4096)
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
