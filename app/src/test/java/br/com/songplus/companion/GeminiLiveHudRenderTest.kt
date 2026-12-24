package br.com.songplus.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.LayoutInflater
import android.view.View
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.ai.GeminiLiveState
import br.com.songplus.companion.databinding.DialogGeminiLiveBinding
import br.com.songplus.companion.mcp.McpAuditEntry
import br.com.songplus.companion.ui.GeminiLiveDialog
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [29], qualifiers = "w1280dp-h720dp-land-mdpi")
class GeminiLiveHudRenderTest {

    private val outDir = File("build/test-screenshots").apply { mkdirs() }

    @Test
    fun renderHorizonteAcusticoListeningAndSpeaking() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sampleChips = listOf(
            McpAuditEntry(
                timestampMs = 1L,
                source = "gemini_live",
                toolName = "vehicle_get_autonomy",
                argumentsSummary = "{}",
                success = true,
                resultSummary = "Autonomia 887 km",
                durationMs = 42L
            ),
            McpAuditEntry(
                timestampMs = 2L,
                source = "gemini_live",
                toolName = "windows_control",
                argumentsSummary = "{\"mode\":\"vent\"}",
                success = true,
                resultSummary = "Vidros 15% (Fresta)",
                durationMs = 128L
            )
        )

        val listenBinding = DialogGeminiLiveBinding.inflate(LayoutInflater.from(ctx))
        GeminiLiveDialog.bindVisualPreview(
            binding = listenBinding,
            state = GeminiLiveState.Listening,
            heroCaption = "“Você tem 887 km de autonomia combinada e os 4 vidros estão em fresta de 15%.”",
            userCaption = "Você: “Verifica a autonomia e deixa os vidros em fresta.”",
            driverName = "Luiz e Gabi",
            clockTemp = "21:09 · 31°C",
            chips = sampleChips,
            totalToolsCount = 16
        )
        renderView(listenBinding.root, 1280, 720, "gemini_live_hud_listening.png")

        val speakBinding = DialogGeminiLiveBinding.inflate(LayoutInflater.from(ctx))
        GeminiLiveDialog.bindVisualPreview(
            binding = speakBinding,
            state = GeminiLiveState.Speaking,
            heroCaption = "“Você tem 887 km de autonomia combinada e os 4 vidros estão em fresta de 15%.”",
            userCaption = "Você: “Verifica a autonomia e deixa os vidros em fresta.”",
            driverName = "Luiz e Gabi",
            clockTemp = "21:09 · 31°C",
            chips = sampleChips,
            totalToolsCount = 16
        )
        renderView(speakBinding.root, 1280, 720, "gemini_live_hud_speaking.png")

        assertTrue(File(outDir, "gemini_live_hud_listening.png").length() > 16_384)
        assertTrue(File(outDir, "gemini_live_hud_speaking.png").length() > 16_384)
    }

    private fun renderView(view: View, width: Int, height: Int, fileName: String) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        view.draw(canvas)
        FileOutputStream(File(outDir, fileName)).use { fos ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
        }
        bmp.recycle()
    }
}
