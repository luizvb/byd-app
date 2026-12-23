package br.com.songplus.companion.adb

import android.content.Context
import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket

data class ShellResult(
    val exitCode: Int,
    val output: String,
    val error: String = ""
) {
    val isSuccess: Boolean get() = exitCode == 0
}

sealed class AdbConnectionState {
    abstract val host: String
    abstract val port: Int

    data class Disconnected(
        override val host: String = "127.0.0.1",
        override val port: Int = 5555,
        val reason: String? = null
    ) : AdbConnectionState()

    data class Connecting(
        override val host: String,
        override val port: Int
    ) : AdbConnectionState()

    data class Connected(
        override val host: String,
        override val port: Int,
        val lastCheckedMs: Long = System.currentTimeMillis()
    ) : AdbConnectionState()

    data class Error(
        override val host: String,
        override val port: Int,
        val message: String
    ) : AdbConnectionState()
}

/**
 * Connects to the BYD DiLink 3.0 head unit's own ADB daemon over TCP (127.0.0.1:5555)
 * using an app-private RSA keypair. On first connection, accept "Allow USB debugging?" on the car screen.
 *
 * Exposes [connectionState] as a realtime [StateFlow] updated on every connect, health check,
 * shell call, drop, or explicit close.
 */
open class LocalAdbClient(context: Context) {

    private val appContext = context.applicationContext
    private val keyDir = File(appContext.filesDir, "adb").apply { mkdirs() }
    private val privateKeyFile = File(keyDir, "adbkey")
    private val publicKeyFile = File(keyDir, "adbkey.pub")

    private val connectMutex = Mutex()
    private val _connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
    val connectionState: StateFlow<AdbConnectionState> = _connectionState.asStateFlow()

    @Volatile
    private var dadb: Dadb? = null

    @Volatile
    private var connectedHost: String = ""

    @Volatile
    private var connectedPort: Int = 0

    @Volatile
    private var lastHost: String = "127.0.0.1"

    @Volatile
    private var lastPort: Int = 5555

    private fun getOrCreateKeyPair(): AdbKeyPair {
        if (!privateKeyFile.exists() || !publicKeyFile.exists()) {
            AdbKeyPair.generate(privateKeyFile, publicKeyFile)
        }
        return AdbKeyPair.read(privateKeyFile, publicKeyFile)
    }

    open suspend fun isPortReachable(
        host: String = "127.0.0.1",
        port: Int = 5555,
        timeoutMs: Int = 400
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    open suspend fun connect(host: String = "127.0.0.1", port: Int = 5555): Result<Unit> =
        withContext(Dispatchers.IO) {
            connectMutex.withLock {
                lastHost = host
                lastPort = port
                _connectionState.value = AdbConnectionState.Connecting(host, port)
                try {
                    runCatching { dadb?.close() }
                    dadb = null
                    connectedHost = ""
                    connectedPort = 0

                    val keyPair = getOrCreateKeyPair()
                    val client = Dadb.create(host, port, keyPair)
                    // Smoke check to trigger the authorization popup immediately if needed
                    val check = client.shell("echo ok")
                    if (check.exitCode != 0) {
                        runCatching { client.close() }
                        val msg = "ADB handshake failed: ${check.allOutput}"
                        _connectionState.value = AdbConnectionState.Error(host, port, msg)
                        return@withLock Result.failure(IllegalStateException(msg))
                    }
                    dadb = client
                    connectedHost = host
                    connectedPort = port
                    _connectionState.value = AdbConnectionState.Connected(host, port, System.currentTimeMillis())
                    Result.success(Unit)
                } catch (e: Exception) {
                    val isRefused = e is ConnectException ||
                        e.message?.contains("refused", ignoreCase = true) == true
                    if (isRefused) {
                        _connectionState.value = AdbConnectionState.Disconnected(
                            host = host,
                            port = port,
                            reason = "ADB desativado"
                        )
                    } else {
                        _connectionState.value = AdbConnectionState.Error(
                            host = host,
                            port = port,
                            message = e.message ?: "Erro ADB desconhecido"
                        )
                    }
                    Result.failure(e)
                }
            }
        }

    open suspend fun checkHealth(host: String = "127.0.0.1", port: Int = 5555): Boolean =
        withContext(Dispatchers.IO) {
            val client = dadb
            if (client == null || connectedHost != host || connectedPort != port) {
                return@withContext false
            }
            try {
                val resp = client.shell("echo ok")
                if (resp.exitCode == 0) {
                    _connectionState.value = AdbConnectionState.Connected(host, port, System.currentTimeMillis())
                    true
                } else {
                    clearClientIfSame(client, host, port, "handshake inválido")
                    false
                }
            } catch (e: Exception) {
                clearClientIfSame(client, host, port, e.message ?: "conexão perdida")
                false
            }
        }

    fun markDisconnected(host: String = lastHost, port: Int = lastPort, reason: String? = null) {
        lastHost = host
        lastPort = port
        if (dadb == null) {
            val current = _connectionState.value
            if (current is AdbConnectionState.Disconnected &&
                current.host == host &&
                current.port == port &&
                current.reason == reason
            ) {
                return
            }
            _connectionState.value = AdbConnectionState.Disconnected(host, port, reason)
        }
    }

    private suspend fun clearClientIfSame(client: Dadb, host: String, port: Int, errorMsg: String) {
        connectMutex.withLock {
            if (dadb === client) {
                runCatching { client.close() }
                dadb = null
                connectedHost = ""
                connectedPort = 0
                val reachable = isPortReachable(host, port)
                _connectionState.value = if (reachable) {
                    AdbConnectionState.Error(host, port, errorMsg)
                } else {
                    AdbConnectionState.Disconnected(host, port, "ADB desativado")
                }
            }
        }
    }

    open suspend fun shell(
        command: String,
        host: String = "127.0.0.1",
        port: Int = 5555
    ): ShellResult = withContext(Dispatchers.IO) {
        var currentClient = dadb
        if (currentClient == null || connectedHost != host || connectedPort != port) {
            if (!isPortReachable(host, port)) {
                markDisconnected(host, port, "ADB desativado")
                return@withContext ShellResult(
                    exitCode = -1,
                    output = "",
                    error = "ADB desativado em $host:$port"
                )
            }
            val res = connect(host, port)
            if (res.isFailure) {
                return@withContext ShellResult(
                    exitCode = -1,
                    output = "",
                    error = res.exceptionOrNull()?.message ?: "Falha ao conectar via ADB"
                )
            }
            currentClient = dadb
        }
        val client = currentClient ?: return@withContext ShellResult(
            exitCode = -1,
            output = "",
            error = "Falha ao conectar via ADB"
        )
        try {
            val resp = client.shell(command)
            _connectionState.value = AdbConnectionState.Connected(host, port, System.currentTimeMillis())
            ShellResult(
                exitCode = resp.exitCode,
                output = resp.output.trim(),
                error = resp.errorOutput.trim()
            )
        } catch (e: Exception) {
            val msg = e.message ?: "Erro ADB desconhecido"
            clearClientIfSame(client, host, port, msg)
            ShellResult(exitCode = -1, output = "", error = msg)
        }
    }

    fun isConnected(): Boolean = dadb != null

    fun close() {
        val old = dadb
        dadb = null
        connectedHost = ""
        connectedPort = 0
        runCatching { old?.close() }
        _connectionState.value = AdbConnectionState.Disconnected(lastHost, lastPort)
    }
}
