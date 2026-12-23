package br.com.songplus.companion

import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.data.AppPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
class DashcamCaptureTest {

    @Test
    fun sizeSelectionPrefers720pAndLightweightAnalysis() {
        val video = DashcamSentryManager.pickBestVideoSize(
            listOf(3840 to 2160, 1920 to 1080, 1280 to 720, 640 to 480)
        )
        assertEquals(1280 to 720, video)

        val fallback = DashcamSentryManager.pickBestVideoSize(listOf(800 to 600, 640 to 480))
        assertEquals(800 to 600, fallback)

        val analysis = DashcamSentryManager.pickBestAnalysisSize(
            listOf(1280 to 720, 640 to 480, 320 to 240, 160 to 120)
        )
        assertEquals(320 to 240, analysis)
    }

    @Test
    fun promoteDeleteAndPathTraversalProtectionWorkSafely() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)
        val tempDir: File = createTempDirectory("dashcam_test").toFile()
        try {
            val mgr = DashcamSentryManager(ctx, prefs, tempDir)
            val loopFile = mgr.createClip(isSentry = false, label = "c0", payloadBytes = ByteArray(2048) { 7 })
            assertEquals(loopFile.name, mgr.latestLoopClip()?.name)

            val promoted = mgr.promoteClipToSentry(loopFile, label = "manual")
            assertNotNull(promoted)
            assertTrue(promoted!!.name.startsWith("SENTRY_"))
            assertEquals(2048L, promoted.length())

            // Safe lookup finds both loop & sentry clips and blocks traversal attempts
            assertNotNull(mgr.findClipFileByName(loopFile.name))
            assertNotNull(mgr.findClipFileByName(promoted.name))
            assertNull(mgr.findClipFileByName("../index.json"))
            assertNull(mgr.findClipFileByName("loop/../../secret"))

            // Deleting outside baseDir is refused
            val outsideFile = File.createTempFile("outside", ".mp4")
            try {
                assertFalse(mgr.deleteClip(outsideFile.absolutePath))
                assertTrue(outsideFile.exists())
            } finally {
                outsideFile.delete()
            }

            // Pruning removes oldest loop clips before touching protected sentry clips
            val extraLoop = mgr.createClip(isSentry = false, label = "c1", payloadBytes = ByteArray(2048) { 9 })
            loopFile.setLastModified(1_000L)
            extraLoop.setLastModified(2_000L)
            promoted.setLastModified(500L)

            val deleted = mgr.pruneOldClipsBytes(4096L)
            assertEquals(1, deleted)
            assertFalse(loopFile.exists())
            assertTrue(promoted.exists())
            assertTrue(extraLoop.exists())

            assertTrue(mgr.deleteClip(promoted.absolutePath))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
