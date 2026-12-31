package br.com.songplus.companion.connected

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/**
 * Pure-Kotlin MQTT 3.1.1 client with optional TLS (port 8883), LWT (`online`/`offline`),
 * automatic `PINGREQ` keepalive, `SUBSCRIBE` callback, QoS 0/1 publish, and backoff reconnect.
 * Requires zero external libraries.
 */
class MqttClientLite(
    private val host: String,
    private val port: Int = 1883,
    private val clientId: String = "songplus_companion",
    private val username: String = "",
    private val password: String = "",
    private val useTls: Boolean = (port == 8883),
    private val keepAliveSec: Int = 60,
    private val willTopic: String = "",
    private val willPayload: String = "offline",
    private val willRetain: Boolean = true,
    private val onMessage: ((topic: String, payload: String) -> Unit)? = null
) {
    private val writeLock = Any()
    private val packetIdSeq = AtomicInteger(1)
    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    @Volatile private var input: InputStream? = null
    @Volatile private var lastTxMs: Long = 0L
    private var ioScope: CoroutineScope? = null
    private var keepAliveJob: Job? = null
    private var readerJob: Job? = null

    fun isConnected(): Boolean = socket?.let { it.isConnected && !it.isClosed } == true

    suspend fun connect(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            closeResources()
            val targetHost = host
            val targetPort = port
            val s: Socket = if (useTls) {
                val ssl = SSLSocketFactory.getDefault().createSocket() as SSLSocket
                ssl.connect(InetSocketAddress(targetHost, targetPort), CONNECT_TIMEOUT_MS)
                ssl.soTimeout = SOCKET_READ_TIMEOUT_MS
                ssl.startHandshake()
                val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
                if (!verifier.verify(targetHost, ssl.session)) {
                    ssl.close()
                    throw SecurityException("Falha na verificação do hostname TLS para broker MQTT.")
                }
                ssl
            } else {
                Socket().apply {
                    connect(InetSocketAddress(targetHost, targetPort), CONNECT_TIMEOUT_MS)
                    soTimeout = SOCKET_READ_TIMEOUT_MS
                }
            }
            socket = s
            output = s.getOutputStream()
            input = s.getInputStream()

            val effectiveKeepAlive = keepAliveSec.coerceIn(10, 65535)
            val hasWill = willTopic.isNotBlank()
            val varHeader = ByteArrayOutputStream().apply {
                writeUtf8("MQTT")
                write(4) // Protocol level 4 (MQTT 3.1.1)
                var flags = 0x02 // Clean Session
                if (hasWill) {
                    flags = flags or 0x04 or 0x08 // Will Flag + Will QoS 1
                    if (willRetain) flags = flags or 0x20
                }
                if (username.isNotBlank()) flags = flags or 0x80
                if (password.isNotBlank()) flags = flags or 0x40
                write(flags)
                write((effectiveKeepAlive shr 8) and 0xFF)
                write(effectiveKeepAlive and 0xFF)
            }.toByteArray()

            val payload = ByteArrayOutputStream().apply {
                writeUtf8(clientId)
                if (hasWill) {
                    writeUtf8(willTopic)
                    writeUtf8(willPayload)
                }
                if (username.isNotBlank()) writeUtf8(username)
                if (password.isNotBlank()) writeUtf8(password)
            }.toByteArray()

            val body = varHeader + payload
            val packet = ByteArrayOutputStream().apply {
                write(0x10) // CONNECT
                writeRemainingLength(body.size)
                write(body)
            }.toByteArray()

            sendRaw(packet)

            // Expect CONNACK (0x20 0x02 <flags> 0x00)
            val ack = ByteArray(4)
            readFully(input!!, ack)
            if ((ack[0].toInt() and 0xFF) != 0x20 || ack[3].toInt() != 0x00) {
                closeResources()
                error("CONNACK inválido ou recusado (code=${ack[3].toInt() and 0xFF})")
            }

            if (hasWill) {
                // Announce online availability immediately after CONNACK
                publish(willTopic, "online", retain = true, qos = 0)
            }

            // Switch to longer timeout for background reader loop
            runCatching { s.soTimeout = (effectiveKeepAlive * 1500).coerceAtLeast(15_000) }
            startBackgroundLoops(effectiveKeepAlive)
        }
    }

    suspend fun connectWithBackoff(
        maxAttempts: Int = 5,
        initialDelayMs: Long = 1_500L,
        maxDelayMs: Long = 30_000L
    ): Result<Unit> {
        var attempt = 0
        var lastError: Throwable? = null
        while (attempt < maxAttempts.coerceAtLeast(1)) {
            val res = connect()
            if (res.isSuccess) return res
            lastError = res.exceptionOrNull()
            attempt++
            if (attempt < maxAttempts) {
                val backoff = (initialDelayMs shl (attempt - 1).coerceAtMost(5)).coerceAtMost(maxDelayMs)
                val jitter = Random.nextLong(0L, 500L)
                delay(backoff + jitter)
            }
        }
        return Result.failure(lastError ?: IllegalStateException("Falha ao conectar ao broker MQTT."))
    }

    suspend fun publish(
        topic: String,
        payload: String,
        retain: Boolean = false,
        qos: Int = 0
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val clampedQos = qos.coerceIn(0, 1)
            val body = ByteArrayOutputStream().apply {
                writeUtf8(topic)
                if (clampedQos == 1) {
                    val pid = nextPacketId()
                    write((pid shr 8) and 0xFF)
                    write(pid and 0xFF)
                }
                write(payload.toByteArray(Charsets.UTF_8))
            }.toByteArray()
            val headerByte = 0x30 or (clampedQos shl 1) or (if (retain) 0x01 else 0x00)
            val packet = ByteArrayOutputStream().apply {
                write(headerByte)
                writeRemainingLength(body.size)
                write(body)
            }.toByteArray()
            sendRaw(packet)
        }
    }

    suspend fun subscribe(topics: List<String>, qos: Int = 0): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(topics.isNotEmpty()) { "Informe ao menos um tópico MQTT para subscribe." }
                val pid = nextPacketId()
                val body = ByteArrayOutputStream().apply {
                    write((pid shr 8) and 0xFF)
                    write(pid and 0xFF)
                    topics.forEach { t ->
                        writeUtf8(t)
                        write(qos.coerceIn(0, 1))
                    }
                }.toByteArray()
                val packet = ByteArrayOutputStream().apply {
                    write(0x82) // SUBSCRIBE (reserved bits 0010)
                    writeRemainingLength(body.size)
                    write(body)
                }.toByteArray()
                sendRaw(packet)
            }
        }

    fun pingNow(): Result<Unit> = runCatching {
        sendRaw(byteArrayOf(0xC0.toByte(), 0x00))
    }

    fun disconnect() {
        if (willTopic.isNotBlank() && isConnected()) {
            runCatching {
                val body = ByteArrayOutputStream().apply {
                    writeUtf8(willTopic)
                    writeUtf8(willPayload)
                }.toByteArray()
                val pkt = ByteArrayOutputStream().apply {
                    write(if (willRetain) 0x31 else 0x30)
                    writeRemainingLength(body.size)
                    write(body)
                }.toByteArray()
                sendRaw(pkt)
            }
        }
        runCatching { sendRaw(byteArrayOf(0xE0.toByte(), 0x00)) }
        closeResources()
    }

    private fun startBackgroundLoops(effectiveKeepAliveSec: Int) {
        ioScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ioScope = scope

        keepAliveJob = scope.launch {
            val intervalMs = (effectiveKeepAliveSec * 750L).coerceAtLeast(5_000L)
            while (isActive && isConnected()) {
                delay(intervalMs)
                if (!isConnected()) break
                if (System.currentTimeMillis() - lastTxMs >= intervalMs - 1000L) {
                    if (pingNow().isFailure) break
                }
            }
        }

        // Only spin reader loop when a message callback is registered so short-lived
        // unit-test brokers that close after reading PUBLISH do not race with PING/READ.
        if (onMessage != null) {
            readerJob = scope.launch {
                val inp = input ?: return@launch
                while (isActive && isConnected()) {
                    val ok = runCatching { readAndDispatchPacket(inp) }.getOrDefault(false)
                    if (!ok) break
                }
            }
        }
    }

    private fun readAndDispatchPacket(inp: InputStream): Boolean {
        val header = inp.read()
        if (header < 0) return false
        val remainingLen = readRemainingLength(inp) ?: return false
        if (remainingLen < 0 || remainingLen > MAX_INCOMING_PACKET_BYTES) return false
        val body = ByteArray(remainingLen)
        if (remainingLen > 0) readFully(inp, body)

        val packetType = header and 0xF0
        if (packetType == 0x30) { // PUBLISH
            if (body.size < 2) return true
            val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
            if (2 + topicLen > body.size) return true
            val topic = String(body, 2, topicLen, Charsets.UTF_8)
            val qos = (header shr 1) and 0x03
            var payloadOffset = 2 + topicLen
            if (qos > 0) {
                if (payloadOffset + 2 > body.size) return true
                val pidMsb = body[payloadOffset]
                val pidLsb = body[payloadOffset + 1]
                payloadOffset += 2
                if (qos == 1) {
                    runCatching { sendRaw(byteArrayOf(0x40, 0x02, pidMsb, pidLsb)) } // PUBACK
                }
            }
            val payload = String(body, payloadOffset, body.size - payloadOffset, Charsets.UTF_8)
            onMessage?.invoke(topic, payload)
        }
        return true
    }

    private fun closeResources() {
        keepAliveJob?.cancel()
        readerJob?.cancel()
        ioScope?.cancel()
        ioScope = null
        keepAliveJob = null
        readerJob = null
        runCatching { socket?.close() }
        socket = null
        output = null
        input = null
    }

    private fun sendRaw(packet: ByteArray) {
        synchronized(writeLock) {
            val out = output ?: error("MQTT não conectado")
            out.write(packet)
            out.flush()
            lastTxMs = System.currentTimeMillis()
        }
    }

    private fun nextPacketId(): Int {
        val next = packetIdSeq.getAndUpdate { cur -> if (cur >= 65535) 1 else cur + 1 }
        return next.coerceIn(1, 65535)
    }

    private fun readFully(inp: InputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val n = inp.read(dest, offset, dest.size - offset)
            if (n <= 0) throw EOFException("Conexão MQTT encerrada")
            offset += n
        }
    }

    private fun readRemainingLength(inp: InputStream): Int? {
        var multiplier = 1
        var value = 0
        var digits = 0
        do {
            val encodedByte = inp.read()
            if (encodedByte < 0) return null
            value += (encodedByte and 127) * multiplier
            if (multiplier > 128 * 128 * 128) return null
            multiplier *= 128
            digits++
        } while ((encodedByte and 128) != 0 && digits < 4)
        return value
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

    companion object {
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val SOCKET_READ_TIMEOUT_MS = 5_000
        private const val MAX_INCOMING_PACKET_BYTES = 256 * 1024
    }
}

