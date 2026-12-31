package br.com.songplus.companion

import android.media.MediaFormat
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.camera.AvmMp4Writer
import br.com.songplus.companion.camera.AvmRecordingPipeline
import br.com.songplus.companion.camera.DashcamCaptureEngine
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.camera.MicAudioRecorder
import br.com.songplus.companion.camera.Mp4Validator
import br.com.songplus.companion.camera.RecordingOverlayRenderer
import br.com.songplus.companion.camera.RecordingTelemetry
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
class DashcamVideoCoreTest {

    private fun box(type: String, payload: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(8 + payload.size)
        val dos = DataOutputStream(baos)
        dos.writeInt(8 + payload.size)
        dos.write(type.toByteArray(Charsets.ISO_8859_1))
        dos.write(payload)
        return baos.toByteArray()
    }

    private fun buildMvhdV0(timescale: Int, duration: Int): ByteArray {
        val baos = ByteArrayOutputStream(100)
        val dos = DataOutputStream(baos)
        dos.writeInt(0) // version + flags
        dos.writeInt(0) // creation_time
        dos.writeInt(0) // modification_time
        dos.writeInt(timescale)
        dos.writeInt(duration)
        dos.write(ByteArray(80)) // remaining fields
        return box("mvhd", baos.toByteArray())
    }

    private fun buildTrak(handlerType: String): ByteArray {
        val hdlrPayload = ByteArrayOutputStream().apply {
            val dos = DataOutputStream(this)
            dos.writeInt(0) // version + flags
            dos.writeInt(0) // pre_defined
            dos.write(handlerType.toByteArray(Charsets.ISO_8859_1))
            dos.write(ByteArray(12)) // reserved
        }.toByteArray()
        val mdia = box("mdia", box("hdlr", hdlrPayload))
        return box("trak", mdia)
    }

    private fun buildSyntheticMp4(
        includeFtyp: Boolean = true,
        includeMoov: Boolean = true,
        mdatBytes: Int = 256,
        handlers: List<String> = listOf("vide"),
        durationMs: Long = 5_000L
    ): ByteArray {
        val out = ByteArrayOutputStream()
        if (includeFtyp) {
            val ftypPayload = "isom\u0000\u0000\u0002\u0000isomavc1mp41".toByteArray(Charsets.ISO_8859_1)
            out.write(box("ftyp", ftypPayload))
        }
        if (mdatBytes > 0) {
            out.write(box("mdat", ByteArray(mdatBytes) { 0x55 }))
        }
        if (includeMoov) {
            val moovPayload = ByteArrayOutputStream()
            moovPayload.write(buildMvhdV0(timescale = 1000, duration = durationMs.toInt()))
            handlers.forEach { moovPayload.write(buildTrak(it)) }
            out.write(box("moov", moovPayload.toByteArray()))
        }
        return out.toByteArray()
    }

