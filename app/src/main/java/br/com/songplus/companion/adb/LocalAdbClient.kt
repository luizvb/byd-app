package br.com.songplus.companion.adb

import android.content.Context
import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class AdbErrorKind {
    NONE,
    AUTH_REQUIRED,
    TIMEOUT,
    REFUSED,
    CONNECTION_LOST,
    UNKNOWN
}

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
 *
 * Serializes shell execution through [shellMutex] and gives user-triggered vehicle commands
 * ([shellPriority]) priority over background telemetry polling ([shellBackground]) so rapid
 * cockpit/climate button taps never contend with polling or drop the ADB socket.
 */
open class LocalAdbClient(context: Context) {

    companion object {
        const val CONNECT_TIMEOUT_MS = 3_000
        const val SOCKET_TIMEOUT_MS = 18_000
        const val SHELL_WATCHDOG_TIMEOUT_MS = 22_000L
        const val HEALTH_CHECK_TIMEOUT_MS = 4_000L

        fun classifyError(error: Throwable): Pair<AdbErrorKind, String> {
            val msg = error.message.orEmpty()
            val cls = error.javaClass.simpleName
            return when {
                error is ConnectException || msg.contains("refused", ignoreCase = true) ->
                    AdbErrorKind.REFUSED to "ADB desativado (porta recusada)"
                error is SocketTimeoutException || msg.contains("timed out", ignoreCase = true) ||
                    msg.contains("timeout", ignoreCase = true) ->
                    AdbErrorKind.TIMEOUT to "Sem resposta do ADB (verifique o aviso 'Sempre permitir' na tela do carro)"
                cls.contains("Auth", ignoreCase = true) || msg.contains("auth", ignoreCase = true) ||
                    msg.contains("unauthorized", ignoreCase = true) ->
                    AdbErrorKind.AUTH_REQUIRED to "Chave ADB recusada — aprove o aviso 'Sempre permitir' ou revogue autorizações nas opções de desenvolvedor"
                msg.contains("closed", ignoreCase = true) || msg.contains("broken pipe", ignoreCase = true) ||
                    msg.contains("reset", ignoreCase = true) ->
                    AdbErrorKind.CONNECTION_LOST to "Conexão ADB interrompida ($msg)"
                else ->
                    AdbErrorKind.UNKNOWN to (msg.ifBlank { "Erro ADB ($cls)" })
            }
        }
    }

    private val appContext = context.applicationContext
    private val keyDir = File(appContext.filesDir, "adb").apply { mkdirs() }
    private val privateKeyFile = File(keyDir, "adbkey")
    private val publicKeyFile = File(keyDir, "adbkey.pub")

    private val connectMutex = Mutex()
    private val shellMutex = Mutex()
    private val pendingPriorityCount = AtomicInteger(0)
    private val _connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
    val connectionState: StateFlow<AdbConnectionState> = _connectionState.asStateFlow()

    @Volatile
    var lastErrorKind: AdbErrorKind = AdbErrorKind.NONE
        private set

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

    @Volatile
    private var lastSuccessAtMs: Long = 0L

    @Volatile
    private var pauseBackgroundUntilMs: Long = 0L

    private fun getOrCreateKeyPair(): AdbKeyPair {
        if (!privateKeyFile.exists() || !publicKeyFile.exists()) {
            AdbKeyPair.generate(privateKeyFile, publicKeyFile)
        }
        return AdbKeyPair.read(privateKeyFile, publicKeyFile)
    }

    /** Signals active user button interaction so background telemetry polling yields briefly. */
    fun notifyUserActivity(pauseBackgroundMs: Long = 1_800L) {
        val until = System.currentTimeMillis() + pauseBackgroundMs.coerceAtLeast(0L)
        if (until > pauseBackgroundUntilMs) {
            pauseBackgroundUntilMs = until
        }
    }