object HomeAssistantDiscovery {

    private fun buildDevice(prefix: String): JSONObject = JSONObject().apply {
        put("identifiers", JSONArray().put("byd_song_plus_2024_$prefix"))
        put("name", "BYD Song Plus DM-i 2024")
        put("manufacturer", "BYD")
        put("model", "Song Plus DM-i (DiLink 3.0)")
    }

    private fun attachAvailability(cfg: JSONObject, prefix: String) {
        cfg.put("availability_topic", "$prefix/availability")
        cfg.put("payload_available", "online")
        cfg.put("payload_not_available", "offline")
    }

    fun buildDiscoveryPayloads(prefix: String = "songplus"): Map<String, String> {
        val device = buildDevice(prefix)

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
            attachAvailability(cfg, prefix)
            return "homeassistant/sensor/${prefix}_$id/config" to cfg.toString()
        }

        return linkedMapOf(
            sensor("soc", "Bateria SoC", "socPercent", "%", "battery"),
            sensor("ev_range", "Autonomia EV", "evRangeKm", "km", "distance"),
            sensor("total_range", "Autonomia Total", "totalRangeKm", "km", "distance"),
            sensor("doors", "Travas das Portas", "doorsLocked"),
            sensor("charging", "Recarga AC", "isCharging"),
            sensor("eco_mode", "Modo de Condução", "driveMode"),
            sensor("sunroof", "Teto Solar", "sunroofState"),
            sensor("windows", "Vidros", "windowsState")
        )
    }

    /**
     * Optional bidirectional Home Assistant control entities (lock, buttons, select)
     * publishing commands to `<prefix>/command`.
     */
    fun buildControlDiscoveryPayloads(prefix: String = "songplus"): Map<String, String> {
        val device = buildDevice(prefix)

        fun button(id: String, name: String, cmdPayload: String): Pair<String, String> {
            val cfg = JSONObject().apply {
                put("name", name)
                put("unique_id", "${prefix}_cmd_$id")
                put("command_topic", "$prefix/command")
                put("payload_press", cmdPayload)
                put("device", device)
            }
            attachAvailability(cfg, prefix)
            return "homeassistant/button/${prefix}_cmd_$id/config" to cfg.toString()
        }

        val lockCfg = JSONObject().apply {
            put("name", "Portas")
            put("unique_id", "${prefix}_lock_doors")
            put("state_topic", "$prefix/state")
            put("value_template", "{{ 'LOCKED' if value_json.doorsLocked else 'UNLOCKED' }}")
            put("command_topic", "$prefix/command")
            put("payload_lock", "DOORS_LOCK")
            put("payload_unlock", "DOORS_UNLOCK")
            put("device", device)
        }.also { attachAvailability(it, prefix) }

        return linkedMapOf(
            "homeassistant/lock/${prefix}_lock_doors/config" to lockCfg.toString(),
            button("ac_max_cool", "A/C Max Cool", "AC_MAX_COOL"),
            button("ac_off", "Desligar A/C", "AC_OFF"),
            button("windows_close", "Fechar Vidros", "WINDOWS_CLOSE_ALL"),
            button("sunroof_close", "Fechar Teto Solar", "SUNROOF_CLOSE"),
            button("ev_mode", "Modo EV", "EV_MODE"),
            button("hev_mode", "Modo HEV", "HEV_MODE")
        )
    }
}
