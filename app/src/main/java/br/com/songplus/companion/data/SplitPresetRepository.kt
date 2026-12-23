package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class SplitPreset(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val app1Pkg: String,
    val app2Pkg: String = "",
    val ratioPercent: Int = 70,
    val isSingleFullscreen: Boolean = false,
    val orientation: String = "HORIZONTAL",
    val app1Bounds: String = "",
    val app2Bounds: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("app1Pkg", app1Pkg)
        put("app2Pkg", app2Pkg)
        put("ratioPercent", ratioPercent)
        put("isSingleFullscreen", isSingleFullscreen)
        put("orientation", orientation)
        put("app1Bounds", app1Bounds)
        put("app2Bounds", app2Bounds)
    }

    companion object {
        fun fromJson(obj: JSONObject): SplitPreset = SplitPreset(
            id = obj.optString("id", UUID.randomUUID().toString()),
            name = obj.optString("name", "Split"),
            app1Pkg = obj.optString("app1Pkg", "com.waze"),
            app2Pkg = obj.optString("app2Pkg", "com.google.android.youtube"),
            ratioPercent = obj.optInt("ratioPercent", 70).coerceIn(15, 100),
            isSingleFullscreen = obj.optBoolean("isSingleFullscreen", false),
            orientation = obj.optString("orientation", "HORIZONTAL").let {
                if (it.equals("VERTICAL", ignoreCase = true)) "VERTICAL" else "HORIZONTAL"
            },
            app1Bounds = obj.optString("app1Bounds", ""),
            app2Bounds = obj.optString("app2Bounds", "")
        )
    }
}

class SplitPresetRepository(context: Context) {

    private val sp = context.getSharedPreferences("song_plus_split_presets", Context.MODE_PRIVATE)
    private val key = "presets_json"

    fun loadAll(): MutableList<SplitPreset> {
        val raw = sp.getString(key, null)
        if (raw.isNullOrBlank()) {
            return defaults().also { saveAll(it) }
        }
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<SplitPreset>()
            for (i in 0 until arr.length()) {
                list.add(SplitPreset.fromJson(arr.getJSONObject(i)))
            }
            if (list.isEmpty()) defaults().also { saveAll(it) } else list
        }.getOrElse { defaults().also { saveAll(it) } }
    }

    fun saveAll(presets: List<SplitPreset>) {
        val arr = JSONArray()
        presets.forEach { arr.put(it.toJson()) }
        sp.edit().putString(key, arr.toString()).apply()
    }

    fun addOrUpdate(preset: SplitPreset) {
        val all = loadAll()
        val idx = all.indexOfFirst { it.id == preset.id }
        if (idx >= 0) all[idx] = preset else all.add(preset)
        saveAll(all)
    }

    fun delete(id: String) {
        val all = loadAll()
        all.removeAll { it.id == id }
        if (all.isNotEmpty()) saveAll(all)
    }

    fun resetToDefault(): MutableList<SplitPreset> = defaults().also { saveAll(it) }

    fun exportJson(): String {
        val arr = JSONArray()
        loadAll().forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    fun importJson(raw: String) {
        val arr = JSONArray(raw)
        val list = mutableListOf<SplitPreset>()
        for (i in 0 until arr.length()) {
            list.add(SplitPreset.fromJson(arr.getJSONObject(i)))
        }
        if (list.isNotEmpty()) saveAll(list)
    }

    private fun defaults(): MutableList<SplitPreset> = mutableListOf(
        SplitPreset(
            id = "split_estrada",
            name = "Estrada · Waze + YouTube",
            app1Pkg = "com.waze",
            app2Pkg = "com.google.android.youtube",
            ratioPercent = 70,
            isSingleFullscreen = false
        ),
        SplitPreset(
            id = "split_cidade",
            name = "Cidade · Waze + Spotify",
            app1Pkg = "com.waze",
            app2Pkg = "com.spotify.music",
            ratioPercent = 65,
            isSingleFullscreen = false
        ),
        SplitPreset(
            id = "split_parado",
            name = "Parado · YouTube 100%",
            app1Pkg = "com.google.android.youtube",
            app2Pkg = "",
            ratioPercent = 100,
            isSingleFullscreen = true
        )
    )
}
