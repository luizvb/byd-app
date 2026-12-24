package br.com.songplus.companion.automation

/**
 * Granular climate & seat control models for BYD Song Plus DM-i 2024 (DiLink 3.0 · 13.1.32.2608).
 * Values are aligned with BYD Auto SDK enums (`BYDAutoAcDevice` / `BYDAutoSettingDevice`).
 */
enum class AcCycleMode(val sdkValue: Int, val labelPt: String) {
    INTERNAL(1, "Recirculação"),
    EXTERNAL(0, "Ar Externo");

    companion object {
        fun fromSdk(value: Int?): AcCycleMode? = entries.firstOrNull { it.sdkValue == value }
    }
}

enum class SeatPosition(val key: String, val labelPt: String) {
    DRIVER("DRIVER", "Motorista"),
    PASSENGER("PASSENGER", "Passageiro");

    companion object {
        fun fromKey(key: String?): SeatPosition? =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
    }
}

/**
 * Parameterized climate & seat commands dispatched by [BydVehicleController.executeClimateCommand].
 */
sealed class ClimateCommand(val label: String, val prefKey: String) {
    // --- A/C Power & Modes ---
    data class SetAcPower(val on: Boolean) :
        ClimateCommand(if (on) "Ligar A/C" else "Desligar A/C", if (on) "AC_ON" else "AC_OFF")

    data class SetAutoMode(val auto: Boolean) :
        ClimateCommand(if (auto) "A/C AUTO" else "A/C Manual", if (auto) "AC_AUTO_ON" else "AC_AUTO_OFF")

    data class SetCompressor(val on: Boolean) :
        ClimateCommand(if (on) "Compressor ON" else "Compressor OFF", if (on) "AC_COMP_ON" else "AC_COMP_OFF")

    data class SetMaxCool(val on: Boolean) :
        ClimateCommand(if (on) "Max Cool ON" else "Max Cool OFF", if (on) "AC_MAX_COOL" else "AC_MAX_COOL_OFF")

    // --- Dual-Zone Temperature (17..33 °C) ---
    data class SetDualZone(val dual: Boolean) :
        ClimateCommand(if (dual) "Zona Dupla (DUAL)" else "Sincronizado (SYNC)", if (dual) "AC_DUAL_ON" else "AC_SYNC_ON")

    data class SetDriverTemp(val tempC: Int) :
        ClimateCommand("Temp. Motorista ${tempC.coerceIn(MIN_TEMP_C, MAX_TEMP_C)}°C", "AC_TEMP_DRIVER_${tempC.coerceIn(MIN_TEMP_C, MAX_TEMP_C)}")

    data class SetPassengerTemp(val tempC: Int) :
        ClimateCommand("Temp. Passageiro ${tempC.coerceIn(MIN_TEMP_C, MAX_TEMP_C)}°C", "AC_TEMP_PASS_${tempC.coerceIn(MIN_TEMP_C, MAX_TEMP_C)}")

    // --- Fan Speed (0..7) & Air Circulation ---
    data class SetFanLevel(val level: Int) :
        ClimateCommand("Ventilador nível ${level.coerceIn(0, MAX_FAN_LEVEL)}", "AC_FAN_${level.coerceIn(0, MAX_FAN_LEVEL)}")

    data class SetCycleMode(val mode: AcCycleMode) :
        ClimateCommand("Circulação: ${mode.labelPt}", "AC_CYCLE_${mode.name}")

    // --- Defrosters & Air Quality ---
    data class SetFrontDefrost(val on: Boolean) :
        ClimateCommand(if (on) "Desemb. Diant. ON" else "Desemb. Diant. OFF", if (on) "AC_DEFROST" else "AC_DEFROST_OFF")

    data class SetRearDefrost(val on: Boolean) :
        ClimateCommand(if (on) "Desemb. Tras. ON" else "Desemb. Tras. OFF", if (on) "AC_DEFROST_REAR_ON" else "AC_DEFROST_REAR_OFF")

    data class SetAirPurifier(val on: Boolean) :
        ClimateCommand(if (on) "Purificador PM2.5 ON" else "Purificador PM2.5 OFF", if (on) "AC_PURIFIER_ON" else "AC_PURIFIER_OFF")

