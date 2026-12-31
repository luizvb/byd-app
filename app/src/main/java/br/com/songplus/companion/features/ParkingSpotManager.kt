package br.com.songplus.companion.features

import android.content.Context
import br.com.songplus.companion.data.AppPrefs
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Saved "Onde Parei?" parking record captured on `D -> P` (single-shot before head-unit sleep).
 * No 24/7 parked Sentry recording is used (respects retired Sentry behavior & 12V safety).
 */
data class ParkingSpotRecord(
    val latitude: Double?,
    val longitude: Double?,
    val accuracyM: Float?,
    val note: String,
    val photoPath: String?,
    val capturedAtMs: Long,
    val socPercent: Int? = null,
    val evRangeKm: Int? = null,
    val gpsStaleFallback: Boolean = false
) {
    val hasCoordinates: Boolean get() = latitude != null && longitude != null

    fun googleMapsUrl(): String? {
        val lat = latitude ?: return null
        val lon = longitude ?: return null
        return String.format(Locale.US, "https://www.google.com/maps/search/?api=1&query=%.6f,%.6f", lat, lon)
    }

    fun wazeUrl(): String? {
        val lat = latitude ?: return null
        val lon = longitude ?: return null
        return String.format(Locale.US, "https://waze.com/ul?ll=%.6f,%.6f&navigate=yes", lat, lon)
    }

    fun formatTelegramText(): String = buildString {
        appendLine("📍 Onde parei o Song Plus")
        if (note.isNotBlank()) appendLine("Vaga/Nota: $note")
        if (hasCoordinates) {
            val accTxt = accuracyM?.let { " (±${it.toInt()} m)" }.orEmpty()
            val staleTxt = if (gpsStaleFallback) " [último fix válido]" else ""
            appendLine("GPS: %.6f, %.6f$accTxt$staleTxt".format(Locale.US, latitude, longitude))
            googleMapsUrl()?.let { appendLine("Mapa: $it") }
        } else {
            appendLine("GPS indisponível (subterrâneo/garagem fechada).")
        }
        if (socPercent != null) {
            val evTxt = evRangeKm?.let { " · EV $it km" }.orEmpty()
            append("Bateria: $socPercent%$evTxt")
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        latitude?.let { put("latitude", it) }
        longitude?.let { put("longitude", it) }
        accuracyM?.let { put("accuracyM", it.toDouble()) }
        put("note", note)
        photoPath?.let { put("photoPath", it) }
        put("capturedAtMs", capturedAtMs)
        socPercent?.let { put("socPercent", it) }
        evRangeKm?.let { put("evRangeKm", it) }
        put("gpsStaleFallback", gpsStaleFallback)
    }

    companion object {
        fun fromJson(obj: JSONObject): ParkingSpotRecord = ParkingSpotRecord(
            latitude = if (obj.has("latitude") && !obj.isNull("latitude")) obj.optDouble("latitude") else null,
            longitude = if (obj.has("longitude") && !obj.isNull("longitude")) obj.optDouble("longitude") else null,
            accuracyM = if (obj.has("accuracyM") && !obj.isNull("accuracyM")) obj.optDouble("accuracyM").toFloat() else null,
            note = obj.optString("note", ""),
            photoPath = if (obj.has("photoPath") && !obj.isNull("photoPath")) {
                obj.optString("photoPath").takeIf { it.isNotBlank() }
            } else {
                null
            },
            capturedAtMs = obj.optLong("capturedAtMs", 0L),
            socPercent = if (obj.has("socPercent") && !obj.isNull("socPercent")) obj.optInt("socPercent") else null,
            evRangeKm = if (obj.has("evRangeKm") && !obj.isNull("evRangeKm")) obj.optInt("evRangeKm") else null,
            gpsStaleFallback = obj.optBoolean("gpsStaleFallback", false)
        )
    }
}

/**
 * Persists the last parking spot metadata and an optional single-shot AVM JPEG frame captured
 * when transitioning from driving (`D`) to parked (`P`).
 */
class ParkingSpotManager(
    context: Context,
    private val prefs: AppPrefs,
    storageDirOverride: File? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val storageDir: File = storageDirOverride
        ?: File(context.filesDir, "parking_spot").apply { mkdirs() }
    private val metaFile: File = File(storageDir, "last_spot.json")
    private val photoFile: File = File(storageDir, "last_spot.jpg")

    private val lock = Any()

    /**
     * Records a new parking spot on `D -> P`. Uses [snapshotJpeg] when [AppPrefs.parkingSpotPhotoEnabled]
     * is true; falls back to the previously saved valid GPS fix when underground without a new fix.
     */
    fun recordOnPark(
        latitude: Double?,
        longitude: Double?,
        accuracyM: Float? = null,
        snapshotJpeg: ByteArray? = null,
        socPercent: Int? = null,
        evRangeKm: Int? = null,
        note: String = ""
    ): ParkingSpotRecord = synchronized(lock) {
        storageDir.mkdirs()
        val previous = loadLastSpotLocked()

        val hasNewFix = isValidCoord(latitude, longitude)
        val finalLat = if (hasNewFix) latitude else previous?.latitude
        val finalLon = if (hasNewFix) longitude else previous?.longitude
        val finalAcc = if (hasNewFix) accuracyM else previous?.accuracyM
        val usedStale = !hasNewFix && previous?.hasCoordinates == true

        var savedPhotoPath: String? = null
        if (prefs.parkingSpotPhotoEnabled && snapshotJpeg != null && snapshotJpeg.isNotEmpty()) {
            writeBytesAtomic(photoFile, snapshotJpeg)
            savedPhotoPath = photoFile.absolutePath
        } else if (!prefs.parkingSpotPhotoEnabled && photoFile.exists()) {
            photoFile.delete()
        }

        val record = ParkingSpotRecord(
            latitude = finalLat,
            longitude = finalLon,
            accuracyM = finalAcc,
            note = note.trim(),
            photoPath = savedPhotoPath,
            capturedAtMs = clockMs(),
            socPercent = socPercent,
            evRangeKm = evRangeKm,
            gpsStaleFallback = usedStale
        )
        writeBytesAtomic(metaFile, record.toJson().toString().toByteArray(Charsets.UTF_8))
        record
    }

    /**
     * Updates only the manual spot note (e.g. "G2 · Pilar D4").
     */
    fun updateNote(note: String): ParkingSpotRecord? = synchronized(lock) {
        val current = loadLastSpotLocked() ?: return null
        val updated = current.copy(note = note.trim())
        writeBytesAtomic(metaFile, updated.toJson().toString().toByteArray(Charsets.UTF_8))
        updated
    }

    fun getLastSpot(): ParkingSpotRecord? = synchronized(lock) {
        loadLastSpotLocked()
    }

    fun getLastSpotPhotoBytes(): ByteArray? = synchronized(lock) {
        if (!photoFile.isFile) return null
        runCatching { photoFile.readBytes() }.getOrNull()
    }

    fun clear() = synchronized(lock) {
        if (metaFile.exists()) metaFile.delete()
        if (photoFile.exists()) photoFile.delete()
    }

    private fun loadLastSpotLocked(): ParkingSpotRecord? {
        if (!metaFile.isFile) return null
        return runCatching {
            val raw = metaFile.readText(Charsets.UTF_8)
            ParkingSpotRecord.fromJson(JSONObject(raw))
        }.getOrNull()
    }

    private fun isValidCoord(lat: Double?, lon: Double?): Boolean =
        lat != null && lon != null &&
            !lat.isNaN() && !lon.isNaN() &&
            lat in -90.0..90.0 && lon in -180.0..180.0 &&
            !(lat == 0.0 && lon == 0.0)

    private fun writeBytesAtomic(target: File, data: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.outputStream().use {
            it.write(data)
            it.flush()
        }
        if (!tmp.renameTo(target)) {
            target.writeBytes(data)
            tmp.delete()
        }
    }
}