    /** True while a user button command is running or recently finished. */
    fun isUserActivityRecent(): Boolean =
        pendingPriorityCount.get() > 0 || System.currentTimeMillis() < pauseBackgroundUntilMs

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

    private suspend fun <T> runWithClientWatchdog(
        client: Dadb,
        timeoutMs: Long,
        block: () -> T
    ): T = coroutineScope {
        val finished = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val watchdog = launch(Dispatchers.IO) {
            delay(timeoutMs)
            if (finished.compareAndSet(false, true)) {
                timedOut.set(true)
                runCatching { client.close() }
            }
        }
        try {
            val result = withContext(Dispatchers.IO) { block() }
            if (timedOut.get()) {
                throw SocketTimeoutException("ADB command timed out after ${timeoutMs}ms")
            }
            result
        } catch (e: Exception) {
            if (timedOut.get()) {
                throw SocketTimeoutException("ADB command timed out after ${timeoutMs}ms")
            }
            throw e
        } finally {
            finished.set(true)
            watchdog.cancel()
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
                    val client = Dadb.create(
                        host = host,
                        port = port,
                        keyPair = keyPair,
                        connectTimeout = CONNECT_TIMEOUT_MS,
                        socketTimeout = SOCKET_TIMEOUT_MS
                    )
                    // Smoke check to trigger the authorization popup immediately if needed
                    val check = try {
                        runWithClientWatchdog(client, SOCKET_TIMEOUT_MS.toLong()) {
                            client.shell("echo ok")
                        }
                    } catch (e: Exception) {
                        runCatching { client.close() }
                        throw e
                    }
                    if (check.exitCode != 0) {
                        runCatching { client.close() }
                        val msg = "ADB handshake failed: ${check.allOutput}"
                        lastErrorKind = AdbErrorKind.UNKNOWN
                        _connectionState.value = AdbConnectionState.Error(host, port, msg)
                        return@withLock Result.failure(IllegalStateException(msg))
                    }
                    val now = System.currentTimeMillis()
                    dadb = client
                    connectedHost = host
                    connectedPort = port
                    lastSuccessAtMs = now
                    lastErrorKind = AdbErrorKind.NONE
                    _connectionState.value = AdbConnectionState.Connected(host, port, now)
                    Result.success(Unit)
                } catch (e: Exception) {
                    val (kind, friendlyMsg) = classifyError(e)
                    lastErrorKind = kind
                    if (kind == AdbErrorKind.REFUSED) {
                        _connectionState.value = AdbConnectionState.Disconnected(
                            host = host,
                            port = port,
                            reason = "ADB desativado"
                        )
                    } else {
                        _connectionState.value = AdbConnectionState.Error(
                            host = host,
                            port = port,
                            message = friendlyMsg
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
            val now = System.currentTimeMillis()
            // Skip redundant `echo ok` probe when recent ADB traffic already proved the link alive
            if (now - lastSuccessAtMs in 0L..6_000L) {
                return@withContext true
            }
            if (isUserActivityRecent()) {
                return@withContext true
            }
            shellMutex.withLock {
                val activeClient = dadb
                if (activeClient == null || connectedHost != host || connectedPort != port) {
                    return@withLock false
                }
                try {
                    val resp = runWithClientWatchdog(activeClient, HEALTH_CHECK_TIMEOUT_MS) {
                        activeClient.shell("echo ok")
                    }
                    if (resp.exitCode == 0) {
                        val ts = System.currentTimeMillis()
                        lastSuccessAtMs = ts
                        lastErrorKind = AdbErrorKind.NONE
                        _connectionState.value = AdbConnectionState.Connected(host, port, ts)
                        true
                    } else {
                        lastErrorKind = AdbErrorKind.CONNECTION_LOST
                        clearClientIfSame(activeClient, host, port, "handshake inválido")
                        false
                    }
                } catch (e: Exception) {
                    val (kind, friendlyMsg) = classifyError(e)
                    lastErrorKind = kind
                    clearClientIfSame(activeClient, host, port, friendlyMsg)
                    false
                }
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
                    lastErrorKind = AdbErrorKind.REFUSED
                    AdbConnectionState.Disconnected(host, port, "ADB desativado")
                }
            }
        }
    }

    /**
     * High-priority shell execution for interactive vehicle button writes.
     * Pauses background telemetry polling briefly and routes through [shell].
     */
    open suspend fun shellPriority(
        command: String,
        host: String = "127.0.0.1",
        port: Int = 5555
    ): ShellResult {
        notifyUserActivity()
        pendingPriorityCount.incrementAndGet()
        return try {
            shell(command, host, port)
        } finally {
            pendingPriorityCount.decrementAndGet()
            notifyUserActivity(1_500L)
        }
    }

    /**
     * Background shell execution for periodic telemetry polling.
     * Yields while high-priority user commands are queued so buttons stay responsive.
     */
    open suspend fun shellBackground(
        command: String,
        host: String = "127.0.0.1",
        port: Int = 5555
    ): ShellResult {
        var waitedMs = 0L
        while (pendingPriorityCount.get() > 0 && waitedMs < 1_000L) {
            delay(40L)
            waitedMs += 40L
        }
        return shell(command, host, port)
    }

    open suspend fun shell(
        command: String,
        host: String = "127.0.0.1",
        port: Int = 5555
    ): ShellResult = withContext(Dispatchers.IO) {
        shellMutex.withLock {
            val firstAttempt = executeShellLocked(command, host, port)
            if (firstAttempt.isSuccess) return@withLock firstAttempt

            // Retry once on transient broken-pipe / dropped-socket error when adbd is reachable
            if (dadb == null && isPortReachable(host, port)) {
                val retry = executeShellLocked(command, host, port)
                if (retry.isSuccess) return@withLock retry
            }
            firstAttempt
        }
    }

    private suspend fun executeShellLocked(
        command: String,
        host: String,
        port: Int
    ): ShellResult {
        var currentClient = dadb
        if (currentClient == null || connectedHost != host || connectedPort != port) {
            if (!isPortReachable(host, port)) {
                lastErrorKind = AdbErrorKind.REFUSED
                markDisconnected(host, port, "ADB desativado")
                return ShellResult(
                    exitCode = -1,
                    output = "",
                    error = "ADB desativado em $host:$port"
                )
            }
            val res = connect(host, port)
            if (res.isFailure) {
                val errMsg = res.exceptionOrNull()?.let { classifyError(it).second }
                    ?: "Falha ao conectar via ADB"
                return ShellResult(
                    exitCode = -1,
                    output = "",
                    error = errMsg
                )
            }
            currentClient = dadb
        }
        val client = currentClient ?: return ShellResult(
            exitCode = -1,
            output = "",
            error = "Falha ao conectar via ADB"
        )
        return try {
            val resp = runWithClientWatchdog(client, SHELL_WATCHDOG_TIMEOUT_MS) {
                client.shell(command)
            }
            val ts = System.currentTimeMillis()
            lastSuccessAtMs = ts
            lastErrorKind = AdbErrorKind.NONE
            _connectionState.value = AdbConnectionState.Connected(host, port, ts)
            ShellResult(
                exitCode = resp.exitCode,
                output = resp.output.trim(),
                error = resp.errorOutput.trim()
            )
        } catch (e: Exception) {
            val (kind, friendlyMsg) = classifyError(e)
            lastErrorKind = kind
            clearClientIfSame(client, host, port, friendlyMsg)
            ShellResult(exitCode = -1, output = "", error = friendlyMsg)
        }
    }

    fun isConnected(): Boolean = dadb != null

    fun close() {
        val old = dadb
        dadb = null
        connectedHost = ""
        connectedPort = 0
        lastSuccessAtMs = 0L
        lastErrorKind = AdbErrorKind.NONE
        runCatching { old?.close() }
        _connectionState.value = AdbConnectionState.Disconnected(lastHost, lastPort)
    }
}
