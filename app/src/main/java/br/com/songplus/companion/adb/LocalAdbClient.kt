package br.com.songplus.companion.adb

import android.content.Context
import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class ShellResult(
    val exitCode: Int,
    val output: String,
    val error: String = ""
) {
    val isSuccess: Boolean get() = exitCode == 0
}

/**
 * Connects to the BYD DiLink 3.0 head unit's own ADB daemon over TCP (127.0.0.1:5555)
 * using an app-private RSA keypair. On first connection, accept "Allow USB debugging?" on the car screen.
 */
open class LocalAdbClient(context: Context) {

    private val appContext = context.applicationContext
    private val keyDir = File(appContext.filesDir, "adb").apply { mkdirs() }
    private val privateKeyFile = File(keyDir, "adbkey")
    private val publicKeyFile = File(keyDir, "adbkey.pub")

    @Volatile
    private var dadb: Dadb? = null

    private fun getOrCreateKeyPair(): AdbKeyPair {
        if (!privateKeyFile.exists() || !publicKeyFile.exists()) {
            AdbKeyPair.generate(privateKeyFile, publicKeyFile)
        }
        return AdbKeyPair.read(privateKeyFile, publicKeyFile)
    }

    suspend fun connect(host: String = "127.0.0.1", port: Int = 5555): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                dadb?.close()
                val keyPair = getOrCreateKeyPair()
                val client = Dadb.create(host, port, keyPair)
                // Smoke check to trigger the authorization popup immediately if needed
                val check = client.shell("echo ok")
                if (check.exitCode != 0) {
                    client.close()
                    error("ADB handshake failed: ${check.allOutput}")
                }
                dadb = client
            }
        }

    open suspend fun shell(
        command: String,
        host: String = "127.0.0.1",
        port: Int = 5555
    ): ShellResult = withContext(Dispatchers.IO) {
        try {
            if (dadb == null) {
                val res = connect(host, port)
                if (res.isFailure) {
                    return@withContext ShellResult(
                        exitCode = -1,
                        output = "",
                        error = res.exceptionOrNull()?.message ?: "Falha ao conectar via ADB"
                    )
                }
            }
            val resp = dadb!!.shell(command)
            ShellResult(
                exitCode = resp.exitCode,
                output = resp.output.trim(),
                error = resp.errorOutput.trim()
            )
        } catch (e: Exception) {
            dadb?.close()
            dadb = null
            ShellResult(exitCode = -1, output = "", error = e.message ?: "Erro ADB desconhecido")
        }
    }

    fun isConnected(): Boolean = dadb != null

    fun close() {
        runCatching { dadb?.close() }
        dadb = null
    }
}