    // --- Seat Heating & Ventilation (level: 0=Off, 1=Low, 2=High) ---
    data class SetSeatVent(val seat: SeatPosition, val level: Int) :
        ClimateCommand(
            "Ventilação ${seat.labelPt}: ${levelLabel(level)}",
            "SEAT_VENT_${seat.key}_${level.coerceIn(0, 2)}"
        )

    data class SetSeatHeat(val seat: SeatPosition, val level: Int) :
        ClimateCommand(
            "Aquecimento ${seat.labelPt}: ${levelLabel(level)}",
            "SEAT_HEAT_${seat.key}_${level.coerceIn(0, 2)}"
        )

    data object TurnOffAllSeats : ClimateCommand("Desligar todos os bancos", "SEAT_ALL_OFF")

    companion object {
        const val MIN_TEMP_C = 17
        const val MAX_TEMP_C = 33
        const val MAX_FAN_LEVEL = 7
        const val MAX_SEAT_LEVEL = 2

        fun levelLabel(level: Int): String = when (level.coerceIn(0, 2)) {
            0 -> "OFF"
            1 -> "Nível 1"
            else -> "Nível 2"
        }

        /**
         * Parses a string command key (e.g. from WebDashboardServer / HTTP API / MQTT)
         * into a strongly-typed [ClimateCommand].
         */
        fun fromCommandKey(rawKey: String?): ClimateCommand? {
            val k = rawKey?.trim()?.uppercase() ?: return null
            return when {
                k == "AC_ON" -> SetAcPower(true)
                k == "AC_OFF" -> SetAcPower(false)
                k == "AC_AUTO_ON" -> SetAutoMode(true)
                k == "AC_AUTO_OFF" -> SetAutoMode(false)
                k == "AC_COMP_ON" -> SetCompressor(true)
                k == "AC_COMP_OFF" -> SetCompressor(false)
                k == "AC_MAX_COOL" || k == "AC_MAX_COOL_ON" -> SetMaxCool(true)
                k == "AC_MAX_COOL_OFF" -> SetMaxCool(false)
                k == "AC_DUAL_ON" -> SetDualZone(true)
                k == "AC_SYNC_ON" || k == "AC_DUAL_OFF" -> SetDualZone(false)
                k == "AC_DEFROST" || k == "AC_DEFROST_ON" -> SetFrontDefrost(true)
                k == "AC_DEFROST_OFF" -> SetFrontDefrost(false)
                k == "AC_DEFROST_REAR_ON" -> SetRearDefrost(true)
                k == "AC_DEFROST_REAR_OFF" -> SetRearDefrost(false)
                k == "AC_PURIFIER_ON" -> SetAirPurifier(true)
                k == "AC_PURIFIER_OFF" -> SetAirPurifier(false)
                k == "AC_CYCLE_INTERNAL" -> SetCycleMode(AcCycleMode.INTERNAL)
                k == "AC_CYCLE_EXTERNAL" -> SetCycleMode(AcCycleMode.EXTERNAL)
                k == "SEAT_ALL_OFF" -> TurnOffAllSeats
                k.startsWith("AC_TEMP_DRIVER_") ->
                    k.removePrefix("AC_TEMP_DRIVER_").toIntOrNull()?.let { SetDriverTemp(it) }
                k.startsWith("AC_TEMP_PASS_") ->
                    k.removePrefix("AC_TEMP_PASS_").toIntOrNull()?.let { SetPassengerTemp(it) }
                k.startsWith("AC_TEMP_PASSENGER_") ->
                    k.removePrefix("AC_TEMP_PASSENGER_").toIntOrNull()?.let { SetPassengerTemp(it) }
                k.startsWith("AC_FAN_") ->
                    k.removePrefix("AC_FAN_").toIntOrNull()?.let { SetFanLevel(it) }
                k.startsWith("SEAT_VENT_") -> {
                    val tail = k.removePrefix("SEAT_VENT_")
                    val lvl = tail.substringAfterLast('_').toIntOrNull() ?: return null
                    val seat = SeatPosition.fromKey(tail.substringBeforeLast('_')) ?: return null
                    SetSeatVent(seat, lvl)
                }
                k.startsWith("SEAT_HEAT_") -> {
                    val tail = k.removePrefix("SEAT_HEAT_")
                    val lvl = tail.substringAfterLast('_').toIntOrNull() ?: return null
                    val seat = SeatPosition.fromKey(tail.substringBeforeLast('_')) ?: return null
                    SetSeatHeat(seat, lvl)
                }
                else -> null
            }
        }
    }
}
