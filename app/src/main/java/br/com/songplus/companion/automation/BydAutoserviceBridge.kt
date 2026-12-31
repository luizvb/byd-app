package br.com.songplus.companion.automation

import android.os.Build
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.reflect.Modifier
import kotlin.math.abs

data class BydFeatureWrite(
    val deviceType: Int,
    val featureId: Int,
    val value: Int,
    val fieldName: String = "",
    val delayAfterMs: Long = 0L,
    val optional: Boolean = false,
    val verifyReadFid: Int? = null,
    val verifyExpectedValues: Set<Int> = emptySet()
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
    val acAutoMode: Boolean? = null,
    val acCompressorOn: Boolean? = null,
    val acMaxCool: Boolean? = null,
    val acDualZone: Boolean? = null,
    val acTargetTempC: Int? = null,
    val acPassengerTempC: Int? = null,
    val acFanLevel: Int? = null,
    val acCycleMode: AcCycleMode? = null,
    val acFrontDefrost: Boolean? = null,
    val acRearDefrost: Boolean? = null,
    val acAirPurifier: Boolean? = null,
    val seatDriverVentLevel: Int? = null,
    val seatDriverHeatLevel: Int? = null,
    val seatPassVentLevel: Int? = null,
    val seatPassHeatLevel: Int? = null,
    val tpmsPsi: List<Int>? = null,
    val tpmsBar: List<Float>? = null,
    val instantFuelLPer100Km: Float? = null,
    val avgFuel50KmLPer100Km: Float? = null,
    val instantElecKwhPer100Km: Float? = null,
    val driveMode: String? = null,
    val driveModeAmbiguousEcoNormal: Boolean = false,
    val evHevMode: String? = null,
    val highRegen: Boolean? = null,
    val steeringFeel: String? = null,
    val brakeFeel: String? = null,
    val laneAssistMode: String? = null,
    val laneAssistFeel: String? = null,
    val socTargetPercent: Int? = null,
    val sunroofPercent: Int? = null,
    val sunshadePercent: Int? = null,
    val trunkOpen: Boolean? = null,
    val doorsLocked: Boolean? = null,
    val windowLevels: Map<String, Int>? = null,
    val ecoSportSetting: Int? = null,
    val odometerKm: Float? = null,
    val bodyworkPowerLevel: Int? = null,
    val roadSlopePercent: Int? = null,
    val pm25InsideUgM3: Int? = null,
    val pm25OutsideUgM3: Int? = null,
    val epbState: Int? = null,
    val batterySohPercent: Int? = null,
    val batteryTempHighC: Int? = null,
    val batteryTempLowC: Int? = null,
    val batteryTempAvgC: Int? = null,
    val chargingRestMinutes: Int? = null,
    val chargingAcCoverOpen: Boolean? = null,
    val chargingGunState: Int? = null,
    val chargingBatteryVoltV: Float? = null,
    val chargingCurrentA: Float? = null,
    val chargingPowerKw: Float? = null,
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
    private val prefs: AppPrefs,
    private val fidTableOverride: Map<String, Int>? = null,
    val writeLogger: BydWriteLogger? = null
) {
    companion object {
        // Universal BYD invalid-reading sentinels (255 is NOT here because 255 kPa / 255 km are valid;
        // 8-bit status fields enforce explicit ranges via parseBool01 / takeIf).
        private val INVALID_INT_SENTINELS = setOf(
            -1, -10011, -10013, -10014, 65535, 1048575, Int.MIN_VALUE, Int.MAX_VALUE
        )

        // Definitive rejections from native autoservice / HAL (unsupported, invalid param, denied)
        private val HARD_REJECTED_WRITE_CODES = setOf(
            -10011, -10013, -10014, -2147482645 // AC_COMMAND_INVALID_VALUE
        )

        // Ambiguous return codes frequently returned by BYDAutoAcDevice / CAN bridge even after
        // the target ECU physically applied the command (verified via read-back when available)
        private val AMBIGUOUS_WRITE_CODES = setOf(
            -1,           // BYDAUTO_RES_ERROR / async CAN ACK missed
            -2147482648,  // AC_COMMAND_FAILED (0x800003e8)
            -2147482647,  // AC_COMMAND_BUSY (0x800003e9)
            -2147482646,  // AC_COMMAND_TIMEOUT (0x800003ea)
            Int.MIN_VALUE // BYDAUTO_VALUE_INVALID (0x80000000)
        )

        private val REJECTED_WRITE_CODES = HARD_REJECTED_WRITE_CODES + AMBIGUOUS_WRITE_CODES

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
        // A/C (dev 1000) — verified against user's 13.1.32.2608 diagnostic dump + BYDAutoAcDevice
        const val FID_AC_WIND_LEVEL_SET = 501219340               // 0x1de0000c: 0..7
        const val FID_AC_COMPRESSOR_MODE_SET = 501219344          // 0x1de00010: 0=off, 1=on
        const val FID_AC_TEMPCTRL_SEPARATE_STATE_SET = 501219346  // 0x1de00012: 0=SYNC, 1=DUAL
        const val FID_AC_CTRL_MODE_SET = 501219352                // 0x1de00018: 0=AUTO, 1=manual
        const val FID_AC_CYCLE_MODE_SET = 501219355               // 0x1de0001b: 0=external, 1=internal
        const val FID_AC_DEFROST_REAR_STATE_SET = 501219357       // 0x1de0001d: 0=off, 1=on
        const val FID_AC_DEFROST_FRONT_STATE_SET = 501219362      // 0x1de00022: 0=off, 1=on
        const val FID_AC_POWER_STATE_SET = 501219364              // 0x1de00024: 0=off, 1=on
        const val FID_AC_TEMP_MAIN_SET = 501219368                // 0x1de00028: 17..33 °C
        const val FID_AC_TEMP_DEPUTY_SET = 501219376              // 0x1de00030: 17..33 °C
        const val FID_AC_QUICK_CLEAN_AIR_SET = 1330642960         // 0x4f500010: 0=off, 1=on (PM2.5 quick clean)
        const val FID_AC_AUTO_CLEAN_AIR_SET = 1337982992          // 0x4fc00010: 0=off, 1=on
        const val FID_AC_MAX_COOLING_STATE_SET = 1337983004       // 0x4fc0001c: 0=off, 1=on

        // Windows (dev 1001): 1=open full, 2=close, 3=stop, 4=half, 5=vent (~10%)
        const val FID_WINDOW_FL_CTRL_SET = 1125122104
        const val FID_WINDOW_FR_CTRL_SET = 1125122107
        const val FID_WINDOW_RL_CTRL_SET = 1125122112
        const val FID_WINDOW_RR_CTRL_SET = 1125122115

        // Sunroof & Sunshade (dev 1001): 0=close, 21..100=open%, 254=stop
        const val FID_SUNROOF_PERCENT_SET = 1330642976
        const val FID_SUNSHADE_PERCENT_SET = 1330642984

        // Front Seats (dev 1023): 1=off, 2=level 1, 3=level 2
        const val FID_SEAT_VENT_DRIVER_SET = 1125122064           // 0x43100010
        const val FID_SEAT_HEAT_DRIVER_SET = 1125122068           // 0x43100014
        const val FID_SEAT_VENT_PASSENGER_SET = 1125122072        // 0x43100018
        const val FID_SEAT_HEAT_PASSENGER_SET = 1125122076        // 0x4310001c

        // Trunk & Door Locks (dev 1023 — DEV_SETTING, NOT read-only DEV_DOOR_LOCK 1041!)
        const val FID_TRUNK_VOICE_CTRL_SET = 1125122080           // 0x43100020: 1=open, 3=close
        const val FID_CAR_DOOR_LOCK_SET = 515647                  // 0x0007de3f: 1=lock, 0=unlock

        // Seat enum conversion helper: UI level 0..2 <-> BYD SDK 1..3
        fun seatLevelToSdk(level: Int): Int = level.coerceIn(0, 2) + 1
        fun sdkToSeatLevel(raw: Int?): Int? = when (raw) {
            1 -> 0
            2 -> 1
            3 -> 2
            else -> null
        }

        // Drive & Energy (dev 1006)
        // IMPORTANT: BYDAutoEnergyDevice uses TWO DIFFERENT axes:
        //   - READ  (ENERGY_OPERATION_MODE     = 555745294): 1=Eco, 2=Sport, 3=Normal, 4=Snow
        //   - WRITE (ENERGY_OPERATION_MODE_SET = 734003229): 1=Normal, 2=Eco, 3=Sport, 4=Snow
        const val FID_OPERATION_MODE_SET = 734003229              // 0x2bc0001d
        const val FID_ENERGY_MODE_SET = 734003254                 // 0x2bc00036: 1=EV, 2=Forced EV, 3=HEV
        const val FID_ROAD_SURFACE_MODE_SET = 977545              // 0x000eea89: 1=Common, 2=Snow

        // Driving Feel & SOC Target (dev 1023 = DEV_SETTING)
        const val FID_SOC_TARGET_SET = 1311768632                 // 0x4e300038: 0..70 (%)
        const val FID_REGEN_FEEDBACK_SET = 1311768613             // 0x4e300025: SET_DR_ENERGY_FB_SET
        const val FID_STEERING_ASSIST_SET = 1311768610            // 0x4e300022: SET_DR_ST_ASSIS_SET (1=Comfort, 2=Sport)

        // ADAS & IPB Brake Pedal Feel (dev 1038 = DEV_ADAS)
        const val FID_BRAKE_FOOT_SENSE_SET = 944766988            // 0x3850000c: 2=Comfort/Normal, 1=Sport
        const val FID_LKS_SENSITIVITY_SET = 944767012             // 0x38500024: 0=Normal(Intelligence), 1=Sport(Standard)
        const val FID_LKS_MODE_SET = 944767016                    // 0x38500028: 0=Off, 1=LDW, 2=LKA
        const val FID_SLW_SWITCH_SET = 850452531                  // 0x32b0e033: 1=Off, 2=On

        // Lights (dev 1004): double flash hazard / DRL fallback
        const val FID_DOUBLE_FLASH_SET = 960495667                // 0x39400033: 1=on, 2=off
        const val FID_DRL_SET = 1125122118                        // 0x43100046: 1=on, 2=off
        const val FID_INTERIOR_LIGHT_SET = 1330643002

        // --- Hardware-verified DiLink 3.0 READ FIDs (tx 5 / tx 7) ---
        // A/C (dev 1000)
        const val FID_AC_COMPRESSOR_MODE = 1077936137             // 0x40400009
        const val FID_AC_POWER_STATE = 1077936144                 // 0x40400010
        const val FID_AC_CTRL_MODE = 1077936146                   // 0x40400012 (0=AUTO, 1=Manual)
        const val FID_AC_CYCLE_MODE = 1077936148                  // 0x40400014 (0=external, 1=internal)
        const val FID_AC_DEFROST_FRONT_STATE = 1077936150         // 0x40400016
        const val FID_AC_WIND_LEVEL = 1077936156                  // 0x4040001c (0..7)
        const val FID_AC_TEMPCTRL_SEPARATE_STATE = 1077936164     // 0x40400024 (0=SYNC, 1=DUAL)
        const val FID_AC_TEMP_MAIN = 1077936168                   // 0x40400028
        const val FID_AC_TEMP_DEPUTY = 1077936176                 // 0x40400030
        const val FID_AC_TEMP_OUT = 1077936184                    // 0x40400038
        const val FID_AC_DEFROST_REAR_STATE = 1128267825          // 0x43400031
        const val FID_AC_MAX_COOLING_STATE = 1314914324           // 0x4e600014
        const val FID_AC_QUICK_CLEAN_AIR = 1033895944             // 0x3da00008

        // Front Seats READ (dev 1023)
        const val FID_SEAT_VENT_DRIVER_READ = 1335885832          // 0x4fa00008
        const val FID_SEAT_HEAT_DRIVER_READ = 1335885835          // 0x4fa0000b
        const val FID_SEAT_VENT_PASSENGER_READ = 1335885840       // 0x4fa00010
        const val FID_SEAT_HEAT_PASSENGER_READ = 1335885843       // 0x4fa00013

        // Core Vehicle Telemetry READ
        const val FID_GEAR_AUTO_MODE = 555745336                  // dev 1011: 1=P, 2=R, 3=N, 4=D
        const val FID_SPEED_FLOAT = -1807745016                   // dev 1013: tx 7
        const val FID_ENGINE_POWER_KW = 339738656                 // dev 1012: tx 5 int kW
        const val FID_CANFD_SOC = 1246777400                      // dev 1014: tx 7
        const val FID_CANFD_RANGE = 1246765118                    // dev 1014: tx 5
        const val FID_FUEL_RANGE_READ = 1246773304                // dev 1014: STATISTIC_FUEL_DRIVING_RANGE
        const val FID_FUEL_RANGE_YUN_READ = 1032863771            // dev 1014: STATISTIC_FUEL_DRIVING_RANGE_YUN
        const val FID_FUEL_PERCENT_READ = 1246785600              // dev 1014: STATISTIC_FUEL_PERCENTAGE
        const val FID_INSTANT_FUEL_CONSUME = 1246760996           // dev 1014: STATISTIC_INSTANT_FUEL_CONSUME
        const val FID_LAST_50KM_FUEL_CON = 1246785586             // dev 1014: STATISTIC_LAST_50KM_EQUAL_FUEL_CON
        const val FID_LAST_FUEL_CON_PHM = 1032863782              // dev 1014: STATISTIC_LAST_FUEL_CON_PHM
        const val FID_LAST_ELEC_CON_PHM = 1032863794              // dev 1014: STATISTIC_LAST_ELEC_CON_PHM
        const val FID_TOTAL_ELEC_CON_PHM = 1246761008             // dev 1014: STATISTIC_TOTAL_ELEC_CON_PHM
        const val FID_INSTANT_EV_CONSUME = 1146093616             // dev 1014: STATISTIC_INSTANT_EV_CONSUME
        const val FID_TOTAL_MILEAGE = 1246765072                  // dev 1014: STATISTIC_TOTAL_MILEAGE
        const val FID_CANFD_CHARGING = 876609560                  // dev 1009: tx 5 (1=charging)
        const val FID_CANFD_REMAIN_KWH = 882901008                // dev 1005: tx 7
        const val FID_CAN_SOC = 1033543720                        // dev 1014: tx 7
        const val FID_CAN_RANGE = 1033203771                      // dev 1014: tx 5
        const val FID_CAN_CHARGING = 876611608                    // dev 1009: tx 5
        const val FID_12V_BATTERY_VOLT = 1128267816               // dev 1001: tx 7 float V
        const val FID_DRIVE_MODE_READ = 555745294                 // dev 1006: 1=ECO, 2=SPORT, 3=NORMAL, 4=SNOW
        const val FID_ROAD_SURFACE_MODE_READ = 603979827          // dev 1006: 1=Common, 2=Snow
        const val FID_WORK_MODE_READ = 874512420                  // dev 1006: ENERGY_MODE_INSTRUMENT (1/2=EV, 3=HEV)
        const val FID_WORK_MODE_READ_50 = 874512424               // dev 1006: ENERGY_MODE_INSTRUMENT_50
        const val FID_SOC_TARGET_READ = 873463848                 // dev 1023: 0..70
        const val FID_REGEN_FEEDBACK_READ = 873463842             // dev 1023: SET_DR_ENERGY_FB
        const val FID_STEERING_ASSIST_READ = 616562704            // dev 1023: SET_DR_ST_ASSIS (1=Comfort, 2=Sport)
        const val FID_BRAKE_FOOT_SENSE_READ = 305135629           // dev 1038: ADAS_CMD_BRAKE_FOOT_SENSE (0/2=Normal, 1=Sport)
        const val FID_LKS_MODE_READ = 828375054                   // dev 1038: ADAS_LKS_MODE
        const val FID_LKS_SENSITIVITY_READ = 828375056            // dev 1038: ADAS_LKS_SENSITIVITY
        const val FID_SLW_SWITCH_READ = 535834664                 // dev 1038: ADAS_SLW_FUNC_SWITCH_STATE (1=Off, 2=On)
        const val FID_WINDOW_FL_READ = 947912728                  // dev 1001: 0..100%
        const val FID_WINDOW_FR_READ = 1267728400                 // dev 1001: 0..100%
        const val FID_WINDOW_RL_READ = 947912736                  // dev 1001: 0..100%
        const val FID_WINDOW_RR_READ = 1267728408                 // dev 1001: 0..100%
        const val FID_SUNROOF_OPEN_PERCENT_READ = 1101004808      // dev 1001: BODYWORK_MOON_ROOF_OPEN_PERCENT (0..100%)
        const val FID_SUNROOF_READ = 1101004832                   // dev 1001: BODYWORK_SUNROOF_STATE fallback
        const val FID_SUNSHADE_READ = 1101004816                  // dev 1001: 0..100%
        const val FID_TRUNK_READ = 692060186                      // dev 1001: 0=closed, 1=open
        const val FID_DOOR_LOCK_LF_READ = 960495668               // dev 1041: 1=unlocked, 2=locked
        const val FID_LOCK_FL_READ = 1081081864                   // dev 1032: 1=unlocked, 2=locked (fallback)
        const val FID_TIRE_KPA_FL = -1728052956                   // dev 1001: kPa
        const val FID_TIRE_KPA_FR = -1728052952
        const val FID_TIRE_KPA_RL = -1728052948
        const val FID_TIRE_KPA_RR = -1728052944

        // Candidate extended read-only FIDs (guarded by reflection preference, range checks & cooldown on 13.1.32.2608)
        const val FID_GEARBOX_EPB_STATE = 562036753               // dev 1011: 0=releasing, 1=released, 2=applying, 3=applied, 4=fault
        const val FID_CHARGING_GUN_CONNECT_STATE = 0x34400832     // dev 1009: 1=none, 2=AC, ...
        const val FID_CHARGING_AC_COVER_STATE = 0x12D00012        // dev 1009: 0=closed, 1=open
        const val FID_CHARGING_FULL_REST_HOUR = 0x44500818        // dev 1009: hours
        const val FID_CHARGING_FULL_REST_MINUTE = 0x44500820      // dev 1009: minutes
        const val FID_CHARGING_BATTERY_VOLT = 0x44400808          // dev 1009: V (int)
        const val FID_CHARGING_CURRENT = 0x44400818               // dev 1009: A (tx 7 double!)
        const val FID_STATISTIC_BATTERY_SOH = 0x44400828          // dev 1014: %
        const val FID_STATISTIC_BATTERY_TEMP_HIGH = 0x44700820    // dev 1014: raw - 40 °C
        const val FID_STATISTIC_BATTERY_TEMP_AVG = 0x44700838     // dev 1014: raw - 40 °C
        const val FID_STATISTIC_BATTERY_TEMP_LOW = 0x44700810     // dev 1014: raw - 40 °C

        // Drive mode READ enum values (`ENERGY_OPERATION_MODE` = 555745294)
        const val OP_MODE_READ_ECO = 1
        const val OP_MODE_READ_SPORT = 2
        const val OP_MODE_READ_NORMAL = 3
        const val OP_MODE_READ_SNOW = 4

        // Drive mode WRITE enum values (`ENERGY_OPERATION_MODE_SET` = 734003229 direct autoservice!)
        // BYDAutoEnergyDevice.setOperationMode() remaps Normal(3)->1, Eco(1)->2, Sport(2)->3, Snow(4)->4.
        const val OP_MODE_WRITE_NORMAL = 1
        const val OP_MODE_WRITE_ECO = 2
        const val OP_MODE_WRITE_SPORT = 3
        const val OP_MODE_WRITE_SNOW = 4

        const val ROAD_SURFACE_COMMON = 1
        const val ROAD_SURFACE_SNOW = 2

        // Energy mode enum values (verified against BYDAutoEnergyDevice)
        const val ENERGY_MODE_EV = 1
        const val ENERGY_MODE_HEV = 3

        // DiLink 3.0 fallback enum values (dynamically overridden via BYDAuto*Device reflection on the car)
        const val REGEN_STANDARD_FALLBACK = 1
        const val REGEN_LARGE_FALLBACK = 2
        const val STEERING_COMFORT = 1
        const val STEERING_SPORT = 2
        const val BRAKE_SPORT_SET = 1
        const val BRAKE_COMFORT_SET = 2
        const val LKS_SENS_NORMAL = 0
        const val LKS_SENS_SPORT = 1
        const val SLW_OFF = 1
        const val SLW_ON = 2
        const val DOOR_UNLOCK = 0
        const val DOOR_LOCK = 1

        // Window control command vocabulary
        const val WINDOW_CMD_OPEN = 1
        const val WINDOW_CMD_CLOSE = 2
        const val WINDOW_CMD_STOP = 3
        const val WINDOW_CMD_HALF = 4
        const val WINDOW_CMD_VENT = 5

        private const val WINDOW_BATCH_DELAY_MS = 400L
        private const val READBACK_VERIFY_DELAY_MS = 180L
        private const val EXTENDED_PROBE_COOLDOWN_MS = 300_000L

        fun normalizeWindowPercent(raw: Int?): Int? =
            raw?.takeIf { it in 0..100 }?.let { if (it >= 95) 100 else it }

        fun decodeBatteryTempC(raw: Int?): Int? =
            raw?.takeIf { it in 1..140 }?.minus(40)

        fun parseParcelInt(output: String): Int? {
            val words = extractParcelWords(output)
            if (words.size < 2 || words[0] != 0) return null
            val value = words[1]
            return if (value in INVALID_INT_SENTINELS) null else value
        }

        private fun parseBool01(raw: Int?): Boolean? = when (raw) {
            0 -> false
            1 -> true
            else -> null
        }

        fun isAutoserviceUnavailableOutput(output: String, error: String): Boolean {
            val combined = "$output $error"
            return combined.contains("does not exist", ignoreCase = true) ||
                combined.contains("not found", ignoreCase = true) ||
                combined.contains("permission denied", ignoreCase = true) ||
                combined.contains("avc: denied", ignoreCase = true) ||
                combined.contains("securityexception", ignoreCase = true) ||
                combined.contains("could not get service", ignoreCase = true)
        }

        /**
         * Parses `service call autoservice 6` write reply:
         * - 1-word native `BYDAutoServer` reply (hardware-observed on DiLink 3.0 `13.1.32.2608`):
         *   `Parcel(00000001)` (`1` = true/accepted) or `Parcel(00000000)` (`0` = BYDAUTO_RES_OK) -> accepted;
         *   negative/rejected code (e.g. `Parcel(ffffffff)` = -1, `Parcel(ffffd8e5)` = -10011) -> rejected.
         * - 2+-word AIDL reply:
         *   `Parcel(00000000 00000001)` or `Parcel(00000000 00000000)` -> accepted;
         *   `Parcel(00000000 ffffd8e5)` (-10011) or `ffffd8e2` (-10014) -> rejected by car;
         *   `Parcel(00000000 ffffffff)` (-1) or `800003ea` (-2147482646) -> ambiguous (verified via read-back in [executeWriteBatch]);
         *   non-zero Binder exception header in `words[0]` (e.g. EX_SECURITY = -1 + UTF-16 message) -> rejected.
         * - Empty / non-Parcel output -> fail-closed `false to null`.
         */
        fun parseWriteReply(output: String): Pair<Boolean, Int?> {
            val words = extractParcelWords(output)
            if (words.isEmpty()) {
                return false to null
            }
            if (words.size == 1) {
                val rc = words[0]
                if (rc in REJECTED_WRITE_CODES || rc < 0) {
                    return false to rc
                }
                return true to rc
            }
            if (words[0] != 0) return false to words[0]
            val rc = words.getOrNull(1)
            if (rc != null && rc in REJECTED_WRITE_CODES) {
                return false to rc
            }
            return true to rc
        }

        fun isAmbiguousWriteCode(rc: Int?): Boolean = rc != null && rc in AMBIGUOUS_WRITE_CODES

        fun isHardRejectedWriteCode(rc: Int?): Boolean = rc != null && rc in HARD_REJECTED_WRITE_CODES

        fun parseParcelNumber(output: String): Double? {
            val words = extractParcelWords(output)
            if (words.size < 2 || words[0] != 0) return null
            if (words.size >= 3) {
                if (words[2] == 0 && words[1] in INVALID_INT_SENTINELS) return null
                val low = words[1].toLong() and 0xFFFFFFFFL
                val high = words[2].toLong() and 0xFFFFFFFFL
                val bits = (high shl 32) or low
                val d = java.lang.Double.longBitsToDouble(bits)
                val isSubnormalGarbage = (words[1] != 0 || words[2] != 0) && abs(d) < 1e-6
                if (!isSubnormalGarbage && !d.isNaN() && !d.isInfinite() &&
                    d > -10000.0 && d < 100000.0 &&
                    d != 65535.0 && d != 1048575.0 &&
                    d != -10011.0 && d != -10013.0 && d != -10014.0
                ) {
                    return d
                }
            }
            if (words[1] in INVALID_INT_SENTINELS) return null
            val f = java.lang.Float.intBitsToFloat(words[1])
            val isSubnormalGarbage = words[1] != 0 && abs(f) < 1e-5f
            if (!isSubnormalGarbage && !f.isNaN() && !f.isInfinite() &&
                f > -10000f && f < 100000f &&
                f != 65535f && f != 1048575f &&
                f != -10011f && f != -10013f && f != -10014f
            ) {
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

        /** Splits batched shell output framed with `@@<key>` lines into a map of key -> trimmed body. */
        fun parseBatchSections(output: String): Map<String, String> {
            if (!output.contains("@@")) return emptyMap()
            val sections = linkedMapOf<String, StringBuilder>()
            var currentKey: String? = null
            output.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("@@") && trimmed.length > 2) {
                    currentKey = trimmed.substring(2).trim()
                    sections[currentKey!!] = StringBuilder()
                } else if (currentKey != null) {
                    sections[currentKey!!]?.appendLine(line)
                }
            }
            return sections.mapValues { it.value.toString().trim() }
        }

        fun decodeGear(raw: Int?): String? = when (raw) {
            1 -> "P"
            2 -> "R"
            3 -> "N"
            4, 5, 6 -> "D"
            else -> null
        }

        fun decodeDriveMode(
            raw: Int?,
            roadSurface: Int? = null,
            targetDrivingMode: Int? = null
        ): String? {
            if (roadSurface == ROAD_SURFACE_SNOW) return "Neve"
            if (raw == OP_MODE_READ_ECO && targetDrivingMode == OP_MODE_READ_NORMAL) return "Normal"
            return when (raw) {
                OP_MODE_READ_ECO -> "Eco"
                OP_MODE_READ_SPORT -> "Sport"
                OP_MODE_READ_NORMAL -> "Normal"
                OP_MODE_READ_SNOW -> "Neve"
                else -> null
            }
        }

        fun decodeEnergyMode(raw: Int?): String? = when (raw) {
            1, 2 -> "EV"
            3 -> "HEV"
            else -> null
        }

        fun decodeRegenHigh(
            raw: Int?,
            standardVal: Int = REGEN_STANDARD_FALLBACK,
            largeVal: Int = REGEN_LARGE_FALLBACK
        ): Boolean? = when {
            raw == null -> null
            raw == largeVal || raw == 4 || raw == 6 -> true
            raw == standardVal || raw == 1 || raw == 5 -> false
            else -> null
        }

        fun decodeBrakeFeel(raw: Int?): String? = when (raw) {
            0, 2 -> "Normal" // BRAKE_FOOT_SENSE_COMFORTABLE_GET (0) / BRAKE_FOOT_SENSE_COMFORTABLE (2)
            1 -> "Sport"     // BRAKE_FOOT_SENSE_STANDARD_GET / BRAKE_FOOT_SENSE_SPORT (1)
            else -> null
        }

        fun decodeSteeringFeel(raw: Int?): String? = when (raw) {
            STEERING_COMFORT -> "Comfort"
            STEERING_SPORT -> "Sport"
            else -> null
        }

        fun decodeLaneAssistMode(raw: Int?): String? = when (raw) {
            0 -> "Off"
            1 -> "Avisos"
            2 -> "Manutencao"
            3, 4 -> "Ambos"
            else -> null
        }

        fun decodeLaneAssistFeel(raw: Int?): String? = when (raw) {
            LKS_SENS_NORMAL -> "Normal" // LKS_SENSITIVITY_INTELLIGENCE (0)
            LKS_SENS_SPORT -> "Sport"   // LKS_SENSITIVITY_STANDARD (1)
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
    private val reflectedFids: Map<String, Int> by lazy { fidTableOverride ?: reflectFeatureIds() }

    // Runtime-reflected enum constants from the car's own BYDAuto*Device classes (safe fallbacks when off-device)
    private val regenStandardVal: Int by lazy {
        reflectDeviceInt("android.hardware.bydauto.setting.BYDAutoSettingDevice", "SET_DR_ENERGY_FB_STANDARD", REGEN_STANDARD_FALLBACK)
    }
    private val regenLargeVal: Int by lazy {
        reflectDeviceInt("android.hardware.bydauto.setting.BYDAutoSettingDevice", "SET_DR_ENERGY_FB_LARGE", REGEN_LARGE_FALLBACK)
    }
    private val steeringComfortVal: Int by lazy {
        reflectDeviceInt("android.hardware.bydauto.setting.BYDAutoSettingDevice", "SET_DR_ST_ASSIS_COMFORT", STEERING_COMFORT)
    }
    private val steeringSportVal: Int by lazy {
        reflectDeviceInt("android.hardware.bydauto.setting.BYDAutoSettingDevice", "SET_DR_ST_ASSIS_SPORT", STEERING_SPORT)
    }
    private val brakeComfortSetVal: Int by lazy {
        reflectDeviceInt("android.hardware.bydauto.adas.BYDAutoADASDevice", "BRAKE_FOOT_SENSE_COMFORTABLE_SET", BRAKE_COMFORT_SET)
    }
    private val brakeSportSetVal: Int by lazy {
        reflectDeviceInt("android.hardware.bydauto.adas.BYDAutoADASDevice", "BRAKE_FOOT_SENSE_STANDARD_SET", BRAKE_SPORT_SET)
    }
    private val lksSensNormalVal: Int by lazy {
        reflectDeviceInt("android.hardware.bydauto.adas.BYDAutoADASDevice", "LKS_SENSITIVITY_INTELLIGENCE", LKS_SENS_NORMAL)
    }
    private val lksSensSportVal: Int by lazy {
        reflectDeviceInt("android.hardware.bydauto.adas.BYDAutoADASDevice", "LKS_SENSITIVITY_STANDARD", LKS_SENS_SPORT)
    }

    private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedProtocol: String? = null

    @Volatile
    private var tpmsFallbackCooldownUntilMs: Long = 0L

    @Volatile
    private var canSocFallbackCooldownUntilMs: Long = 0L

    @Volatile
    private var canRangeFallbackCooldownUntilMs: Long = 0L

    @Volatile
    private var autoserviceUnavailableUntilMs: Long = 0L

    @Volatile
    private var extendedSensorsCooldownUntilMs: Long = 0L

    @Volatile
    private var bmsProbeCooldownUntilMs: Long = 0L

    @Volatile
    private var acChargeProbeCooldownUntilMs: Long = 0L

    private fun buildFirmwareLabel(): String {
        val display = Build.DISPLAY.orEmpty().trim()
        val proto = cachedProtocol.orEmpty().trim()
        return when {
            display.isNotEmpty() && proto.isNotEmpty() && !display.equals(proto, ignoreCase = true) -> "$display ($proto)"
            display.isNotEmpty() -> display
            else -> proto
        }
    }

    private fun buildDeviceTag(): String {
        val parts = listOf(Build.MANUFACTURER.orEmpty().trim(), Build.MODEL.orEmpty().trim())
            .filter { it.isNotEmpty() }
        return parts.joinToString("/")
    }

    private fun reflectDeviceInt(className: String, fieldName: String, fallback: Int): Int {
        return runCatching {
            val cls = Class.forName(className)
            val f = cls.getField(fieldName)
            if (Modifier.isStatic(f.modifiers) && f.type == Int::class.javaPrimitiveType) {
                f.getInt(null)
            } else {
                fallback
            }
        }.getOrDefault(fallback)
    }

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
            "AC (Ar-Condicionado)" to Regex("^(?:.*\\.)?AC_.*(POWER|TEMP|WIND|CYCLE|MODE|DEFROST|MAX|COOL|COMPRESSOR|SEPARATE|DUAL|SYNC|CLEAN|PURIF|PM2|SET)", RegexOption.IGNORE_CASE),
            "ENERGY" to Regex("^(?:.*\\.)?ENERGY_.*(MODE|SOC|OP|FEED|REGEN|SET|HEV|EV|ROAD)", RegexOption.IGNORE_CASE),
            "STATISTIC (Autonomia & Consumo)" to Regex("^(?:.*\\.)?STATISTIC_.*(RANGE|FUEL|ELEC|CON|SOC|PERC|50|INST|TRIP|TOT|VOLT|12V)", RegexOption.IGNORE_CASE),
            "BODYWORK (Vidros/Teto/12V)" to Regex("^(?:.*\\.)?BODYWORK_.*(WINDOW|ROOF|SHADE|LUGGAGE|TRUNK|VOLT|BAT|LOCK|SET)", RegexOption.IGNORE_CASE),
            "SETTING (Bancos/Regen/Dir/Malas/Travas)" to Regex("^(?:.*\\.)?SET_.*(SEAT|VENT|HEAT|ENERGY_FB|ST_ASSIS|BACK_DOOR|TRUNK|LOCK|SOC|DRIVE|MODE).*_SET$", RegexOption.IGNORE_CASE),
            "DOOR_LOCK & LIGHT" to Regex("^(?:.*\\.)?(DOOR_LOCK|LIGHT)_.*(LOCK|HORN|FIND|FLASH|BEAM|DRL|DAY|SET)", RegexOption.IGNORE_CASE),
            "ADAS (Freio IPB / Faixa / SLW)" to Regex("^(?:.*\\.)?ADAS_.*(BRAKE_FOOT|LKA|LKS|LDW|ELKA|SENS|STYLE|MODE|SLW|ISLA|SPEED|BSD).*_SET$", RegexOption.IGNORE_CASE)
        )

        for ((label, regex) in groups) {
            val hits = reflectedFids.entries.filter { regex.containsMatchIn(it.key) }.take(40)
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
     * DiLink 3.0 CANFD FIDs as guaranteed fallbacks so EVERY cockpit button works out-of-the-box.
     */
    fun resolveActionWrites(
        action: VehicleAction,
        currentSeatVentLevel: Int = 0,
        currentSeatHeatLevel: Int = 0,
        currentPassSeatVentLevel: Int = 0,
        currentPassSeatHeatLevel: Int = 0,
        currentTrunkOpen: Boolean = false,
        previousWindowLevels: Map<String, Int> = emptyMap(),
        previousLightsFlashing: Boolean = false,
        targetAcCycleInternal: Boolean = true,
        targetAcDualZone: Boolean = true,
        targetAcPurifierOn: Boolean = true,
        previousDriveMode: String = ""
    ): List<BydFeatureWrite> {
        val bodyDev = dev("BODYWORK", DEV_BODYWORK)
        val energyDev = dev("ENERGY", DEV_ENERGY)
        val settingDev = dev("SETTING", DEV_SETTING)
        val lightDev = dev("LIGHT", DEV_LIGHT)
        val adasDev = dev("ADAS", DEV_ADAS)

        fun single(
            device: Int,
            hit: Pair<String, Int>?,
            value: Int,
            fallbackFid: Int? = null,
            fallbackName: String = "",
            verifyReadFid: Int? = null,
            verifyExpectedValues: Set<Int> = if (verifyReadFid != null) setOf(value) else emptySet()
        ): List<BydFeatureWrite> {
            return when {
                hit != null -> listOf(
                    BydFeatureWrite(
                        deviceType = device,
                        featureId = hit.second,
                        value = value,
                        fieldName = hit.first.substringAfterLast('.'),
                        verifyReadFid = verifyReadFid,
                        verifyExpectedValues = verifyExpectedValues
                    )
                )
                fallbackFid != null -> listOf(
                    BydFeatureWrite(
                        deviceType = device,
                        featureId = fallbackFid,
                        value = value,
                        fieldName = fallbackName,
                        verifyReadFid = verifyReadFid,
                        verifyExpectedValues = verifyExpectedValues
                    )
                )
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

        fun driveModeWrites(writeVal: Int, expectedReadValues: Set<Int>): List<BydFeatureWrite> {
            val opHit = fid(listOf("ENERGY_OPERATION_MODE_SET"), "ENERGY_", listOf("OPERATION", "MODE"))
            val roadSetHit = fid(listOf("ENERGY_ROAD_SURFACE_MODE_SET"), "ENERGY_", listOf("ROAD", "SURFACE"))
            val roadSetFid = roadSetHit?.second ?: FID_ROAD_SURFACE_MODE_SET
            val roadSetName = roadSetHit?.first?.substringAfterLast('.') ?: "ENERGY_ROAD_SURFACE_MODE_SET"
            val roadReadFid = fid(
                listOf("ENERGY_ROAD_SURFACE_MODE"),
                "ENERGY_",
                listOf("ROAD", "SURFACE"),
                mustBeSet = false
            )?.second ?: FID_ROAD_SURFACE_MODE_READ

            if (writeVal == OP_MODE_WRITE_SNOW) {
                // On DiLink 3.0 Song Plus DM-i 2024, Snow is controlled on the road-surface terrain
                // axis (ENERGY_ROAD_SURFACE_MODE_SET=2 -> ENERGY_ROAD_SURFACE_MODE=2), while other
                // firmwares accept ENERGY_OPERATION_MODE_SET=4. Marking both optional lets the batch
                // succeed whenever either hardware route is accepted.
                val opWrite = BydFeatureWrite(
                    deviceType = energyDev,
                    featureId = opHit?.second ?: FID_OPERATION_MODE_SET,
                    value = OP_MODE_WRITE_SNOW,
                    fieldName = opHit?.first?.substringAfterLast('.') ?: "ENERGY_OPERATION_MODE_SET",
                    delayAfterMs = 80L,
                    optional = true,
                    verifyReadFid = FID_DRIVE_MODE_READ,
                    verifyExpectedValues = setOf(OP_MODE_READ_SNOW)
                )
                val roadWrite = BydFeatureWrite(
                    deviceType = energyDev,
                    featureId = roadSetFid,
                    value = ROAD_SURFACE_SNOW,
                    fieldName = roadSetName,
                    optional = true,
                    verifyReadFid = roadReadFid,
                    verifyExpectedValues = setOf(ROAD_SURFACE_SNOW)
                )
                return listOf(opWrite, roadWrite)
            }

            val primary = single(
                device = energyDev,
                hit = opHit,
                value = writeVal,
                fallbackFid = FID_OPERATION_MODE_SET,
                fallbackName = "ENERGY_OPERATION_MODE_SET",
                verifyReadFid = FID_DRIVE_MODE_READ,
                verifyExpectedValues = expectedReadValues
            )
            if (previousDriveMode.equals("Neve", ignoreCase = true)) {
                return listOf(
                    BydFeatureWrite(
                        deviceType = energyDev,
                        featureId = roadSetFid,
                        value = ROAD_SURFACE_COMMON,
                        fieldName = roadSetName,
                        delayAfterMs = 80L,
                        optional = true,
                        verifyReadFid = roadReadFid,
                        verifyExpectedValues = setOf(ROAD_SURFACE_COMMON)
                    )
                ) + primary
            }
            return primary
        }

        return when (action) {
            // --- A/C (Exact IDs verified on user's 13.1.32.2608!) ---
            VehicleAction.AC_ON -> resolveClimateCommand(ClimateCommand.SetAcPower(true))
            VehicleAction.AC_MAX_COOL -> resolveClimateCommand(ClimateCommand.SetMaxCool(true))
            VehicleAction.AC_OFF -> resolveClimateCommand(ClimateCommand.SetAcPower(false))
            VehicleAction.AC_AUTO_ON -> resolveClimateCommand(ClimateCommand.SetAutoMode(true))
            VehicleAction.AC_DEFROST -> resolveClimateCommand(ClimateCommand.SetFrontDefrost(true))
            VehicleAction.AC_DEFROST_REAR -> resolveClimateCommand(ClimateCommand.SetRearDefrost(true))
            VehicleAction.AC_RECIRC_TOGGLE -> resolveClimateCommand(
                ClimateCommand.SetCycleMode(if (targetAcCycleInternal) AcCycleMode.INTERNAL else AcCycleMode.EXTERNAL)
            )
            VehicleAction.AC_DUAL_TOGGLE -> resolveClimateCommand(ClimateCommand.SetDualZone(targetAcDualZone))
            VehicleAction.AC_PURIFIER_TOGGLE -> resolveClimateCommand(ClimateCommand.SetAirPurifier(targetAcPurifierOn))
            VehicleAction.SEAT_VENT_PASSENGER -> resolveClimateCommand(
                ClimateCommand.SetSeatVent(SeatPosition.PASSENGER, currentPassSeatVentLevel)
            )
            VehicleAction.SEAT_HEAT_PASSENGER -> resolveClimateCommand(
                ClimateCommand.SetSeatHeat(SeatPosition.PASSENGER, currentPassSeatHeatLevel)
            )
            VehicleAction.SEAT_ALL_OFF -> resolveClimateCommand(ClimateCommand.TurnOffAllSeats)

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

            // --- Trunk / Tailgate (dev 1023, fid 1125122080: 1=open, 3=close) ---
            VehicleAction.TRUNK_TOGGLE -> single(
                settingDev,
                fid(listOf("SET_VOICE_CTRL_BACK_DOOR_SET"), "SET_", listOf("BACK_DOOR")),
                if (currentTrunkOpen) 3 else 1,
                FID_TRUNK_VOICE_CTRL_SET,
                "SET_VOICE_CTRL_BACK_DOOR_SET"
            )

            // --- Driver Seat (Car-verified Setting FIDs: 1=Off, 2=Lvl1, 3=Lvl2) ---
            VehicleAction.SEAT_VENT_DRIVER -> single(
                settingDev,
                fid(listOf("SET_DRIVER_SEAT_VENTILATING_STATE_SET"), "SET_", listOf("DRIVER", "SEAT", "VENT")),
                seatLevelToSdk(currentSeatVentLevel),
                FID_SEAT_VENT_DRIVER_SET,
                "SET_DRIVER_SEAT_VENTILATING_STATE_SET",
                verifyReadFid = FID_SEAT_VENT_DRIVER_READ
            )
            VehicleAction.SEAT_HEAT_DRIVER -> single(
                settingDev,
                fid(listOf("SET_DRIVER_SEAT_HEATING_STATE_SET"), "SET_", listOf("DRIVER", "SEAT", "HEAT")),
                seatLevelToSdk(currentSeatHeatLevel),
                FID_SEAT_HEAT_DRIVER_SET,
                "SET_DRIVER_SEAT_HEATING_STATE_SET",
                verifyReadFid = FID_SEAT_HEAT_DRIVER_READ
            )

            // --- Drive Modes (WRITE axis on dev 1006, fid 734003229: 1=Normal, 2=Eco, 3=Sport, 4=Snow!) ---
            // On DiLink 3.0 DM-i, ENERGY_OPERATION_MODE (555745294) reports 1 for both Eco and Normal
            // (and 3 on firmwares that distinguish Normal), so Normal verification accepts {3, 1}.
            VehicleAction.DRIVE_MODE_NORMAL -> driveModeWrites(OP_MODE_WRITE_NORMAL, setOf(OP_MODE_READ_NORMAL, OP_MODE_READ_ECO))
            VehicleAction.DRIVE_MODE_ECO -> driveModeWrites(OP_MODE_WRITE_ECO, setOf(OP_MODE_READ_ECO))
            VehicleAction.DRIVE_MODE_SPORT -> driveModeWrites(OP_MODE_WRITE_SPORT, setOf(OP_MODE_READ_SPORT))
            VehicleAction.DRIVE_MODE_SNOW -> driveModeWrites(OP_MODE_WRITE_SNOW, setOf(OP_MODE_READ_SNOW))

            // --- Energy Mode (Hardware-verified: 1=EV, 3=HEV on dev 1006, fid 734003254) ---
            VehicleAction.EV_MODE -> single(
                energyDev,
                fid(listOf("ENERGY_MODE_SET"), "ENERGY_", listOf("MODE"), exclude = listOf("OPERATION", "SOC", "ROAD")),
                ENERGY_MODE_EV,
                FID_ENERGY_MODE_SET,
                "ENERGY_MODE_SET",
                verifyReadFid = FID_WORK_MODE_READ,
                verifyExpectedValues = setOf(1, 2)
            )
            VehicleAction.HEV_MODE -> single(
                energyDev,
                fid(listOf("ENERGY_MODE_SET"), "ENERGY_", listOf("MODE"), exclude = listOf("OPERATION", "SOC", "ROAD")),
                ENERGY_MODE_HEV,
                FID_ENERGY_MODE_SET,
                "ENERGY_MODE_SET",
                verifyReadFid = FID_WORK_MODE_READ,
                verifyExpectedValues = setOf(3)
            )

            // --- DM-i SOC Target (Hardware-verified: dev 1023, fid 1311768632, values 0..70) ---
            VehicleAction.SOC_TARGET_OFF -> single(
                settingDev,
                fid(listOf("SET_DR_SOC_TARGET_SET", "SET_SOC_TARGET_SET", "ENERGY_SOC_TARGET_SET"), "", listOf("SOC", "TARGET")),
                0,
                FID_SOC_TARGET_SET,
                "SET_DR_SOC_TARGET_SET",
                verifyReadFid = FID_SOC_TARGET_READ,
                verifyExpectedValues = setOf(0, 1, 2, 3, 4, 5)
            )
            VehicleAction.SOC_TARGET_30 -> single(
                settingDev,
                fid(listOf("SET_DR_SOC_TARGET_SET", "SET_SOC_TARGET_SET", "ENERGY_SOC_TARGET_SET"), "", listOf("SOC", "TARGET")),
                30,
                FID_SOC_TARGET_SET,
                "SET_DR_SOC_TARGET_SET",
                verifyReadFid = FID_SOC_TARGET_READ
            )
            VehicleAction.SOC_TARGET_50 -> single(
                settingDev,
                fid(listOf("SET_DR_SOC_TARGET_SET", "SET_SOC_TARGET_SET", "ENERGY_SOC_TARGET_SET"), "", listOf("SOC", "TARGET")),
                50,
                FID_SOC_TARGET_SET,
                "SET_DR_SOC_TARGET_SET",
                verifyReadFid = FID_SOC_TARGET_READ
            )
            VehicleAction.SOC_TARGET_70 -> single(
                settingDev,
                fid(listOf("SET_DR_SOC_TARGET_SET", "SET_SOC_TARGET_SET", "ENERGY_SOC_TARGET_SET"), "", listOf("SOC", "TARGET")),
                70,
                FID_SOC_TARGET_SET,
                "SET_DR_SOC_TARGET_SET",
                verifyReadFid = FID_SOC_TARGET_READ
            )

            // --- Regenerative Braking (dev 1023, SET_DR_ENERGY_FB_SET = 1311768613) ---
            VehicleAction.REGEN_HIGH -> single(
                settingDev,
                fid(
                    listOf("SET_DR_ENERGY_FB_SET", "SET_ENERGY_FEEDBACK_STRENGTH_SET", "SET_ENERGY_FEEDBACK_SET"),
                    "SET_",
                    listOf("ENERGY", "FB")
                ) ?: fid(emptyList(), "SET_", listOf("ENERGY", "FEEDBACK")),
                regenLargeVal,
                FID_REGEN_FEEDBACK_SET,
                "SET_DR_ENERGY_FB_SET",
                verifyReadFid = FID_REGEN_FEEDBACK_READ,
                verifyExpectedValues = setOf(regenLargeVal, 4, 6)
            )
            VehicleAction.REGEN_STANDARD -> single(
                settingDev,
                fid(
                    listOf("SET_DR_ENERGY_FB_SET", "SET_ENERGY_FEEDBACK_STRENGTH_SET", "SET_ENERGY_FEEDBACK_SET"),
                    "SET_",
                    listOf("ENERGY", "FB")
                ) ?: fid(emptyList(), "SET_", listOf("ENERGY", "FEEDBACK")),
                regenStandardVal,
                FID_REGEN_FEEDBACK_SET,
                "SET_DR_ENERGY_FB_SET",
                verifyReadFid = FID_REGEN_FEEDBACK_READ,
                verifyExpectedValues = setOf(regenStandardVal, 1, 5)
            )

            // --- Steering Feel C-EPS (dev 1023, SET_DR_ST_ASSIS_SET = 1311768610; NEVER steering wheel heater!) ---
            VehicleAction.STEERING_COMFORT -> single(
                settingDev,
                fid(
                    listOf("SET_DR_ST_ASSIS_SET", "SET_POWER_ASSIST_STEERING_MODE_SET", "SET_STEERING_ASSIS_MODE_SET", "SET_EPS_MODE_SET"),
                    "SET_",
                    listOf("ST", "ASSIS"),
                    exclude = listOf("HEAT", "WHEEL", "POSITION", "RETURN")
                ),
                steeringComfortVal,
                FID_STEERING_ASSIST_SET,
                "SET_DR_ST_ASSIS_SET",
                verifyReadFid = FID_STEERING_ASSIST_READ
            )
            VehicleAction.STEERING_SPORT -> single(
                settingDev,
                fid(
                    listOf("SET_DR_ST_ASSIS_SET", "SET_POWER_ASSIST_STEERING_MODE_SET", "SET_STEERING_ASSIS_MODE_SET", "SET_EPS_MODE_SET"),
                    "SET_",
                    listOf("ST", "ASSIS"),
                    exclude = listOf("HEAT", "WHEEL", "POSITION", "RETURN")
                ),
                steeringSportVal,
                FID_STEERING_ASSIST_SET,
                "SET_DR_ST_ASSIS_SET",
                verifyReadFid = FID_STEERING_ASSIST_READ
            )

            // --- IPB Brake Pedal Feel (dev 1038 DEV_ADAS, ADAS_CMD_BRAKE_FOOT_SENSE_SET = 944766988: 2=Comfort, 1=Sport!) ---
            VehicleAction.BRAKE_COMFORT -> single(
                adasDev,
                fid(
                    listOf("ADAS_CMD_BRAKE_FOOT_SENSE_SET"),
                    "ADAS_",
                    listOf("BRAKE", "FOOT")
                ),
                brakeComfortSetVal,
                FID_BRAKE_FOOT_SENSE_SET,
                "ADAS_CMD_BRAKE_FOOT_SENSE_SET",
                verifyReadFid = FID_BRAKE_FOOT_SENSE_READ,
                verifyExpectedValues = setOf(0, 2)
            )
            VehicleAction.BRAKE_SPORT -> single(
                adasDev,
                fid(
                    listOf("ADAS_CMD_BRAKE_FOOT_SENSE_SET"),
                    "ADAS_",
                    listOf("BRAKE", "FOOT")
                ),
                brakeSportSetVal,
                FID_BRAKE_FOOT_SENSE_SET,
                "ADAS_CMD_BRAKE_FOOT_SENSE_SET",
                verifyReadFid = FID_BRAKE_FOOT_SENSE_READ,
                verifyExpectedValues = setOf(1)
            )

            // --- Door Locks (dev 1023 DEV_SETTING, SET_CAR_DOOR_LOCK_SET = 515647: 1=lock, 0=unlock!) ---
            VehicleAction.DOORS_LOCK -> single(
                settingDev,
                fid(
                    listOf("SET_CAR_DOOR_LOCK_SET", "SET_DOOR_LOCK_SET"),
                    "SET_",
                    listOf("CAR", "DOOR", "LOCK"),
                    exclude = listOf("AUTO", "OFF", "WINDOW", "VIDEO", "MICRO", "RESET", "TIME")
                ),
                DOOR_LOCK,
                FID_CAR_DOOR_LOCK_SET,
                "SET_CAR_DOOR_LOCK_SET"
            )
            VehicleAction.DOORS_UNLOCK -> single(
                settingDev,
                fid(
                    listOf("SET_CAR_DOOR_LOCK_SET", "SET_DOOR_LOCK_SET"),
                    "SET_",
                    listOf("CAR", "DOOR", "LOCK"),
                    exclude = listOf("AUTO", "OFF", "WINDOW", "VIDEO", "MICRO", "RESET", "TIME")
                ),
                DOOR_UNLOCK,
                FID_CAR_DOOR_LOCK_SET,
                "SET_CAR_DOOR_LOCK_SET"
            )

            // --- Lights / Hazard Double Flash (dev 1004, LIGHT_CMD_DOUBLE_FLASH_STATE = 960495667: 1=on, 2=off) ---
            VehicleAction.LIGHTS_FLASH_HORN -> {
                val findCar = fid(listOf("LIGHT_FIND_CAR_SET", "BODYWORK_FIND_CAR_SET"), "", listOf("FIND", "CAR"))
                if (findCar != null) {
                    listOf(BydFeatureWrite(lightDev, findCar.second, 1, findCar.first.substringAfterLast('.')))
                } else {
                    val doubleFlash = fid(
                        listOf("LIGHT_CMD_DOUBLE_FLASH_STATE"),
                        "LIGHT_",
                        listOf("DOUBLE", "FLASH"),
                        mustBeSet = false
                    )
                    val nextState = if (previousLightsFlashing) 2 else 1
                    listOf(
                        BydFeatureWrite(
                            deviceType = lightDev,
                            featureId = doubleFlash?.second ?: FID_DOUBLE_FLASH_SET,
                            value = nextState,
                            fieldName = doubleFlash?.first?.substringAfterLast('.') ?: "LIGHT_CMD_DOUBLE_FLASH_STATE"
                        )
                    )
                }
            }

            // --- ADAS: Lane Assist Mode (dev 1038, ADAS_LKS_MODE_SET = 944767016: 0=Off, 1=LDW, 2=LKA, 3=Ambos LDW+LKA) ---
            VehicleAction.LKA_OFF -> single(
                adasDev,
                fid(listOf("ADAS_LKS_MODE_SET", "ADAS_LKS_SWITCH_SET", "ADAS_LKA_SWITCH_SET"), "ADAS_", listOf("LKS", "MODE")),
                0,
                FID_LKS_MODE_SET,
                "ADAS_LKS_MODE_SET",
                verifyReadFid = FID_LKS_MODE_READ,
                verifyExpectedValues = setOf(0)
            )
            VehicleAction.LANE_ASSIST_WARNING -> single(
                adasDev,
                fid(
                    listOf("ADAS_LKS_MODE_SET", "ADAS_LKA_MODE_SET", "ADAS_LDW_MODE_SET", "ADAS_LKS_WORK_MODE_SET"),
                    "ADAS_",
                    listOf("LKS", "MODE")
                ),
                1,
                FID_LKS_MODE_SET,
                "ADAS_LKS_MODE_SET",
                verifyReadFid = FID_LKS_MODE_READ,
                verifyExpectedValues = setOf(1)
            )
            VehicleAction.LANE_ASSIST_KEEP -> single(
                adasDev,
                fid(
                    listOf("ADAS_LKS_MODE_SET", "ADAS_LKA_MODE_SET", "ADAS_LDW_MODE_SET", "ADAS_LKS_WORK_MODE_SET"),
                    "ADAS_",
                    listOf("LKS", "MODE")
                ),
                2,
                FID_LKS_MODE_SET,
                "ADAS_LKS_MODE_SET",
                verifyReadFid = FID_LKS_MODE_READ,
                verifyExpectedValues = setOf(2)
            )
            VehicleAction.LANE_ASSIST_BOTH -> single(
                adasDev,
                fid(
                    listOf("ADAS_LKS_MODE_SET", "ADAS_LKA_MODE_SET", "ADAS_LDW_MODE_SET", "ADAS_LKS_WORK_MODE_SET"),
                    "ADAS_",
                    listOf("LKS", "MODE")
                ),
                3,
                FID_LKS_MODE_SET,
                "ADAS_LKS_MODE_SET",
                verifyReadFid = FID_LKS_MODE_READ,
                verifyExpectedValues = setOf(3, 4)
            )

            // --- ADAS: Lane Assist Sensitivity (dev 1038, ADAS_LKS_SENSITIVITY_SET = 944767012: 0=Normal, 1=Sport!) ---
            VehicleAction.LANE_ASSIST_NORMAL -> single(
                adasDev,
                fid(
                    listOf("ADAS_LKS_SENSITIVITY_SET", "ADAS_LDW_SENSITIVITY_SET", "ADAS_LKA_SENSITIVITY_SET", "ADAS_LKS_STYLE_SET"),
                    "ADAS_",
                    listOf("LKS", "SENS")
                ),
                lksSensNormalVal,
                FID_LKS_SENSITIVITY_SET,
                "ADAS_LKS_SENSITIVITY_SET",
                verifyReadFid = FID_LKS_SENSITIVITY_READ
            )
            VehicleAction.LANE_ASSIST_SPORT -> single(
                adasDev,
                fid(
                    listOf("ADAS_LKS_SENSITIVITY_SET", "ADAS_LDW_SENSITIVITY_SET", "ADAS_LKA_SENSITIVITY_SET", "ADAS_LKS_STYLE_SET"),
                    "ADAS_",
                    listOf("LKS", "SENS")
                ),
                lksSensSportVal,
                FID_LKS_SENSITIVITY_SET,
                "ADAS_LKS_SENSITIVITY_SET",
                verifyReadFid = FID_LKS_SENSITIVITY_READ
            )

            // --- ADAS: Speed Limit Warning OFF (dev 1038, ADAS_SLW_FUNC_SWITCH_STATE_SET = 850452531: 1=OFF, 2=ON!) ---
            // On DiLink 3.0 (13.1.32.2608), ADAS_SLW_FUNC_SWITCH_STATE (535834664) reports 0 (or 1) when OFF, 2 when ON.
            VehicleAction.SPEED_LIMIT_OFF -> single(
                adasDev,
                fid(listOf("ADAS_SLW_FUNC_SWITCH_STATE_SET", "ADAS_ISLA_SWITCH_SET"), "ADAS_", listOf("SLW")),
                SLW_OFF,
                FID_SLW_SWITCH_SET,
                "ADAS_SLW_FUNC_SWITCH_STATE_SET",
                verifyReadFid = FID_SLW_SWITCH_READ,
                verifyExpectedValues = setOf(0, SLW_OFF)
            )
        }
    }

    /**
     * Resolves a granular [ClimateCommand] into ordered [BydFeatureWrite] binder calls.
     * Prefers the vehicle's reflected `BYDAutoFeatureIds` constants; uses hardware-verified
     * DiLink 3.0 `13.1.32.2608` FIDs as guaranteed fallbacks for every confirmed control.
     */
    fun resolveClimateCommand(
        cmd: ClimateCommand,
        fidTable: Map<String, Int> = reflectedFids,
        syncMode: Boolean = false,
        alreadyDualZone: Boolean = false
    ): List<BydFeatureWrite> {
        val acDev = dev("AC", DEV_AC)
        val settingDev = dev("SETTING", DEV_SETTING)

        fun lookup(
            exact: List<String>,
            prefix: String = "",
            tokens: List<String> = emptyList(),
            exclude: List<String> = emptyList()
        ): Pair<String, Int>? = matchFeatureId(fidTable, exact, prefix, tokens, exclude, mustBeSet = true)

        fun write(
            device: Int,
            hit: Pair<String, Int>?,
            value: Int,
            fallbackFid: Int? = null,
            fallbackName: String = "",
            delayAfterMs: Long = 0L,
            optional: Boolean = false,
            verifyReadFid: Int? = null,
            verifyExpectedValues: Set<Int> = if (verifyReadFid != null) setOf(value) else emptySet()
        ): List<BydFeatureWrite> = when {
            hit != null -> listOf(
                BydFeatureWrite(
                    deviceType = device,
                    featureId = hit.second,
                    value = value,
                    fieldName = hit.first.substringAfterLast('.'),
                    delayAfterMs = delayAfterMs,
                    optional = optional,
                    verifyReadFid = verifyReadFid,
                    verifyExpectedValues = verifyExpectedValues
                )
            )
            fallbackFid != null -> listOf(
                BydFeatureWrite(
                    deviceType = device,
                    featureId = fallbackFid,
                    value = value,
                    fieldName = fallbackName,
                    delayAfterMs = delayAfterMs,
                    optional = optional,
                    verifyReadFid = verifyReadFid,
                    verifyExpectedValues = verifyExpectedValues
                )
            )
            else -> emptyList()
        }

        fun seatFid(seat: SeatPosition, isVent: Boolean): Pair<String, Int> = when (seat) {
            SeatPosition.DRIVER -> if (isVent) {
                lookup(listOf("SET_DRIVER_SEAT_VENTILATING_STATE_SET"), "SET_", listOf("DRIVER", "SEAT", "VENT"))
                    ?: ("SET_DRIVER_SEAT_VENTILATING_STATE_SET" to FID_SEAT_VENT_DRIVER_SET)
            } else {
                lookup(listOf("SET_DRIVER_SEAT_HEATING_STATE_SET"), "SET_", listOf("DRIVER", "SEAT", "HEAT"))
                    ?: ("SET_DRIVER_SEAT_HEATING_STATE_SET" to FID_SEAT_HEAT_DRIVER_SET)
            }
            SeatPosition.PASSENGER -> if (isVent) {
                lookup(
                    listOf(
                        "SET_PASSENGER_SEAT_VENTILATING_STATE_SET",
                        "SET_COPILOT_SEAT_VENTILATING_STATE_SET",
                        "SET_DEPUTY_SEAT_VENTILATING_STATE_SET",
                        "SET_FR_SEAT_VENTILATING_STATE_SET"
                    ),
                    "SET_",
                    listOf("SEAT", "VENT"),
                    exclude = listOf("DRIVER", "REAR", "LR", "RR")
                ) ?: ("SET_PASSENGER_SEAT_VENTILATING_STATE_SET" to FID_SEAT_VENT_PASSENGER_SET)
            } else {
                lookup(
                    listOf(
                        "SET_PASSENGER_SEAT_HEATING_STATE_SET",
                        "SET_COPILOT_SEAT_HEATING_STATE_SET",
                        "SET_DEPUTY_SEAT_HEATING_STATE_SET",
                        "SET_FR_SEAT_HEATING_STATE_SET"
                    ),
                    "SET_",
                    listOf("SEAT", "HEAT"),
                    exclude = listOf("DRIVER", "REAR", "LR", "RR")
                ) ?: ("SET_PASSENGER_SEAT_HEATING_STATE_SET" to FID_SEAT_HEAT_PASSENGER_SET)
            }
        }

        fun seatReadFid(seat: SeatPosition, isVent: Boolean): Int = when (seat) {
            SeatPosition.DRIVER -> if (isVent) FID_SEAT_VENT_DRIVER_READ else FID_SEAT_HEAT_DRIVER_READ
            SeatPosition.PASSENGER -> if (isVent) FID_SEAT_VENT_PASSENGER_READ else FID_SEAT_HEAT_PASSENGER_READ
        }

        return when (cmd) {
            is ClimateCommand.SetAcPower -> write(
                acDev,
                lookup(listOf("AC_POWER_STATE_SET")),
                if (cmd.on) 1 else 0,
                FID_AC_POWER_STATE_SET,
                "AC_POWER_STATE_SET",
                verifyReadFid = FID_AC_POWER_STATE
            )
            is ClimateCommand.SetAutoMode -> write(
                acDev,
                lookup(listOf("AC_CTRL_MODE_SET")),
                if (cmd.auto) 0 else 1,
                FID_AC_CTRL_MODE_SET,
                "AC_CTRL_MODE_SET",
                verifyReadFid = FID_AC_CTRL_MODE
            )
            is ClimateCommand.SetCompressor -> write(
                acDev,
                lookup(
                    listOf("AC_COMPRESSOR_MODE_SET", "AC_COMPRESSOR_STATE_SET"),
                    "AC_",
                    listOf("COMPRESSOR")
                ),
                if (cmd.on) 1 else 0,
                FID_AC_COMPRESSOR_MODE_SET,
                "AC_COMPRESSOR_MODE_SET",
                verifyReadFid = FID_AC_COMPRESSOR_MODE
            )
            is ClimateCommand.SetMaxCool -> if (cmd.on) {
                val (driverHeatName, driverHeatFid) = seatFid(SeatPosition.DRIVER, isVent = false)
                val (driverVentName, driverVentFid) = seatFid(SeatPosition.DRIVER, isVent = true)
                val (passHeatName, passHeatFid) = seatFid(SeatPosition.PASSENGER, isVent = false)
                val (passVentName, passVentFid) = seatFid(SeatPosition.PASSENGER, isVent = true)
                listOf(
                    BydFeatureWrite(
                        deviceType = acDev,
                        featureId = lookup(listOf("AC_POWER_STATE_SET"))?.second ?: FID_AC_POWER_STATE_SET,
                        value = 1,
                        fieldName = "AC_POWER_STATE_SET",
                        delayAfterMs = 120L,
                        optional = true,
                        verifyReadFid = FID_AC_POWER_STATE,
                        verifyExpectedValues = setOf(1)
                    ),
                    BydFeatureWrite(
                        deviceType = acDev,
                        featureId = lookup(listOf("AC_MAX_COOLING_STATE_SET"))?.second ?: FID_AC_MAX_COOLING_STATE_SET,
                        value = 1,
                        fieldName = "AC_MAX_COOLING_STATE_SET",
                        delayAfterMs = 80L,
                        optional = false,
                        verifyReadFid = FID_AC_MAX_COOLING_STATE,
                        verifyExpectedValues = setOf(1)
                    ),
                    BydFeatureWrite(
                        deviceType = settingDev,
                        featureId = driverHeatFid,
                        value = seatLevelToSdk(0),
                        fieldName = driverHeatName.substringAfterLast('.'),
                        delayAfterMs = 60L,
                        optional = true,
                        verifyReadFid = seatReadFid(SeatPosition.DRIVER, isVent = false),
                        verifyExpectedValues = setOf(seatLevelToSdk(0))
                    ),
                    BydFeatureWrite(
                        deviceType = settingDev,
                        featureId = driverVentFid,
                        value = seatLevelToSdk(2),
                        fieldName = driverVentName.substringAfterLast('.'),
                        delayAfterMs = 60L,
                        optional = true,
                        verifyReadFid = seatReadFid(SeatPosition.DRIVER, isVent = true),
                        verifyExpectedValues = setOf(seatLevelToSdk(2))
                    ),
                    BydFeatureWrite(
                        deviceType = settingDev,
                        featureId = passHeatFid,
                        value = seatLevelToSdk(0),
                        fieldName = passHeatName.substringAfterLast('.'),
                        delayAfterMs = 60L,
                        optional = true,
                        verifyReadFid = seatReadFid(SeatPosition.PASSENGER, isVent = false),
                        verifyExpectedValues = setOf(seatLevelToSdk(0))
                    ),
                    BydFeatureWrite(
                        deviceType = settingDev,
                        featureId = passVentFid,
                        value = seatLevelToSdk(2),
                        fieldName = passVentName.substringAfterLast('.'),
                        delayAfterMs = 0L,
                        optional = true,
                        verifyReadFid = seatReadFid(SeatPosition.PASSENGER, isVent = true),
                        verifyExpectedValues = setOf(seatLevelToSdk(2))
                    )
                )
            } else {
                write(
                    acDev,
                    lookup(listOf("AC_MAX_COOLING_STATE_SET")),
                    0,
                    FID_AC_MAX_COOLING_STATE_SET,
                    "AC_MAX_COOLING_STATE_SET",
                    verifyReadFid = FID_AC_MAX_COOLING_STATE
                )
            }
            is ClimateCommand.SetDualZone -> write(
                acDev,
                lookup(
                    listOf(
                        "AC_TEMPCTRL_SEPARATE_STATE_SET",
                        "AC_SEPARATE_STATE_SET",
                        "AC_SEPARATE_MODE_SET",
                        "AC_DUAL_ZONE_SET"
                    ),
                    "AC_",
                    listOf("SEPARATE")
                ) ?: lookup(emptyList(), "AC_", listOf("DUAL")),
                if (cmd.dual) 1 else 0,
                FID_AC_TEMPCTRL_SEPARATE_STATE_SET,
                "AC_TEMPCTRL_SEPARATE_STATE_SET",
                verifyReadFid = FID_AC_TEMPCTRL_SEPARATE_STATE
            )
            is ClimateCommand.SetDriverTemp -> {
                val clamped = cmd.tempC.coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
                val driverWrite = write(
                    acDev,
                    lookup(listOf("AC_TEMP_MAIN_SET", "AC_MAIN_TEMP_SET", "AC_DRIVER_TEMP_SET")),
                    clamped,
                    FID_AC_TEMP_MAIN_SET,
                    "AC_TEMP_MAIN_SET",
                    verifyReadFid = FID_AC_TEMP_MAIN
                )
                if (syncMode) {
                    val passHit = lookup(
                        listOf("AC_TEMP_DEPUTY_SET", "AC_DEPUTY_TEMP_SET", "AC_PASSENGER_TEMP_SET", "AC_TEMP_CO_PILOT_SET"),
                        "AC_",
                        listOf("TEMP", "DEPUTY")
                    ) ?: lookup(emptyList(), "AC_", listOf("TEMP", "PASSENGER"))
                    if (passHit != null) {
                        driverWrite.map { it.copy(delayAfterMs = 80L) } +
                            BydFeatureWrite(
                                deviceType = acDev,
                                featureId = passHit.second,
                                value = clamped,
                                fieldName = passHit.first.substringAfterLast('.'),
                                optional = true,
                                verifyReadFid = FID_AC_TEMP_DEPUTY,
                                verifyExpectedValues = setOf(clamped)
                            )
                    } else {
                        driverWrite
                    }
                } else {
                    driverWrite
                }
            }
            is ClimateCommand.SetPassengerTemp -> {
                val clamped = cmd.tempC.coerceIn(ClimateCommand.MIN_TEMP_C, ClimateCommand.MAX_TEMP_C)
                val passWrite = write(
                    acDev,
                    lookup(
                        listOf("AC_TEMP_DEPUTY_SET", "AC_DEPUTY_TEMP_SET", "AC_PASSENGER_TEMP_SET", "AC_TEMP_CO_PILOT_SET"),
                        "AC_",
                        listOf("TEMP", "DEPUTY")
                    ) ?: lookup(emptyList(), "AC_", listOf("TEMP", "PASSENGER")),
                    clamped,
                    FID_AC_TEMP_DEPUTY_SET,
                    "AC_TEMP_DEPUTY_SET",
                    verifyReadFid = FID_AC_TEMP_DEPUTY
                )
                if (!alreadyDualZone && passWrite.isNotEmpty()) {
                    val dualHit = lookup(
                        listOf("AC_TEMPCTRL_SEPARATE_STATE_SET", "AC_SEPARATE_STATE_SET", "AC_SEPARATE_MODE_SET", "AC_DUAL_ZONE_SET"),
                        "AC_",
                        listOf("SEPARATE")
                    )
                    listOf(
                        BydFeatureWrite(
                            deviceType = acDev,
                            featureId = dualHit?.second ?: FID_AC_TEMPCTRL_SEPARATE_STATE_SET,
                            value = 1,
                            fieldName = dualHit?.first?.substringAfterLast('.') ?: "AC_TEMPCTRL_SEPARATE_STATE_SET",
                            delayAfterMs = 80L,
                            optional = true,
                            verifyReadFid = FID_AC_TEMPCTRL_SEPARATE_STATE,
                            verifyExpectedValues = setOf(1)
                        )
                    ) + passWrite
                } else {
                    passWrite
                }
            }
            is ClimateCommand.SetFanLevel -> write(
                acDev,
                lookup(listOf("AC_WIND_LEVEL_SET", "AC_FAN_LEVEL_SET")),
                cmd.level.coerceIn(0, ClimateCommand.MAX_FAN_LEVEL),
                FID_AC_WIND_LEVEL_SET,
                "AC_WIND_LEVEL_SET",
                verifyReadFid = FID_AC_WIND_LEVEL
            )
            is ClimateCommand.SetCycleMode -> write(
                acDev,
                lookup(listOf("AC_CYCLE_MODE_SET", "AC_CIRCULATION_MODE_SET"), "AC_", listOf("CYCLE")),
                cmd.mode.sdkValue,
                FID_AC_CYCLE_MODE_SET,
                "AC_CYCLE_MODE_SET",
                verifyReadFid = FID_AC_CYCLE_MODE
            )
            is ClimateCommand.SetFrontDefrost -> write(
                acDev,
                lookup(listOf("AC_DEFROST_FRONT_STATE_SET", "AC_DEFROST_STATE_SET")),
                if (cmd.on) 1 else 0,
                FID_AC_DEFROST_FRONT_STATE_SET,
                "AC_DEFROST_FRONT_STATE_SET",
                verifyReadFid = FID_AC_DEFROST_FRONT_STATE
            )
            is ClimateCommand.SetRearDefrost -> write(
                acDev,
                lookup(listOf("AC_DEFROST_REAR_STATE_SET", "AC_REAR_DEFROST_STATE_SET"), "AC_", listOf("DEFROST", "REAR")),
                if (cmd.on) 1 else 0,
                FID_AC_DEFROST_REAR_STATE_SET,
                "AC_DEFROST_REAR_STATE_SET",
                verifyReadFid = FID_AC_DEFROST_REAR_STATE
            )
            is ClimateCommand.SetAirPurifier -> write(
                acDev,
                lookup(
                    listOf(
                        "AC_QUICK_CLEAN_AIR_SET",
                        "AC_AIR_PURIFY_STATE_SET",
                        "AC_AUTO_CLEAN_AIR_SET",
                        "AC_PURIFIER_STATE_SET",
                        "AC_PM25_FILTER_SET"
                    ),
                    "AC_",
                    listOf("CLEAN", "AIR"),
                    exclude = listOf("PEOMPT", "PROMPT", "TIP", "REAR")
                ) ?: lookup(
                    emptyList(),
                    "AC_",
                    listOf("PURIF"),
                    exclude = listOf("PEOMPT", "PROMPT", "TIP", "REAR")
                ) ?: lookup(emptyList(), "AC_", listOf("PM25"), exclude = listOf("PEOMPT", "PROMPT")),
                if (cmd.on) 1 else 0,
                FID_AC_QUICK_CLEAN_AIR_SET,
                "AC_QUICK_CLEAN_AIR_SET",
                verifyReadFid = FID_AC_QUICK_CLEAN_AIR
            )
            is ClimateCommand.SetSeatVent -> {
                val lvl = cmd.level.coerceIn(0, 2)
                val out = mutableListOf<BydFeatureWrite>()
                // Mutual exclusion: best-effort turn off heating on the same seat before enabling cooling
                if (lvl > 0) {
                    val (n, id) = seatFid(cmd.seat, isVent = false)
                    out.add(
                        BydFeatureWrite(
                            deviceType = settingDev,
                            featureId = id,
                            value = seatLevelToSdk(0),
                            fieldName = n.substringAfterLast('.'),
                            delayAfterMs = 80L,
                            optional = true,
                            verifyReadFid = seatReadFid(cmd.seat, isVent = false),
                            verifyExpectedValues = setOf(seatLevelToSdk(0))
                        )
                    )
                }
                val (n, id) = seatFid(cmd.seat, isVent = true)
                out.add(
                    BydFeatureWrite(
                        deviceType = settingDev,
                        featureId = id,
                        value = seatLevelToSdk(lvl),
                        fieldName = n.substringAfterLast('.'),
                        verifyReadFid = seatReadFid(cmd.seat, isVent = true),
                        verifyExpectedValues = setOf(seatLevelToSdk(lvl))
                    )
                )
                out
            }
            is ClimateCommand.SetSeatHeat -> {
                val lvl = cmd.level.coerceIn(0, 2)
                val out = mutableListOf<BydFeatureWrite>()
                // Mutual exclusion: best-effort turn off ventilation on the same seat before enabling heating
                if (lvl > 0) {
                    val (n, id) = seatFid(cmd.seat, isVent = true)
                    out.add(
                        BydFeatureWrite(
                            deviceType = settingDev,
                            featureId = id,
                            value = seatLevelToSdk(0),
                            fieldName = n.substringAfterLast('.'),
                            delayAfterMs = 80L,
                            optional = true,
                            verifyReadFid = seatReadFid(cmd.seat, isVent = true),
                            verifyExpectedValues = setOf(seatLevelToSdk(0))
                        )
                    )
                }
                val (n, id) = seatFid(cmd.seat, isVent = false)
                out.add(
                    BydFeatureWrite(
                        deviceType = settingDev,
                        featureId = id,
                        value = seatLevelToSdk(lvl),
                        fieldName = n.substringAfterLast('.'),
                        verifyReadFid = seatReadFid(cmd.seat, isVent = false),
                        verifyExpectedValues = setOf(seatLevelToSdk(lvl))
                    )
                )
                out
            }
            ClimateCommand.TurnOffAllSeats -> {
                val rawList = mutableListOf<BydFeatureWrite>()
                for (seat in SeatPosition.entries) {
                    val (nv, idv) = seatFid(seat, isVent = true)
                    rawList.add(
                        BydFeatureWrite(
                            deviceType = settingDev,
                            featureId = idv,
                            value = seatLevelToSdk(0),
                            fieldName = nv.substringAfterLast('.'),
                            delayAfterMs = 60L,
                            optional = true,
                            verifyReadFid = seatReadFid(seat, isVent = true),
                            verifyExpectedValues = setOf(seatLevelToSdk(0))
                        )
                    )
                    val (nh, idh) = seatFid(seat, isVent = false)
                    rawList.add(
                        BydFeatureWrite(
                            deviceType = settingDev,
                            featureId = idh,
                            value = seatLevelToSdk(0),
                            fieldName = nh.substringAfterLast('.'),
                            delayAfterMs = 60L,
                            optional = true,
                            verifyReadFid = seatReadFid(seat, isVent = false),
                            verifyExpectedValues = setOf(seatLevelToSdk(0))
                        )
                    )
                }
                if (rawList.isNotEmpty()) {
                    rawList[rawList.lastIndex] = rawList.last().copy(delayAfterMs = 0L)
                }
                rawList
            }
        }
    }

    /**
     * Compact catalog of all discovered AC & Seat Feature IDs for calibration on the car.
     */
    fun dumpClimateAndSeatCatalog(): String {
        val sb = StringBuilder()
        val fixed = listOf(
            "AC_POWER_STATE_SET (dev $DEV_AC)" to FID_AC_POWER_STATE_SET,
            "AC_CTRL_MODE_SET (dev $DEV_AC)" to FID_AC_CTRL_MODE_SET,
            "AC_COMPRESSOR_MODE_SET (dev $DEV_AC)" to FID_AC_COMPRESSOR_MODE_SET,
            "AC_TEMPCTRL_SEPARATE_STATE_SET (dev $DEV_AC)" to FID_AC_TEMPCTRL_SEPARATE_STATE_SET,
            "AC_CYCLE_MODE_SET (dev $DEV_AC)" to FID_AC_CYCLE_MODE_SET,
            "AC_DEFROST_FRONT_STATE_SET (dev $DEV_AC)" to FID_AC_DEFROST_FRONT_STATE_SET,
            "AC_DEFROST_REAR_STATE_SET (dev $DEV_AC)" to FID_AC_DEFROST_REAR_STATE_SET,
            "AC_MAX_COOLING_STATE_SET (dev $DEV_AC)" to FID_AC_MAX_COOLING_STATE_SET,
            "AC_TEMP_MAIN_SET (dev $DEV_AC)" to FID_AC_TEMP_MAIN_SET,
            "AC_TEMP_DEPUTY_SET (dev $DEV_AC)" to FID_AC_TEMP_DEPUTY_SET,
            "AC_WIND_LEVEL_SET (dev $DEV_AC)" to FID_AC_WIND_LEVEL_SET,
            "AC_QUICK_CLEAN_AIR_SET (dev $DEV_AC)" to FID_AC_QUICK_CLEAN_AIR_SET,
            "SET_DRIVER_SEAT_VENTILATING_STATE_SET (dev $DEV_SETTING)" to FID_SEAT_VENT_DRIVER_SET,
            "SET_DRIVER_SEAT_HEATING_STATE_SET (dev $DEV_SETTING)" to FID_SEAT_HEAT_DRIVER_SET,
            "SET_PASSENGER_SEAT_VENTILATING_STATE_SET (dev $DEV_SETTING)" to FID_SEAT_VENT_PASSENGER_SET,
            "SET_PASSENGER_SEAT_HEATING_STATE_SET (dev $DEV_SETTING)" to FID_SEAT_HEAT_PASSENGER_SET
        )
        sb.appendLine("== Validados em Hardware / SDK (13.1.32.2608) ==")
        fixed.forEach { (k, v) -> sb.appendLine("  ✓ $k = $v") }

        val dynamicChecks: List<Pair<String, ClimateCommand>> = listOf(
            "Compressor A/C" to ClimateCommand.SetCompressor(true),
            "Zona Dupla (SYNC/DUAL)" to ClimateCommand.SetDualZone(true),
            "Temp. Passageiro" to ClimateCommand.SetPassengerTemp(22),
            "Circulação Interna/Externa" to ClimateCommand.SetCycleMode(AcCycleMode.INTERNAL),
            "Desembaçador Traseiro" to ClimateCommand.SetRearDefrost(true),
            "Purificador PM2.5" to ClimateCommand.SetAirPurifier(true),
            "Ventilação Passageiro" to ClimateCommand.SetSeatVent(SeatPosition.PASSENGER, 1),
            "Aquecimento Passageiro" to ClimateCommand.SetSeatHeat(SeatPosition.PASSENGER, 1)
        )
        sb.appendLine()
        sb.appendLine("== Resolução Ativa (BYDAutoFeatureIds: ${reflectedFids.size}) ==")
        dynamicChecks.forEach { (label, cmd) ->
            val w = resolveClimateCommand(cmd).lastOrNull()
            if (w != null) {
                sb.appendLine("  ✓ $label → ${w.fieldName} (${w.featureId})")
            } else {
                sb.appendLine("  ○ $label → não encontrado nesta ROM (use override em Config)")
            }
        }
        return sb.toString().trim()
    }

    suspend fun getInt(deviceType: Int, featureId: Int): Int? {
        val res = adb.shell("service call autoservice 5 i32 $deviceType i32 $featureId", prefs.adbHost, prefs.adbPort)
        if (!res.isSuccess) return null
        return parseParcelInt(res.output)
    }

    private suspend fun getIntPriority(deviceType: Int, featureId: Int): Int? {
        val res = adb.shellPriority("service call autoservice 5 i32 $deviceType i32 $featureId", prefs.adbHost, prefs.adbPort)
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
        val startedMs = System.currentTimeMillis()
        val res = adb.shellPriority(
            "service call autoservice 6 i32 $deviceType i32 $featureId i32 $value",
            prefs.adbHost,
            prefs.adbPort
        )
        val durationMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        if (!res.isSuccess) {
            writeLogger?.recordError(
                actionLabel = "SET_INT",
                mode = "set_int_error",
                message = "autoservice 6 exit=${res.exitCode}",
                rawStdout = res.output,
                rawStderr = res.error,
                exitCode = res.exitCode,
                firmware = buildFirmwareLabel(),
                notes = "dev=$deviceType fid=$featureId val=$value ${durationMs}ms"
            )
            return false to null
        }
        val parsed = parseWriteReply(res.output)
        if (!parsed.first) {
            writeLogger?.record(
                BydWriteLogEntry(
                    timestampMs = startedMs,
                    firmware = buildFirmwareLabel(),
                    actionLabel = "SET_INT",
                    mode = "set_int_rejected",
                    deviceType = deviceType,
                    featureId = featureId,
                    fieldName = "SET_INT",
                    value = value,
                    exitCode = res.exitCode,
                    rawStdout = res.output,
                    rawStderr = res.error,
                    parsedAccepted = false,
                    parsedRc = parsed.second,
                    finalAccepted = false,
                    durationMs = durationMs
                )
            )
        }
        return parsed
    }

    /**
     * Dispatches a batch of [BydFeatureWrite] commands over high-priority ADB in a single shell
     * roundtrip when possible, and verifies ambiguous BYD replies (such as `-1` or
     * `AC_COMMAND_TIMEOUT = -2147482646`, which DiLink 3.0 frequently returns even when the ECU
     * applied the command) by reading back the live vehicle state.
     *
     * Every write attempt (exitCode, raw Parcel output, stderr, parsed rc, and read-back result)
     * is recorded in [writeLogger] when provided.
     */
    suspend fun executeWriteBatch(
        writes: List<BydFeatureWrite>,
        actionLabel: String = ""
    ): WriteBatchResult {
        if (writes.isEmpty()) {
            writeLogger?.recordError(
                actionLabel = actionLabel.ifBlank { "EMPTY_WRITES" },
                mode = "unmapped_fid",
                message = "nenhum FID mapeado",
                firmware = buildFirmwareLabel()
            )
            return WriteBatchResult(false, "nenhum FID mapeado")
        }

        val startedMs = System.currentTimeMillis()
        val mode = if (writes.size == 1) "single" else "batch"
        val fw = buildFirmwareLabel()

        // Step 1: Execute all writes in 1 priority shell roundtrip
        val rawExitCode: Int
        val rawStdoutFull: String
        val rawStderrFull: String
        val perStepRawOut: List<String>
        val perStepNotes: List<String>
        val rawReplies: List<Pair<Boolean, Int?>>

        if (writes.size == 1) {
            val w = writes[0]
            val res = adb.shellPriority(
                "service call autoservice 6 i32 ${w.deviceType} i32 ${w.featureId} i32 ${w.value}",
                prefs.adbHost,
                prefs.adbPort
            )
            val durationMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            rawExitCode = res.exitCode
            rawStdoutFull = res.output
            rawStderrFull = res.error
            if (!res.isSuccess) {
                writeLogger?.record(
                    BydWriteLogEntry(
                        timestampMs = startedMs,
                        firmware = fw,
                        actionLabel = actionLabel,
                        mode = mode,
                        batchSize = 1,
                        batchIndex = 0,
                        deviceType = w.deviceType,
                        featureId = w.featureId,
                        fieldName = w.fieldName,
                        value = w.value,
                        optional = w.optional,
                        exitCode = res.exitCode,
                        rawStdout = res.output,
                        rawStderr = res.error,
                        parsedAccepted = false,
                        finalAccepted = false,
                        readbackFid = w.verifyReadFid,
                        readbackExpected = w.verifyExpectedValues.joinToString(","),
                        durationMs = durationMs,
                        notes = "adb_nonzero_exit"
                    )
                )
                return WriteBatchResult(false, "ADB offline/erro (${res.error.ifBlank { res.output }})")
            }
            perStepRawOut = listOf(res.output)
            perStepNotes = listOf("")
            rawReplies = listOf(parseWriteReply(res.output))
        } else {
            val script = buildString {
                writes.forEachIndexed { idx, w ->
                    if (idx > 0) append("; ")
                    append("echo @@W$idx; service call autoservice 6 i32 ${w.deviceType} i32 ${w.featureId} i32 ${w.value}")
                    if (w.delayAfterMs > 0L && idx < writes.lastIndex) {
                        val secs = "%.2f".format(java.util.Locale.US, w.delayAfterMs / 1000.0)
                        append("; sleep $secs")
                    }
                }
            }
            val res = adb.shellPriority(script, prefs.adbHost, prefs.adbPort)
            val durationMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            rawExitCode = res.exitCode
            rawStdoutFull = res.output
            rawStderrFull = res.error
            if (!res.isSuccess) {
                writeLogger?.recordAll(
                    writes.mapIndexed { idx, w ->
                        BydWriteLogEntry(
                            timestampMs = startedMs,
                            firmware = fw,
                            actionLabel = actionLabel,
                            mode = mode,
                            batchSize = writes.size,
                            batchIndex = idx,
                            deviceType = w.deviceType,
                            featureId = w.featureId,
                            fieldName = w.fieldName,
                            value = w.value,
                            optional = w.optional,
                            exitCode = res.exitCode,
                            rawStdout = res.output,
                            rawStderr = res.error,
                            parsedAccepted = false,
                            finalAccepted = false,
                            readbackFid = w.verifyReadFid,
                            readbackExpected = w.verifyExpectedValues.joinToString(","),
                            durationMs = durationMs,
                            notes = "batch_adb_nonzero_exit"
                        )
                    }
                )
                return WriteBatchResult(false, "ADB offline/erro (${res.error.ifBlank { res.output }})")
            }
            val sections = parseBatchSections(res.output)
            if (sections.isNotEmpty()) {
                perStepRawOut = writes.indices.map { idx -> sections["W$idx"].orEmpty() }
                perStepNotes = writes.indices.map { idx -> if (sections.containsKey("W$idx")) "" else "missing_section_W$idx" }
                rawReplies = writes.indices.map { idx ->
                    val sec = sections["W$idx"]
                    if (sec != null) parseWriteReply(sec) else (false to null)
                }
            } else {
                // Fail closed: without @@W<i> markers we cannot attribute a single Parcel reply to every write.
                perStepRawOut = List(writes.size) { res.output }
                perStepNotes = List(writes.size) { "missing_batch_markers_unconfirmed" }
                rawReplies = List(writes.size) { false to null }
            }
        }

        val outcomes = rawReplies.map { it.first }.toMutableList()
        val rcs = rawReplies.map { it.second }
        val confirmedByReadback = BooleanArray(writes.size)
        val readbackValues = arrayOfNulls<Int>(writes.size)
        val readbackRaws = Array(writes.size) { "" }
        val readbackDelays = LongArray(writes.size)

        // Step 2: Read-back verification for ambiguous replies (e.g. A/C returning -1 / TIMEOUT even though applied!)
        val pendingVerifyIndices = writes.indices.filter { idx ->
            !outcomes[idx] &&
                isAmbiguousWriteCode(rcs[idx]) &&
                writes[idx].verifyReadFid != null &&
                writes[idx].verifyExpectedValues.isNotEmpty()
        }
        if (pendingVerifyIndices.isNotEmpty()) {
            delay(READBACK_VERIFY_DELAY_MS)
            val verifyRawMap: Map<Int, Pair<String, Int?>> = if (pendingVerifyIndices.size == 1) {
                val idx = pendingVerifyIndices[0]
                val w = writes[idx]
                val vRes = adb.shellPriority(
                    "service call autoservice 5 i32 ${w.deviceType} i32 ${w.verifyReadFid}",
                    prefs.adbHost,
                    prefs.adbPort
                )
                val parsed = if (vRes.isSuccess) parseParcelInt(vRes.output) else null
                mapOf(idx to (vRes.output.ifBlank { vRes.error } to parsed))
            } else {
                val vScript = pendingVerifyIndices.joinToString("; ") { idx ->
                    val w = writes[idx]
                    "echo @@V$idx; service call autoservice 5 i32 ${w.deviceType} i32 ${w.verifyReadFid}"
                }
                val vRes = adb.shellPriority(vScript, prefs.adbHost, prefs.adbPort)
                if (vRes.isSuccess) {
                    val vSecs = parseBatchSections(vRes.output)
                    if (vSecs.isNotEmpty()) {
                        pendingVerifyIndices.associateWith { idx ->
                            val raw = vSecs["V$idx"].orEmpty()
                            raw to (if (raw.isNotEmpty()) parseParcelInt(raw) else null)
                        }
                    } else {
                        pendingVerifyIndices.associateWith { idx ->
                            val w = writes[idx]
                            val singleRes = adb.shellPriority(
                                "service call autoservice 5 i32 ${w.deviceType} i32 ${w.verifyReadFid}",
                                prefs.adbHost,
                                prefs.adbPort
                            )
                            val parsed = if (singleRes.isSuccess) parseParcelInt(singleRes.output) else null
                            singleRes.output.ifBlank { singleRes.error } to parsed
                        }
                    }
                } else {
                    pendingVerifyIndices.associateWith { (vRes.error.ifBlank { vRes.output }) to null }
                }
            }
            for (idx in pendingVerifyIndices) {
                val (rawRb, actual) = verifyRawMap[idx] ?: ("" to null)
                readbackRaws[idx] = rawRb
                readbackValues[idx] = actual
                readbackDelays[idx] = READBACK_VERIFY_DELAY_MS
                if (actual != null && actual in writes[idx].verifyExpectedValues) {
                    outcomes[idx] = true
                    confirmedByReadback[idx] = true
                }
            }
        }

        val totalDurationMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)

        // Step 2b: Emit raw write telemetry to in-memory ring buffer & optional Apps Script Sheet
        if (writeLogger != null) {
            val entries = writes.indices.map { idx ->
                val w = writes[idx]
                BydWriteLogEntry(
                    timestampMs = startedMs,
                    firmware = fw,
                    actionLabel = actionLabel,
                    mode = mode,
                    batchSize = writes.size,
                    batchIndex = idx,
                    deviceType = w.deviceType,
                    featureId = w.featureId,
                    fieldName = w.fieldName,
                    value = w.value,
                    optional = w.optional,
                    exitCode = rawExitCode,
                    rawStdout = perStepRawOut[idx].ifBlank { rawStdoutFull },
                    rawStderr = rawStderrFull,
                    parsedAccepted = rawReplies[idx].first,
                    parsedRc = rcs[idx],
                    finalAccepted = outcomes[idx],
                    confirmedByReadback = confirmedByReadback[idx],
                    readbackFid = w.verifyReadFid,
                    readbackExpected = w.verifyExpectedValues.joinToString(","),
                    readbackRaw = readbackRaws[idx],
                    readbackValue = readbackValues[idx],
                    readbackDelayMs = readbackDelays[idx],
                    durationMs = totalDurationMs,
                    notes = perStepNotes[idx]
                )
            }
            writeLogger.recordAll(entries)

            // When remote logging is active, schedule a non-blocking +600ms read-back probe
            // for any rejected write that has a read-back FID (including hard rejections & slow ECUs)
            if (writeLogger.isRemoteEnabled()) {
                val probeTargets = writes.indices.filter { idx -> !outcomes[idx] && writes[idx].verifyReadFid != null }
                if (probeTargets.isNotEmpty()) {
                    probeScope.launch {
                        delay(600L)
                        for (idx in probeTargets) {
                            val w = writes[idx]
                            val pRes = adb.shellBackground(
                                "service call autoservice 5 i32 ${w.deviceType} i32 ${w.verifyReadFid}",
                                prefs.adbHost,
                                prefs.adbPort
                            )
                            val pVal = if (pRes.isSuccess) parseParcelInt(pRes.output) else null
                            val lateMatch = pVal != null && pVal in w.verifyExpectedValues
                            writeLogger.record(
                                BydWriteLogEntry(
                                    timestampMs = System.currentTimeMillis(),
                                    firmware = buildFirmwareLabel(),
                                    actionLabel = actionLabel,
                                    mode = "probe_600ms",
                                    batchSize = writes.size,
                                    batchIndex = idx,
                                    deviceType = w.deviceType,
                                    featureId = w.featureId,
                                    fieldName = w.fieldName,
                                    value = w.value,
                                    optional = w.optional,
                                    exitCode = pRes.exitCode,
                                    rawStdout = perStepRawOut[idx],
                                    rawStderr = pRes.error,
                                    parsedAccepted = rawReplies[idx].first,
                                    parsedRc = rcs[idx],
                                    finalAccepted = lateMatch,
                                    confirmedByReadback = lateMatch,
                                    readbackFid = w.verifyReadFid,
                                    readbackExpected = w.verifyExpectedValues.joinToString(","),
                                    readbackRaw = pRes.output,
                                    readbackValue = pVal,
                                    readbackDelayMs = READBACK_VERIFY_DELAY_MS + 600L,
                                    durationMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                                    notes = if (lateMatch) "applied_late_after_write" else "still_mismatched_600ms"
                                )
                            )
                        }
                    }
                }
            }
        }

        // Step 3: Aggregate batch outcome (optional helper steps never fail a batch when primary writes succeed)
        val requiredIndices = writes.indices.filterNot { writes[it].optional }
        val accepted = if (requiredIndices.isNotEmpty()) {
            requiredIndices.all { outcomes[it] }
        } else {
            outcomes.any { it }
        }

        val parts = writes.indices.map { idx ->
            val w = writes[idx]
            val ok = outcomes[idx]
            val rc = rcs[idx]
            when {
                confirmedByReadback[idx] -> "${w.fieldName}=${w.value} ✓ confirmado"
                ok -> "${w.fieldName}=${w.value} ✓"
                w.optional -> "${w.fieldName}=${w.value} (opc)"
                else -> {
                    val rcTxt = if (rc != null) " rc=$rc" else ""
                    "${w.fieldName}=${w.value} ✗($rcTxt)"
                }
            }
        }
        return WriteBatchResult(accepted, parts.joinToString(", "))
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
            VehicleAction.REGEN_STANDARD,
            VehicleAction.REGEN_HIGH,
            VehicleAction.STEERING_COMFORT,
            VehicleAction.STEERING_SPORT,
            VehicleAction.BRAKE_COMFORT,
            VehicleAction.BRAKE_SPORT,
            VehicleAction.SOC_TARGET_50,
            VehicleAction.WINDOWS_VENT,
            VehicleAction.SUNROOF_OPEN,
            VehicleAction.SUNSHADE_OPEN,
            VehicleAction.TRUNK_TOGGLE,
            VehicleAction.DOORS_LOCK,
            VehicleAction.DOORS_UNLOCK,
            VehicleAction.AC_ON,
            VehicleAction.AC_MAX_COOL,
            VehicleAction.AC_DUAL_TOGGLE,
            VehicleAction.AC_RECIRC_TOGGLE,
            VehicleAction.AC_PURIFIER_TOGGLE,
            VehicleAction.SEAT_VENT_DRIVER,
            VehicleAction.SEAT_HEAT_DRIVER,
            VehicleAction.SEAT_VENT_PASSENGER,
            VehicleAction.SEAT_HEAT_PASSENGER,
            VehicleAction.LIGHTS_FLASH_HORN,
            VehicleAction.SPEED_LIMIT_OFF,
            VehicleAction.LKA_OFF,
            VehicleAction.LANE_ASSIST_WARNING,
            VehicleAction.LANE_ASSIST_KEEP,
            VehicleAction.LANE_ASSIST_BOTH,
            VehicleAction.LANE_ASSIST_NORMAL,
            VehicleAction.LANE_ASSIST_SPORT
        )
        val ready = mutableListOf<String>()
        val missing = mutableListOf<String>()
        for (a in coreActions) {
            val custom = prefs.getCommand(a.key)
            val writes = resolveActionWrites(a)
            when {
                custom.isNotBlank() -> ready.add("✓ ${a.label}: calibrado")
                writes.isNotEmpty() -> {
                    val w = writes.lastOrNull { !it.optional } ?: writes.first()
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

    private suspend fun getIntBackground(deviceType: Int, featureId: Int): Int? {
        val res = adb.shellBackground("service call autoservice 5 i32 $deviceType i32 $featureId", prefs.adbHost, prefs.adbPort)
        if (!res.isSuccess) return null
        return parseParcelInt(res.output)
    }

    private suspend fun getDoubleBackground(deviceType: Int, featureId: Int): Double? {
        val res = adb.shellBackground("service call autoservice 7 i32 $deviceType i32 $featureId", prefs.adbHost, prefs.adbPort)
        if (!res.isSuccess) return null
        return parseParcelNumber(res.output)
    }

    /** Fast single-IPC gear query ("P", "R", "N", "D") for low-overhead D/P transition polling. */
    suspend fun readGearQuick(): String? {
        if (System.currentTimeMillis() < autoserviceUnavailableUntilMs) return null
        val res = adb.shellBackground(
            "service call autoservice 5 i32 $DEV_GEARBOX i32 $FID_GEAR_AUTO_MODE",
            prefs.adbHost,
            prefs.adbPort
        )
        if (!res.isSuccess) {
            val unavailable = isAutoserviceUnavailableOutput(res.output, res.error)
            if (unavailable) {
                autoserviceUnavailableUntilMs = System.currentTimeMillis() + 30_000L
            }
            val deviceNote = buildDeviceTag().takeIf { unavailable && it.isNotEmpty() }?.let { "device=$it" }.orEmpty()
            writeLogger?.recordError(
                actionLabel = "READ_GEAR",
                mode = if (unavailable) "autoservice_unavailable" else "telemetry_error",
                message = res.error.ifBlank { res.output }.ifBlank { "exit=${res.exitCode}" },
                rawStdout = res.output,
                rawStderr = res.error,
                exitCode = res.exitCode,
                firmware = buildFirmwareLabel(),
                notes = deviceNote,
                throttleKey = "read_gear_err_${res.exitCode}_${unavailable}",
                throttleMs = if (unavailable) 300_000L else 60_000L
            )
            return null
        }
        return decodeGear(parseParcelInt(res.output))
    }

    /** Single-roundtrip high-priority gear + speed read for fail-closed park verification. */
    suspend fun readGearAndSpeedQuick(): Pair<String?, Float?> {
        val b = runTelemetryBatch(
            listOf(
                intQuery("gear", DEV_GEARBOX, FID_GEAR_AUTO_MODE),
                dblQuery("speed", DEV_SPEED, FID_SPEED_FLOAT)
            ),
            priority = true
        ) ?: return null to null
        val gear = b["gear"]?.let { decodeGear(parseParcelInt(it)) }
        val speed = b["speed"]?.let { parseParcelNumber(it)?.takeIf { v -> v in 0.0..300.0 }?.toFloat() }
        return gear to speed
    }

    /** Reads BODYWORK_POWER_LEVEL (0=OFF, 1=ACC, 2=ON, 3=READY) when reflected on this ROM. */
    suspend fun readPowerLevel(): Int? {
        if (System.currentTimeMillis() < extendedSensorsCooldownUntilMs) return null
        val pwrFid = fid(listOf("BODYWORK_POWER_LEVEL"), "BODYWORK_", listOf("POWER", "LEVEL"), mustBeSet = false)?.second
            ?: return null
        val raw = getIntBackground(dev("BODYWORK", DEV_BODYWORK), pwrFid)
        return raw?.takeIf { it in 0..5 }
    }

    private data class TelemetryQuery(val key: String, val command: String)

    private fun intQuery(key: String, devId: Int, fidVal: Int) =
        TelemetryQuery(key, "service call autoservice 5 i32 $devId i32 $fidVal")

    private fun dblQuery(key: String, devId: Int, fidVal: Int) =
        TelemetryQuery(key, "service call autoservice 7 i32 $devId i32 $fidVal")

    /**
     * Executes a compact batch of telemetry shell commands in a single ADB roundtrip.
     * If exitCode is 0 but `@@<key>` framing markers are missing, performs AT MOST 1 retry
     * of the single batched script (never falling back to 16–20 sequential ADB calls).
     */
    private suspend fun runTelemetryBatch(
        queries: List<TelemetryQuery>,
        priority: Boolean = false
    ): Map<String, String>? {
        if (queries.isEmpty()) return emptyMap()
        if (!priority && System.currentTimeMillis() < autoserviceUnavailableUntilMs) return null
        val script = queries.joinToString("; ") { "echo @@${it.key}; ${it.command}" }

        suspend fun runOnce() = if (priority) {
            adb.shellPriority(script, prefs.adbHost, prefs.adbPort)
        } else {
            adb.shellBackground(script, prefs.adbHost, prefs.adbPort)
        }

        var res = runOnce()
        if (!res.isSuccess) {
            val unavailable = isAutoserviceUnavailableOutput(res.output, res.error)
            if (unavailable) {
                autoserviceUnavailableUntilMs = System.currentTimeMillis() + 30_000L
            }
            val devicePrefix = buildDeviceTag().takeIf { unavailable && it.isNotEmpty() }?.let { "device=$it " }.orEmpty()
            writeLogger?.recordError(
                actionLabel = "TELEMETRY_BATCH",
                mode = if (unavailable) "autoservice_unavailable" else "telemetry_error",
                message = res.error.ifBlank { res.output }.ifBlank { "exit=${res.exitCode}" },
                rawStdout = res.output,
                rawStderr = res.error,
                exitCode = res.exitCode,
                firmware = buildFirmwareLabel(),
                notes = "${devicePrefix}queries=${queries.joinToString(",") { it.key }.take(120)}",
                throttleKey = "telemetry_batch_${res.exitCode}_${unavailable}",
                throttleMs = if (unavailable) 300_000L else 60_000L
            )
            return null
        }
        autoserviceUnavailableUntilMs = 0L
        var sections = parseBatchSections(res.output)
        if (sections.isNotEmpty()) return sections

        // Single retry of the batch only (avoid flooding adbd with 16-20 sequential calls)
        res = runOnce()
        if (res.isSuccess) {
            sections = parseBatchSections(res.output)
            if (sections.isNotEmpty()) return sections
        }
        writeLogger?.recordError(
            actionLabel = "TELEMETRY_BATCH",
            mode = "missing_batch_markers",
            message = "Saída sem marcadores @@ após retry único",
            rawStdout = res.output,
            rawStderr = res.error,
            exitCode = res.exitCode,
            firmware = buildFirmwareLabel(),
            notes = "queries=${queries.joinToString(",") { it.key }.take(120)}",
            throttleKey = "telemetry_batch_no_markers",
            throttleMs = 60_000L
        )
        return null
    }

    /**
     * Fast single-batch autonomy + gear + charging + speed query (~8 calls, 1 ADB roundtrip)
     * so EV/Fuel range, SoC%, and gear stay crisp without running all 55+ telemetry FIDs.
     */
    suspend fun readAutonomyQuick(priority: Boolean = false): LiveTelemetryReading {
        val statDev = dev("STATISTIC", DEV_STATISTIC)
        val bodyDev = dev("BODYWORK", DEV_BODYWORK)
        val acDev = dev("AC", DEV_AC)
        val fuelRangeFid = fid(listOf("STATISTIC_FUEL_DRIVING_RANGE"), "STATISTIC_", listOf("FUEL", "RANGE"), mustBeSet = false)?.second
            ?: FID_FUEL_RANGE_READ
        val fuelPctFid = fid(listOf("STATISTIC_FUEL_PERCENTAGE"), "STATISTIC_", listOf("FUEL", "PERCENT"), mustBeSet = false)?.second
            ?: FID_FUEL_PERCENT_READ

        val b = runTelemetryBatch(
            listOf(
                intQuery("gear", DEV_GEARBOX, FID_GEAR_AUTO_MODE),
                dblQuery("soc", statDev, FID_CANFD_SOC),
                intQuery("evRange", statDev, FID_CANFD_RANGE),
                intQuery("fuelRange", statDev, fuelRangeFid),
                intQuery("fuelPct", statDev, fuelPctFid),
                intQuery("chg", DEV_CHARGING, FID_CANFD_CHARGING),
                dblQuery("speed", DEV_SPEED, FID_SPEED_FLOAT),
                intQuery("powerKw", DEV_ENGINE, FID_ENGINE_POWER_KW),
                dblQuery("volt12v", bodyDev, FID_12V_BATTERY_VOLT),
                intQuery("outTemp", acDev, FID_AC_TEMP_OUT)
            ),
            priority = priority
        ) ?: return LiveTelemetryReading()

        fun rInt(key: String): Int? = b[key]?.let { parseParcelInt(it) }
        fun rDbl(key: String): Double? = b[key]?.let { parseParcelNumber(it) }
        fun rNum(key: String): Double? = rDbl(key) ?: rInt(key)?.toDouble()

        val socRaw = rDbl("soc")?.takeIf { it in 0.0..100.0 }
            ?: rInt("soc")?.toDouble()?.takeIf { it in 0.0..100.0 }
        val rawVolt = rNum("volt12v")
        val volts12v = when {
            rawVolt == null -> null
            rawVolt in 8.0..16.5 -> rawVolt.toFloat()
            rawVolt in 80.0..165.0 -> (rawVolt / 10.0).toFloat()
            rawVolt in 8000.0..16500.0 -> (rawVolt / 1000.0).toFloat()
            else -> null
        }

        return LiveTelemetryReading(
            gear = decodeGear(rInt("gear")),
            socPercent = socRaw?.toInt(),
            socExactPercent = socRaw?.toFloat(),
            evRangeKm = rInt("evRange")?.takeIf { it in 0..2000 },
            fuelRangeKm = rNum("fuelRange")?.toInt()?.takeIf { it in 0..2500 },
            fuelPercent = rNum("fuelPct")?.toInt()?.takeIf { it in 0..100 },
            isCharging = parseBool01(rInt("chg")),
            speedKmh = rDbl("speed")?.takeIf { it in 0.0..300.0 }?.toFloat(),
            powerKw = rInt("powerKw")?.takeIf { it in -200..350 }?.toFloat(),
            battery12vVolts = volts12v,
            outsideTempC = rInt("outTemp")?.takeIf { it in -40..70 }
        )
    }

    /**
     * Fast single-batch climate (A/C) & front seats read so opening the Climate dialog
     * syncs immediately in 1 roundtrip instead of 4 full telemetry batches.
     */
    suspend fun readClimateAndSeatsQuick(priority: Boolean = false): LiveTelemetryReading {
        val acDev = dev("AC", DEV_AC)
        val settingDev = dev("SETTING", DEV_SETTING)

        val acAutoFid = fid(listOf("AC_CTRL_MODE"), mustBeSet = false)?.second ?: FID_AC_CTRL_MODE
        val acCompFid = fid(listOf("AC_COMPRESSOR_MODE", "AC_COMPRESSOR_STATE"), mustBeSet = false)?.second ?: FID_AC_COMPRESSOR_MODE
        val acMaxFid = fid(listOf("AC_MAX_COOLING_STATE"), mustBeSet = false)?.second ?: FID_AC_MAX_COOLING_STATE
        val acDualFid = fid(listOf("AC_TEMPCTRL_SEPARATE_STATE", "AC_SEPARATE_STATE"), mustBeSet = false)?.second ?: FID_AC_TEMPCTRL_SEPARATE_STATE
        val acPassFid = fid(listOf("AC_TEMP_DEPUTY", "AC_DEPUTY_TEMP"), mustBeSet = false)?.second ?: FID_AC_TEMP_DEPUTY
        val acFanFid = fid(listOf("AC_WIND_LEVEL", "AC_FAN_LEVEL"), mustBeSet = false)?.second ?: FID_AC_WIND_LEVEL
        val acCycleFid = fid(listOf("AC_CYCLE_MODE"), mustBeSet = false)?.second ?: FID_AC_CYCLE_MODE
        val acDefFrontFid = fid(listOf("AC_DEFROST_FRONT_STATE"), mustBeSet = false)?.second ?: FID_AC_DEFROST_FRONT_STATE
        val acDefRearFid = fid(listOf("AC_DEFROST_REAR_STATE"), mustBeSet = false)?.second ?: FID_AC_DEFROST_REAR_STATE
        val acPurifFid = fid(listOf("AC_QUICK_CLEAN_AIR", "AC_AIR_PURIFY_STATE"), mustBeSet = false)?.second ?: FID_AC_QUICK_CLEAN_AIR

        val seatDVFid = fid(listOf("SET_DRIVER_SEAT_VENTILATING_STATE"), mustBeSet = false)?.second ?: FID_SEAT_VENT_DRIVER_READ
        val seatDHFid = fid(listOf("SET_DRIVER_SEAT_HEATING_STATE"), mustBeSet = false)?.second ?: FID_SEAT_HEAT_DRIVER_READ
        val seatPVFid = fid(listOf("SET_PASSENGER_SEAT_VENTILATING_STATE"), mustBeSet = false)?.second ?: FID_SEAT_VENT_PASSENGER_READ
        val seatPHFid = fid(listOf("SET_PASSENGER_SEAT_HEATING_STATE"), mustBeSet = false)?.second ?: FID_SEAT_HEAT_PASSENGER_READ

        val b2 = runTelemetryBatch(
            listOf(
                intQuery("acPower", acDev, FID_AC_POWER_STATE),
                intQuery("acTempMain", acDev, FID_AC_TEMP_MAIN),
                intQuery("acTempPass", acDev, acPassFid),
                intQuery("acAuto", acDev, acAutoFid),
                intQuery("acComp", acDev, acCompFid),
                intQuery("acMaxCool", acDev, acMaxFid),
                intQuery("acDual", acDev, acDualFid),
                intQuery("acFan", acDev, acFanFid),
                intQuery("acCycle", acDev, acCycleFid),
                intQuery("acDefFront", acDev, acDefFrontFid),
                intQuery("acDefRear", acDev, acDefRearFid),
                intQuery("acPurif", acDev, acPurifFid),
                intQuery("seatDV", settingDev, seatDVFid),
                intQuery("seatDH", settingDev, seatDHFid),
                intQuery("seatPV", settingDev, seatPVFid),
                intQuery("seatPH", settingDev, seatPHFid)
            ),
            priority = priority
        ) ?: return LiveTelemetryReading()

        return parseClimateSection(b2)
    }

    private fun parseClimateSection(all: Map<String, String>): LiveTelemetryReading {
        fun rInt(key: String): Int? = all[key]?.let { parseParcelInt(it) }
        return LiveTelemetryReading(
            acOn = parseBool01(rInt("acPower")),
            acTargetTempC = rInt("acTempMain")?.takeIf { it in 15..34 },
            acPassengerTempC = rInt("acTempPass")?.takeIf { it in 15..34 },
            acAutoMode = when (rInt("acAuto")) {
                0 -> true
                1 -> false
                else -> null
            },
            acCompressorOn = parseBool01(rInt("acComp")),
            acMaxCool = parseBool01(rInt("acMaxCool")),
            acDualZone = parseBool01(rInt("acDual")),
            acFanLevel = rInt("acFan")?.takeIf { it in 0..7 },
            acCycleMode = AcCycleMode.fromSdk(rInt("acCycle")),
            acFrontDefrost = parseBool01(rInt("acDefFront")),
            acRearDefrost = parseBool01(rInt("acDefRear")),
            acAirPurifier = parseBool01(rInt("acPurif")),
            seatDriverVentLevel = sdkToSeatLevel(rInt("seatDV")),
            seatDriverHeatLevel = sdkToSeatLevel(rInt("seatDH")),
            seatPassVentLevel = sdkToSeatLevel(rInt("seatPV")),
            seatPassHeatLevel = sdkToSeatLevel(rInt("seatPH"))
        )
    }

    private fun parseControlsSection(all: Map<String, String>): LiveTelemetryReading {
        fun rInt(key: String): Int? = all[key]?.let { parseParcelInt(it) }
        val wFl = normalizeWindowPercent(rInt("wFl"))
        val wFr = normalizeWindowPercent(rInt("wFr"))
        val wRl = normalizeWindowPercent(rInt("wRl"))
        val wRr = normalizeWindowPercent(rInt("wRr"))
        val winLevels = if (wFl != null || wFr != null || wRl != null || wRr != null) {
            mapOf("FL" to (wFl ?: 0), "FR" to (wFr ?: 0), "RL" to (wRl ?: 0), "RR" to (wRr ?: 0))
        } else {
            null
        }
        val rawDriveMode = rInt("driveMode")
        val rawRoadSurf = rInt("roadSurf")
        val rawTargetDriveMode = rInt("targetDriveMode")
        val ambiguousEcoNormal = rawRoadSurf != ROAD_SURFACE_SNOW &&
            rawDriveMode == OP_MODE_READ_ECO &&
            rawTargetDriveMode == null
        return LiveTelemetryReading(
            driveMode = decodeDriveMode(rawDriveMode, rawRoadSurf, rawTargetDriveMode),
            driveModeAmbiguousEcoNormal = ambiguousEcoNormal,
            evHevMode = decodeEnergyMode(rInt("evHev")) ?: decodeEnergyMode(rInt("evHev50")),
            highRegen = decodeRegenHigh(rInt("regen"), regenStandardVal, regenLargeVal),
            steeringFeel = decodeSteeringFeel(rInt("steer")),
            brakeFeel = decodeBrakeFeel(rInt("brake")),
            laneAssistMode = decodeLaneAssistMode(rInt("lksMode")),
            laneAssistFeel = decodeLaneAssistFeel(rInt("lksSens")),
            socTargetPercent = rInt("socTarget")?.takeIf { it in 0..80 },
            sunroofPercent = rInt("sunroof")?.takeIf { it in 0..100 } ?: rInt("sunroofAlt")?.takeIf { it in 0..100 },
            sunshadePercent = rInt("sunshade")?.takeIf { it in 0..100 },
            trunkOpen = parseBool01(rInt("trunk")),
            doorsLocked = when (rInt("lockDoor") ?: rInt("lockOta")) {
                1 -> false
                2 -> true
                else -> null
            },
            windowLevels = winLevels
        )
    }

    /**
     * Reads complete live DM-i telemetry directly from the car's `autoservice` binder using
     * 4 compact batched ADB shell calls instead of 55+ sequential roundtrips.
     *
     * When [onPartial] is supplied, each completed batch is emitted immediately so the UI
     * updates autonomy, climate, and button states progressively instead of waiting for all 4 batches.
     */
    suspend fun readLiveTelemetry(
        priority: Boolean = false,
        includeEcoSetting: Boolean = false,
        onPartial: ((LiveTelemetryReading) -> Unit)? = null
    ): LiveTelemetryReading {
        val statDev = dev("STATISTIC", DEV_STATISTIC)
        val instDev = dev("INSTRUMENT", DEV_INSTRUMENT)
        val bodyDev = dev("BODYWORK", DEV_BODYWORK)
        val acDev = dev("AC", DEV_AC)
        val energyDev = dev("ENERGY", DEV_ENERGY)
        val settingDev = dev("SETTING", DEV_SETTING)
        val adasDev = dev("ADAS", DEV_ADAS)
        val lockDev = dev("DOOR_LOCK", DEV_DOOR_LOCK)

        // Resolve optional reflected overrides once (with hardware-verified fallbacks)
        val fuelRangeFid = fid(listOf("STATISTIC_FUEL_DRIVING_RANGE"), "STATISTIC_", listOf("FUEL", "RANGE"), mustBeSet = false)?.second
            ?: FID_FUEL_RANGE_READ
        val fuelRangeYunFid = fid(listOf("STATISTIC_FUEL_DRIVING_RANGE_YUN"), mustBeSet = false)?.second
            ?: FID_FUEL_RANGE_YUN_READ
        val fuelPctFid = fid(listOf("STATISTIC_FUEL_PERCENTAGE"), "STATISTIC_", listOf("FUEL", "PERCENT"), mustBeSet = false)?.second
            ?: FID_FUEL_PERCENT_READ
        val instFuelFid = fid(listOf("STATISTIC_INSTANT_FUEL_CONSUME", "STATISTIC_INSTANT_FUEL_CON"), "STATISTIC_", listOf("INSTANT", "FUEL"), mustBeSet = false)?.second
            ?: FID_INSTANT_FUEL_CONSUME
        val avg50FuelFid = fid(listOf("STATISTIC_LAST_50KM_EQUAL_FUEL_CON", "STATISTIC_LAST_50KM_FUEL_CON"), mustBeSet = false)?.second
            ?: FID_LAST_50KM_FUEL_CON
        val avg50FuelAltFid = fid(listOf("STATISTIC_LAST_FUEL_CON_PHM", "STATISTIC_LAST_FUEL_CON"), mustBeSet = false)?.second
            ?: FID_LAST_FUEL_CON_PHM
        val elecConFid = fid(listOf("STATISTIC_LAST_ELEC_CON_PHM", "STATISTIC_LAST_50KM_ELEC_CON"), mustBeSet = false)?.second
            ?: FID_LAST_ELEC_CON_PHM
        val elecConTotFid = fid(listOf("STATISTIC_TOTAL_ELEC_CON_PHM", "STATISTIC_TOTAL_ELEC_CON"), mustBeSet = false)?.second
            ?: FID_TOTAL_ELEC_CON_PHM
        val instEvFid = fid(listOf("STATISTIC_INSTANT_EV_CONSUME", "STATISTIC_INSTANT_EV_CON"), mustBeSet = false)?.second
            ?: FID_INSTANT_EV_CONSUME
        val odoFid = fid(listOf("STATISTIC_TOTAL_MILEAGE", "STATISTIC_ODOMETER"), mustBeSet = false)?.second
            ?: FID_TOTAL_MILEAGE

        val acAutoFid = fid(listOf("AC_CTRL_MODE"), mustBeSet = false)?.second ?: FID_AC_CTRL_MODE
        val acCompFid = fid(listOf("AC_COMPRESSOR_MODE", "AC_COMPRESSOR_STATE"), mustBeSet = false)?.second ?: FID_AC_COMPRESSOR_MODE
        val acMaxFid = fid(listOf("AC_MAX_COOLING_STATE"), mustBeSet = false)?.second ?: FID_AC_MAX_COOLING_STATE
        val acDualFid = fid(listOf("AC_TEMPCTRL_SEPARATE_STATE", "AC_SEPARATE_STATE"), mustBeSet = false)?.second ?: FID_AC_TEMPCTRL_SEPARATE_STATE
        val acPassFid = fid(listOf("AC_TEMP_DEPUTY", "AC_DEPUTY_TEMP"), mustBeSet = false)?.second ?: FID_AC_TEMP_DEPUTY
        val acFanFid = fid(listOf("AC_WIND_LEVEL", "AC_FAN_LEVEL"), mustBeSet = false)?.second ?: FID_AC_WIND_LEVEL
        val acCycleFid = fid(listOf("AC_CYCLE_MODE"), mustBeSet = false)?.second ?: FID_AC_CYCLE_MODE
        val acDefFrontFid = fid(listOf("AC_DEFROST_FRONT_STATE"), mustBeSet = false)?.second ?: FID_AC_DEFROST_FRONT_STATE
        val acDefRearFid = fid(listOf("AC_DEFROST_REAR_STATE"), mustBeSet = false)?.second ?: FID_AC_DEFROST_REAR_STATE
        val acPurifFid = fid(listOf("AC_QUICK_CLEAN_AIR", "AC_AIR_PURIFY_STATE"), mustBeSet = false)?.second ?: FID_AC_QUICK_CLEAN_AIR

        val seatDVFid = fid(listOf("SET_DRIVER_SEAT_VENTILATING_STATE"), mustBeSet = false)?.second ?: FID_SEAT_VENT_DRIVER_READ
        val seatDHFid = fid(listOf("SET_DRIVER_SEAT_HEATING_STATE"), mustBeSet = false)?.second ?: FID_SEAT_HEAT_DRIVER_READ
        val seatPVFid = fid(listOf("SET_PASSENGER_SEAT_VENTILATING_STATE"), mustBeSet = false)?.second ?: FID_SEAT_VENT_PASSENGER_READ
        val seatPHFid = fid(listOf("SET_PASSENGER_SEAT_HEATING_STATE"), mustBeSet = false)?.second ?: FID_SEAT_HEAT_PASSENGER_READ

        val regenFid = fid(listOf("SET_DR_ENERGY_FB"), mustBeSet = false)?.second ?: FID_REGEN_FEEDBACK_READ
        val steerFid = fid(listOf("SET_DR_ST_ASSIS"), mustBeSet = false)?.second ?: FID_STEERING_ASSIST_READ
        val brakeFid = fid(listOf("ADAS_CMD_BRAKE_FOOT_SENSE"), mustBeSet = false)?.second ?: FID_BRAKE_FOOT_SENSE_READ
        val lksModeFid = fid(listOf("ADAS_LKS_MODE"), mustBeSet = false)?.second ?: FID_LKS_MODE_READ
        val lksSensFid = fid(listOf("ADAS_LKS_SENSITIVITY"), mustBeSet = false)?.second ?: FID_LKS_SENSITIVITY_READ
        val sunroofPctFid = fid(listOf("BODYWORK_MOON_ROOF_OPEN_PERCENT"), mustBeSet = false)?.second ?: FID_SUNROOF_OPEN_PERCENT_READ

        val nowMs = System.currentTimeMillis()
        val includeExtendedSensors = nowMs >= extendedSensorsCooldownUntilMs
        val includeBmsProbes = nowMs >= bmsProbeCooldownUntilMs
        val includeAcChargeProbes = nowMs >= acChargeProbeCooldownUntilMs

        val powerLevelFid = if (includeExtendedSensors) {
            fid(listOf("BODYWORK_POWER_LEVEL"), "BODYWORK_", listOf("POWER", "LEVEL"), mustBeSet = false)?.second
        } else null
        val slopeFid = if (includeExtendedSensors) {
            fid(listOf("SENSOR_AUTO_SLOPE"), "SENSOR_", listOf("SLOPE"), mustBeSet = false)?.second
        } else null
        val pm25InFid = if (includeExtendedSensors) {
            fid(listOf("PM2P5_VALUE_IN"), "PM2P5_", listOf("VALUE", "IN"), mustBeSet = false)?.second
        } else null
        val pm25OutFid = if (includeExtendedSensors) {
            fid(listOf("PM2P5_VALUE_OUT"), "PM2P5_", listOf("VALUE", "OUT"), mustBeSet = false)?.second
        } else null
        val pm25Dev = dev("PM2P5", 0)
        val sensorDev = dev("SENSOR", DEV_SENSOR)
        val epbFid = if (includeExtendedSensors) {
            fid(listOf("GEARBOX_EPB_STATE"), "GEARBOX_", listOf("EPB"), mustBeSet = false)?.second
                ?: FID_GEARBOX_EPB_STATE
        } else null
        val sohFid = if (includeBmsProbes) {
            fid(listOf("STATISTIC_BATTERY_HEALTHY_INDEX"), "STATISTIC_", listOf("HEALTHY", "INDEX"), mustBeSet = false)?.second
                ?: FID_STATISTIC_BATTERY_SOH
        } else null
        val batTempHighFid = if (includeBmsProbes) {
            fid(listOf("STATISTIC_HIGHEST_BATTERY_TEMP"), "STATISTIC_", listOf("HIGHEST", "TEMP"), mustBeSet = false)?.second
                ?: FID_STATISTIC_BATTERY_TEMP_HIGH
        } else null
        val batTempAvgFid = if (includeBmsProbes) {
            fid(listOf("STATISTIC_AVERAGE_BATTERY_TEMP"), "STATISTIC_", listOf("AVERAGE", "TEMP"), mustBeSet = false)?.second
                ?: FID_STATISTIC_BATTERY_TEMP_AVG
        } else null
        val batTempLowFid = if (includeBmsProbes) {
            fid(listOf("STATISTIC_LOWEST_BATTERY_TEMP"), "STATISTIC_", listOf("LOWEST", "TEMP"), mustBeSet = false)?.second
                ?: FID_STATISTIC_BATTERY_TEMP_LOW
        } else null

        // --- Batch 1: Core Powertrain, Battery, Range, 12V, TPMS + guarded AC Charge / PowerLevel ---
        val b1Queries = mutableListOf(
            intQuery("gear", DEV_GEARBOX, FID_GEAR_AUTO_MODE),
            dblQuery("soc", statDev, FID_CANFD_SOC),
            intQuery("evRange", statDev, FID_CANFD_RANGE),
            intQuery("fuelRange", statDev, fuelRangeFid),
            intQuery("fuelRangeYun", statDev, fuelRangeYunFid),
            intQuery("fuelPct", statDev, fuelPctFid),
            intQuery("chg", DEV_CHARGING, FID_CANFD_CHARGING),
            dblQuery("speed", DEV_SPEED, FID_SPEED_FLOAT),
            intQuery("powerKw", DEV_ENGINE, FID_ENGINE_POWER_KW),
            dblQuery("remainKwh", DEV_POWER, FID_CANFD_REMAIN_KWH),
            dblQuery("volt12v", bodyDev, FID_12V_BATTERY_VOLT),
            intQuery("outTemp", acDev, FID_AC_TEMP_OUT),
            intQuery("tpmsFl", bodyDev, FID_TIRE_KPA_FL),
            intQuery("tpmsFr", bodyDev, FID_TIRE_KPA_FR),
            intQuery("tpmsRl", bodyDev, FID_TIRE_KPA_RL),
            intQuery("tpmsRr", bodyDev, FID_TIRE_KPA_RR)
        )
        if (powerLevelFid != null) {
            b1Queries.add(intQuery("pwrLvl", bodyDev, powerLevelFid))
        }
        if (includeAcChargeProbes) {
            b1Queries.add(intQuery("chgGun", DEV_CHARGING, FID_CHARGING_GUN_CONNECT_STATE))
            b1Queries.add(intQuery("chgAcCov", DEV_CHARGING, FID_CHARGING_AC_COVER_STATE))
            b1Queries.add(intQuery("chgRestH", DEV_CHARGING, FID_CHARGING_FULL_REST_HOUR))
            b1Queries.add(intQuery("chgRestM", DEV_CHARGING, FID_CHARGING_FULL_REST_MINUTE))
            b1Queries.add(intQuery("chgVolt", DEV_CHARGING, FID_CHARGING_BATTERY_VOLT))
            // MUST use tx 7 (getDouble): int tx 5 returns -10013 on BYDAutoChargingDevice current!
            b1Queries.add(dblQuery("chgCurr", DEV_CHARGING, FID_CHARGING_CURRENT))
        }
        val b1 = runTelemetryBatch(b1Queries, priority = priority) ?: return LiveTelemetryReading()

        fun b1Int(key: String): Int? = b1[key]?.let { parseParcelInt(it) }
        fun b1Dbl(key: String): Double? = b1[key]?.let { parseParcelNumber(it) }
        fun b1Num(key: String): Double? = b1Dbl(key) ?: b1Int(key)?.toDouble()

        val gear = decodeGear(b1Int("gear"))

        // Exact SoC % (CANFD primary; CAN fallback only if needed & not on cooldown)
        var socRaw = b1Dbl("soc")?.takeIf { it in 0.0..100.0 }
            ?: b1Int("soc")?.toDouble()?.takeIf { it in 0.0..100.0 }
        if (socRaw == null && gear != null && nowMs >= canSocFallbackCooldownUntilMs) {
            socRaw = (if (priority) getDouble(statDev, FID_CAN_SOC) else getDoubleBackground(statDev, FID_CAN_SOC))
                ?.takeIf { it in 0.0..100.0 }
            if (socRaw == null) canSocFallbackCooldownUntilMs = nowMs + 60_000L
        }

        // EV Driving Range (km)
        var evRange = b1Int("evRange")?.takeIf { it in 0..2000 }
        if (evRange == null && gear != null && nowMs >= canRangeFallbackCooldownUntilMs) {
            evRange = (if (priority) getIntPriority(statDev, FID_CAN_RANGE) else getIntBackground(statDev, FID_CAN_RANGE))
                ?.takeIf { it in 0..2000 }
            if (evRange == null) canRangeFallbackCooldownUntilMs = nowMs + 60_000L
        }

        // Fuel Driving Range (km) & Fuel Tank %
        val fuelRange = b1Num("fuelRange")?.toInt()?.takeIf { it in 0..2500 }
            ?: b1Num("fuelRangeYun")?.toInt()?.takeIf { it in 0..2500 }
        val fuelPct = b1Num("fuelPct")?.toInt()?.takeIf { it in 0..100 }

        // Charging, Speed, Live Power kW, Remaining kWh
        val isCharging = parseBool01(b1Int("chg"))
        val speed = b1Dbl("speed")?.takeIf { it in 0.0..300.0 }?.toFloat()
        val powerKw = b1Int("powerKw")?.takeIf { it in -200..350 }?.toFloat()
        val remainKwh = b1Dbl("remainKwh")?.takeIf { it in 0.0..200.0 }?.toFloat()
        val outTemp = b1Int("outTemp")?.takeIf { it in -40..70 }
        val powerLevel = b1Int("pwrLvl")?.takeIf { it in 0..5 }

        // Extended AC charging telemetry (Song Plus DM-i 2024 BR: AC Tipo 2 only, <= 6.6 kW)
        val chgGunState = b1Int("chgGun")?.takeIf { it in 1..6 }
        val chgAcCoverOpen = parseBool01(b1Int("chgAcCov"))
        val chgRestH = b1Int("chgRestH")?.takeIf { it in 0..48 }
        val chgRestM = b1Int("chgRestM")?.takeIf { it in 0..59 }
        val chgRestMinutes = if (chgRestH != null && chgRestM != null && (chgRestH > 0 || chgRestM > 0)) {
            chgRestH * 60 + chgRestM
        } else null
        val chgVolt = b1Int("chgVolt")?.takeIf { it in 150..800 }?.toFloat()
        val chgCurr = b1Dbl("chgCurr")?.takeIf { it in -500.0..500.0 }?.toFloat()
        val chgPowerKw = if (chgVolt != null && chgCurr != null && kotlin.math.abs(chgCurr) > 0.5f) {
            (chgVolt * kotlin.math.abs(chgCurr)) / 1000f
        } else null
        if (includeAcChargeProbes &&
            chgGunState == null && chgAcCoverOpen == null && chgRestMinutes == null &&
            chgVolt == null && chgCurr == null && gear != null
        ) {
            acChargeProbeCooldownUntilMs = nowMs + EXTENDED_PROBE_COOLDOWN_MS
        }

        // 12V Battery Voltage
        val rawVolt = b1Num("volt12v")
        val volts12v = when {
            rawVolt == null -> null
            rawVolt in 8.0..16.5 -> rawVolt.toFloat()
            rawVolt in 80.0..165.0 -> (rawVolt / 10.0).toFloat()
            rawVolt in 8000.0..16500.0 -> (rawVolt / 1000.0).toFloat()
            else -> null
        }

        // 4-wheel TPMS (dev 1001 kPa primary; instrument tenths-of-PSI fallback with 60s cooldown)
        val rawKpa = listOf("tpmsFl", "tpmsFr", "tpmsRl", "tpmsRr")
            .mapNotNull { b1Int(it)?.takeIf { kpa -> kpa in 50..500 } }
        val (tpmsPsi, tpmsBar) = if (rawKpa.size == 4) {
            rawKpa.map { Math.round(it * 0.145038).toInt() } to rawKpa.map { it / 100f }
        } else if (nowMs >= tpmsFallbackCooldownUntilMs) {
            val corners = listOf("LF", "RF", "LB", "RB")
            val instQueries = corners.mapNotNull { c ->
                val tfid = fid(listOf("INSTRUMENT_2IN1_${c}_TYRE_PRESSURE"), mustBeSet = false)?.second
                tfid?.let { intQuery("t_$c", instDev, it) }
            }
            val rawTenths = if (instQueries.size == 4) {
                val tMap = runTelemetryBatch(instQueries, priority = priority).orEmpty()
                corners.mapNotNull { c -> tMap["t_$c"]?.let { parseParcelInt(it) }?.takeIf { it in 50..800 } }
            } else {
                emptyList()
            }
            if (rawTenths.size == 4) {
                rawTenths.map { Math.round(it / 10.0).toInt() } to rawTenths.map { ((it / 10.0) * 0.0689476).toFloat() }
            } else {
                tpmsFallbackCooldownUntilMs = nowMs + 60_000L
                null to null
            }
        } else {
            null to null
        }

        val partial1 = LiveTelemetryReading(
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
            tpmsPsi = tpmsPsi,
            tpmsBar = tpmsBar,
            bodyworkPowerLevel = powerLevel,
            chargingRestMinutes = chgRestMinutes,
            chargingAcCoverOpen = chgAcCoverOpen,
            chargingGunState = chgGunState,
            chargingBatteryVoltV = chgVolt,
            chargingCurrentA = chgCurr,
            chargingPowerKw = chgPowerKw
        )
        onPartial?.invoke(partial1)

        // --- Batch 2: Climate (A/C) & Front Seats ---
        val b2 = runTelemetryBatch(
            listOf(
                intQuery("acPower", acDev, FID_AC_POWER_STATE),
                intQuery("acTempMain", acDev, FID_AC_TEMP_MAIN),
                intQuery("acTempPass", acDev, acPassFid),
                intQuery("acAuto", acDev, acAutoFid),
                intQuery("acComp", acDev, acCompFid),
                intQuery("acMaxCool", acDev, acMaxFid),
                intQuery("acDual", acDev, acDualFid),
                intQuery("acFan", acDev, acFanFid),
                intQuery("acCycle", acDev, acCycleFid),
                intQuery("acDefFront", acDev, acDefFrontFid),
                intQuery("acDefRear", acDev, acDefRearFid),
                intQuery("acPurif", acDev, acPurifFid),
                intQuery("seatDV", settingDev, seatDVFid),
                intQuery("seatDH", settingDev, seatDHFid),
                intQuery("seatPV", settingDev, seatPVFid),
                intQuery("seatPH", settingDev, seatPHFid)
            ),
            priority = priority
        ) ?: emptyMap()
        val partial2 = parseClimateSection(b2)
        if (b2.isNotEmpty()) onPartial?.invoke(partial2)

        // --- Batch 3: Driving, ADAS & Bodywork ---
        val targetDriveModeFid = fid(listOf("SETTING_TARGET_DRIVING_MODE"), mustBeSet = false)?.second
        val b3Queries = mutableListOf(
            intQuery("driveMode", energyDev, FID_DRIVE_MODE_READ),
            intQuery("roadSurf", energyDev, FID_ROAD_SURFACE_MODE_READ),
            intQuery("evHev", energyDev, FID_WORK_MODE_READ),
            intQuery("evHev50", energyDev, FID_WORK_MODE_READ_50),
            intQuery("socTarget", settingDev, FID_SOC_TARGET_READ),
            intQuery("regen", settingDev, regenFid),
            intQuery("steer", settingDev, steerFid),
            intQuery("brake", adasDev, brakeFid),
            intQuery("lksMode", adasDev, lksModeFid),
            intQuery("lksSens", adasDev, lksSensFid),
            intQuery("sunroof", bodyDev, sunroofPctFid),
            intQuery("sunroofAlt", bodyDev, FID_SUNROOF_READ),
            intQuery("sunshade", bodyDev, FID_SUNSHADE_READ),
            intQuery("trunk", bodyDev, FID_TRUNK_READ),
            intQuery("lockDoor", lockDev, FID_DOOR_LOCK_LF_READ),
            intQuery("lockOta", DEV_OTA, FID_LOCK_FL_READ),
            intQuery("wFl", bodyDev, FID_WINDOW_FL_READ),
            intQuery("wFr", bodyDev, FID_WINDOW_FR_READ),
            intQuery("wRl", bodyDev, FID_WINDOW_RL_READ),
            intQuery("wRr", bodyDev, FID_WINDOW_RR_READ)
        )
        if (targetDriveModeFid != null) {
            b3Queries.add(intQuery("targetDriveMode", settingDev, targetDriveModeFid))
        }
        val b3 = runTelemetryBatch(b3Queries, priority = priority) ?: emptyMap()
        val partial3 = parseControlsSection(b3)
        if (b3.isNotEmpty()) onPartial?.invoke(partial3)

        // --- Batch 4: Consumption, Odometer, Protocol + guarded EPB/Slope/PM2.5/BMS SOH & Temps ---
        val b4Queries = mutableListOf(
            dblQuery("instFuel", statDev, instFuelFid),
            dblQuery("avg50Fuel", statDev, avg50FuelFid),
            dblQuery("avg50FuelAlt", statDev, avg50FuelAltFid),
            dblQuery("elecCon", statDev, elecConFid),
            dblQuery("elecConTot", statDev, elecConTotFid),
            dblQuery("instEv", statDev, instEvFid),
            intQuery("odo", statDev, odoFid)
        )
        if (epbFid != null) b4Queries.add(intQuery("epb", DEV_GEARBOX, epbFid))
        if (slopeFid != null) b4Queries.add(intQuery("slope", sensorDev, slopeFid))
        if (pm25InFid != null && pm25Dev > 0) b4Queries.add(intQuery("pm25In", pm25Dev, pm25InFid))
        if (pm25OutFid != null && pm25Dev > 0) b4Queries.add(intQuery("pm25Out", pm25Dev, pm25OutFid))
        if (sohFid != null) b4Queries.add(intQuery("batSoh", statDev, sohFid))
        if (batTempHighFid != null) b4Queries.add(intQuery("batTempH", statDev, batTempHighFid))
        if (batTempAvgFid != null) b4Queries.add(intQuery("batTempA", statDev, batTempAvgFid))
        if (batTempLowFid != null) b4Queries.add(intQuery("batTempL", statDev, batTempLowFid))
        if (includeEcoSetting) {
            b4Queries.add(TelemetryQuery("ecoSet", "settings get global key_eco_sport_state"))
        }
        if (cachedProtocol == null) {
            b4Queries.add(TelemetryQuery("proto", "getprop ro.car.protocol"))
        }
        val b4 = runTelemetryBatch(b4Queries, priority = priority) ?: emptyMap()

        fun b4Int(key: String): Int? = b4[key]?.let { parseParcelInt(it) }
        fun b4Dbl(key: String): Double? = b4[key]?.let { parseParcelNumber(it) }
        fun b4Num(key: String): Double? = b4Dbl(key) ?: b4Int(key)?.toDouble()

        val proto = (b4["proto"]?.trim()?.also { cachedProtocol = it }) ?: cachedProtocol.orEmpty()
        val instFuel = b4Num("instFuel")?.takeIf { it in 0.1..50.0 }?.toFloat()
        val avg50Fuel = (b4Num("avg50Fuel")?.takeIf { it in 0.1..40.0 }
            ?: b4Num("avg50FuelAlt")?.takeIf { it in 0.1..40.0 })?.toFloat()
        val instElec = (b4Num("elecCon")?.takeIf { it in 1.0..80.0 }
            ?: b4Num("elecConTot")?.takeIf { it in 1.0..80.0 }
            ?: b4Num("instEv")?.takeIf { it in 1.0..80.0 })?.toFloat()
        val ecoState = b4["ecoSet"]?.trim()?.toIntOrNull()
        val odometerKm = b4Int("odo")?.takeIf { it in 1..2_000_000 }?.toFloat()

        val epbState = b4Int("epb")?.takeIf { it in 0..4 }
        val roadSlope = b4Int("slope")?.takeIf { it in -60..60 }
        val pm25In = b4Int("pm25In")?.takeIf { it in 0..999 }
        val pm25Out = b4Int("pm25Out")?.takeIf { it in 0..999 }
        if (includeExtendedSensors && powerLevel == null && epbState == null &&
            roadSlope == null && pm25In == null && pm25Out == null && gear != null
        ) {
            extendedSensorsCooldownUntilMs = nowMs + EXTENDED_PROBE_COOLDOWN_MS
        }

        val batSoh = b4Int("batSoh")?.takeIf { it in 1..100 }
        val batTempH = decodeBatteryTempC(b4Int("batTempH"))
        val batTempA = decodeBatteryTempC(b4Int("batTempA"))
        val batTempL = decodeBatteryTempC(b4Int("batTempL"))
        if (includeBmsProbes && batSoh == null && batTempH == null &&
            batTempA == null && batTempL == null && gear != null
        ) {
            bmsProbeCooldownUntilMs = nowMs + EXTENDED_PROBE_COOLDOWN_MS
        }

        return LiveTelemetryReading(
            socPercent = partial1.socPercent,
            socExactPercent = partial1.socExactPercent,
            evRangeKm = partial1.evRangeKm,
            fuelRangeKm = partial1.fuelRangeKm,
            fuelPercent = partial1.fuelPercent,
            gear = partial1.gear,
            isCharging = partial1.isCharging,
            speedKmh = partial1.speedKmh,
            powerKw = partial1.powerKw,
            remainKwh = partial1.remainKwh,
            battery12vVolts = partial1.battery12vVolts,
            outsideTempC = partial1.outsideTempC,
            acOn = partial2.acOn,
            acAutoMode = partial2.acAutoMode,
            acCompressorOn = partial2.acCompressorOn,
            acMaxCool = partial2.acMaxCool,
            acDualZone = partial2.acDualZone,
            acTargetTempC = partial2.acTargetTempC,
            acPassengerTempC = partial2.acPassengerTempC,
            acFanLevel = partial2.acFanLevel,
            acCycleMode = partial2.acCycleMode,
            acFrontDefrost = partial2.acFrontDefrost,
            acRearDefrost = partial2.acRearDefrost,
            acAirPurifier = partial2.acAirPurifier,
            seatDriverVentLevel = partial2.seatDriverVentLevel,
            seatDriverHeatLevel = partial2.seatDriverHeatLevel,
            seatPassVentLevel = partial2.seatPassVentLevel,
            seatPassHeatLevel = partial2.seatPassHeatLevel,
            tpmsPsi = partial1.tpmsPsi,
            tpmsBar = partial1.tpmsBar,
            instantFuelLPer100Km = instFuel,
            avgFuel50KmLPer100Km = avg50Fuel,
            instantElecKwhPer100Km = instElec,
            driveMode = partial3.driveMode,
            driveModeAmbiguousEcoNormal = partial3.driveModeAmbiguousEcoNormal,
            evHevMode = partial3.evHevMode,
            highRegen = partial3.highRegen,
            steeringFeel = partial3.steeringFeel,
            brakeFeel = partial3.brakeFeel,
            laneAssistMode = partial3.laneAssistMode,
            laneAssistFeel = partial3.laneAssistFeel,
            socTargetPercent = partial3.socTargetPercent,
            sunroofPercent = partial3.sunroofPercent,
            sunshadePercent = partial3.sunshadePercent,
            trunkOpen = partial3.trunkOpen,
            doorsLocked = partial3.doorsLocked,
            windowLevels = partial3.windowLevels,
            ecoSportSetting = ecoState,
            odometerKm = odometerKm,
            bodyworkPowerLevel = powerLevel,
            roadSlopePercent = roadSlope,
            pm25InsideUgM3 = pm25In,
            pm25OutsideUgM3 = pm25Out,
            epbState = epbState,
            batterySohPercent = batSoh,
            batteryTempHighC = batTempH,
            batteryTempLowC = batTempL,
            batteryTempAvgC = batTempA,
            chargingRestMinutes = partial1.chargingRestMinutes,
            chargingAcCoverOpen = partial1.chargingAcCoverOpen,
            chargingGunState = partial1.chargingGunState,
            chargingBatteryVoltV = partial1.chargingBatteryVoltV,
            chargingCurrentA = partial1.chargingCurrentA,
            chargingPowerKw = partial1.chargingPowerKw,
            protocol = proto
        )
    }
}
