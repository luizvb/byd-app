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
    private const val MAX_METADATA_BYTES = 1024 * 1024 // 1 MB
    private const val MAX_APK_BYTES = 200L * 1024L * 1024L // 200 MB safety cap
    private const val USER_AGENT = "SongPlusCompanion-OTA"
    private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

    val ALLOWED_OTA_HOSTS: Set<String> = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "codeload.github.com"
    )

    private fun isLoopbackHost(host: String): Boolean {
        val h = host.trim().lowercase(Locale.ROOT)
        return h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "[::1]"
    }

    /**
     * Validates that an OTA URL uses HTTPS on an allowlisted GitHub host
     * (loopback HTTP is permitted strictly for local unit/mock tests).
     */
    fun isAllowedOtaUrl(urlString: String, previousScheme: String? = null): Boolean {
        val parsed = runCatching { URL(urlString) }.getOrNull() ?: return false
        val scheme = parsed.protocol.lowercase(Locale.ROOT)
        val host = parsed.host.orEmpty().lowercase(Locale.ROOT)
        if (host.isBlank()) return false

        // Block any https -> http downgrade on redirects
        if (previousScheme.equals("https", ignoreCase = true) && scheme != "https") {
            return false
        }

        if (isLoopbackHost(host)) {
            return scheme == "http" || scheme == "https"
        }
        return scheme == "https" && host in ALLOWED_OTA_HOSTS
    }

    /**
     * Compares two SemVer 2.0 version strings (e.g. "2.0.0", "v2.1.0", "2.1.0-rc.1", "2.1.0+build5").
     * Returns <0 if current < latest, 0 if equal, >0 if current > latest.
     */
    fun compareSemver(current: String, latest: String): Int {
        val c = parseSemver(current)
        val l = parseSemver(latest)
        val maxCore = maxOf(c.core.size, l.core.size)
        for (i in 0 until maxCore) {
            val cv = c.core.getOrElse(i) { 0 }
            val lv = l.core.getOrElse(i) { 0 }
            if (cv != lv) return cv.compareTo(lv)
        }
        // SemVer precedence: release (empty prerelease) > prerelease
        if (c.preRelease.isEmpty() && l.preRelease.isEmpty()) return 0
        if (c.preRelease.isEmpty()) return 1
        if (l.preRelease.isEmpty()) return -1

        val maxPre = maxOf(c.preRelease.size, l.preRelease.size)
        for (i in 0 until maxPre) {
            val cp = c.preRelease.getOrNull(i) ?: return -1
            val lp = l.preRelease.getOrNull(i) ?: return 1
            val cn = cp.toIntOrNull()
            val ln = lp.toIntOrNull()
            val cmp = when {
                cn != null && ln != null -> cn.compareTo(ln)
                cn != null -> -1 // numeric identifiers have lower precedence than non-numeric
                ln != null -> 1
                else -> cp.compareTo(lp, ignoreCase = true)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    private data class ParsedSemver(val core: List<Int>, val preRelease: List<String>)

    private fun parseSemver(raw: String): ParsedSemver {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val corePart = cleaned.substringBefore('-')
        val prePart = if ('-' in cleaned) cleaned.substringAfter('-') else ""
        val core = corePart.split('.').map { it.toIntOrNull() ?: 0 }
        val pre = if (prePart.isBlank()) {
            emptyList()
        } else {
            prePart.split('.', '-').filter { it.isNotBlank() }
        }
        return ParsedSemver(core, pre)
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
     * Automatically selects the best `.apk` asset from `assets`, prioritizing
     * companion release APKs over mobile APKs in dual-APK releases.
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
        var chosenScore = -1

        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val dlUrl = asset.optString("browser_download_url", "")
                val lowerName = name.lowercase(Locale.ROOT)
                if (!lowerName.endsWith(".apk") || dlUrl.isBlank()) continue
                val score = scoreCompanionApkAsset(lowerName)
                if (chosenApkUrl.isBlank() || score > chosenScore) {
                    chosenApkUrl = dlUrl
                    chosenApkName = name
                    chosenApkSize = asset.optLong("size", 0L)
                    val digest = asset.optString("digest", "").trim()
                    chosenSha256 = if (digest.startsWith("sha256:", ignoreCase = true)) {
                        digest.substringAfter(':').trim().lowercase(Locale.ROOT)
                    } else {
                        ""
                    }
                    chosenScore = score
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

    private fun scoreCompanionApkAsset(lowerName: String): Int {
        val hasCompanion = lowerName.contains("companion")
        val hasRelease = lowerName.contains("release")
        val hasMobile = lowerName.contains("mobile")
        return when {
            hasCompanion && hasRelease -> 4
            hasCompanion -> 3
            hasRelease && !hasMobile -> 2
            !hasMobile -> 1
            else -> 0
        }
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
                val body = readCappedUtf8(conn, MAX_METADATA_BYTES)
                parseReleaseJson(body, currentVersion)
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * Downloads the APK to a single fixed path (`cacheDir/ota_updates/update.apk`).
     * Enforces SHA-256 verification fail-closed by default ([requireSha256] = true),
     * HTTPS + allowlisted GitHub hosts, and removes partial files on any failure.
     */
    suspend fun downloadApk(
        context: Context,
        release: OtaReleaseInfo,
        requireSha256: Boolean = true,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        val url = release.apkDownloadUrl.trim()
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Esta release não possui um arquivo APK anexado."))
        }
        val expectedSha = release.apkSha256.trim().lowercase(Locale.ROOT)
        if (requireSha256) {
            if (expectedSha.isBlank()) {
                return@withContext Result.failure(
                    SecurityException("Release sem digest SHA-256 verificável. Atualização bloqueada por segurança.")
                )
            }
            if (!SHA256_HEX_REGEX.matches(expectedSha)) {
                return@withContext Result.failure(
                    SecurityException("Digest SHA-256 da release possui formato inválido.")
                )
            }
        } else if (expectedSha.isNotBlank() && !SHA256_HEX_REGEX.matches(expectedSha)) {
            return@withContext Result.failure(
                SecurityException("Digest SHA-256 da release possui formato inválido.")
            )
        }

        if (!isAllowedOtaUrl(url)) {
            return@withContext Result.failure(
                SecurityException("URL de atualização bloqueada (exige HTTPS em host oficial do GitHub).")
            )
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
            if (contentLength > MAX_APK_BYTES) {
                error("Tamanho do APK excede o limite de segurança.")
            }
            val expectedTotal = when {
                contentLength > 0L -> contentLength
                release.apkSizeBytes > 0L -> release.apkSizeBytes
                else -> -1L
            }

            val digest = if (expectedSha.isNotBlank()) MessageDigest.getInstance("SHA-256") else null
            var downloaded = 0L
            var lastReportedBytes = 0L
            val buffer = ByteArray(16 * 1024)

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        downloaded += read
                        if (downloaded > MAX_APK_BYTES) {
                            error("Download excedeu o tamanho máximo permitido.")
                        }
                        output.write(buffer, 0, read)
                        digest?.update(buffer, 0, read)
                        if (downloaded - lastReportedBytes >= 64 * 1024 || downloaded == expectedTotal) {
                            lastReportedBytes = downloaded
                            onProgress(downloaded, expectedTotal)
                        }
                    }
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }

            if (downloaded <= 0L || !partFile.exists()) {
                error("Download vazio ou corrompido.")
            }

            if (expectedTotal > 0L && downloaded != expectedTotal) {
                error("Download incompleto ($downloaded de $expectedTotal bytes).")
            }

            if (digest != null) {
                val actualBytes = digest.digest()
                val expectedBytes = hexToBytes(expectedSha)
                if (!MessageDigest.isEqual(actualBytes, expectedBytes)) {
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
     * Android's PackageInstaller. Signature verification is fail-closed: missing signer sets
     * are rejected.
     */
    fun validateApkMetadata(
        input: ApkInstallCheckInput,
        expectedSignerSha256: Set<String> = emptySet()
    ): OtaInstallResult? {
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
        if (input.installedSignerSha256.isEmpty() || input.archiveSignerSha256.isEmpty()) {
            return OtaInstallResult.SignatureMismatch(
                "Não foi possível verificar a assinatura digital do APK ou do app instalado. Instalação bloqueada por segurança."
            )
        }
        val normalizedInstalled = input.installedSignerSha256.map { it.lowercase(Locale.ROOT) }.toSet()
        val normalizedArchive = input.archiveSignerSha256.map { it.lowercase(Locale.ROOT) }.toSet()
        val compatible = normalizedInstalled.intersect(normalizedArchive).isNotEmpty()
        if (!compatible) {
            return OtaInstallResult.SignatureMismatch(
                "Assinatura diferente da versão instalada. Desinstale o app atual uma única vez e instale o novo APK manualmente; nas próximas atualizações a instalação será direta."
            )
        }
        if (expectedSignerSha256.isNotEmpty()) {
            val normalizedExpected = expectedSignerSha256.map { it.lowercase(Locale.ROOT) }.toSet()
            if (normalizedArchive.intersect(normalizedExpected).isEmpty()) {
                return OtaInstallResult.SignatureMismatch(
                    "A assinatura do APK não corresponde ao fingerprint esperado da release oficial."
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

    fun checkApkCompatibility(
        context: Context,
        apkFile: File,
        expectedSignerSha256: Set<String> = emptySet()
    ): OtaInstallResult? {
        val pm = context.packageManager
        val flags = getPackageFlagsForSignatures()
        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: return OtaInstallResult.Error("O APK baixado está inválido ou corrompido. Baixe novamente.")
        val installedInfo = runCatching {
            pm.getPackageInfo(context.packageName, flags)
        }.getOrNull()
            ?: return OtaInstallResult.Error("Não foi possível consultar os metadados de assinatura do app instalado.")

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
            input = ApkInstallCheckInput(
                installedPackageName = installedInfo.packageName.orEmpty(),
                installedVersionCode = installedVersion,
                installedSignerSha256 = extractSignerSha256Set(installedInfo),
                archivePackageName = archiveInfo.packageName.orEmpty(),
                archiveVersionCode = archiveVersion,
                archiveSignerSha256 = extractSignerSha256Set(archiveInfo)
            ),
            expectedSignerSha256 = expectedSignerSha256
        )
    }

    /**
     * Launches the Android system package installer for the downloaded single APK.
     */
    fun launchInstaller(
        context: Context,
        apkFile: File,
        expectedSignerSha256: Set<String> = emptySet()
    ): OtaInstallResult {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return OtaInstallResult.Error("Arquivo de atualização não encontrado. Baixe novamente.")
        }
        val compatibilityError = checkApkCompatibility(context, apkFile, expectedSignerSha256)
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
        var previousScheme: String? = null
        repeat(MAX_REDIRECTS) {
            if (!isAllowedOtaUrl(currentUrl, previousScheme)) {
                throw SecurityException("URL de atualização não permitida ou downgrade de HTTPS bloqueado.")
            }
            val parsed = URL(currentUrl)
            previousScheme = parsed.protocol
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val next = conn.getHeaderField("Location")
                conn.disconnect()
                if (next.isNullOrBlank()) error("Redirecionamento inválido (HTTP $code)")
                val resolved = URL(parsed, next).toString()
                if (!isAllowedOtaUrl(resolved, previousScheme)) {
                    throw SecurityException("Redirecionamento bloqueado para destino não autorizado ou HTTP inseguro.")
                }
                currentUrl = resolved
            } else {
                return conn
            }
        }
        error("Excesso de redirecionamentos ao acessar endpoint de atualização")
    }

    private fun readCappedUtf8(conn: HttpURLConnection, maxBytes: Int): String {
        conn.inputStream.use { input ->
            val buf = ByteArray(8 * 1024)
            val out = java.io.ByteArrayOutputStream()
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) error("Resposta de metadados excede limite permitido.")
                out.write(buf, 0, n)
            }
            return out.toString("UTF-8")
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        val out = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            out[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
            i += 2
        }
        return out
    }
}