    @Test
    fun mp4ValidatorDetectsValidVideoAudioAndRejectsCorruptFiles() {
        val dir = createTempDirectory("mp4_val_test").toFile()
        try {
            val videoOnly = File(dir, "video.mp4").apply {
                writeBytes(buildSyntheticMp4(handlers = listOf("vide"), durationMs = 12_340L))
            }
            val infoV = Mp4Validator.inspect(videoOnly)
            assertTrue(infoV.isValid)
            assertTrue(infoV.hasFtyp && infoV.hasMoov && infoV.hasMdat && infoV.hasVideo)
            assertFalse(infoV.hasAudio)
            assertEquals(12_340L, infoV.durationMs)
            assertTrue(Mp4Validator.isPlayableMp4(videoOnly))

            val avFile = File(dir, "av.mp4").apply {
                writeBytes(buildSyntheticMp4(handlers = listOf("vide", "soun"), durationMs = 7_500L))
            }
            val infoAv = Mp4Validator.inspect(avFile)
            assertTrue(infoAv.isValid)
            assertTrue(infoAv.hasVideo && infoAv.hasAudio)
            assertEquals(7_500L, infoAv.durationMs)

            // Missing moov (crashed recording)
            val noMoov = File(dir, "nomoov.mp4").apply {
                writeBytes(buildSyntheticMp4(includeMoov = false))
            }
            assertFalse(Mp4Validator.inspect(noMoov).isValid)
            assertFalse(Mp4Validator.isPlayableMp4(noMoov))

            // Missing ftyp
            val noFtyp = File(dir, "noftyp.mp4").apply {
                writeBytes(buildSyntheticMp4(includeFtyp = false))
            }
            assertFalse(Mp4Validator.inspect(noFtyp).isValid)

            // Empty mdat
            val noMdat = File(dir, "nomdat.mp4").apply {
                writeBytes(buildSyntheticMp4(mdatBytes = 0))
            }
            assertFalse(Mp4Validator.inspect(noMdat).isValid)

            // Empty moov (no trak/hdlr boxes)
            val emptyMoov = File(dir, "emptymoov.mp4").apply {
                writeBytes(buildSyntheticMp4(handlers = emptyList()))
            }
            assertFalse(Mp4Validator.inspect(emptyMoov).isValid)
            assertFalse(Mp4Validator.isPlayableMp4(emptyMoov))

            // Temp extension never treated as playable
            val tmpValid = File(dir, "clip.mp4.tmp").apply {
                writeBytes(buildSyntheticMp4(handlers = listOf("vide")))
            }
            assertFalse(Mp4Validator.isPlayableMp4(tmpValid))

            // Atomic commit succeeds for valid temp and deletes invalid temp
            val finalGood = File(dir, "committed.mp4")
            assertTrue(Mp4Validator.commitTempFile(tmpValid, finalGood))
            assertFalse(tmpValid.exists())
            assertTrue(finalGood.isFile)
            assertTrue(Mp4Validator.isPlayableMp4(finalGood))

            val badTmp = File(dir, "bad.mp4.tmp").apply { writeBytes(ByteArray(300) { 1 }) }
            val finalBad = File(dir, "bad.mp4")
            assertFalse(Mp4Validator.commitTempFile(badTmp, finalBad))
            assertFalse(badTmp.exists())
            assertFalse(finalBad.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun managerFiltersTempZeroByteAndPopulatesMp4Metadata() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)
        val dir = createTempDirectory("mgr_hardening").toFile()
        try {
            val mgr = DashcamSentryManager(ctx, prefs, dir)
            val validAv = mgr.createClip(
                isSentry = true,
                label = "ok_av",
                payloadBytes = buildSyntheticMp4(handlers = listOf("vide", "soun"), durationMs = 4_200L)
            )
            val legacyDummy = mgr.createClip(
                isSentry = false,
                label = "dummy",
                payloadBytes = ByteArray(256) { 9 }
            )
            val emptyMp4 = mgr.createClip(isSentry = false, label = "empty", payloadBytes = ByteArray(0)).apply {
                writeBytes(ByteArray(0))
            }
            assertTrue(emptyMp4.isFile)
            assertEquals(0L, emptyMp4.length())
            val loopDir = File(dir, "loop")
            val staleTmp = File(loopDir, "LOOP_old.mp4.tmp").apply {
                writeBytes(buildSyntheticMp4())
                setLastModified(System.currentTimeMillis() - 2 * 3_600_000L)
            }
            val freshTmp = File(loopDir, "LOOP_active.mp4.tmp").apply {
                writeBytes(buildSyntheticMp4())
                setLastModified(System.currentTimeMillis())
            }
            val nonMp4 = File(loopDir, "notes.txt").apply { writeText("ignore") }

            val allListed = mgr.listClips()
            assertEquals(2, allListed.size)
            val avItem = allListed.first { it.name == validAv.name }
            assertTrue(avItem.isValidMp4)
            assertTrue(avItem.hasAudio)
            assertEquals(4_200L, avItem.durationMs)
            assertTrue(avItem.toJson().getBoolean("isValidMp4"))
            assertTrue(avItem.toJson().getBoolean("hasAudio"))
            assertEquals(4_200L, avItem.toJson().getLong("durationMs"))

            val dummyItem = allListed.first { it.name == legacyDummy.name }
            assertFalse(dummyItem.isValidMp4)

            val playable = mgr.listPlayableClips()
            assertEquals(listOf(validAv.name), playable.map { it.name })

            assertNotNull(mgr.findClipFileByName(validAv.name))
            assertNull(mgr.findClipFileByName(emptyMp4.name))
            assertNull(mgr.findClipFileByName(staleTmp.name))
            assertNull(mgr.findClipFileByName(freshTmp.name))
            assertNull(mgr.findClipFileByName(nonMp4.name))
            assertNull(mgr.promoteClipToSentry(staleTmp, "bad"))

            val cleaned = mgr.cleanupStaleTempFiles()
            assertEquals(2, cleaned) // staleTmp + emptyMp4
            assertFalse(staleTmp.exists())
            assertFalse(emptyMp4.exists())
            assertTrue(freshTmp.exists())
            assertTrue(validAv.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun recordingOverlayFormatsTelemetryAndBurnsBottomStripOnly() {
        val ts = 1_798_656_312_000L // deterministic timestamp
        val snap = VehicleSnapshot(fuelRangeKm = 742, evRangeKm = 61, socPercent = 78)
        val t = RecordingOverlayRenderer.fromVehicleSnapshot(snap, timestampMs = ts, hasAudio = true)
        val formatted = RecordingOverlayRenderer.formatHudText(t)
        assertTrue("Expected GAS range in: $formatted", formatted.contains("GAS: 742 km"))
        assertTrue("Expected EV range in: $formatted", formatted.contains("EV: 61 km"))
        assertTrue("Expected BAT % in: $formatted", formatted.contains("BAT: 78%"))
        assertTrue("Expected MIC tag in: $formatted", formatted.contains("MIC"))

        val missing = RecordingOverlayRenderer.fromVehicleSnapshot(
            snapshot = null,
            timestampMs = ts,
            fallbackSocPercent = -1,
            hasAudio = false
        )
        val missingText = RecordingOverlayRenderer.formatHudText(missing)
        assertTrue("Expected missing GAS placeholder: $missingText", missingText.contains("GAS: -- km"))
        assertTrue("Expected missing EV placeholder: $missingText", missingText.contains("EV: -- km"))
        assertTrue("Expected missing BAT placeholder: $missingText", missingText.contains("BAT: --%"))
        assertFalse(missingText.contains("MIC"))

        val w = 320
        val h = 240
        val nv21 = ByteArray(w * h * 3 / 2) { 128.toByte() }
        val renderer = RecordingOverlayRenderer()
        try {
            renderer.applyToNv21(nv21, w, h, RecordingTelemetry(ts, 500, 45, 52, hasAudio = false))
            // Top area remains completely untouched
            assertEquals(128.toByte(), nv21[0])
            assertEquals(128.toByte(), nv21[w * 20 + 100])
            // Bottom strip was visibly modified (dark translucent bar drawn over neutral 128 luma)
            var changedInBottom = 0
            for (y in (h - 32) until h) {
                for (x in 0 until w) {
                    if (nv21[y * w + x] != 128.toByte()) changedInBottom++
                }
            }
            assertTrue("Expected bottom HUD strip pixels to be modified", changedInBottom > w * 20)
        } finally {
            renderer.release()
        }
    }

    @Test
    fun monotonicPtsNv21ToI420AndAnnexBCsdFallbackWorkCorrectly() {
        assertEquals(0L, AvmMp4Writer.nextMonotonicPtsUs(-50L, -1L))
        assertEquals(1_000L, AvmMp4Writer.nextMonotonicPtsUs(500L, 0L, minStepUs = 1_000L))
        assertEquals(5_000L, AvmMp4Writer.nextMonotonicPtsUs(5_000L, 1_000L, minStepUs = 1_000L))
        assertEquals(5_001L, MicAudioRecorder.clampMonotonicPtsUs(4_900L, 5_000L))

        // 4x2 NV21 -> I420: Y=8 bytes, VU pairs = (V0=10, U0=20, V1=30, U1=40)
        val nv21 = byteArrayOf(
            1, 2, 3, 4, 5, 6, 7, 8,
            10, 20, 30, 40
        )
        AvmMp4Writer.nv21ToI420InPlace(nv21, 4, 2)
        // Planar U then Planar V
        assertEquals(20.toByte(), nv21[8])
        assertEquals(40.toByte(), nv21[9])
        assertEquals(10.toByte(), nv21[10])
        assertEquals(30.toByte(), nv21[11])

        // Annex-B SPS (NAL type 7) + PPS (NAL type 8) fallback attachment
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 640, 480)
        AvmMp4Writer.ensureCsdAttached(format, sps + pps)
        val csd0 = format.getByteBuffer("csd-0")
        val csd1 = format.getByteBuffer("csd-1")
        assertNotNull(csd0)
        assertNotNull(csd1)
        assertEquals(ByteBuffer.wrap(sps), csd0)
        assertEquals(ByteBuffer.wrap(pps), csd1)
    }

    @Test
    fun engineReportsAudioPermissionFallbackGracefully() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPrefs(ctx)
        val dir = createTempDirectory("engine_audio_test").toFile()
        try {
            prefs.dashcamRecordAudio = true
            val mgr = DashcamSentryManager(ctx, prefs, dir)
            val engine = DashcamCaptureEngine(
                context = ctx,
                prefs = prefs,
                manager = mgr,
                getTelemetrySnapshot = { VehicleSnapshot(fuelRangeKm = 610, evRangeKm = 35, socPercent = 44) }
            )
            // Under default Robolectric test context RECORD_AUDIO is not granted
            assertFalse(engine.hasAudioPermission())
            engine.onAudioPreferenceChanged()
            assertFalse(engine.isAudioRecording.value)
            assertTrue(engine.audioStatusNote.value.orEmpty().contains("sem permissão", ignoreCase = true))

            prefs.dashcamRecordAudio = false
            engine.onAudioPreferenceChanged()
            assertNull(engine.audioStatusNote.value)
            engine.release()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun continuousTripRecordingDoesNotSplitByTimeAndRotatesOnlyOnSizeOrResolution() {
        val safeMax = AvmMp4Writer.SAFE_MP4_MAX_FILE_BYTES
        val threeHoursMs = 3L * 60L * 60L * 1000L

        // A 3-hour (or 12-hour) driving trip under maxFileBytes MUST NOT rotate by elapsed time.
        assertFalse(
            AvmRecordingPipeline.shouldRotateWriter(
                isProtected = false,
                dimChanged = false,
                elapsedMs = threeHoursMs,
                protectedMaxMs = 30_000L,
                currentFileBytes = 500L * 1024L * 1024L,
                maxFileBytes = safeMax
            )
        )
        assertFalse(
            AvmRecordingPipeline.shouldRotateWriter(
                isProtected = false,
                dimChanged = false,
                elapsedMs = 12L * 60L * 60L * 1000L,
                protectedMaxMs = 0L,
                currentFileBytes = safeMax - 1L,
                maxFileBytes = safeMax
            )
        )

        // Driving trip rotates ONLY when reaching/exceeding maxFileBytes or when resolution changes.
        assertTrue(
            AvmRecordingPipeline.shouldRotateWriter(
                isProtected = false,
                dimChanged = false,
                elapsedMs = 60_000L,
                protectedMaxMs = 30_000L,
                currentFileBytes = safeMax,
                maxFileBytes = safeMax
            )
        )
        assertTrue(
            AvmRecordingPipeline.shouldRotateWriter(
                isProtected = false,
                dimChanged = false,
                elapsedMs = 60_000L,
                protectedMaxMs = 30_000L,
                currentFileBytes = safeMax + 4096L,
                maxFileBytes = safeMax
            )
        )
        assertTrue(
            AvmRecordingPipeline.shouldRotateWriter(
                isProtected = false,
                dimChanged = true,
                elapsedMs = 1_000L,
                protectedMaxMs = 30_000L,
                currentFileBytes = 0L,
                maxFileBytes = safeMax
            )
        )

        // Protected clips still honor protectedMaxMs (and file-size / resolution guards).
        assertFalse(
            AvmRecordingPipeline.shouldRotateWriter(
                isProtected = true,
                dimChanged = false,
                elapsedMs = 29_999L,
                protectedMaxMs = 30_000L,
                currentFileBytes = 10L * 1024L * 1024L,
                maxFileBytes = safeMax
            )
        )
        assertTrue(
            AvmRecordingPipeline.shouldRotateWriter(
                isProtected = true,
                dimChanged = false,
                elapsedMs = 30_000L,
                protectedMaxMs = 30_000L,
                currentFileBytes = 10L * 1024L * 1024L,
                maxFileBytes = safeMax
            )
        )
        assertTrue(
            AvmRecordingPipeline.shouldRotateWriter(
                isProtected = true,
                dimChanged = false,
                elapsedMs = 5_000L,
                protectedMaxMs = 30_000L,
                currentFileBytes = safeMax,
                maxFileBytes = safeMax
            )
        )
    }

    @Test
    fun computeEffectiveMaxFileBytesRespectsSafeCeilingQuotaAndDiskHeadroom() {
        val mib = 1024L * 1024L

        // Large storage quotas cap safely at SAFE_MP4_MAX_FILE_BYTES (~3.8 GiB)
        assertEquals(
            AvmMp4Writer.SAFE_MP4_MAX_FILE_BYTES,
            AvmRecordingPipeline.computeEffectiveMaxFileBytes(maxStorageMb = 8192, freeDiskBytes = null)
        )
        assertEquals(
            AvmMp4Writer.SAFE_MP4_MAX_FILE_BYTES,
            AvmRecordingPipeline.computeEffectiveMaxFileBytes(maxStorageMb = 16384, freeDiskBytes = 20_000L * mib)
        )

        // Default 2048 MB quota leaves 64 MiB headroom so a single trip file fits cleanly in budget
        assertEquals(
            (2048L - 64L) * mib,
            AvmRecordingPipeline.computeEffectiveMaxFileBytes(maxStorageMb = 2048, freeDiskBytes = null)
        )
        assertEquals(
            (2048L - 64L) * mib,
            AvmRecordingPipeline.computeEffectiveMaxFileBytes(maxStorageMb = 2048, freeDiskBytes = 20_000L * mib)
        )

        // Minimum 128 MB quota uses 85% budget; tiny values clamp to MIN_TRIP_FILE_BYTES (64 MiB)
        assertEquals(
            (128L * mib * 85L) / 100L,
            AvmRecordingPipeline.computeEffectiveMaxFileBytes(maxStorageMb = 128, freeDiskBytes = null)
        )
        assertEquals(
            AvmMp4Writer.MIN_TRIP_FILE_BYTES,
            AvmRecordingPipeline.computeEffectiveMaxFileBytes(maxStorageMb = 32, freeDiskBytes = null)
        )

        // Tight free disk space caps below quota while preserving MIN_FREE_DISK_HEADROOM_BYTES (256 MiB)
        assertEquals(
            (1024L - 256L) * mib,
            AvmRecordingPipeline.computeEffectiveMaxFileBytes(maxStorageMb = 8192, freeDiskBytes = 1024L * mib)
        )
        // Very low free disk space safely floors at MIN_TRIP_FILE_BYTES
        assertEquals(
            AvmMp4Writer.MIN_TRIP_FILE_BYTES,
            AvmRecordingPipeline.computeEffectiveMaxFileBytes(maxStorageMb = 8192, freeDiskBytes = 200L * mib)
        )

        // Human-readable limit formatter works for both GB and MB caps
        assertTrue(DashcamSentryManager.formatFileLimitGb(8192).endsWith(" GB"))
        assertTrue(DashcamSentryManager.formatFileLimitGb(512).endsWith(" MB"))
    }

    @Test
    fun avmMp4WriterTracksWrittenSampleBytesAndPeriodicTempFileLength() {
        val dir = createTempDirectory("mp4_writer_size_test").toFile()
        try {
            val outFile = File(dir, "trip.mp4")
            val writer = AvmMp4Writer(file = outFile, width = 640, height = 480)

            assertEquals(0L, writer.currentFileSizeBytes())
            assertFalse(writer.hasReachedMaxFileSize(1024L))
            assertFalse(writer.hasReachedMaxFileSize(0L))
            assertFalse(writer.hasReachedMaxFileSize(-10L))

            // Accumulates video and audio bytes and ignores negative sizes
            writer.recordSampleBytesForTest(600, isVideo = true)
            writer.recordSampleBytesForTest(424, isVideo = false)
            writer.recordSampleBytesForTest(-100, isVideo = true)
            assertEquals(1024L, writer.currentFileSizeBytes())
            assertFalse(writer.hasReachedMaxFileSize(1025L))
            assertTrue(writer.hasReachedMaxFileSize(1024L))

            // Periodic tempFile.length() observation every 30 video samples captures container overhead
            writer.tempFile.writeBytes(ByteArray(8192) { 0x2A })
            // We already recorded 2 video samples above; push 28 more to hit frame #30
            repeat(28) {
                writer.recordSampleBytesForTest(10, isVideo = true)
            }
            assertEquals(8192L, writer.currentFileSizeBytes())
            assertTrue(writer.hasReachedMaxFileSize(8192L))
            assertFalse(writer.hasReachedMaxFileSize(8193L))
        } finally {
            dir.deleteRecursively()
        }
    }
}
