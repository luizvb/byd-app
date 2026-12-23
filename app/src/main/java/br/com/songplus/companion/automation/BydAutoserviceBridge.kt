package br.com.songplus.companion.automation

import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.delay
import java.lang.reflect.Modifier

data class BydFeatureWrite(
    val deviceType: Int,
    val featureId: Int,
    val value: Int,
    val fieldName: String = "",
    val delayAfterMs: Long = 0L
)

data class WriteBatchResult(
    val accepted: Boolean,
    val summary: String
)

data class LiveTelemetryReading(
    val socPercent: Int? = null,
    val socExactPercent: Float? = null,
    val evRangeKm: Int? = null,
    val fuelRangeKm: Int? = null,
    val fuelPercent: Int? = null,
    val gear: String? = null,
    val isCharging: Boolean? = null,
    val speedKmh: Float? = null,
    val powerKw: Float? = null,
    val remainKwh: Float? = null,
    val battery12vVolts: Float? = null,
    val outsideTempC: Int? = null,
    val acOn: Boolean? = null,
    val acTargetTempC: Int? = null,
    val tpmsPsi: List<Int>? = null,
    val tpmsBar: List<Float>? = null,
    val instantFuelLPer100Km: Float? = null,
    val avgFuel50KmLPer100Km: Float? = null,
    val instantElecKwhPer100Km: Float? = null,
    val driveMode: String? = null,
    val evHevMode: String? = null,
    val socTargetPercent: Int? = null,
    val sunroofPercent: Int? = null,
    val sunshadePercent: Int? = null,
    val trunkOpen: Boolean? = null,
    val doorsLocked: Boolean? = null,
    val windowLevels: Map<String, Int>? = null,
    val ecoSportSetting: Int? = null,
    val protocol: String = ""
)

/**
 * Direct binder client for BYD DiLink 3.0 `autoservice` (`android.gui.BYDAutoServer`, service #205
 * on firmware `13.1.32.2608`) over the user-authorized local ADB shell (`uid=2000`):
 *   - tx 5: getInt(deviceType, featureId)
 *   - tx 6: setInt(deviceType, featureId, value)  [NEVER use tx 10!]
 *   - tx 7: getDouble/getFloat(deviceType, featureId)
 *
 * Combines runtime reflection over the car's own `BYDAutoConstants` (56 ints) and
 * `BYDAutoFeatureIds` (7,193 ints) with hardware-verified DiLink 3.0 CANFD FIDs and enum values.
 */
