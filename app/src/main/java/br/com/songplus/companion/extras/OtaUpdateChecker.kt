package br.com.songplus.companion.extras

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

data class OtaReleaseInfo(
    val currentVersion: String,
    val latestVersion: String,
    val hasUpdate: Boolean,
    val downloadUrl: String,
    val releaseNotes: String,
    val apkDownloadUrl: String = "",
    val apkFileName: String = "",
    val apkSizeBytes: Long = 0L,
    val apkSha256: String = ""
)

sealed class OtaInstallResult {
    object Launched : OtaInstallResult()
    object NeedsPermission : OtaInstallResult()
    data class SignatureMismatch(val message: String) : OtaInstallResult()
    data class Error(val message: String) : OtaInstallResult()
}

data class ApkInstallCheckInput(
    val installedPackageName: String,
    val installedVersionCode: Long,
    val installedSignerSha256: Set<String>,
    val archivePackageName: String,
    val archiveVersionCode: Long,
    val archiveSignerSha256: Set<String>
)

object OtaUpdateChecker {

    private const val UPDATE_DIR_NAME = "ota_updates"
    private const val SINGLE_APK_NAME = "update.apk"
    private const val PART_APK_NAME = "update.apk.part"
    private const val STALE_APK_MAX_AGE_MS = 60 * 60 * 1000L // 1 hour
    private const val MAX_REDIRECTS = 5
    private const val USER_AGENT = "SongPlusCompanion-OTA"

