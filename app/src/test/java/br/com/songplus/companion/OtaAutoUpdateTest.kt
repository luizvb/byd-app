package br.com.songplus.companion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.extras.ApkInstallCheckInput
import br.com.songplus.companion.extras.OtaInstallResult
import br.com.songplus.companion.extras.OtaUpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OtaAutoUpdateTest {

    @Test
    fun parseReleaseJson_selectsApkAssetAndDigest() {
        val json = """
            {
              "tag_name": "v2.4.0",
              "html_url": "https://github.com/luizvb/byd-app/releases/tag/v2.4.0",
              "body": "Auto-update integrado",
              "assets": [
                {
                  "name": "notes.txt",
                  "browser_download_url": "https://example.com/notes.txt",
                  "size": 120
                },
                {
                  "name": "song-plus-companion-v2.4.0.apk",
                  "browser_download_url": "https://example.com/app-v2.4.0.apk",
                  "size": 12345678,
                  "digest": "sha256:abcdef0123456789"
                }
              ]
            }
        """.trimIndent()

        val info = OtaUpdateChecker.parseReleaseJson(json, "2.3.0")
        assertTrue(info.hasUpdate)
        assertEquals("2.4.0", info.latestVersion)
        assertEquals("https://example.com/app-v2.4.0.apk", info.apkDownloadUrl)
        assertEquals("song-plus-companion-v2.4.0.apk", info.apkFileName)
        assertEquals(12345678L, info.apkSizeBytes)
        assertEquals("abcdef0123456789", info.apkSha256)
    }

    @Test
    fun parseReleaseJson_prioritizesCompanionReleaseApkOverMobileApk() {
        val json = """
            {
              "tag_name": "v3.4.0",
              "html_url": "https://github.com/luizvb/byd-app/releases/tag/v3.4.0",
              "body": "Dual APK release",
              "assets": [
                {
                  "name": "song-plus-mobile-v3.4.0-release.apk",
                  "browser_download_url": "https://github.com/luizvb/byd-app/releases/download/v3.4.0/song-plus-mobile-v3.4.0-release.apk",
                  "size": 8500000,
                  "digest": "sha256:1111111111111111111111111111111111111111111111111111111111111111"
                },
                {
                  "name": "song-plus-companion-v3.4.0-release.apk",
                  "browser_download_url": "https://github.com/luizvb/byd-app/releases/download/v3.4.0/song-plus-companion-v3.4.0-release.apk",
                  "size": 14200000,
                  "digest": "sha256:2222222222222222222222222222222222222222222222222222222222222222"
                },
                {
                  "name": "song-plus-companion-v3.4.0-debug.apk",
                  "browser_download_url": "https://github.com/luizvb/byd-app/releases/download/v3.4.0/song-plus-companion-v3.4.0-debug.apk",
                  "size": 15000000,
                  "digest": "sha256:3333333333333333333333333333333333333333333333333333333333333333"
                }
              ]
            }
        """.trimIndent()

        val info = OtaUpdateChecker.parseReleaseJson(json, "3.3.0")
        assertTrue(info.hasUpdate)
        assertEquals("3.4.0", info.latestVersion)
        assertEquals("song-plus-companion-v3.4.0-release.apk", info.apkFileName)
        assertEquals(
            "https://github.com/luizvb/byd-app/releases/download/v3.4.0/song-plus-companion-v3.4.0-release.apk",
            info.apkDownloadUrl
        )
        assertEquals(14200000L, info.apkSizeBytes)
        assertEquals(
            "2222222222222222222222222222222222222222222222222222222222222222",
            info.apkSha256
        )
    }

    @Test
    fun parseReleaseJson_prefersNonMobileApkOverMobileReleaseAndFallsBackWhenOnlyMobileExists() {
        val mixedJson = """
            {
              "tag_name": "v3.4.1",
              "html_url": "https://github.com/luizvb/byd-app/releases/tag/v3.4.1",
              "body": "Mixed assets",
              "assets": [
                {
                  "name": "song-plus-mobile-v3.4.1-release.apk",
                  "browser_download_url": "https://github.com/luizvb/byd-app/releases/download/v3.4.1/mobile.apk",
                  "size": 8000000
                },
                {
                  "name": "song-plus-v3.4.1-release.apk",
                  "browser_download_url": "https://github.com/luizvb/byd-app/releases/download/v3.4.1/headunit.apk",
                  "size": 12000000
                }
              ]
            }
        """.trimIndent()
        val mixed = OtaUpdateChecker.parseReleaseJson(mixedJson, "3.4.0")
        assertEquals("song-plus-v3.4.1-release.apk", mixed.apkFileName)

        val mobileOnlyJson = """
            {
              "tag_name": "v3.4.2",
              "html_url": "https://github.com/luizvb/byd-app/releases/tag/v3.4.2",
              "body": "Fallback",
              "assets": [
                {
                  "name": "song-plus-mobile-v3.4.2-release.apk",
                  "browser_download_url": "https://github.com/luizvb/byd-app/releases/download/v3.4.2/mobile.apk",
                  "size": 8000000
                }
              ]
            }
        """.trimIndent()
        val fallback = OtaUpdateChecker.parseReleaseJson(mobileOnlyJson, "3.4.0")
        assertEquals("song-plus-mobile-v3.4.2-release.apk", fallback.apkFileName)
    }

    @Test
    fun appPrefs_migratesLegacyOtaRepoSlugToLuizvb() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = AppPrefs(context)
        prefs.otaRepoSlug = AppPrefs.LEGACY_OTA_REPO_SLUG
        assertEquals("luizvb/byd-app", prefs.otaRepoSlug)
    }

    @Test
    fun downloadApk_replacesOldFilesAndLeavesOnlySingleApk() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = OtaUpdateChecker.getUpdateDir(context)
        dir.mkdirs()
        File(dir, "old-v2.1.0.apk").writeBytes(ByteArray(512) { 1 })
        File(dir, "old-v2.2.0.apk").writeBytes(ByteArray(1024) { 2 })
        File(dir, "broken.apk.part").writeBytes(ByteArray(256) { 3 })

        val payload = "FAKE-APK-CONTENT-FOR-TEST-V2.4.0".toByteArray()
        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }

        val server = ServerSocket(0)
        try {
            val serveJob = async(Dispatchers.IO) {
                server.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val header = "HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\n\r\n"
                    s.getOutputStream().write(header.toByteArray())
                    s.getOutputStream().write(payload)
                    s.getOutputStream().flush()
                }
            }

            val release = OtaUpdateChecker.parseReleaseJson(
                """
                {
                  "tag_name": "v2.4.0",
                  "html_url": "https://example.com/release",
                  "body": "ok",
                  "assets": [
                    {
                      "name": "app.apk",
                      "browser_download_url": "http://127.0.0.1:${server.localPort}/app.apk",
                      "size": ${payload.size},
                      "digest": "sha256:$sha256"
                    }
                  ]
                }
                """.trimIndent(),
                "2.3.0"
            )

            val downloaded = OtaUpdateChecker.downloadApk(context, release).getOrThrow()
            serveJob.await()

            assertEquals("update.apk", downloaded.name)
            assertEquals(payload.size.toLong(), downloaded.length())
            // Only ONE file may exist in the OTA directory.
            val remaining = dir.listFiles()?.toList().orEmpty()
            assertEquals(1, remaining.size)
            assertEquals("update.apk", remaining.first().name)
        } finally {
            server.close()
        }
    }

    @Test
    fun downloadApk_cleansPartFileOnSha256Mismatch() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val payload = "CORRUPT-DATA".toByteArray()
        val server = ServerSocket(0)
        try {
            val serveJob = async(Dispatchers.IO) {
                server.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val header = "HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\n\r\n"
                    s.getOutputStream().write(header.toByteArray())
                    s.getOutputStream().write(payload)
                    s.getOutputStream().flush()
                }
            }

            val release = OtaUpdateChecker.parseReleaseJson(
                """
                {
                  "tag_name": "v2.4.0",
                  "html_url": "https://example.com/release",
                  "body": "ok",
                  "assets": [
                    {
                      "name": "app.apk",
                      "browser_download_url": "http://127.0.0.1:${server.localPort}/app.apk",
                      "size": ${payload.size},
                      "digest": "sha256:0000000000000000000000000000000000000000000000000000000000000000"
                    }
                  ]
                }
                """.trimIndent(),
                "2.3.0"
            )

            val res = OtaUpdateChecker.downloadApk(context, release)
            serveJob.await()

            assertTrue(res.isFailure)
            val remaining = OtaUpdateChecker.getUpdateDir(context).listFiles()?.toList().orEmpty()
            assertTrue("Expected zero leftover files after failed download, got $remaining", remaining.isEmpty())
        } finally {
            server.close()
        }
    }

    @Test
    fun cleanupAfterInstallIfUpdated_purgesApkWhenVersionCodeChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = AppPrefs(context)
        prefs.lastInstalledVersionCode = 7

        val apk = OtaUpdateChecker.getSingleApkFile(context)
        apk.parentFile?.mkdirs()
        apk.writeBytes(ByteArray(2048) { 7 })
        assertTrue(apk.exists())

        val cleaned = OtaUpdateChecker.cleanupAfterInstallIfUpdated(context, prefs, currentVersionCode = 8)
        assertTrue(cleaned)
        assertFalse(apk.exists())
        assertEquals(8, prefs.lastInstalledVersionCode)
    }

    @Test
    fun validateApkMetadata_allowsSameSignatureAndNewerVersion() {
        val result = OtaUpdateChecker.validateApkMetadata(
            ApkInstallCheckInput(
                installedPackageName = "br.com.songplus.companion",
                installedVersionCode = 12L,
                installedSignerSha256 = setOf("3b9753"),
                archivePackageName = "br.com.songplus.companion",
                archiveVersionCode = 13L,
                archiveSignerSha256 = setOf("3b9753")
            )
        )
        assertEquals(null, result)
    }

    @Test
    fun validateApkMetadata_allowsKeyRotationWhenHistoryIncludesInstalledCert() {
        val result = OtaUpdateChecker.validateApkMetadata(
            ApkInstallCheckInput(
                installedPackageName = "br.com.songplus.companion",
                installedVersionCode = 12L,
                installedSignerSha256 = setOf("oldcert"),
                archivePackageName = "br.com.songplus.companion",
                archiveVersionCode = 13L,
                archiveSignerSha256 = setOf("newcert", "oldcert")
            )
        )
        assertEquals(null, result)
    }

    @Test
    fun validateApkMetadata_detectsSignatureMismatch() {
        val result = OtaUpdateChecker.validateApkMetadata(
            ApkInstallCheckInput(
                installedPackageName = "br.com.songplus.companion",
                installedVersionCode = 12L,
                installedSignerSha256 = setOf("8ce528c9"),
                archivePackageName = "br.com.songplus.companion",
                archiveVersionCode = 13L,
                archiveSignerSha256 = setOf("0fee2512")
            )
        )
        assertTrue(result is OtaInstallResult.SignatureMismatch)
    }

    @Test
    fun validateApkMetadata_rejectsDowngradeAndWrongPackage() {
        val downgrade = OtaUpdateChecker.validateApkMetadata(
            ApkInstallCheckInput(
                installedPackageName = "br.com.songplus.companion",
                installedVersionCode = 13L,
                installedSignerSha256 = setOf("3b9753"),
                archivePackageName = "br.com.songplus.companion",
                archiveVersionCode = 12L,
                archiveSignerSha256 = setOf("3b9753")
            )
        )
        assertTrue(downgrade is OtaInstallResult.Error)

        val wrongPkg = OtaUpdateChecker.validateApkMetadata(
            ApkInstallCheckInput(
                installedPackageName = "br.com.songplus.companion",
                installedVersionCode = 12L,
                installedSignerSha256 = setOf("3b9753"),
                archivePackageName = "com.other.app",
                archiveVersionCode = 13L,
                archiveSignerSha256 = setOf("3b9753")
            )
        )
        assertTrue(wrongPkg is OtaInstallResult.Error)
    }

    @Test
    fun launchInstaller_rejectsCorruptApkFile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apk = OtaUpdateChecker.getSingleApkFile(context)
        apk.parentFile?.mkdirs()
        apk.writeBytes("not-a-valid-apk".toByteArray())

        val result = OtaUpdateChecker.launchInstaller(context, apk)
        assertTrue("Expected Error for corrupt APK, got $result", result is OtaInstallResult.Error)
    }
}
