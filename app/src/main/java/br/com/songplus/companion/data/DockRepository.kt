package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class DockActionType {
    LAUNCH_APP,
    OPEN_SPLIT_PRESETS,
    APPLY_PROFILE,
    ALL_APPS,
    VOICE
}

data class DockItem(
    val id: String = UUID.randomUUID().toString(),
    var label: String,
    var actionType: DockActionType,
    var target: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("actionType", actionType.name)
        put("target", target)
    }

    companion object {
        fun fromJson(obj: JSONObject): DockItem? {
            val type = runCatching { DockActionType.valueOf(obj.optString("actionType")) }.getOrNull() ?: return null
            return DockItem(
                id = obj.optString("id", UUID.randomUUID().toString()),
                label = obj.optString("label", "Atalho"),
                actionType = type,
                target = obj.optString("target", "")
            )
        }
    }
}

class DockRepository(context: Context) {

    private val sp = context.getSharedPreferences("song_plus_dock", Context.MODE_PRIVATE)
    private val key = "dock_items_json"

    fun loadAll(): MutableList<DockItem> {
        val raw = sp.getString(key, null)
        if (raw.isNullOrBlank()) {
            return defaults().also { saveAll(it) }
        }
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<DockItem>()
            for (i in 0 until arr.length()) {
                DockItem.fromJson(arr.getJSONObject(i))?.let { list.add(it) }
            }
            if (list.isEmpty()) defaults().also { saveAll(it) } else list
        }.getOrElse { defaults().also { saveAll(it) } }
    }

    fun saveAll(items: List<DockItem>) {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        sp.edit().putString(key, arr.toString()).apply()
    }

    fun resetToDefault(): MutableList<DockItem> = defaults().also { saveAll(it) }

    fun exportJson(): String {
        val arr = JSONArray()
        loadAll().forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    fun importJson(raw: String) {
        val arr = JSONArray(raw)
        val list = mutableListOf<DockItem>()
        for (i in 0 until arr.length()) {
            DockItem.fromJson(arr.getJSONObject(i))?.let { list.add(it) }
        }
        if (list.isNotEmpty()) saveAll(list)
    }

    private fun defaults(): MutableList<DockItem> = mutableListOf(
        DockItem(id = "dock_waze", label = "Waze", actionType = DockActionType.LAUNCH_APP, target = "com.waze"),
        DockItem(id = "dock_yt", label = "YouTube", actionType = DockActionType.LAUNCH_APP, target = "com.google.android.youtube"),
        DockItem(id = "dock_spotify", label = "Spotify", actionType = DockActionType.LAUNCH_APP, target = "com.spotify.music"),
        DockItem(id = "dock_split", label = "Split Custom", actionType = DockActionType.OPEN_SPLIT_PRESETS),
        DockItem(id = "dock_profile", label = "Eco / Perfil", actionType = DockActionType.APPLY_PROFILE),
        DockItem(id = "dock_apps", label = "Apps", actionType = DockActionType.ALL_APPS)
    )
}