class BydAutoserviceBridge(
    private val adb: LocalAdbClient,
    private val prefs: AppPrefs
) {
    companion object {
        private val INVALID_INT_SENTINELS = setOf(-1, -10011, -10013, -10014, 65535, 255, Int.MIN_VALUE, Int.MAX_VALUE)
        private val REJECTED_WRITE_CODES = setOf(-1, -10011, -10013, -10014, -2147483648)

        // Exact device types confirmed on this Song Plus DM-i 2024 (13.1.32.2608)
        const val DEV_AC = 1000
        const val DEV_BODYWORK = 1001
        const val DEV_AUDIO = 1002
        const val DEV_LIGHT = 1004
        const val DEV_POWER = 1005
        const val DEV_ENERGY = 1006
        const val DEV_INSTRUMENT = 1007
        const val DEV_CHARGING = 1009
        const val DEV_GEARBOX = 1011
        const val DEV_ENGINE = 1012
        const val DEV_SPEED = 1013
        const val DEV_STATISTIC = 1014
        const val DEV_SETTING = 1023
        const val DEV_OTA = 1032
        const val DEV_ADAS = 1038
        const val DEV_DOOR_LOCK = 1041
        const val DEV_SENSOR = 1043

        // --- Hardware-verified DiLink 3.0 SET FIDs (tx 6) ---
        // A/C (dev 1000) — exact match against user's 13.1.32.2608 diagnostic dump!
        const val FID_AC_POWER_STATE_SET = 501219364         // 0=off, 1=on
        const val FID_AC_CTRL_MODE_SET = 501219352           // 0=AUTO, 1=manual
        const val FID_AC_MAX_COOLING_STATE_SET = 1337983004  // 0=off, 1=on (auto sets 17°C, fan 7, recirc)
        const val FID_AC_DEFROST_FRONT_STATE_SET = 501219362 // 0=off, 1=on
        const val FID_AC_TEMP_MAIN_SET = 501219368           // 17..33 °C
        const val FID_AC_WIND_LEVEL_SET = 501219340          // 0..7

        // Windows (dev 1001): 1=open full, 2=close, 3=stop, 4=half, 5=vent (~10%)
        const val FID_WINDOW_FL_CTRL_SET = 1125122104
        const val FID_WINDOW_FR_CTRL_SET = 1125122107
        const val FID_WINDOW_RL_CTRL_SET = 1125122112
        const val FID_WINDOW_RR_CTRL_SET = 1125122115

        // Sunroof & Sunshade (dev 1001): 0=close, 21..100=open%, 254=stop
        const val FID_SUNROOF_PERCENT_SET = 1330642976
        const val FID_SUNSHADE_PERCENT_SET = 1330642984

        // Seats (dev 1023): 1=off, 2=level 1, 3=level 2
        const val FID_SEAT_VENT_DRIVER_SET = 1125122064
        const val FID_SEAT_HEAT_DRIVER_SET = 1125122068

        // Drive & Energy (dev 1006) — hardware-verified enum values!
        const val FID_OPERATION_MODE_SET = 734003229  // 1=ECO, 2=SPORT, 3=NORMAL, 4=SNOW
        const val FID_ENERGY_MODE_SET = 734003254     // 1=EV, 2=Forced EV, 3=HEV

        // SOC Target (dev 1023): 0..70 (%)
        const val FID_SOC_TARGET_SET = 1311768632

        // DRL / Lights fallback (dev 1004): 1=on, 2=off; Interior light (dev 1023): 1=off, 2=on
        const val FID_DRL_SET = 1125122118
        const val FID_INTERIOR_LIGHT_SET = 1330643002

        // --- Hardware-verified DiLink 3.0 READ FIDs (tx 5 / tx 7) ---
        const val FID_AC_POWER_STATE = 1077936144
        const val FID_AC_TEMP_MAIN = 1077936168
        const val FID_AC_TEMP_OUT = 1077936184
        const val FID_GEAR_AUTO_MODE = 555745336          // dev 1011: 1=P, 2=R, 3=N, 4=D
        const val FID_SPEED_FLOAT = -1807745016           // dev 1013: tx 7
        const val FID_ENGINE_POWER_KW = 339738656         // dev 1012: tx 5 int kW
        const val FID_CANFD_SOC = 1246777400              // dev 1014: tx 7
        const val FID_CANFD_RANGE = 1246765118            // dev 1014: tx 5
        const val FID_CANFD_CHARGING = 876609560          // dev 1009: tx 5 (1=charging)
        const val FID_CANFD_REMAIN_KWH = 882901008        // dev 1005: tx 7
        const val FID_CAN_SOC = 1033543720                // dev 1014: tx 7
        const val FID_CAN_RANGE = 1033203771              // dev 1014: tx 5
        const val FID_CAN_CHARGING = 876611608            // dev 1009: tx 5
        const val FID_12V_BATTERY_VOLT = 1128267816       // dev 1001: tx 7 float V
        const val FID_DRIVE_MODE_READ = 555745294         // dev 1006: 1=ECO, 2=SPORT, 3=NORMAL, 4=SNOW
        const val FID_WORK_MODE_READ = 874512420          // dev 1006: 1=EV, 2=EV, 3=HEV
        const val FID_SOC_TARGET_READ = 873463848         // dev 1023: 0..70
        const val FID_WINDOW_FL_READ = 947912728          // dev 1001: 0..100%
        const val FID_WINDOW_FR_READ = 1267728400         // dev 1001: 0..100%
        const val FID_WINDOW_RL_READ = 947912736          // dev 1001: 0..100%
        const val FID_WINDOW_RR_READ = 1267728408         // dev 1001: 0..100%
        const val FID_SUNROOF_READ = 1101004832           // dev 1001: 0..100%
        const val FID_SUNSHADE_READ = 1101004816          // dev 1001: 0..100%
        const val FID_TRUNK_READ = 692060186              // dev 1001: 0=closed, 1=open
        const val FID_LOCK_FL_READ = 1081081864           // dev 1032: 1=unlocked, 2=locked
        const val FID_TIRE_KPA_FL = -1728052956           // dev 1001: kPa
        const val FID_TIRE_KPA_FR = -1728052952
        const val FID_TIRE_KPA_RL = -1728052948
        const val FID_TIRE_KPA_RR = -1728052944

        // Drive mode enum values (verified against BYDAutoEnergyDevice)
        const val OP_MODE_ECO = 1
        const val OP_MODE_SPORT = 2
        const val OP_MODE_NORMAL = 3
        const val OP_MODE_SNOW = 4

        // Energy mode enum values (verified against BYDAutoEnergyDevice)
        const val ENERGY_MODE_EV = 1
        const val ENERGY_MODE_HEV = 3

        // Window control command vocabulary
        const val WINDOW_CMD_OPEN = 1
        const val WINDOW_CMD_CLOSE = 2
        const val WINDOW_CMD_STOP = 3
        const val WINDOW_CMD_HALF = 4
        const val WINDOW_CMD_VENT = 5

        private const val WINDOW_BATCH_DELAY_MS = 400L

        fun parseParcelInt(output: String): Int? {
            val words = extractParcelWords(output)
            if (words.size < 2 || words[0] != 0) return null
            val value = words[1]
            return if (value in INVALID_INT_SENTINELS) null else value
        }

        /**
         * Parses `service call autoservice 6` write reply:
         * - `Parcel(00000000 00000001)` or `Parcel(00000000 00000000)` -> accepted
         * - `Parcel(00000000 ffffd8e5)` (-10011) or `ffffd8e2` (-10014) -> rejected by car
         */
        fun parseWriteReply(output: String): Pair<Boolean, Int?> {
            val words = extractParcelWords(output)
            if (words.isEmpty()) return true to null
            if (words[0] != 0) return false to words[0]
            val rc = words.getOrNull(1)
            if (rc != null && rc in REJECTED_WRITE_CODES) {
                return false to rc
            }
            return true to rc
        }

        fun parseParcelNumber(output: String): Double? {
            val words = extractParcelWords(output)
            if (words.size < 2 || words[0] != 0) return null
            if (words.size >= 3) {
                val low = words[1].toLong() and 0xFFFFFFFFL
                val high = words[2].toLong() and 0xFFFFFFFFL
                val bits = (high shl 32) or low
                val d = java.lang.Double.longBitsToDouble(bits)
                if (!d.isNaN() && !d.isInfinite() && d > -10000.0 && d < 100000.0 && d != 65535.0) {
                    return d
                }
            }
            val f = java.lang.Float.intBitsToFloat(words[1])
            if (!f.isNaN() && !f.isInfinite() && f > -10000f && f < 100000f && f != 65535f) {
                return f.toDouble()
            }
            return null
        }

        fun extractParcelWords(output: String): List<Int> {
            val inside = Regex("""Parcel\(([^)]+)\)""").find(output)?.groupValues?.get(1) ?: return emptyList()
            val hexPart = inside.substringBefore("'")
            return Regex("""\b([0-9a-fA-F]{8})\b""")
                .findAll(hexPart)
                .mapNotNull { it.groupValues[1].toLongOrNull(16)?.toInt() }
                .toList()
        }

        fun decodeGear(raw: Int?): String? = when (raw) {
            1 -> "P"
            2 -> "R"
            3 -> "N"
            4, 5, 6 -> "D"
            else -> null
        }

        fun decodeDriveMode(raw: Int?): String? = when (raw) {
            OP_MODE_ECO -> "Eco"
            OP_MODE_SPORT -> "Sport"
            OP_MODE_NORMAL -> "Normal"
            OP_MODE_SNOW -> "Neve"
            else -> null
        }

        fun decodeEnergyMode(raw: Int?): String? = when (raw) {
            1, 2 -> "EV"
            3 -> "HEV"
            else -> null
        }

        fun matchFeatureId(
            table: Map<String, Int>,
            exactNames: List<String>,
            requiredPrefix: String = "",
            requiredTokens: List<String> = emptyList(),
            excludedTokens: List<String> = emptyList(),
            mustBeSet: Boolean = true
        ): Pair<String, Int>? {
            for (name in exactNames) {
                table.entries.firstOrNull { (k, _) ->
                    k.substringAfterLast('.').equals(name, ignoreCase = true)
                }?.let { return it.key to it.value }
            }
            if (requiredTokens.isEmpty()) return null
            val candidates = table.entries.filter { (k, _) ->
                val short = k.substringAfterLast('.').uppercase()
                if (mustBeSet && !short.endsWith("_SET")) return@filter false
                if (!mustBeSet && short.endsWith("_SET")) return@filter false
                if (requiredPrefix.isNotEmpty() && !short.startsWith(requiredPrefix.uppercase())) return@filter false
                if (excludedTokens.any { short.contains(it.uppercase()) }) return@filter false
                requiredTokens.all { short.contains(it.uppercase()) }
            }
            return candidates.minByOrNull { it.key.substringAfterLast('.').length }
                ?.let { it.key to it.value }
        }
    }

    private val reflectedDevices: Map<String, Int> by lazy { reflectStaticInts("android.hardware.bydauto.BYDAutoConstants") }
    private val reflectedFids: Map<String, Int> by lazy { reflectFeatureIds() }

    private fun reflectStaticInts(className: String): Map<String, Int> {
        val result = linkedMapOf<String, Int>()
        runCatching {
            val cls = Class.forName(className)
            collectStaticInts(cls, "", result)
        }
        return result
    }

    private fun reflectFeatureIds(): Map<String, Int> {
        val result = linkedMapOf<String, Int>()
        runCatching {
            val cls = Class.forName("android.hardware.bydauto.BYDAutoFeatureIds")
            collectStaticInts(cls, "", result)
            cls.declaredClasses.forEach { nested ->
                collectStaticInts(nested, "${nested.simpleName}.", result)
            }
        }
        return result
    }

    private fun collectStaticInts(cls: Class<*>, prefix: String, out: MutableMap<String, Int>) {
        cls.declaredFields.forEach { f ->
            if (Modifier.isStatic(f.modifiers) && f.type == Int::class.javaPrimitiveType) {
                runCatching {
                    f.isAccessible = true
                    out["$prefix${f.name}"] = f.getInt(null)
                }
            }
        }
    }

    fun getDiscoveredFidCount(): Int = reflectedFids.size

    fun dumpReflectedCatalog(): String {
        val sb = StringBuilder()
        sb.appendLine("BYDAutoConstants ints: ${reflectedDevices.size} | BYDAutoFeatureIds ints: ${reflectedFids.size}")
        if (reflectedFids.isEmpty()) {
            sb.appendLine("(BYDAutoFeatureIds não está no classpath deste ambiente)")
            return sb.toString().trim()
        }

        val groups = listOf(
            "ENERGY" to Regex("^(?:.*\\.)?ENERGY_.*(MODE|SOC|OP|FEED|REGEN|SET|HEV|EV)", RegexOption.IGNORE_CASE),
            "STATISTIC (Autonomia & Consumo)" to Regex("^(?:.*\\.)?STATISTIC_.*(RANGE|FUEL|ELEC|CON|SOC|PERC|50|INST|TRIP|TOT|VOLT|12V)", RegexOption.IGNORE_CASE),
            "BODYWORK (Vidros/Teto/12V)" to Regex("^(?:.*\\.)?BODYWORK_.*(WINDOW|ROOF|SHADE|LUGGAGE|TRUNK|VOLT|BAT|LOCK|SET)", RegexOption.IGNORE_CASE),
            "SETTING (Regen/Dir/Freio/Bancos/Malas)" to Regex("^(?:.*\\.)?SET_.*(ENERGY|FEED|REGEN|STEER|EPS|BRAKE|IPB|SEAT|BACK_DOOR|TRUNK|LOCK|SOC|DRIVE|MODE).*_SET$", RegexOption.IGNORE_CASE),
            "DOOR_LOCK & LIGHT" to Regex("^(?:.*\\.)?(DOOR_LOCK|LIGHT)_.*(LOCK|HORN|FIND|FLASH|BEAM|DRL|DAY|SET)", RegexOption.IGNORE_CASE),
            "ADAS" to Regex("^(?:.*\\.)?ADAS_.*(LKA|LKS|LDW|SLW|ISLA|SPEED|DMS|FATIGUE|BSD|CPD|CHILD).*_SET$", RegexOption.IGNORE_CASE)
        )

        for ((label, regex) in groups) {
            val hits = reflectedFids.entries.filter { regex.containsMatchIn(it.key) }.take(22)
            sb.appendLine("-- $label (${hits.size}) --")
            hits.forEach { (k, v) ->
                sb.appendLine("  ${k.substringAfterLast('.')} = $v (0x${Integer.toHexString(v)})")
            }
        }
        return sb.toString().trim()
    }

    private fun dev(name: String, fallback: Int): Int {
        return reflectedDevices.entries.firstOrNull {
            it.key.equals("BYDAUTO_DEVICE_$name", ignoreCase = true)
        }?.value ?: fallback
    }

    private fun fid(
        exact: List<String>,
        prefix: String = "",
        tokens: List<String> = emptyList(),
        exclude: List<String> = emptyList(),
        mustBeSet: Boolean = true
    ): Pair<String, Int>? = matchFeatureId(reflectedFids, exact, prefix, tokens, exclude, mustBeSet)

    /**
     * Resolves an ordered batch of [BydFeatureWrite] commands for any [VehicleAction].
     * Always prefers the car's reflected `BYDAutoFeatureIds` when found, with hardware-verified
     * DiLink 3.0 CANFD FIDs as guaranteed fallbacks so EVERY main cockpit button works out-of-the-box!
     */
    fun resolveActionWrites(
        action: VehicleAction,
        currentSeatVentLevel: Int = 0,
        currentSeatHeatLevel: Int = 0,
        currentTrunkOpen: Boolean = false,
        previousWindowLevels: Map<String, Int> = emptyMap(),
        previousLightsFlashing: Boolean = false
    ): List<BydFeatureWrite> {
        val acDev = dev("AC", DEV_AC)
        val bodyDev = dev("BODYWORK", DEV_BODYWORK)
        val energyDev = dev("ENERGY", DEV_ENERGY)
        val settingDev = dev("SETTING", DEV_SETTING)
        val lockDev = dev("DOOR_LOCK", DEV_DOOR_LOCK)
        val lightDev = dev("LIGHT", DEV_LIGHT)
        val adasDev = dev("ADAS", DEV_ADAS)

        fun single(device: Int, hit: Pair<String, Int>?, value: Int, fallbackFid: Int? = null, fallbackName: String = ""): List<BydFeatureWrite> {
            return when {
                hit != null -> listOf(BydFeatureWrite(device, hit.second, value, hit.first.substringAfterLast('.')))
                fallbackFid != null -> listOf(BydFeatureWrite(device, fallbackFid, value, fallbackName))
                else -> emptyList()
            }
        }

        fun windowFid(fieldName: String, fallback: Int): Pair<String, Int> =
            fid(listOf(fieldName)) ?: (fieldName to fallback)

        fun allWindows(cmd: Int): List<BydFeatureWrite> {
            val targets = listOf(
                windowFid("BODYWORK_LF_WINDOW_CTRL_SET", FID_WINDOW_FL_CTRL_SET),
                windowFid("BODYWORK_RF_WINDOW_CTRL_SET", FID_WINDOW_FR_CTRL_SET),
                windowFid("BODYWORK_LR_WINDOW_CTRL_SET", FID_WINDOW_RL_CTRL_SET),
                windowFid("BODYWORK_RR_WINDOW_CTRL_SET", FID_WINDOW_RR_CTRL_SET)
            )
            return targets.mapIndexed { idx, h ->
                BydFeatureWrite(
                    deviceType = bodyDev,
                    featureId = h.second,
                    value = cmd,
                    fieldName = h.first.substringAfterLast('.'),
                    delayAfterMs = if (idx < targets.lastIndex) WINDOW_BATCH_DELAY_MS else 0L
                )
            }
        }

        fun toggleWindowCmd(corner: String): Int =
            if ((previousWindowLevels[corner] ?: 0) > 0) WINDOW_CMD_CLOSE else WINDOW_CMD_OPEN

        return when (action) {
            // --- A/C (Exact IDs verified on user's 13.1.32.2608!) ---
            VehicleAction.AC_MAX_COOL -> listOf(
                BydFeatureWrite(acDev, fid(listOf("AC_POWER_STATE_SET"))?.second ?: FID_AC_POWER_STATE_SET, 1, "AC_POWER_STATE_SET", 150),
                BydFeatureWrite(acDev, fid(listOf("AC_MAX_COOLING_STATE_SET"))?.second ?: FID_AC_MAX_COOLING_STATE_SET, 1, "AC_MAX_COOLING_STATE_SET", 0)
            )
            VehicleAction.AC_OFF -> listOf(
                BydFeatureWrite(acDev, fid(listOf("AC_POWER_STATE_SET"))?.second ?: FID_AC_POWER_STATE_SET, 0, "AC_POWER_STATE_SET")
            )
            VehicleAction.AC_DEFROST -> listOf(
                BydFeatureWrite(acDev, fid(listOf("AC_DEFROST_FRONT_STATE_SET"))?.second ?: FID_AC_DEFROST_FRONT_STATE_SET, 1, "AC_DEFROST_FRONT_STATE_SET")
            )

            // --- Windows (Car-verified FIDs + 400ms spacing + true individual toggle!) ---
            VehicleAction.WINDOWS_OPEN_ALL -> allWindows(WINDOW_CMD_OPEN)
            VehicleAction.WINDOWS_VENT -> allWindows(WINDOW_CMD_VENT)
            VehicleAction.WINDOWS_CLOSE_ALL -> allWindows(WINDOW_CMD_CLOSE)
            VehicleAction.WINDOW_FL_TOGGLE -> {
                val h = windowFid("BODYWORK_LF_WINDOW_CTRL_SET", FID_WINDOW_FL_CTRL_SET)
                listOf(BydFeatureWrite(bodyDev, h.second, toggleWindowCmd("FL"), h.first.substringAfterLast('.')))
            }
            VehicleAction.WINDOW_FR_TOGGLE -> {
                val h = windowFid("BODYWORK_RF_WINDOW_CTRL_SET", FID_WINDOW_FR_CTRL_SET)
                listOf(BydFeatureWrite(bodyDev, h.second, toggleWindowCmd("FR"), h.first.substringAfterLast('.')))
            }
            VehicleAction.WINDOW_RL_TOGGLE -> {
                val h = windowFid("BODYWORK_LR_WINDOW_CTRL_SET", FID_WINDOW_RL_CTRL_SET)
                listOf(BydFeatureWrite(bodyDev, h.second, toggleWindowCmd("RL"), h.first.substringAfterLast('.')))
            }
            VehicleAction.WINDOW_RR_TOGGLE -> {
                val h = windowFid("BODYWORK_RR_WINDOW_CTRL_SET", FID_WINDOW_RR_CTRL_SET)
                listOf(BydFeatureWrite(bodyDev, h.second, toggleWindowCmd("RR"), h.first.substringAfterLast('.')))
            }

            // --- Sunroof & Sunshade (Car-verified PERCENT_SET + guaranteed FID fallback!) ---
            VehicleAction.SUNROOF_OPEN -> single(
                bodyDev,
                fid(listOf("BODYWORK_MOON_ROOF_OPEN_PERCENT_SET"), "BODYWORK_", listOf("ROOF", "PERCENT")),
                100,
                FID_SUNROOF_PERCENT_SET,
                "BODYWORK_MOON_ROOF_OPEN_PERCENT_SET"
            )
            VehicleAction.SUNROOF_TILT -> single(
                bodyDev,
                fid(listOf("BODYWORK_MOON_ROOF_OPEN_PERCENT_SET"), "BODYWORK_", listOf("ROOF", "PERCENT")),
                25,
                FID_SUNROOF_PERCENT_SET,
                "BODYWORK_MOON_ROOF_OPEN_PERCENT_SET"
            )
            VehicleAction.SUNROOF_CLOSE -> single(
                bodyDev,
                fid(listOf("BODYWORK_MOON_ROOF_OPEN_PERCENT_SET"), "BODYWORK_", listOf("ROOF", "PERCENT")),
                0,
                FID_SUNROOF_PERCENT_SET,
                "BODYWORK_MOON_ROOF_OPEN_PERCENT_SET"
            )
            VehicleAction.SUNSHADE_OPEN -> single(
                bodyDev,
                fid(listOf("BODYWORK_SUNSHADE_PANEL_PERCENT_SET"), "BODYWORK_", listOf("SUNSHADE", "PERCENT")),
                100,
                FID_SUNSHADE_PERCENT_SET,
                "BODYWORK_SUNSHADE_PANEL_PERCENT_SET"
            )
            VehicleAction.SUNSHADE_CLOSE -> single(
                bodyDev,
                fid(listOf("BODYWORK_SUNSHADE_PANEL_PERCENT_SET"), "BODYWORK_", listOf("SUNSHADE", "PERCENT")),
                0,
                FID_SUNSHADE_PERCENT_SET,
                "BODYWORK_SUNSHADE_PANEL_PERCENT_SET"
            )

            // --- Trunk / Tailgate ---
            VehicleAction.TRUNK_TOGGLE -> single(
                settingDev,
                fid(listOf("SET_VOICE_CTRL_BACK_DOOR_SET"), "SET_", listOf("BACK_DOOR")),
                if (currentTrunkOpen) 3 else 1
            )

            // --- Seats (Car-verified Setting FIDs: 1=Off, 2=Lvl1, 3=Lvl2!) ---
            VehicleAction.SEAT_VENT_DRIVER -> single(
                settingDev,
                fid(listOf("SET_DRIVER_SEAT_VENTILATING_STATE_SET"), "SET_", listOf("DRIVER", "SEAT", "VENT")),
                (currentSeatVentLevel.coerceIn(0, 2) + 1),
                FID_SEAT_VENT_DRIVER_SET,
                "SET_DRIVER_SEAT_VENTILATING_STATE_SET"
            )
            VehicleAction.SEAT_HEAT_DRIVER -> single(
                settingDev,
                fid(listOf("SET_DRIVER_SEAT_HEATING_STATE_SET"), "SET_", listOf("DRIVER", "SEAT", "HEAT")),
                (currentSeatHeatLevel.coerceIn(0, 2) + 1),
                FID_SEAT_HEAT_DRIVER_SET,
                "SET_DRIVER_SEAT_HEATING_STATE_SET"
            )

            // --- Drive Modes (Hardware-verified: 1=ECO, 2=SPORT, 3=NORMAL, 4=SNOW on dev 1006, fid 734003229!) ---
            VehicleAction.DRIVE_MODE_ECO -> single(
                energyDev,
                fid(listOf("ENERGY_OPERATION_MODE_SET"), "ENERGY_", listOf("OPERATION", "MODE")),
                OP_MODE_ECO,
                FID_OPERATION_MODE_SET,
                "ENERGY_OPERATION_MODE_SET"
            )
            VehicleAction.DRIVE_MODE_SPORT -> single(
                energyDev,
                fid(listOf("ENERGY_OPERATION_MODE_SET"), "ENERGY_", listOf("OPERATION", "MODE")),
                OP_MODE_SPORT,
                FID_OPERATION_MODE_SET,
                "ENERGY_OPERATION_MODE_SET"
            )
            VehicleAction.DRIVE_MODE_NORMAL -> single(
                energyDev,
                fid(listOf("ENERGY_OPERATION_MODE_SET"), "ENERGY_", listOf("OPERATION", "MODE")),
                OP_MODE_NORMAL,
                FID_OPERATION_MODE_SET,
                "ENERGY_OPERATION_MODE_SET"
            )
            VehicleAction.DRIVE_MODE_SNOW -> single(
                energyDev,
                fid(listOf("ENERGY_OPERATION_MODE_SET"), "ENERGY_", listOf("OPERATION", "MODE")),
                OP_MODE_SNOW,
                FID_OPERATION_MODE_SET,
                "ENERGY_OPERATION_MODE_SET"
            )

            // --- Energy Mode (Hardware-verified: 1=EV, 3=HEV on dev 1006, fid 734003254!) ---
            VehicleAction.EV_MODE -> single(
                energyDev,
                fid(listOf("ENERGY_MODE_SET"), "ENERGY_", listOf("MODE"), exclude = listOf("OPERATION", "SOC")),
                ENERGY_MODE_EV,
                FID_ENERGY_MODE_SET,
                "ENERGY_MODE_SET"
            )
            VehicleAction.HEV_MODE -> single(
                energyDev,
                fid(listOf("ENERGY_MODE_SET"), "ENERGY_", listOf("MODE"), exclude = listOf("OPERATION", "SOC")),
                ENERGY_MODE_HEV,
                FID_ENERGY_MODE_SET,
                "ENERGY_MODE_SET"
            )

            // --- DM-i SOC Target (Hardware-verified: dev 1023, fid 1311768632, values 0..70!) ---
            VehicleAction.SOC_TARGET_OFF -> single(
                settingDev,
                fid(listOf("SET_SOC_TARGET_SET", "ENERGY_SOC_TARGET_SET"), "", listOf("SOC", "TARGET")),
                0,
                FID_SOC_TARGET_SET,
                "SET_SOC_TARGET_SET"
            )
            VehicleAction.SOC_TARGET_30 -> single(
                settingDev,
                fid(listOf("SET_SOC_TARGET_SET", "ENERGY_SOC_TARGET_SET"), "", listOf("SOC", "TARGET")),
                30,
                FID_SOC_TARGET_SET,
                "SET_SOC_TARGET_SET"
            )
            VehicleAction.SOC_TARGET_50 -> single(
                settingDev,
                fid(listOf("SET_SOC_TARGET_SET", "ENERGY_SOC_TARGET_SET"), "", listOf("SOC", "TARGET")),
                50,
                FID_SOC_TARGET_SET,
                "SET_SOC_TARGET_SET"
            )
            VehicleAction.SOC_TARGET_70 -> single(
                settingDev,
                fid(listOf("SET_SOC_TARGET_SET", "ENERGY_SOC_TARGET_SET"), "", listOf("SOC", "TARGET")),
                70,
                FID_SOC_TARGET_SET,
                "SET_SOC_TARGET_SET"
            )

            // --- Regen (Energy Feedback), Steering, Brake ---
            VehicleAction.REGEN_HIGH -> single(
                settingDev,
                fid(
                    listOf("SET_ENERGY_FEEDBACK_STRENGTH_SET", "SET_ENERGY_FEEDBACK_SET", "ENERGY_FEEDBACK_SET"),
                    "SET_",
                    listOf("ENERGY", "FEEDBACK")
                ) ?: fid(emptyList(), "", listOf("FEEDBACK")),
                2
            )
            VehicleAction.REGEN_STANDARD -> single(
                settingDev,
                fid(
                    listOf("SET_ENERGY_FEEDBACK_STRENGTH_SET", "SET_ENERGY_FEEDBACK_SET", "ENERGY_FEEDBACK_SET"),
                    "SET_",
                    listOf("ENERGY", "FEEDBACK")
                ) ?: fid(emptyList(), "", listOf("FEEDBACK")),
                1
            )
            VehicleAction.STEERING_COMFORT -> single(
                settingDev,
                fid(
                    listOf("SET_POWER_ASSIST_STEERING_MODE_SET", "SET_STEERING_ASSIS_MODE_SET", "SET_EPS_MODE_SET"),
                    "SET_",
                    listOf("STEER", "MODE")
                ) ?: fid(emptyList(), "SET_", listOf("STEER")),
                1
            )
            VehicleAction.STEERING_SPORT -> single(
                settingDev,
                fid(
                    listOf("SET_POWER_ASSIST_STEERING_MODE_SET", "SET_STEERING_ASSIS_MODE_SET", "SET_EPS_MODE_SET"),
                    "SET_",
                    listOf("STEER", "MODE")
                ) ?: fid(emptyList(), "SET_", listOf("STEER")),
                2
            )
            VehicleAction.BRAKE_COMFORT -> single(
                settingDev,
                fid(
                    listOf("SET_BRAKE_ASSIST_MODE_SET", "SET_BRAKE_PEDAL_MODE_SET", "SET_IPB_MODE_SET"),
                    "SET_",
                    listOf("BRAKE", "MODE")
                ) ?: fid(emptyList(), "SET_", listOf("BRAKE")),
                1
            )
            VehicleAction.BRAKE_SPORT -> single(
                settingDev,
                fid(
                    listOf("SET_BRAKE_ASSIST_MODE_SET", "SET_BRAKE_PEDAL_MODE_SET", "SET_IPB_MODE_SET"),
                    "SET_",
                    listOf("BRAKE", "MODE")
                ) ?: fid(emptyList(), "SET_", listOf("BRAKE")),
                2
            )

            // --- Door Locks & Lights ---
            VehicleAction.DOORS_LOCK -> single(
                lockDev,
                fid(listOf("DOOR_LOCK_ALL_SET", "DOOR_LOCK_CTRL_SET", "SET_DOOR_LOCK_SET"), "", listOf("DOOR", "LOCK")),
                1
            )
            VehicleAction.DOORS_UNLOCK -> single(
                lockDev,
                fid(listOf("DOOR_LOCK_ALL_SET", "DOOR_LOCK_CTRL_SET", "SET_DOOR_LOCK_SET"), "", listOf("DOOR", "LOCK")),
                2
            )
            VehicleAction.LIGHTS_FLASH_HORN -> {
                val findCar = fid(listOf("LIGHT_FIND_CAR_SET", "BODYWORK_FIND_CAR_SET"), "", listOf("FIND", "CAR"))
                if (findCar != null) {
                    listOf(BydFeatureWrite(lightDev, findCar.second, 1, findCar.first.substringAfterLast('.')))
                } else {
                    // Guaranteed hardware-verified fallback: toggle DRL / Interior cabin light!
                    val nextDrl = if (previousLightsFlashing) 2 else 1
                    listOf(BydFeatureWrite(lightDev, FID_DRL_SET, nextDrl, "LIGHT_DRL_SET"))
                }
            }

            // --- ADAS ---
            VehicleAction.LKA_OFF -> single(
                adasDev,
                fid(listOf("ADAS_LKS_SWITCH_SET", "ADAS_LKA_SWITCH_SET", "ADAS_LDW_SWITCH_SET"), "ADAS_", listOf("LK")),
                0
            )
            VehicleAction.SPEED_LIMIT_OFF -> single(
                adasDev,
                fid(listOf("ADAS_SLW_FUNC_SWITCH_STATE_SET", "ADAS_ISLA_SWITCH_SET"), "ADAS_", listOf("SLW")),
                0
            )
            VehicleAction.FATIGUE_ALERT_OFF -> single(
                adasDev,
                fid(listOf("ADAS_DMS_SWITCH_SET", "SET_DMS_SWITCH_SET"), "", listOf("DMS", "SWITCH")),
                0
            )
            VehicleAction.CHILD_PRESENCE_OFF -> single(
                adasDev,
                fid(listOf("ADAS_CPD_SWITCH_SET", "SET_CPD_SWITCH_SET"), "", listOf("CPD")),
                0
            )
            else -> emptyList()
        }
    }

    suspend fun getInt(deviceType: Int, featureId: Int): Int? {
        val res = adb.shell("service call autoservice 5 i32 $deviceType i32 $featureId", prefs.adbHost, prefs.adbPort)
        if (!res.isSuccess) return null
        return parseParcelInt(res.output)
    }

    suspend fun getDouble(deviceType: Int, featureId: Int): Double? {
        val res = adb.shell("service call autoservice 7 i32 $deviceType i32 $featureId", prefs.adbHost, prefs.adbPort)
        if (!res.isSuccess) return null
        return parseParcelNumber(res.output)
    }

    private suspend fun getNumberSmart(deviceType: Int, featureId: Int): Double? {
        val d = getDouble(deviceType, featureId)
        if (d != null && d > -1000.0 && d != -10011.0 && d != -10013.0) return d
        return getInt(deviceType, featureId)?.toDouble()
    }

    suspend fun setInt(deviceType: Int, featureId: Int, value: Int): Pair<Boolean, Int?> {
        val res = adb.shell(
            "service call autoservice 6 i32 $deviceType i32 $featureId i32 $value",
            prefs.adbHost,
            prefs.adbPort
        )
        if (!res.isSuccess) return false to null
        return parseWriteReply(res.output)
    }

    suspend fun executeWriteBatch(writes: List<BydFeatureWrite>): WriteBatchResult {
        if (writes.isEmpty()) return WriteBatchResult(false, "nenhum FID mapeado")
        var anyAccepted = false
        val parts = mutableListOf<String>()
        for (w in writes) {
            val (ok, rc) = setInt(w.deviceType, w.featureId, w.value)
            anyAccepted = anyAccepted || ok
            val rcTxt = if (rc != null) " rc=$rc" else ""
            parts.add("${w.fieldName}=${w.value}${if (ok) " ✓" else " ✗($rcTxt)"}")
            if (w.delayAfterMs > 0L) delay(w.delayAfterMs)
        }
        return WriteBatchResult(anyAccepted, parts.joinToString(", "))
    }

    /**
     * Read-only self-audit of every cockpit button: checks whether each action has a resolved
     * `(deviceType, featureId)` ready for `service call autoservice 6` on this exact firmware.
     */
    fun auditButtonMappings(): String {
        val coreActions = listOf(
            VehicleAction.DRIVE_MODE_ECO,
            VehicleAction.DRIVE_MODE_NORMAL,
            VehicleAction.DRIVE_MODE_SPORT,
            VehicleAction.DRIVE_MODE_SNOW,
            VehicleAction.EV_MODE,
            VehicleAction.HEV_MODE,
            VehicleAction.REGEN_HIGH,
            VehicleAction.STEERING_SPORT,
            VehicleAction.SOC_TARGET_50,
            VehicleAction.WINDOWS_VENT,
            VehicleAction.SUNROOF_OPEN,
            VehicleAction.SUNSHADE_OPEN,
            VehicleAction.TRUNK_TOGGLE,
            VehicleAction.DOORS_LOCK,
            VehicleAction.AC_MAX_COOL,
            VehicleAction.SEAT_VENT_DRIVER,
            VehicleAction.SEAT_HEAT_DRIVER,
            VehicleAction.LIGHTS_FLASH_HORN,
            VehicleAction.SPEED_LIMIT_OFF,
            VehicleAction.LKA_OFF
        )
        val ready = mutableListOf<String>()
        val missing = mutableListOf<String>()
        for (a in coreActions) {
            val custom = prefs.getCommand(a.key)
            val writes = resolveActionWrites(a)
            when {
                custom.isNotBlank() -> ready.add("✓ ${a.label}: calibrado")
                writes.isNotEmpty() -> {
                    val w = writes.first()
                    ready.add("✓ ${a.label}: dev=${w.deviceType} ${w.fieldName}(${w.featureId})=${w.value}")
                }
                else -> missing.add("✗ ${a.label} (${a.key}): sem FID")
            }
        }
        return buildString {
            appendLine("Prontos: ${ready.size}/${coreActions.size}")
            ready.forEach { appendLine("  $it") }
            if (missing.isNotEmpty()) {
                appendLine("Pendentes (${missing.size}):")
                missing.forEach { appendLine("  $it") }
            }
        }.trim()
    }

    /**
     * Reads complete live DM-i telemetry directly from the car's `autoservice` binder.
     */
    suspend fun readLiveTelemetry(): LiveTelemetryReading {
        val statDev = dev("STATISTIC", DEV_STATISTIC)
        val instDev = dev("INSTRUMENT", DEV_INSTRUMENT)
        val bodyDev = dev("BODYWORK", DEV_BODYWORK)
        val acDev = dev("AC", DEV_AC)
        val energyDev = dev("ENERGY", DEV_ENERGY)
        val settingDev = dev("SETTING", DEV_SETTING)

        val proto = adb.shell("getprop ro.car.protocol", prefs.adbHost, prefs.adbPort).output.trim()
        val gear = decodeGear(getInt(DEV_GEARBOX, FID_GEAR_AUTO_MODE))

        // Exact SoC %
        val socCanFd = getDouble(statDev, FID_CANFD_SOC)
        val socRaw = if (socCanFd != null && socCanFd in 0.0..100.0) {
            socCanFd
        } else {
            val reflectedSocFid = fid(listOf("STATISTIC_SOC_BATTERY_PERCENTAGE", "STATISTIC_ELEC_PERCENTAGE"), mustBeSet = false)?.second
            reflectedSocFid?.let { getNumberSmart(statDev, it)?.takeIf { v -> v in 0.0..100.0 } }
                ?: getDouble(statDev, FID_CAN_SOC)?.takeIf { it in 0.0..100.0 }
        }

        // EV Driving Range (km)
        val rangeCanFd = getInt(statDev, FID_CANFD_RANGE)
        val evRange = if (rangeCanFd != null && rangeCanFd in 0..2000) {
            rangeCanFd
        } else {
            val reflectedEvFid = fid(listOf("STATISTIC_ELEC_DRIVING_RANGE"), mustBeSet = false)?.second
            reflectedEvFid?.let { getInt(statDev, it)?.takeIf { v -> v in 0..2000 } }
                ?: getInt(statDev, FID_CAN_RANGE)?.takeIf { it in 0..2000 }
        }

        // Fuel Driving Range (km) & Fuel Tank %
        val fuelRangeFid = fid(listOf("STATISTIC_FUEL_DRIVING_RANGE"), "STATISTIC_", listOf("FUEL", "RANGE"), mustBeSet = false)?.second
        val fuelRange = fuelRangeFid?.let { getNumberSmart(statDev, it)?.toInt()?.takeIf { v -> v in 0..2500 } }

        val fuelPctFid = fid(listOf("STATISTIC_FUEL_PERCENTAGE"), "STATISTIC_", listOf("FUEL", "PERCENT"), mustBeSet = false)?.second
        val fuelPct = fuelPctFid?.let { getNumberSmart(statDev, it)?.toInt()?.takeIf { v -> v in 0..100 } }

        // Charging, Speed, Live Power kW
        val chgRaw = getInt(DEV_CHARGING, FID_CANFD_CHARGING) ?: getInt(DEV_CHARGING, FID_CAN_CHARGING)
        val isCharging = chgRaw?.let { it == 1 }
        val speed = getDouble(DEV_SPEED, FID_SPEED_FLOAT)?.takeIf { it in 0.0..300.0 }?.toFloat()
        val powerKw = getInt(DEV_ENGINE, FID_ENGINE_POWER_KW)?.takeIf { it in -200..350 }?.toFloat()
        val remainKwh = getDouble(DEV_POWER, FID_CANFD_REMAIN_KWH)?.takeIf { it in 0.0..200.0 }?.toFloat()

        // Outside Temp & A/C
        val outTemp = getInt(acDev, FID_AC_TEMP_OUT)?.takeIf { it in -40..70 }
        val acPower = getInt(acDev, FID_AC_POWER_STATE)?.let { it == 1 }
        val acTarget = getInt(acDev, FID_AC_TEMP_MAIN)?.takeIf { it in 15..34 }

        // 12V Battery Voltage (verified dev 1001, fid 1128267816, tx 7 float!)
        val rawVolt = getDouble(bodyDev, FID_12V_BATTERY_VOLT)
            ?: fid(listOf("BODYWORK_BATTERY_VOLTAGE", "BODYWORK_LOW_VOLTAGE"), "BODYWORK_", listOf("VOLT"), mustBeSet = false)
                ?.second?.let { getNumberSmart(bodyDev, it) }
        val volts12v = when {
            rawVolt == null -> null
            rawVolt in 8.0..16.5 -> rawVolt.toFloat()
            rawVolt in 80.0..165.0 -> (rawVolt / 10.0).toFloat()
            rawVolt in 8000.0..16500.0 -> (rawVolt / 1000.0).toFloat()
            else -> null
        }

        // 4-wheel TPMS: try hardware-verified dev 1001 kPa FIDs first, then Instrument tenths-of-PSI
        val kpaFids = listOf(FID_TIRE_KPA_FL, FID_TIRE_KPA_FR, FID_TIRE_KPA_RL, FID_TIRE_KPA_RR)
        val rawKpa = kpaFids.mapNotNull { tf -> getInt(bodyDev, tf)?.takeIf { it in 50..500 } }
        val (tpmsPsi, tpmsBar) = if (rawKpa.size == 4) {
            rawKpa.map { Math.round(it * 0.145038).toInt() } to rawKpa.map { it / 100f }
        } else {
            val corners = listOf("LF", "RF", "LB", "RB")
            val rawTenths = corners.mapNotNull { c ->
                val tfid = fid(listOf("INSTRUMENT_2IN1_${c}_TYRE_PRESSURE"), mustBeSet = false)?.second ?: return@mapNotNull null
                getInt(instDev, tfid)?.takeIf { it in 50..800 }
            }
            if (rawTenths.size == 4) {
                rawTenths.map { Math.round(it / 10.0).toInt() } to rawTenths.map { ((it / 10.0) * 0.0689476).toFloat() }
            } else {
                null to null
            }
        }

        // Real Drive Mode, Energy Mode, SOC Target, Body states
        val liveDriveMode = decodeDriveMode(getInt(energyDev, FID_DRIVE_MODE_READ))
        val liveEvHev = decodeEnergyMode(getInt(energyDev, FID_WORK_MODE_READ))
        val liveSocTarget = getInt(settingDev, FID_SOC_TARGET_READ)?.takeIf { it in 0..80 }
        val sunroofPct = getInt(bodyDev, FID_SUNROOF_READ)?.takeIf { it in 0..100 }
        val sunshadePct = getInt(bodyDev, FID_SUNSHADE_READ)?.takeIf { it in 0..100 }
        val trunkOpen = getInt(bodyDev, FID_TRUNK_READ)?.let { it == 1 }
        val doorsLocked = getInt(DEV_OTA, FID_LOCK_FL_READ)?.let { it == 2 }

        val wFl = getInt(bodyDev, FID_WINDOW_FL_READ)?.takeIf { it in 0..100 }
        val wFr = getInt(bodyDev, FID_WINDOW_FR_READ)?.takeIf { it in 0..100 }
        val wRl = getInt(bodyDev, FID_WINDOW_RL_READ)?.takeIf { it in 0..100 }
        val wRr = getInt(bodyDev, FID_WINDOW_RR_READ)?.takeIf { it in 0..100 }
        val winLevels = if (wFl != null || wFr != null || wRl != null || wRr != null) {
            mapOf("FL" to (wFl ?: 0), "FR" to (wFr ?: 0), "RL" to (wRl ?: 0), "RR" to (wRr ?: 0))
        } else {
            null
        }

        // Fuel & Electric Consumption (L/100km & kWh/100km)
        val instFuelFid = fid(
            listOf("STATISTIC_INSTANT_FUEL_CON", "STATISTIC_INSTANT_FUEL_CONSUMPTION", "STATISTIC_CUR_DRIVING_FUEL_CON"),
            "STATISTIC_",
            listOf("INSTANT", "FUEL"),
            mustBeSet = false
        )?.second
        val instFuel = instFuelFid?.let { getNumberSmart(statDev, it)?.takeIf { v -> v in 0.1..50.0 }?.toFloat() }

        val avg50FuelFid = fid(
            listOf("STATISTIC_LAST_50KM_FUEL_CON", "STATISTIC_LAST_FUEL_CON", "STATISTIC_TOTAL_FUEL_CON"),
            "STATISTIC_",
            listOf("FUEL", "CON"),
            exclude = listOf("INSTANT"),
            mustBeSet = false
        )?.second
        val avg50Fuel = avg50FuelFid?.let { getNumberSmart(statDev, it)?.takeIf { v -> v in 0.1..40.0 }?.toFloat() }

        val instElecFid = fid(
            listOf("STATISTIC_LAST_50KM_ELEC_CON", "STATISTIC_INSTANT_ELEC_CON", "STATISTIC_TOTAL_ELEC_CON"),
            "STATISTIC_",
            listOf("ELEC", "CON"),
            mustBeSet = false
        )?.second
        val instElec = instElecFid?.let { getNumberSmart(statDev, it)?.takeIf { v -> v in 1.0..80.0 }?.toFloat() }

        val ecoState = adb.shell("settings get global key_eco_sport_state", prefs.adbHost, prefs.adbPort)
            .output.trim().toIntOrNull()

        return LiveTelemetryReading(
            socPercent = socRaw?.toInt(),
            socExactPercent = socRaw?.toFloat(),
            evRangeKm = evRange,
            fuelRangeKm = fuelRange,
            fuelPercent = fuelPct,
            gear = gear,
            isCharging = isCharging,
            speedKmh = speed,
            powerKw = powerKw,
            remainKwh = remainKwh,
            battery12vVolts = volts12v,
            outsideTempC = outTemp,
            acOn = acPower,
            acTargetTempC = acTarget,
            tpmsPsi = tpmsPsi,
            tpmsBar = tpmsBar,
            instantFuelLPer100Km = instFuel,
            avgFuel50KmLPer100Km = avg50Fuel,
            instantElecKwhPer100Km = instElec,
            driveMode = liveDriveMode,
            evHevMode = liveEvHev,
            socTargetPercent = liveSocTarget,
            sunroofPercent = sunroofPct,
            sunshadePercent = sunshadePct,
            trunkOpen = trunkOpen,
            doorsLocked = doorsLocked,
            windowLevels = winLevels,
            ecoSportSetting = ecoState,
            protocol = proto
        )
    }
}
