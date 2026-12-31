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

    @Test
    fun deleteAllClipsRemovesBothLoopAndProtectedFilesAndReportsFreedBytes() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)
        val tempDir: File = createTempDirectory("dashcam_delete_all").toFile()
        try {
            val mgr = DashcamSentryManager(ctx, prefs, tempDir)
            mgr.createClip(isSentry = false, label = "loop1", payloadBytes = ByteArray(1024) { 1 })
            mgr.createClip(isSentry = false, label = "loop2", payloadBytes = ByteArray(2048) { 2 })
            mgr.createClip(isSentry = true, label = "saved1", payloadBytes = ByteArray(4096) { 3 })
            assertEquals(3, mgr.listClips().size)
            assertEquals(7168L, mgr.totalStorageBytes())

            val (deletedCount, freedBytes) = mgr.deleteAllClips()
            assertEquals(3, deletedCount)
            assertEquals(7168L, freedBytes)
            assertTrue(mgr.listClips().isEmpty())
            assertEquals(0L, mgr.totalStorageBytes())

            // Deleting again on empty directories is a safe no-op
            assertEquals(0 to 0L, mgr.deleteAllClips())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun drivingLoopGateStartsOnDriveKeepsThroughManeuversAndStopsOnPark() {
        val gate = br.com.songplus.companion.camera.DrivingLoopGate(initialGear = "P")
        assertFalse(gate.isDrivingSessionActive)
        assertFalse(gate.shouldRecord(dashcamLoopEnabled = true))

        // Shifting P -> R (backing out) stays idle until D
        assertFalse(gate.onGear("R"))
        assertFalse(gate.isDrivingSessionActive)
        assertFalse(gate.shouldRecord(dashcamLoopEnabled = true))

        // Shifting into D starts driving recording session
        assertTrue(gate.onGear("D"))
        assertTrue(gate.isDrivingSessionActive)
        assertTrue(gate.shouldRecord(dashcamLoopEnabled = true))
        assertFalse(gate.shouldRecord(dashcamLoopEnabled = false))

        // Mid-drive N / R preserves driving session until P
        assertFalse(gate.onGear("N"))
        assertTrue(gate.isDrivingSessionActive)
        assertFalse(gate.onGear("R"))
        assertTrue(gate.isDrivingSessionActive)
        assertFalse(gate.onGear("D"))
        assertTrue(gate.isDrivingSessionActive)

        // Unknown/blank gear inputs are ignored without interrupting recording
        assertFalse(gate.onGear(""))
        assertFalse(gate.onGear("?"))
        assertTrue(gate.isDrivingSessionActive)

        // Shifting into P ends driving recording session
        assertTrue(gate.onGear("P"))
        assertFalse(gate.isDrivingSessionActive)
        assertFalse(gate.shouldRecord(dashcamLoopEnabled = true))
        assertFalse(gate.onGear("P"))
    }

    @Test
    fun engineRetiresSentryModeAndArmsLoopUntilDriveGear() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)
        val tempDir: File = createTempDirectory("dashcam_engine_test").toFile()
        try {
            prefs.sentryEnabled = true
            prefs.dashcamEnabled = true
            var currentGear = "P"
            val mgr = DashcamSentryManager(ctx, prefs, tempDir)
            val engine = br.com.songplus.companion.camera.DashcamCaptureEngine(
                context = ctx,
                prefs = prefs,
                manager = mgr,
                getCurrentGear = { currentGear }
            )

            val (okPark, msgPark) = engine.syncFromPrefs()
            assertTrue(okPark)
            assertFalse("Sentry mode should be cleared and disabled", prefs.sentryEnabled)
            assertFalse(engine.isSentryMonitoring.value)
            assertFalse(engine.isRecording.value)
            assertFalse(engine.isDrivingSessionActive)
            assertTrue("Expected armed-for-D message, got: $msgPark", msgPark.contains("D"))

            // Shifting to D marks driving session active; shifting back to P stops cleanly
            currentGear = "D"
            engine.onGearChanged("D")
            assertTrue(engine.isDrivingSessionActive)

            currentGear = "P"
            val (_, msgStop) = engine.onGearChanged("P")
            assertFalse(engine.isDrivingSessionActive)
            assertFalse(engine.isRecording.value)
            assertTrue("Expected Park stop status, got: $msgStop", msgStop.contains("P"))

            // deleteAllClipsSafely clears stored clips cleanly
            mgr.createClip(isSentry = false, label = "trip", payloadBytes = ByteArray(512) { 4 })
            val (deleted, freed) = engine.deleteAllClipsSafely()
            assertEquals(1, deleted)
            assertEquals(512L, freed)
            assertTrue(mgr.listClips().isEmpty())
            engine.release()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun avmCameraUsesNative30FpsAndGeometryRespectsExplicitStrip() {
        assertEquals(30, br.com.songplus.companion.camera.AvmCameraBackend.TARGET_PREVIEW_FPS)
        assertEquals(25, br.com.songplus.companion.camera.AvmCameraBackend.FALLBACK_FPS)

        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)
        val mgr = DashcamSentryManager(ctx, prefs)
        val pipeline = br.com.songplus.companion.camera.AvmRecordingPipeline(
            prefs = prefs,
            manager = mgr,
            callbacks = object : br.com.songplus.companion.camera.AvmRecordingPipeline.Callbacks {
                override fun onStatus(message: String) {}
                override fun onRecording(recording: Boolean) {}
                override fun onSnapshot(jpeg: ByteArray, timestampMs: Long, cameraId: String) {}
            }
        )

        val g5120 = pipeline.geometryOf(5120 * 960 * 3 / 2, 1280, 960)
        assertEquals(br.com.songplus.companion.camera.AvmRecordingPipeline.Geometry(5120, 960, 4), g5120)

        val gExplicit = pipeline.geometryOf(5120 * 1080 * 3 / 2, 5120, 1080)
        assertEquals(br.com.songplus.companion.camera.AvmRecordingPipeline.Geometry(5120, 1080, 4), gExplicit)

        val gSingle = pipeline.geometryOf(1280 * 960 * 3 / 2, 1280, 960)
        assertEquals(br.com.songplus.companion.camera.AvmRecordingPipeline.Geometry(1280, 960, 1), gSingle)
    }

    @Test
    fun dewarpAndFitCenterPreventMagnifierCropAndStayInBounds() {
        val srcAspect = 1280f / 960f // 4:3 BYD AVM camera

        // Center pixel stays fixed across all lens presets
        for (mode in br.com.songplus.companion.camera.AvmLivePreviewView.LensMode.values()) {
            val (u, v) = br.com.songplus.companion.camera.AvmLivePreviewView.computeDewarpUv(0.5f, 0.5f, srcAspect, mode.k1)
            assertEquals(0.5f, u, 1e-5f)
            assertEquals(0.5f, v, 1e-5f)

            // Corners remain strictly within [0, 1] so strip sampling never bleeds into neighbors
            val (cu, cv) = br.com.songplus.companion.camera.AvmLivePreviewView.computeDewarpUv(1.0f, 0.0f, srcAspect, mode.k1)
            assertTrue("Expected u in [0,1] for ${mode.name}, got $cu", cu in 0f..1f)
            assertTrue("Expected v in [0,1] for ${mode.name}, got $cv", cv in 0f..1f)
        }

        // Negative k1 pulls fisheye corner inward relative to ORIGINAL (removes "lupa" bulge)
        val (origU, origV) = br.com.songplus.companion.camera.AvmLivePreviewView.computeDewarpUv(1.0f, 0.0f, srcAspect, 0f)
        val (normU, normV) = br.com.songplus.companion.camera.AvmLivePreviewView.computeDewarpUv(1.0f, 0.0f, srcAspect, -0.22f)
        val (linU, linV) = br.com.songplus.companion.camera.AvmLivePreviewView.computeDewarpUv(1.0f, 0.0f, srcAspect, -0.36f)
        assertTrue(normU < origU && linU < normU)
        assertTrue(normV > origV && linV > normV)

        // fitCenter preserves 4:3 camera inside a wider 16:9 tile without vertical cropping
        val rect = br.com.songplus.companion.camera.AvmLivePreviewView.fitCenterRect(-1f, -1f, 1f, 1f, srcAspect, 16f / 9f)
        assertEquals(-1f, rect[1], 1e-5f)
        assertEquals(1f, rect[3], 1e-5f)
        assertEquals(srcAspect / (16f / 9f), (rect[2] - rect[0]) / 2f, 1e-4f)

        // AppPrefs persists lens mode and cycles cleanly
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)
        assertEquals("NORMAL", prefs.avmLensMode)
        assertEquals(br.com.songplus.companion.camera.AvmLivePreviewView.LensMode.LINEAR,
            br.com.songplus.companion.camera.AvmLivePreviewView.LensMode.NORMAL.next())
        assertEquals(br.com.songplus.companion.camera.AvmLivePreviewView.LensMode.ORIGINAL,
            br.com.songplus.companion.camera.AvmLivePreviewView.LensMode.LINEAR.next())
        assertEquals(br.com.songplus.companion.camera.AvmLivePreviewView.LensMode.NORMAL,
            br.com.songplus.companion.camera.AvmLivePreviewView.LensMode.ORIGINAL.next())
    }

    @Test
    fun pruneOldClipsBytesPreservesExcludedFreshTripWhilePruningOlderLoops() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)
        val tempDir: File = createTempDirectory("dashcam_prune_exclude_test").toFile()
        try {
            val mgr = DashcamSentryManager(ctx, prefs, tempDir)
            val oldTrip1 = mgr.createClip(isSentry = false, label = "trip1", payloadBytes = ByteArray(2048) { 1 })
            val oldTrip2 = mgr.createClip(isSentry = false, label = "trip2", payloadBytes = ByteArray(2048) { 2 })
            val freshTrip = mgr.createClip(isSentry = false, label = "trip3", payloadBytes = ByteArray(3072) { 3 })
            val protectedClip = mgr.createClip(isSentry = true, label = "saved", payloadBytes = ByteArray(2048) { 4 })

            oldTrip1.setLastModified(1_000L)
            oldTrip2.setLastModified(2_000L)
            freshTrip.setLastModified(3_000L)
            protectedClip.setLastModified(500L)

            // Total is 9216 bytes > 4096 bytes. Even though freshTrip + protectedClip = 5120 > 4096,
            // excluding freshTrip deletes oldTrip1 & oldTrip2 without deleting the just-finished trip.
            val deleted = mgr.pruneOldClipsBytes(
                maxBytes = 4096L,
                excludePaths = setOf(freshTrip.absolutePath)
            )
            assertEquals(2, deleted)
            assertFalse(oldTrip1.exists())
            assertFalse(oldTrip2.exists())
            assertTrue(freshTrip.exists())
            assertTrue(protectedClip.exists())

            // ClipItem formats >= 1 GiB full-trip recordings cleanly in GB
            val bigTripItem = br.com.songplus.companion.camera.ClipItem(
                name = "LOOP_trip.mp4",
                path = freshTrip.absolutePath,
                sizeBytes = 2L * 1024L * 1024L * 1024L,
                timestampMs = 3_000L,
                isSentry = false
            )
            assertTrue("Expected GB format, got: ${bigTripItem.formattedSize()}", bigTripItem.formattedSize().endsWith(" GB"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun continuousTripRotationIgnoresElapsedMinutesAndEnforcesSafeFileSizeLimit() {
        val maxLimit = br.com.songplus.companion.camera.AvmRecordingPipeline.computeEffectiveMaxFileBytes(
            maxStorageMb = 4096,
            freeDiskBytes = 10L * 1024L * 1024L * 1024L
        )
        assertEquals(br.com.songplus.companion.camera.AvmMp4Writer.SAFE_MP4_MAX_FILE_BYTES, maxLimit)

        // Even after 4 hours of driving, no split occurs while under maxLimit and resolution is stable.
        assertFalse(
            br.com.songplus.companion.camera.AvmRecordingPipeline.shouldRotateWriter(
                isProtected = false,
                dimChanged = false,
                elapsedMs = 4L * 60L * 60L * 1000L,
                protectedMaxMs = 30_000L,
                currentFileBytes = 1_500L * 1024L * 1024L,
                maxFileBytes = maxLimit
            )
        )
        // Hitting maxLimit rotates seamlessly to continue the trip in part #2.
        assertTrue(
            br.com.songplus.companion.camera.AvmRecordingPipeline.shouldRotateWriter(
                isProtected = false,
                dimChanged = false,
                elapsedMs = 2L * 60L * 60L * 1000L,
                protectedMaxMs = 30_000L,
                currentFileBytes = maxLimit,
                maxFileBytes = maxLimit
            )
        )
    }
}