    /**
     * Compares two semantic version strings (e.g. "2.0.0" vs "v2.1.0").
     * Returns <0 if current < latest, 0 if equal, >0 if current > latest.
     */
    fun compareSemver(current: String, latest: String): Int {
        val c = current.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val l = latest.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(c.size, l.size)
        for (i in 0 until maxLen) {
            val cv = c.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (cv != lv) return cv.compareTo(lv)
        }
        return 0
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) {
            String.format(Locale("pt", "BR"), "%.1f MB", mb)
        } else {
            val kb = bytes / 1024.0
            String.format(Locale("pt", "BR"), "%.0f KB", kb)
        }
    }

    fun getUpdateDir(context: Context): File = File(context.cacheDir, UPDATE_DIR_NAME)

    fun getSingleApkFile(context: Context): File = File(getUpdateDir(context), SINGLE_APK_NAME)

    /**
     * Removes every downloaded APK / partial file from OTA cache and any legacy directories.
     * Guarantees multiple downloaded versions never accumulate on the car's storage.
     */
    fun cleanupOldDownloads(context: Context): Long {
        var freedBytes = 0L
        val dirs = listOfNotNull(
            getUpdateDir(context),
            File(context.filesDir, UPDATE_DIR_NAME),
            context.externalCacheDir?.let { File(it, UPDATE_DIR_NAME) }
        )
        for (dir in dirs) {
            if (!dir.exists()) continue
            dir.listFiles()?.forEach { file ->
                val size = if (file.isFile) file.length() else 0L
                val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
                if (deleted) freedBytes += size
            }
            if (dir.listFiles().isNullOrEmpty()) {
                dir.delete()
            }
        }
        return freedBytes
    }

    /**
     * Called on app/service startup:
     * - If the app was updated (versionCode changed), immediately purges all downloaded APKs.
     * - Also purges any stale leftover APK older than [maxAgeMs] (default 1 hour) or any `.part` file.
     */
    fun cleanupAfterInstallIfUpdated(
        context: Context,
        prefs: AppPrefs,
        currentVersionCode: Int,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = STALE_APK_MAX_AGE_MS
    ): Boolean {
        val lastCode = prefs.lastInstalledVersionCode
        if (lastCode != currentVersionCode) {
            cleanupOldDownloads(context)
            prefs.lastInstalledVersionCode = currentVersionCode
            return true
        }
        val dir = getUpdateDir(context)
        if (!dir.exists()) return false
        var deletedAny = false
        dir.listFiles()?.forEach { file ->
            val isPart = file.name.endsWith(".part")
            val isStale = (nowMs - file.lastModified()) > maxAgeMs
            if (isPart || isStale) {
                if (file.delete()) deletedAny = true
            }
        }
        if (dir.listFiles().isNullOrEmpty()) {
            dir.delete()
        }
        return deletedAny
    }

    /**
     * Parses a GitHub Releases `/latest` JSON payload into [OtaReleaseInfo].
     * Automatically selects the best `.apk` asset from `assets`.
     */
    fun parseReleaseJson(body: String, currentVersion: String): OtaReleaseInfo {
        val json = JSONObject(body)
        val tag = json.optString("tag_name", currentVersion)
        val htmlUrl = json.optString("html_url", "")
        val notes = json.optString("body", "")

        var chosenApkUrl = ""
        var chosenApkName = ""
        var chosenApkSize = 0L
        var chosenSha256 = ""
        var chosenIsRelease = false

        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val dlUrl = asset.optString("browser_download_url", "")
                if (!name.lowercase(Locale.ROOT).endsWith(".apk") || dlUrl.isBlank()) continue
                val isRelease = name.lowercase(Locale.ROOT).contains("release")
                if (chosenApkUrl.isBlank() || (isRelease && !chosenIsRelease)) {
                    chosenApkUrl = dlUrl
                    chosenApkName = name
                    chosenApkSize = asset.optLong("size", 0L)
                    val digest = asset.optString("digest", "").trim()
                    chosenSha256 = if (digest.startsWith("sha256:", ignoreCase = true)) {
                        digest.substringAfter(':').trim().lowercase(Locale.ROOT)
                    } else {
                        ""
                    }
                    chosenIsRelease = isRelease
                }
            }
        }

        return OtaReleaseInfo(
            currentVersion = currentVersion,
            latestVersion = tag.removePrefix("v").removePrefix("V"),
            hasUpdate = compareSemver(currentVersion, tag) < 0,
            downloadUrl = htmlUrl,
            releaseNotes = notes,
            apkDownloadUrl = chosenApkUrl,
            apkFileName = chosenApkName,
            apkSizeBytes = chosenApkSize,
            apkSha256 = chosenSha256
        )
    }

    suspend fun checkLatest(
        apiUrl: String,
        currentVersion: String
    ): Result<OtaReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = openConnectionFollowingRedirects(apiUrl, "application/vnd.github+json")
            try {
                val code = conn.responseCode
                if (code !in 200..299) error("HTTP $code ao verificar atualizações")
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseReleaseJson(body, currentVersion)
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * Downloads the APK to a single fixed path (`cacheDir/ota_updates/update.apk`).
     * Deletes every previously downloaded file first so multiple APKs never pile up.
     * On failure or cancellation, deletes the partial `.part` file immediately.
     */
    suspend fun downloadApk(
        context: Context,
        release: OtaReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        val url = release.apkDownloadUrl.trim()
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Esta release não possui um arquivo APK anexado."))
        }

        // Always wipe any prior APK or partial file before downloading the new one.
        cleanupOldDownloads(context)

        val dir = getUpdateDir(context)
        if (!dir.exists() && !dir.mkdirs()) {
            return@withContext Result.failure(IllegalStateException("Não foi possível criar pasta temporária de atualização."))
        }

        val partFile = File(dir, PART_APK_NAME)
        val finalFile = File(dir, SINGLE_APK_NAME)
        var conn: HttpURLConnection? = null
        try {
            conn = openConnectionFollowingRedirects(url, "application/octet-stream")
            val code = conn.responseCode
            if (code !in 200..299) {
                error("HTTP $code ao baixar APK")
            }

            val contentLength = conn.contentLengthLong
            val expectedTotal = when {
                contentLength > 0L -> contentLength
                release.apkSizeBytes > 0L -> release.apkSizeBytes
                else -> -1L
            }

            val digest = if (release.apkSha256.isNotBlank()) MessageDigest.getInstance("SHA-256") else null
            var downloaded = 0L
            var lastReportedBytes = 0L
            val buffer = ByteArray(16 * 1024)

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        digest?.update(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReportedBytes >= 64 * 1024 || downloaded == expectedTotal) {
                            lastReportedBytes = downloaded
                            onProgress(downloaded, expectedTotal)
                        }
                    }
                    output.flush()
                }
            }

            if (downloaded <= 0L || !partFile.exists()) {
                error("Download vazio ou corrompido.")
            }

            if (digest != null) {
                val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualHash.equals(release.apkSha256, ignoreCase = true)) {
                    error("Falha na verificação de integridade (SHA-256).")
                }
            }

            if (finalFile.exists()) {
                finalFile.delete()
            }
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }

            onProgress(downloaded, if (expectedTotal > 0L) expectedTotal else downloaded)
            Result.success(finalFile)
        } catch (ce: CancellationException) {
            partFile.delete()
            throw ce
        } catch (t: Throwable) {
            partFile.delete()
            Result.failure(t)
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Validates parsed APK metadata against the currently installed package before launching
     * Android's PackageInstaller. Returns null when compatible, or a specific failure result.
     */
    fun validateApkMetadata(input: ApkInstallCheckInput): OtaInstallResult? {
        if (input.archivePackageName.isBlank() || input.archivePackageName != input.installedPackageName) {
            return OtaInstallResult.Error(
                "Pacote do APK incompatível (${input.archivePackageName.ifBlank { "desconhecido" }})."
            )
        }
        if (input.archiveVersionCode < input.installedVersionCode) {
            return OtaInstallResult.Error(
                "Não é possível instalar uma versão mais antiga (código ${input.archiveVersionCode} < ${input.installedVersionCode})."
            )
        }
        if (input.installedSignerSha256.isNotEmpty() && input.archiveSignerSha256.isNotEmpty()) {
            val compatible = input.installedSignerSha256.intersect(input.archiveSignerSha256).isNotEmpty()
            if (!compatible) {
                return OtaInstallResult.SignatureMismatch(
                    "Assinatura diferente da versão instalada. Desinstale o app atual uma única vez e instale o novo APK manualmente; nas próximas atualizações a instalação será direta."
                )
            }
        }
        return null
    }

    private fun extractSignerSha256Set(info: PackageInfo): Set<String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val rawSignatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            when {
                signingInfo == null -> null
                signingInfo.hasMultipleSigners() -> signingInfo.apkContentsSigners
                else -> signingInfo.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        return rawSignatures
            ?.map { sig ->
                digest.reset()
                digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
            }
            ?.toSet()
            .orEmpty()
    }

    @Suppress("DEPRECATION")
    private fun getPackageFlagsForSignatures(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }

    fun checkApkCompatibility(context: Context, apkFile: File): OtaInstallResult? {
        val pm = context.packageManager
        val flags = getPackageFlagsForSignatures()
        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: return OtaInstallResult.Error("O APK baixado está inválido ou corrompido. Baixe novamente.")
        val installedInfo = runCatching {
            pm.getPackageInfo(context.packageName, flags)
        }.getOrNull() ?: return null

        val installedVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            installedInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            installedInfo.versionCode.toLong()
        }
        val archiveVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archiveInfo.versionCode.toLong()
        }

        return validateApkMetadata(
            ApkInstallCheckInput(
                installedPackageName = installedInfo.packageName.orEmpty(),
                installedVersionCode = installedVersion,
                installedSignerSha256 = extractSignerSha256Set(installedInfo),
                archivePackageName = archiveInfo.packageName.orEmpty(),
                archiveVersionCode = archiveVersion,
                archiveSignerSha256 = extractSignerSha256Set(archiveInfo)
            )
        )
    }

    /**
     * Launches the Android system package installer for the downloaded single APK.
     */
    fun launchInstaller(context: Context, apkFile: File): OtaInstallResult {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return OtaInstallResult.Error("Arquivo de atualização não encontrado. Baixe novamente.")
        }
        val compatibilityError = checkApkCompatibility(context, apkFile)
        if (compatibilityError != null) {
            return compatibilityError
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            return OtaInstallResult.NeedsPermission
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newRawUri("APK", uri)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            OtaInstallResult.Launched
        }.getOrElse {
            OtaInstallResult.Error("Erro ao abrir instalador: ${it.message}")
        }
    }

    fun openUnknownSourcesSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private fun openConnectionFollowingRedirects(urlString: String, acceptHeader: String): HttpURLConnection {
        var currentUrl = urlString
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val next = conn.getHeaderField("Location")
                conn.disconnect()
                if (next.isNullOrBlank()) error("Redirecionamento inválido (HTTP $code)")
                currentUrl = URL(URL(currentUrl), next).toString()
            } else {
                return conn
            }
        }
        error("Excesso de redirecionamentos ao acessar $urlString")
    }
}
