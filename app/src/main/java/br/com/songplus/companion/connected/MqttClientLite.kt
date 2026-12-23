package br.com.songplus.companion.connected

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/**
 * Pure-Kotlin MQTT 3.1.1 lightweight client (CONNECT, PUBLISH QoS 0, DISCONNECT)
 * requiring zero external libraries.
 */
class MqttClientLite(
    private val host: String,
    private val port: Int = 1883,
    private val clientId: String = "songplus_companion",
    private val username: String = "",
    private val password: String = ""
) {
    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var input: InputStream? = null

    suspend fun connect(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val s = Socket(host, port).apply { soTimeout = 5000 }
            socket = s
            output = s.getOutputStream()
            input = s.getInputStream()

            val varHeader = ByteArrayOutputStream().apply {
                writeUtf8("MQTT")
                write(4) // Protocol level 4 (MQTT 3.1.1)
                var flags = 0x02 // Clean Session
                if (username.isNotBlank()) flags = flags or 0x80
                if (password.isNotBlank()) flags = flags or 0x40
                write(flags)
                write(0) // Keep alive MSB
                write(60) // Keep alive LSB (60s)
            }.toByteArray()

            val payload = ByteArrayOutputStream().apply {
                writeUtf8(clientId)
                if (username.isNotBlank()) writeUtf8(username)
                if (password.isNotBlank()) writeUtf8(password)
            }.toByteArray()

            val body = varHeader + payload
            val packet = ByteArrayOutputStream().apply {
                write(0x10) // CONNECT
                writeRemainingLength(body.size)
                write(body)
            }.toByteArray()

            output!!.write(packet)
            output!!.flush()

            // Expect CONNACK (0x20 0x02 0x00 0x00)
            val ack = ByteArray(4)
            val read = input!!.read(ack)
            if (read < 4 || ack[0].toInt() != 0x20 || ack[3].toInt() != 0x00) {
                error("CONNACK inválido ou recusado (code=${ack.getOrNull(3)})")
            }
        }
    }

    suspend fun publish(topic: String, payload: String, retain: Boolean = false): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val out = output ?: error("MQTT não conectado")
                val body = ByteArrayOutputStream().apply {
                    writeUtf8(topic)
                    write(payload.toByteArray(Charsets.UTF_8))
                }.toByteArray()
                val headerByte = if (retain) 0x31 else 0x30 // PUBLISH QoS 0
                val packet = ByteArrayOutputStream().apply {
                    write(headerByte)
                    writeRemainingLength(body.size)
                    write(body)
                }.toByteArray()
                out.write(packet)
                out.flush()
            }
        }

    fun disconnect() {
        runCatching {
            output?.write(byteArrayOf(0xE0.toByte(), 0x00))
            output?.flush()
        }
        runCatching { socket?.close() }
        socket = null
        output = null
        input = null
    }

    private fun ByteArrayOutputStream.writeUtf8(str: String) {
        val bytes = str.toByteArray(Charsets.UTF_8)
        write((bytes.size shr 8) and 0xFF)
        write(bytes.size and 0xFF)
        write(bytes)
    }

    private fun ByteArrayOutputStream.writeRemainingLength(length: Int) {
        var x = length
        do {
            var encodedByte = x % 128
            x /= 128
            if (x > 0) encodedByte = encodedByte or 128
            write(encodedByte)
        } while (x > 0)
    }
}

object HomeAssistantDiscovery {

    fun buildDiscoveryPayloads(prefix: String = "songplus"): Map<String, String> {
        val device = JSONObject().apply {
            put("identifiers", org.json.JSONArray().put("byd_song_plus_2024_$prefix"))
            put("name", "BYD Song Plus DM-i 2024")
            put("manufacturer", "BYD")
            put("model", "Song Plus DM-i (DiLink 3.0)")
        }

        fun sensor(id: String, name: String, valueKey: String, unit: String? = null, deviceClass: String? = null): Pair<String, String> {
            val cfg = JSONObject().apply {
                put("name", name)
                put("unique_id", "${prefix}_$id")
                put("state_topic", "$prefix/state")
                put("value_template", "{{ value_json.$valueKey }}")
                if (unit != null) put("unit_of_measurement", unit)
                if (deviceClass != null) put("device_class", deviceClass)
                put("device", device)
            }
            return "homeassistant/sensor/${prefix}_$id/config" to cfg.toString()
        }

        return linkedMapOf(
            sensor("soc", "Bateria SoC", "socPercent", "%", "battery"),
            sensor("ev_range", "Autonomia EV", "evRangeKm", "km", "distance"),
            sensor("total_range", "Autonomia Total", "totalRangeKm", "km", "distance"),
            sensor("doors", "Travas das Portas", "doorsLocked"),
            sensor("sentry", "Modo Sentinela", "sentryArmed"),
            sensor("eco_mode", "Modo de Condução", "driveMode"),
            sensor("sunroof", "Teto Solar", "sunroofState"),
            sensor("windows", "Vidros", "windowsState")
        )
    }
}
