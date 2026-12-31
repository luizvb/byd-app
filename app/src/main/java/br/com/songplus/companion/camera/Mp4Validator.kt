package br.com.songplus.companion.camera

import java.io.File
import java.io.RandomAccessFile

/**
 * Pure-JVM ISO BMFF (MP4) structural validator.
 *
 * Scans top-level boxes (`ftyp`, `mdat`, `moov`) and bounded `moov` children (`mvhd`, `trak/mdia/hdlr`)
 * without invoking native Android `MediaExtractor`, making it fast and safe on both head units and JVM tests.
 */
object Mp4Validator {

    const val MIN_VALID_MP4_BYTES = 128L
    private const val MAX_BOX_ITERATIONS = 4096

    data class Mp4Info(
        val isValid: Boolean,
        val hasFtyp: Boolean = false,
        val hasMoov: Boolean = false,
        val hasMoof: Boolean = false,
        val hasMdat: Boolean = false,
        val isFragmented: Boolean = false,
        val durationMs: Long = 0L,
        val hasAudio: Boolean = false,
        val hasVideo: Boolean = false,
        val reason: String = ""
    )

    fun isTempOrIncompleteName(name: String): Boolean {
        val lower = name.trim().lowercase()
        return lower.endsWith(".tmp") || lower.endsWith(".part")
    }

    fun tempFileFor(finalFile: File): File =
        File(finalFile.parentFile, "${finalFile.name}.tmp")

    fun isPlayableMp4(file: File): Boolean {
        if (!file.isFile || isTempOrIncompleteName(file.name)) return false
        if (file.length() < MIN_VALID_MP4_BYTES) return false
        return inspect(file).isValid
    }

