package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * File-backed storage for recorded GPS routes under `filesDir/routes/`.
 * Keeps session summaries in `index.json` and per-route points as newline-delimited JSON (`<id>.jsonl`)
 * so long drives append cheaply without bloating SharedPreferences.
 */
class RouteRepository(private val rootDir: File) {

    constructor(context: Context) : this(File(context.filesDir, "routes"))

    private val indexFile: File get() = File(rootDir, "index.json")

    init {
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    @Synchronized
    fun listSessions(): MutableList<RouteSession> {
        if (!indexFile.exists()) return mutableListOf()
        return runCatching {
            val arr = JSONArray(indexFile.readText(Charsets.UTF_8))
            MutableList(arr.length()) { RouteSession.fromJson(arr.getJSONObject(it)) }
                .sortedByDescending { it.startedAtMs }
                .toMutableList()
        }.getOrElse { mutableListOf() }
    }

    @Synchronized
    fun getSession(id: String): RouteSession? =
        listSessions().firstOrNull { it.id == id }

    @Synchronized
    fun createSession(
        name: String? = null,
        tripId: String? = null,
        startedAtMs: Long = System.currentTimeMillis()
    ): RouteSession {
        if (!rootDir.exists()) rootDir.mkdirs()
        val label = name?.takeIf { it.isNotBlank() } ?: run {
            val fmt = SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR"))
            "Rota ${fmt.format(Date(startedAtMs))}"
        }
        val session = RouteSession(
            name = label,
            startedAtMs = startedAtMs,
            isActive = true,
            tripId = tripId
        )
        val all = listSessions()
        all.add(0, session)
        saveIndex(all)
        return session
    }

    @Synchronized
    fun appendPoint(sessionId: String, point: RoutePoint, updatedSession: RouteSession? = null) {
        if (!rootDir.exists()) rootDir.mkdirs()
        val file = pointsFile(sessionId)
        file.appendText(point.toJson().toString() + "\n", Charsets.UTF_8)
        if (updatedSession != null) {
            upsertSession(updatedSession)
        }
    }

    @Synchronized
    fun upsertSession(session: RouteSession) {
        val all = listSessions()
        val idx = all.indexOfFirst { it.id == session.id }
        if (idx >= 0) {
            all[idx] = session
        } else {
            all.add(0, session)
        }
        saveIndex(all.sortedByDescending { it.startedAtMs })
    }

    @Synchronized
    fun finishSession(sessionId: String, endedAtMs: Long = System.currentTimeMillis()): RouteSession? {
        val existing = getSession(sessionId) ?: return null
        val points = loadPoints(sessionId)
        val finalized = RouteGeometry.computeSessionStats(
            base = existing.copy(isActive = false, endedAtMs = endedAtMs),
            points = points
        )
        upsertSession(finalized)
        return finalized
    }

    /**
     * Marks any previously active sessions as finished (e.g. after service restart).
     */
    @Synchronized
    fun closeOrphanedSessions() {
        val all = listSessions()
        var changed = false
        for (i in all.indices) {
            val s = all[i]
            if (s.isActive) {
                val pts = loadPoints(s.id)
                val endedAt = pts.lastOrNull()?.timestampMs ?: s.startedAtMs
                all[i] = RouteGeometry.computeSessionStats(
                    base = s.copy(isActive = false, endedAtMs = endedAt),
                    points = pts
                )
                changed = true
            }
        }
        if (changed) saveIndex(all)
    }

    @Synchronized
    fun loadPoints(sessionId: String): List<RoutePoint> {
        val file = pointsFile(sessionId)
        if (!file.exists()) return emptyList()
        val out = ArrayList<RoutePoint>()
        runCatching {
            file.forEachLine(Charsets.UTF_8) { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    runCatching {
                        out.add(RoutePoint.fromJson(JSONObject(trimmed)))
                    }
                }
            }
        }
        return out
    }

    @Synchronized
    fun deleteSession(sessionId: String): Boolean {
        val all = listSessions()
        val removed = all.removeAll { it.id == sessionId }
        pointsFile(sessionId).delete()
        if (removed) saveIndex(all)
        return removed
    }

    @Synchronized
    fun exportGpxFile(sessionId: String): File? {
        val session = getSession(sessionId) ?: return null
        val points = loadPoints(sessionId)
        val dir = File(rootDir, "exports").apply { if (!exists()) mkdirs() }
        val safeName = session.id.take(8)
        val file = File(dir, "rota_$safeName.gpx")
        file.writeText(RouteGeometry.exportToGpx(session, points), Charsets.UTF_8)
        return file
    }

    @Synchronized
    fun exportJsonFile(sessionId: String): File? {
        val session = getSession(sessionId) ?: return null
        val points = loadPoints(sessionId)
        val dir = File(rootDir, "exports").apply { if (!exists()) mkdirs() }
        val safeName = session.id.take(8)
        val file = File(dir, "rota_$safeName.json")
        file.writeText(RouteGeometry.exportToJson(session, points), Charsets.UTF_8)
        return file
    }

    private fun pointsFile(sessionId: String): File = File(rootDir, "$sessionId.jsonl")

    private fun saveIndex(sessions: List<RouteSession>) {
        if (!rootDir.exists()) rootDir.mkdirs()
        val arr = JSONArray()
        sessions.forEach { arr.put(it.toJson()) }
        indexFile.writeText(arr.toString(), Charsets.UTF_8)
    }
}
