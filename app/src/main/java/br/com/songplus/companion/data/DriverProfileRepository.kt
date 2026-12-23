package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class DriverProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val seatMemorySlot: Int = 1,
    val driveMode: String = "Eco",
    val highRegen: Boolean = true,
    val steeringFeel: String = "Comfort",
    val brakeFeel: String = "Comfort",
    val evHevMode: String = "EV",
    val laneKeepOff: Boolean = false,
    val speedLimitAlertOff: Boolean = false,
    val fatigueAlertOff: Boolean = false,
    val childPresenceAlertOff: Boolean = false,
    val hotDayStartEnabled: Boolean = false,
    val hotDayTempC: Int = 28,
    val seatVentMode: String = "Off",
    val seatHeatMode: String = "Off",
    val sunshadeMode: String = "Off",
    val preferredSplitPresetId: String = "split_estrada",
    val eqPreset: String = "Bass",
    val bassBoostStrength: Int = 450
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("seatMemorySlot", seatMemorySlot)
        put("driveMode", driveMode)
        put("highRegen", highRegen)
        put("steeringFeel", steeringFeel)
        put("brakeFeel", brakeFeel)
        put("evHevMode", evHevMode)
        put("laneKeepOff", laneKeepOff)
        put("speedLimitAlertOff", speedLimitAlertOff)
        put("fatigueAlertOff", fatigueAlertOff)
        put("childPresenceAlertOff", childPresenceAlertOff)
        put("hotDayStartEnabled", hotDayStartEnabled)
        put("hotDayTempC", hotDayTempC)
        put("seatVentMode", seatVentMode)
        put("seatHeatMode", seatHeatMode)
        put("sunshadeMode", sunshadeMode)
        put("preferredSplitPresetId", preferredSplitPresetId)
        put("eqPreset", eqPreset)
        put("bassBoostStrength", bassBoostStrength)
    }

    companion object {
        fun fromJson(obj: JSONObject): DriverProfile = DriverProfile(
            id = obj.optString("id", UUID.randomUUID().toString()),
            name = obj.optString("name", "Motorista"),
            seatMemorySlot = obj.optInt("seatMemorySlot", 1).coerceIn(1, 2),
            driveMode = obj.optString("driveMode", "Eco"),
            highRegen = obj.optBoolean("highRegen", true),
            steeringFeel = obj.optString("steeringFeel", "Comfort"),
            brakeFeel = obj.optString("brakeFeel", "Comfort"),
            evHevMode = obj.optString("evHevMode", "EV"),
            laneKeepOff = obj.optBoolean("laneKeepOff", false),
            speedLimitAlertOff = obj.optBoolean("speedLimitAlertOff", false),
            fatigueAlertOff = obj.optBoolean("fatigueAlertOff", false),
            childPresenceAlertOff = obj.optBoolean("childPresenceAlertOff", false),
            hotDayStartEnabled = obj.optBoolean("hotDayStartEnabled", false),
            hotDayTempC = obj.optInt("hotDayTempC", 28),
            seatVentMode = obj.optString("seatVentMode", "Off"),
            seatHeatMode = obj.optString("seatHeatMode", "Off"),
            sunshadeMode = obj.optString("sunshadeMode", "Off"),
            preferredSplitPresetId = obj.optString("preferredSplitPresetId", "split_estrada"),
            eqPreset = obj.optString("eqPreset", "Bass"),
            bassBoostStrength = obj.optInt("bassBoostStrength", 450).coerceIn(0, 1000)
        )
    }
}

class DriverProfileRepository(context: Context) {

    private val sp = context.getSharedPreferences("song_plus_profiles", Context.MODE_PRIVATE)
    private val keyProfiles = "profiles_json"
    private val keyActive = "active_profile_id"

    fun loadAll(): MutableList<DriverProfile> {
        val raw = sp.getString(keyProfiles, null)
        if (raw.isNullOrBlank()) {
            return defaults().also { saveAll(it) }
        }
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<DriverProfile>()
            for (i in 0 until arr.length()) {
                list.add(DriverProfile.fromJson(arr.getJSONObject(i)))
            }
            if (list.isEmpty()) defaults().also { saveAll(it) } else list
        }.getOrElse { defaults().also { saveAll(it) } }
    }

    fun saveAll(profiles: List<DriverProfile>) {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        sp.edit().putString(keyProfiles, arr.toString()).apply()
    }

    fun getActive(appPrefs: AppPrefs? = null): DriverProfile {
        val all = loadAll()
        val id = appPrefs?.activeProfileId ?: sp.getString(keyActive, "driver_1")
        return all.firstOrNull { it.id == id } ?: all.first()
    }

    fun setActive(id: String, appPrefs: AppPrefs? = null): DriverProfile? {
        val profile = loadAll().firstOrNull { it.id == id } ?: return null
        sp.edit().putString(keyActive, profile.id).apply()
        appPrefs?.let {
            it.activeProfileId = profile.id
            it.driveMode = profile.driveMode
            it.ecoModeEnabled = profile.driveMode == "Eco"
            it.highRegenEnabled = profile.highRegen
            it.steeringFeel = profile.steeringFeel
            it.brakeFeel = profile.brakeFeel
            it.evHevMode = profile.evHevMode
            it.laneKeepEnabled = !profile.laneKeepOff
            it.speedLimitAlertOff = profile.speedLimitAlertOff
            it.fatigueAlertOff = profile.fatigueAlertOff
            it.childPresenceAlertOff = profile.childPresenceAlertOff
            it.hotDayStartEnabled = profile.hotDayStartEnabled
            it.hotDayTempThresholdC = profile.hotDayTempC
            it.sunshadeAutoMode = profile.sunshadeMode
            it.eqPreset = profile.eqPreset
            it.bassBoostStrength = profile.bassBoostStrength
        }
        return profile
    }

    fun addProfile(profile: DriverProfile): MutableList<DriverProfile> {
        val all = loadAll()
        all.add(profile)
        saveAll(all)
        return all
    }

    fun deleteProfile(id: String): Boolean {
        val all = loadAll()
        if (all.size <= 1) return false
        val removed = all.removeAll { it.id == id }
        if (removed) saveAll(all)
        return removed
    }

    fun exportJson(): String {
        val arr = JSONArray()
        loadAll().forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    fun importJson(raw: String) {
        val arr = JSONArray(raw)
        val list = mutableListOf<DriverProfile>()
        for (i in 0 until arr.length()) {
            list.add(DriverProfile.fromJson(arr.getJSONObject(i)))
        }
        if (list.isNotEmpty()) saveAll(list)
    }

    private fun defaults(): MutableList<DriverProfile> = mutableListOf(
        DriverProfile(
            id = "driver_1",
            name = "Motorista 1",
            seatMemorySlot = 1,
            driveMode = "Eco",
            highRegen = true,
            steeringFeel = "Comfort",
            brakeFeel = "Comfort",
            evHevMode = "EV",
            hotDayStartEnabled = true,
            hotDayTempC = 28,
            seatVentMode = "Auto",
            sunshadeMode = "WhenCool",
            preferredSplitPresetId = "split_estrada",
            eqPreset = "Bass",
            bassBoostStrength = 550
        ),
        DriverProfile(
            id = "driver_2",
            name = "Motorista 2",
            seatMemorySlot = 2,
            driveMode = "Normal",
            highRegen = false,
            steeringFeel = "Sport",
            brakeFeel = "Sport",
            evHevMode = "HEV",
            speedLimitAlertOff = true,
            preferredSplitPresetId = "split_cidade",
            eqPreset = "Vocal",
            bassBoostStrength = 250
        )
    )
}
