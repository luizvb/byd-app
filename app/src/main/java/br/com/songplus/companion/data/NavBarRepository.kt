package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class NavBarButtonType(val defaultLabel: String) {
    BACK("Voltar"),
    HOME("Home"),
    RECENTS("Recentes"),
    SPLIT("Split"),
    CLIMATE("Clima"),
    APPS("Apps"),
    VOLUME_DOWN("Vol -"),
    VOLUME_UP("Vol +"),
    MEDIA_PLAY_PAUSE("Mídia"),
    NOTIFICATIONS("Notif."),
    VOICE("Voz"),
    LAUNCH_APP("App"),
    BYD_HOME("BYD")
}

enum class NavBarPreset(val titlePt: String) {
    BYD_DRIVER_8("Essencial Motorista (8 Botões)"),
    BYD_FULL("Completa BYD Obsidian"),
    ANDROID_CLASSIC_3("Clássica (3 Botões Android)"),
    DRIVER_MINIMAL("Minimalista Motorista")
}

data class NavBarButton(
    val id: String = UUID.randomUUID().toString(),
    var type: NavBarButtonType,
    var label: String = type.defaultLabel,
    var targetPackage: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type.name)
        put("label", label)
        put("targetPackage", targetPackage)
    }

    companion object {
        fun fromJson(obj: JSONObject): NavBarButton? {
            val type = runCatching { NavBarButtonType.valueOf(obj.optString("type")) }.getOrNull() ?: return null
            return NavBarButton(
                id = obj.optString("id", UUID.randomUUID().toString()),
                type = type,
                label = obj.optString("label", type.defaultLabel),
                targetPackage = obj.optString("targetPackage", "")
            )
        }
    }
}

class NavBarRepository(private val context: Context) {

    private val sp = context.getSharedPreferences("song_plus_navbar", Context.MODE_PRIVATE)
    private val key = "navbar_buttons_json"

    private fun defaultPreset(): NavBarPreset = NavBarPreset.BYD_DRIVER_8

    fun loadAll(): MutableList<NavBarButton> {
        val raw = sp.getString(key, null)
        if (raw.isNullOrBlank()) {
            return buttonsForPreset(defaultPreset(), context).also { saveAll(it) }
        }
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<NavBarButton>()
            for (i in 0 until arr.length()) {
                NavBarButton.fromJson(arr.getJSONObject(i))?.let { list.add(it) }
            }
            if (list.isEmpty()) buttonsForPreset(defaultPreset(), context).also { saveAll(it) } else list
        }.getOrElse { buttonsForPreset(defaultPreset(), context).also { saveAll(it) } }
    }

    fun saveAll(items: List<NavBarButton>) {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        sp.edit().putString(key, arr.toString()).apply()
    }

    fun applyPreset(preset: NavBarPreset): MutableList<NavBarButton> =
        buttonsForPreset(preset, context).also { saveAll(it) }

    fun resetToDefault(): MutableList<NavBarButton> = applyPreset(defaultPreset())

    fun exportJson(): String {
        val arr = JSONArray()
        loadAll().forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    fun importJson(raw: String) {
        val arr = JSONArray(raw)
        val list = mutableListOf<NavBarButton>()
        for (i in 0 until arr.length()) {
            NavBarButton.fromJson(arr.getJSONObject(i))?.let { list.add(it) }
        }
        if (list.isNotEmpty()) saveAll(list)
    }

    companion object {
        private fun resolveYoutubePkg(context: Context?): String {
            return if (context != null) {
                runCatching {
                    br.com.songplus.companion.split.FreeformSplitManager.resolveBestYouTubePackage(context)
                }.getOrDefault("com.google.android.youtube")
            } else {
                "com.google.android.youtube"
            }
        }

        fun buttonsForPreset(preset: NavBarPreset): MutableList<NavBarButton> =
            buttonsForPreset(preset, context = null)

        fun buttonsForPreset(preset: NavBarPreset, context: Context?): MutableList<NavBarButton> = when (preset) {
            NavBarPreset.BYD_DRIVER_8 -> mutableListOf(
                // Left-anchored driver ergonomics (Brazil LHD): system nav + essential driving shortcuts
                NavBarButton(id = "nav_back", type = NavBarButtonType.BACK),
                NavBarButton(id = "nav_home", type = NavBarButtonType.HOME),
                NavBarButton(id = "nav_waze", type = NavBarButtonType.LAUNCH_APP, label = "Waze", targetPackage = "com.waze"),
                NavBarButton(id = "nav_split", type = NavBarButtonType.SPLIT),
                NavBarButton(id = "nav_climate", type = NavBarButtonType.CLIMATE),
                NavBarButton(id = "nav_media", type = NavBarButtonType.MEDIA_PLAY_PAUSE, label = "Mídia"),
                NavBarButton(id = "nav_voice", type = NavBarButtonType.VOICE, label = "Voz"),
                NavBarButton(id = "nav_apps", type = NavBarButtonType.APPS)
            )
            NavBarPreset.BYD_FULL -> mutableListOf(
                NavBarButton(id = "nav_back", type = NavBarButtonType.BACK),
                NavBarButton(id = "nav_home", type = NavBarButtonType.HOME),
                NavBarButton(id = "nav_recents", type = NavBarButtonType.RECENTS),
                NavBarButton(id = "nav_waze", type = NavBarButtonType.LAUNCH_APP, label = "Waze", targetPackage = "com.waze"),
                NavBarButton(id = "nav_yt", type = NavBarButtonType.LAUNCH_APP, label = "YouTube", targetPackage = resolveYoutubePkg(context)),
                NavBarButton(id = "nav_spotify", type = NavBarButtonType.LAUNCH_APP, label = "Spotify", targetPackage = "com.spotify.music"),
                NavBarButton(id = "nav_split", type = NavBarButtonType.SPLIT),
                NavBarButton(id = "nav_apps", type = NavBarButtonType.APPS),
                NavBarButton(id = "nav_climate", type = NavBarButtonType.CLIMATE),
                NavBarButton(id = "nav_vol_down", type = NavBarButtonType.VOLUME_DOWN),
                NavBarButton(id = "nav_vol_up", type = NavBarButtonType.VOLUME_UP)
            )
            NavBarPreset.ANDROID_CLASSIC_3 -> mutableListOf(
                NavBarButton(id = "nav_back", type = NavBarButtonType.BACK),
                NavBarButton(id = "nav_home", type = NavBarButtonType.HOME),
                NavBarButton(id = "nav_recents", type = NavBarButtonType.RECENTS)
            )
            NavBarPreset.DRIVER_MINIMAL -> mutableListOf(
                NavBarButton(id = "nav_back", type = NavBarButtonType.BACK),
                NavBarButton(id = "nav_home", type = NavBarButtonType.HOME),
                NavBarButton(id = "nav_recents", type = NavBarButtonType.RECENTS),
                NavBarButton(id = "nav_waze", type = NavBarButtonType.LAUNCH_APP, label = "Waze", targetPackage = "com.waze"),
                NavBarButton(id = "nav_split", type = NavBarButtonType.SPLIT),
                NavBarButton(id = "nav_climate", type = NavBarButtonType.CLIMATE),
                NavBarButton(id = "nav_apps", type = NavBarButtonType.APPS)
            )
        }
    }
}