    /**
     * True when a temporary/incomplete file contains a valid fMP4 initialization header (`ftyp` +
     * `moov` with video track) plus at least one media fragment (`moof` + non-empty `mdat`).
     */
    fun isRecoverableFmp4(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_VALID_MP4_BYTES) return false
        val info = inspect(file)
        return info.isValid && info.isFragmented && info.hasMoof && info.hasMdat && info.hasVideo
    }

    /**
     * Atomically promotes a finalized temporary MP4 file to [finalFile] only after verifying
     * it contains a valid MP4 container (`ftyp` + `moov` + non-empty `mdat` + video track).
     * Always deletes [tmpFile] on failure so corrupt artifacts never linger.
     */
    fun commitTempFile(tmpFile: File, finalFile: File): Boolean {
        if (!tmpFile.isFile || tmpFile.length() < MIN_VALID_MP4_BYTES) {
            runCatching { tmpFile.delete() }
            return false
        }
        val info = inspect(tmpFile)
        if (!info.isValid) {
            runCatching { tmpFile.delete() }
            return false
        }
        finalFile.parentFile?.mkdirs()
        if (finalFile.exists()) {
            runCatching { finalFile.delete() }
        }
        if (tmpFile.renameTo(finalFile)) {
            return finalFile.isFile && finalFile.length() >= MIN_VALID_MP4_BYTES
        }
        return runCatching {
            tmpFile.copyTo(finalFile, overwrite = true)
            val ok = finalFile.isFile && finalFile.length() == tmpFile.length()
            if (!ok) {
                runCatching { finalFile.delete() }
            }
            ok
        }.getOrDefault(false).also {
            runCatching { tmpFile.delete() }
        }
    }

    fun inspect(file: File): Mp4Info {
        if (!file.isFile) return Mp4Info(isValid = false, reason = "arquivo inexistente")
        val fileSize = file.length()
        if (fileSize < MIN_VALID_MP4_BYTES) {
            return Mp4Info(isValid = false, reason = "arquivo vazio ou muito pequeno ($fileSize B)")
        }
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                var pos = 0L
                var hasFtyp = false
                var hasMoov = false
                var hasMoof = false
                var hasMdat = false
                var mdatPayloadBytes = 0L
                var moovStart = -1L
                var moovEnd = -1L
                var iterations = 0
                var sawTruncatedTail = false

                while (pos + 8L <= fileSize && iterations++ < MAX_BOX_ITERATIONS) {
                    val header = readBoxHeader(raf, pos, fileSize)
                    if (header == null) {
                        // Tolerate a truncated trailing fragment in fMP4 if we already have >= 1 valid fragment.
                        if (hasFtyp && hasMoov && hasMoof && hasMdat && mdatPayloadBytes > 0L) {
                            sawTruncatedTail = true
                            break
                        }
                        return@use Mp4Info(
                            isValid = false,
                            hasFtyp = hasFtyp,
                            hasMoov = hasMoov,
                            hasMoof = hasMoof,
                            hasMdat = hasMdat,
                            isFragmented = hasMoof,
                            reason = "cabeçalho MP4 truncado ou inválido"
                        )
                    }
                    when (header.type) {
                        "ftyp" -> if (header.payloadSize >= 4L) hasFtyp = true
                        "moov" -> if (header.payloadSize >= 8L) {
                            hasMoov = true
                            moovStart = header.payloadStart
                            moovEnd = header.boxEnd
                        }
                        "moof" -> if (header.payloadSize >= 8L) {
                            hasMoof = true
                        }
                        "mdat" -> {
                            hasMdat = true
                            mdatPayloadBytes += header.payloadSize
                        }
                    }
                    if (header.boxEnd <= pos) break
                    pos = header.boxEnd
                }

                if (!hasFtyp) {
                    return@use Mp4Info(isValid = false, hasMoov = hasMoov, hasMoof = hasMoof, hasMdat = hasMdat, reason = "sem átomo ftyp")
                }
                if (!hasMoov) {
                    return@use Mp4Info(isValid = false, hasFtyp = true, hasMoof = hasMoof, hasMdat = hasMdat, reason = "sem átomo moov (gravação incompleta)")
                }
                if (!hasMdat || mdatPayloadBytes <= 0L) {
                    return@use Mp4Info(isValid = false, hasFtyp = true, hasMoov = true, hasMoof = hasMoof, hasMdat = hasMdat, reason = "sem dados de mídia (mdat)")
                }

                // Stream-parse moov directly via RandomAccessFile (no 16 MB cap).
                val meta = if (moovStart >= 0L && moovEnd > moovStart + 8L) {
                    parseMoov(raf, moovStart, moovEnd)
                } else {
                    MoovMeta()
                }

                val isFragmented = hasMoof || meta.hasMvex
                val isValid = meta.hasVideo && (!isFragmented || hasMoof)
                val reason = when {
                    !meta.sawAnyHandler -> "sem trilha de vídeo/áudio"
                    !meta.hasVideo -> "sem trilha de vídeo"
                    isFragmented && !hasMoof -> "fMP4 sem fragmentos moof"
                    sawTruncatedTail -> "fMP4 com fragmento final truncado (recuperável)"
                    else -> ""
                }

                Mp4Info(
                    isValid = isValid,
                    hasFtyp = true,
                    hasMoov = true,
                    hasMoof = hasMoof,
                    hasMdat = true,
                    isFragmented = isFragmented,
                    durationMs = meta.durationMs,
                    hasAudio = meta.hasAudio,
                    hasVideo = meta.hasVideo,
                    reason = reason
                )
            }
        }.getOrElse { err ->
            Mp4Info(isValid = false, reason = err.message ?: "erro ao inspecionar MP4")
        }
    }

    private data class BoxHeader(
        val type: String,
        val payloadStart: Long,
        val boxEnd: Long
    ) {
        val payloadSize: Long get() = (boxEnd - payloadStart).coerceAtLeast(0L)
    }

    private data class MoovMeta(
        var durationMs: Long = 0L,
        var hasVideo: Boolean = false,
        var hasAudio: Boolean = false,
        var hasMvex: Boolean = false,
        var sawAnyHandler: Boolean = false
    )

    private fun readBoxHeader(raf: RandomAccessFile, pos: Long, limit: Long): BoxHeader? {
        if (pos < 0L || pos + 8L > limit) return null
        raf.seek(pos)
        val size32 = raf.readInt().toLong() and 0xFFFF_FFFFL
        val typeBytes = ByteArray(4)
        if (raf.read(typeBytes) != 4) return null
        val type = String(typeBytes, Charsets.ISO_8859_1)

        val headerSize: Long
        val boxSize: Long
        when (size32) {
            0L -> {
                headerSize = 8L
                boxSize = limit - pos
            }
            1L -> {
                if (pos + 16L > limit) return null
                headerSize = 16L
                val large = raf.readLong()
                if (large < 16L) return null
                boxSize = large
            }
            else -> {
                if (size32 < 8L) return null
                headerSize = 8L
                boxSize = size32
            }
        }
        val boxEnd = pos + boxSize
        if (boxEnd < pos + headerSize || boxEnd > limit) return null
        return BoxHeader(type = type, payloadStart = pos + headerSize, boxEnd = boxEnd)
    }

    private fun parseMoov(raf: RandomAccessFile, start: Long, end: Long): MoovMeta {
        val meta = MoovMeta()
        var pos = start
        var iterations = 0
        while (pos + 8L <= end && iterations++ < MAX_BOX_ITERATIONS) {
            val header = readBoxHeader(raf, pos, end) ?: break
            when (header.type) {
                "mvhd" -> {
                    val dur = parseMvhdDurationMs(raf, header.payloadStart, header.boxEnd)
                    if (dur > 0L) meta.durationMs = dur
                }
                "mvex" -> meta.hasMvex = true
                "trak" -> parseContainerForHandlers(raf, header.payloadStart, header.boxEnd, meta, depth = 0)
            }
            if (header.boxEnd <= pos) break
            pos = header.boxEnd
        }
        return meta
    }

    private fun parseMvhdDurationMs(raf: RandomAccessFile, start: Long, end: Long): Long {
        if (end - start < 20L) return 0L
        raf.seek(start)
        val version = raf.readUnsignedByte()
        return if (version == 0) {
            if (end - start < 20L) return 0L
            raf.seek(start + 12L)
            val timescale = raf.readInt().toLong() and 0xFFFF_FFFFL
            val duration = raf.readInt().toLong() and 0xFFFF_FFFFL
            if (timescale > 0L) (duration * 1000L) / timescale else 0L
        } else if (version == 1) {
            if (end - start < 32L) return 0L
            raf.seek(start + 20L)
            val timescale = raf.readInt().toLong() and 0xFFFF_FFFFL
            val duration = raf.readLong()
            if (timescale > 0L && duration >= 0L) (duration * 1000L) / timescale else 0L
        } else {
            0L
        }
    }

    private fun parseContainerForHandlers(
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        meta: MoovMeta,
        depth: Int
    ) {
        if (depth > 4) return
        var pos = start
        var iterations = 0
        while (pos + 8L <= end && iterations++ < MAX_BOX_ITERATIONS) {
            val header = readBoxHeader(raf, pos, end) ?: break
            when (header.type) {
                "mdia" -> parseContainerForHandlers(raf, header.payloadStart, header.boxEnd, meta, depth + 1)
                "hdlr" -> {
                    if (header.payloadSize >= 12L) {
                        raf.seek(header.payloadStart + 8L)
                        val handlerBytes = ByteArray(4)
                        if (raf.read(handlerBytes) == 4) {
                            when (String(handlerBytes, Charsets.ISO_8859_1)) {
                                "vide" -> {
                                    meta.hasVideo = true
                                    meta.sawAnyHandler = true
                                }
                                "soun" -> {
                                    meta.hasAudio = true
                                    meta.sawAnyHandler = true
                                }
                            }
                        }
                    }
                }
            }
            if (header.boxEnd <= pos) break
            pos = header.boxEnd
        }
    }
}
