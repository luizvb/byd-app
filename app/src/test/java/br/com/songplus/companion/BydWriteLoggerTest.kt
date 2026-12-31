package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.automation.BydAutoserviceBridge
import br.com.songplus.companion.automation.BydWriteLogEntry
import br.com.songplus.companion.automation.BydWriteLogger
import br.com.songplus.companion.automation.ClimateCommand
import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BydWriteLoggerTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    private class FakeAdbClient(
        context: Context,
        private val responder: (String) -> ShellResult
    ) : LocalAdbClient(context) {
        override suspend fun shell(command: String, host: String, port: Int): ShellResult = responder(command)
    }

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = AppPrefs(context)
    }

    @Test
    fun payloadJson_embedsTokenAndRawWriteFields() {
        val entry = BydWriteLogEntry(
            timestampMs = 1_700_000_000_000L,
            firmware = "13.1.32.2608",
            actionLabel = "AC_TEMP_DRIVER_21",
            mode = "single",
            deviceType = 1000,
            featureId = 501219368,
            fieldName = "AC_TEMP_MAIN_SET",
            value = 21,
            exitCode = 0,
            rawStdout = "Result: Parcel(00000000 ffffffff   '........')",
            rawStderr = "",
            parsedAccepted = false,
            parsedRc = -1,
            finalAccepted = true,
            confirmedByReadback = true,
            readbackFid = 1077936168,
            readbackExpected = "21",
            readbackRaw = "Result: Parcel(00000000 00000015   '........')",
            readbackValue = 21,
            readbackDelayMs = 180L,
            durationMs = 245L
        )
        val json = JSONObject(BydWriteLogger.buildPayloadJson(listOf(entry), "segredo-123"))
        assertEquals("segredo-123", json.getString("token"))
        val item = json.getJSONArray("entries").getJSONObject(0)
        assertEquals(501219368, item.getInt("featureId"))
        assertEquals(-1, item.getInt("parsedRc"))
        assertEquals(21, item.getInt("readbackValue"))
        assertTrue(item.getBoolean("confirmedByReadback"))
        assertTrue(item.getString("rawStdout").contains("ffffffff"))
    }

    @Test
    fun flushPending_retriesOnErrorAndClearsOnSuccess() = runTest {
        prefs.debugWriteLogEnabled = true
        prefs.debugSheetUrl = "https://script.google.com/macros/s/test/exec"
        prefs.debugSheetToken = "tok"

        var shouldFail = true
        val sentBodies = mutableListOf<String>()
        val logger = BydWriteLogger(prefs) { _, body ->
            sentBodies.add(body)
            if (shouldFail) 500 to "error" else 200 to """{"ok":true,"appended":1}"""
        }

        logger.record(BydWriteLogEntry(timestampMs = 100L, actionLabel = "DOORS_LOCK", parsedRc = -1))
        val failRes = logger.flushPending()
        assertTrue(failRes.isFailure)
        assertTrue(logger.pendingCount() >= 1)

        // Rejected JSON body even on HTTP 200 must also stay in queue
        val rejectLogger = BydWriteLogger(prefs) { _, _ -> 200 to """{"ok":false,"error":"unauthorized"}""" }
        rejectLogger.record(BydWriteLogEntry(timestampMs = 101L, actionLabel = "DOORS_LOCK"))
        assertTrue(rejectLogger.flushPending().isFailure)

        // Succeed on retry
        shouldFail = false
        val okRes = logger.flushPending()
        assertTrue(okRes.isSuccess)
        assertEquals(0, logger.pendingCount())
        assertTrue(logger.sentCount >= 1)
        assertTrue(sentBodies.isNotEmpty())
    }

    @Test
    fun bridge_logsSingleBatchReadbackAndNonZeroExit() = runTest {
        // Remote disabled so no async network/probe runs during unit test
        prefs.debugWriteLogEnabled = false
        val logger = BydWriteLogger(prefs)

        val adb = FakeAdbClient(context) { cmd ->
            when {
                cmd.contains("autoservice 6 i32 1000 i32 501219368") ->
                    ShellResult(0, "Result: Parcel(00000000 ffffffff   '........')")
                cmd.contains("autoservice 5 i32 1000 i32 1077936168") ->
                    ShellResult(0, "Result: Parcel(00000000 00000015   '........')")
                cmd.contains("autoservice 6 i32 1023 i32 515647") ->
                    ShellResult(1, "", "permission denied")
                else -> ShellResult(0, "Result: Parcel(00000000 00000001   '........')")
            }
        }
        val bridge = BydAutoserviceBridge(adb, prefs, writeLogger = logger)

        val tempWrites = bridge.resolveClimateCommand(ClimateCommand.SetDriverTemp(21), emptyMap())
        val tempRes = bridge.executeWriteBatch(tempWrites, actionLabel = "AC_TEMP_DRIVER_21")
        assertTrue(tempRes.accepted)

        val lockRes = bridge.executeWriteBatch(
            bridge.resolveActionWrites(br.com.songplus.companion.automation.VehicleAction.DOORS_LOCK),
            actionLabel = "DOORS_LOCK"
        )
        assertFalse(lockRes.accepted)

        val logs = logger.recentEntries(10)
        assertEquals(2, logs.size)

        val acLog = logs[0]
        assertEquals("AC_TEMP_DRIVER_21", acLog.actionLabel)
        assertEquals(0, acLog.exitCode)
        assertEquals(-1, acLog.parsedRc)
        assertTrue(acLog.confirmedByReadback)
        assertEquals(21, acLog.readbackValue)
        assertTrue(acLog.rawStdout.contains("ffffffff"))

        val lockLog = logs[1]
        assertEquals("DOORS_LOCK", lockLog.actionLabel)
        assertEquals(1, lockLog.exitCode)
        assertEquals("permission denied", lockLog.rawStderr)
        assertEquals("adb_nonzero_exit", lockLog.notes)
        assertNull(lockLog.parsedRc)
    }

    @Test
    fun appPrefs_backupExcludesAndPreservesDebugSheetToken() {
        assertFalse(prefs.debugWriteLogEnabled)
        assertEquals(AppPrefs.DEFAULT_DEBUG_SHEET_URL, prefs.debugSheetUrl)
        assertEquals("", prefs.debugSheetUrl)
        prefs.debugSheetUrl = "https://script.google.com/macros/s/abc/exec"
        prefs.debugSheetToken = "super-secret"
        val exported = prefs.exportRawMap()
        assertFalse(exported.has("debug_sheet_token"))
        assertTrue(exported.has("debug_sheet_url"))

        prefs.importRawMap(exported)
        assertEquals("super-secret", prefs.debugSheetToken)
    }

    @Test
    fun postJsonFollowRedirect_handlesAppsScript302WithGet() {
        val server = ServerSocket(0)
        val port = server.localPort
        var echoSawGet = false
        val worker = thread(start = true) {
            repeat(2) {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    val reqLine = reader.readLine().orEmpty()
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLen > 0) {
                        val buf = CharArray(contentLen)
                        reader.read(buf, 0, contentLen)
                    }
                    val out = sock.getOutputStream()
                    if (reqLine.startsWith("POST /exec")) {
                        val hdr = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$port/echo\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.UTF_8))
                    } else {
                        echoSawGet = reqLine.startsWith("GET /echo")
                        val body = """{"ok":true,"appended":1}"""
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        out.write(hdr.toByteArray(Charsets.UTF_8))
                    }
                    out.flush()
                }
            }
            server.close()
        }

        val (code, body) = BydWriteLogger.postJsonFollowRedirect(
            "http://127.0.0.1:$port/exec",
            """{"entries":[]}"""
        )
        worker.join(3000)
        assertEquals(200, code)
        assertTrue(body.contains("\"ok\":true"))
        assertTrue(echoSawGet)
    }

    @Test
    fun recordError_throttlesDuplicatesAndPersistsAcrossRestart() = runTest {
        prefs.debugWriteLogEnabled = true
        prefs.debugSheetUrl = "https://script.google.com/macros/s/test/exec"

        val persistFile = java.io.File(context.cacheDir, "test_pending_logs_${System.nanoTime()}.json")
        persistFile.delete()

        val logger1 = BydWriteLogger(prefs) { _, _ -> 500 to "offline" }
        logger1.attachPersistence(persistFile)
        logger1.recordError(
            actionLabel = "ADB_CONNECTION",
            mode = "adb_error",
            message = "connection reset",
            throttleKey = "adb_reset",
            throttleMs = 60_000L
        )
        // Duplicate within throttle window must be suppressed
        logger1.recordError(
            actionLabel = "ADB_CONNECTION",
            mode = "adb_error",
            message = "connection reset",
            throttleKey = "adb_reset",
            throttleMs = 60_000L
        )
        assertEquals(1, logger1.recentEntries(10).size)
        logger1.awaitPendingPersist()
        assertTrue(persistFile.isFile)

        // Simulate app restart loading persisted entries and flushing successfully
        val flushedBodies = mutableListOf<String>()
        val logger2 = BydWriteLogger(prefs) { _, body ->
            flushedBodies.add(body)
            200 to """{"ok":true,"appended":1}"""
        }
        logger2.attachPersistence(persistFile)
        val flushRes = logger2.flushPending()
        assertTrue(flushRes.isSuccess)
        assertEquals(0, logger2.pendingCount())
        assertTrue(flushedBodies.isNotEmpty() || logger2.sentCount >= 1)
        assertFalse(persistFile.exists())
        persistFile.delete()
    }

    @Test
    fun postJsonFollowRedirect_treats5xxAfter302AsAcceptedToPreventDuplicates() {
        val server = ServerSocket(0)
        val port = server.localPort
        val worker = thread(start = true) {
            repeat(2) {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    val reqLine = reader.readLine().orEmpty()
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLen > 0) {
                        val buf = CharArray(contentLen)
                        reader.read(buf, 0, contentLen)
                    }
                    val out = sock.getOutputStream()
                    if (reqLine.startsWith("POST /exec")) {
                        val hdr = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$port/echo\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.UTF_8))
                    } else {
                        val body = "temporarily unavailable"
                        val hdr = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        out.write(hdr.toByteArray(Charsets.UTF_8))
                    }
                    out.flush()
                }
            }
            server.close()
        }

        val (code, body) = BydWriteLogger.postJsonFollowRedirect(
            "http://127.0.0.1:$port/exec",
            """{"entries":[]}"""
        )
        worker.join(3000)
        assertEquals(200, code)
        assertEquals("redirect_ok", body)
    }
}
