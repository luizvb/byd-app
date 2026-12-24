package br.com.songplus.companion.ui

import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import br.com.songplus.companion.BuildConfig
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.extras.OtaInstallResult
import br.com.songplus.companion.extras.OtaReleaseInfo
import br.com.songplus.companion.extras.OtaUpdateChecker
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * In-app OTA update flow:
 * 1. Checks GitHub Releases (`/releases/latest`) for the configured repo.
 * 2. Shows a dark Obsidian dialog with version diff, size, and release notes.
 * 3. Downloads a single APK (`cacheDir/ota_updates/update.apk`), wiping any prior file first.
 * 4. Launches the Android package installer (or opens Unknown Sources permission settings).
 */
object OtaUpdateDialog {

    fun checkAndShow(
        activity: AppCompatActivity,
        prefs: AppPrefs,
        onStatusChanged: (String) -> Unit = {}
    ) {
        onStatusChanged("Verificando atualizações no GitHub...")
        activity.lifecycleScope.launch {
            val apiUrl = "https://api.github.com/repos/${prefs.otaRepoSlug}/releases/latest"
            val result = OtaUpdateChecker.checkLatest(apiUrl, BuildConfig.VERSION_NAME)
            result.fold(
                onSuccess = { release ->
                    if (!release.hasUpdate) {
                        // Clean up any leftover APK if we're already up to date.
                        OtaUpdateChecker.cleanupOldDownloads(activity)
                        val msg = "Já está na versão mais recente (v${release.currentVersion})."
                        onStatusChanged(msg)
                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    } else {
                        val msg = "Nova versão v${release.latestVersion} disponível!"
                        onStatusChanged(msg)
                        showReleaseDialog(activity, release, onStatusChanged)
                    }
                },
                onFailure = { err ->
                    val msg = "Erro ao buscar atualização: ${err.message ?: "sem conexão"}"
                    onStatusChanged(msg)
                    Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    private fun showReleaseDialog(
        activity: AppCompatActivity,
        release: OtaReleaseInfo,
        onStatusChanged: (String) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * density).toInt() }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        val subtitle = buildString {
            append("Atual: v${release.currentVersion}  →  Nova: v${release.latestVersion}")
            if (release.apkSizeBytes > 0L) {
                append("  ·  ${OtaUpdateChecker.formatBytes(release.apkSizeBytes)}")
            }
        }

        val notesBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            background = GradientDrawable().apply {
                setColor(ObsidianTokens.SURFACE_LOW)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), ObsidianTokens.OUTLINE_VARIANT)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val notesView = TextView(activity).apply {
            text = release.releaseNotes.ifBlank { "Melhorias gerais e correções de estabilidade." }
            setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
            textSize = 12.5f
        }
        notesBox.addView(notesView)
        root.addView(notesBox)

        val storageNote = TextView(activity).apply {
            text = "Espaço otimizado: o download anterior é apagado antes de baixar e após a instalação."
            setTextColor(ObsidianTokens.OUTLINE)
            textSize = 11.5f
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(storageNote)

        val statusView = TextView(activity).apply {
            text = ""
            setTextColor(ObsidianTokens.ON_SURFACE)
            textSize = 12.5f
            fontFeatureSettings = "tnum"
            visibility = View.GONE
            setPadding(0, dp(2), 0, dp(6))
        }
        root.addView(statusView)

        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            progressTintList = android.content.res.ColorStateList.valueOf(ObsidianTokens.PRIMARY)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(ObsidianTokens.SURFACE_HIGH)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(10)
            ).apply {
                bottomMargin = dp(14)
            }
        }
        root.addView(progressBar)

        root.addView(View(activity).apply {
            setBackgroundColor(ObsidianTokens.OUTLINE_VARIANT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1).coerceAtLeast(1)
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(12)
            }
        })

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

        lateinit var btnSecondary: TextView
        lateinit var btnPrimary: TextView

        var downloadJob: Job? = null
        var downloadedApk: File? = null
        var waitingPermission = false

        btnSecondary = ObsidianDialogs.styledButton(
            context = activity,
            text = "Agora não",
            primary = false,
            danger = false
        ) {}
        btnSecondary.minimumHeight = dp(48)

        btnPrimary = ObsidianDialogs.styledButton(
            context = activity,
            text = if (release.apkDownloadUrl.isNotBlank()) "Baixar e instalar" else "Abrir release",
            primary = true,
            danger = false
        ) {}.apply {
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(48)
            ).apply {
                marginStart = dp(10)
            }
        }

        btnRow.addView(btnSecondary)
        btnRow.addView(btnPrimary)
        root.addView(btnRow)

        val dialog = ObsidianDialogs.showCustom(
            context = activity,
            title = "Atualização disponível · v${release.latestVersion}",
            subtitle = subtitle,
            content = root,
            positiveText = null,
            negativeText = null,
            neutralText = null,
            widthFraction = 0.62f,
            maxWidthDp = 640
        ) ?: return

        fun attemptInstall(apkFile: File) {
            when (val res = OtaUpdateChecker.launchInstaller(activity, apkFile)) {
                OtaInstallResult.Launched -> {
                    val msg = "Instalador aberto para v${release.latestVersion}."
                    onStatusChanged(msg)
                    dialog.dismiss()
                }
                OtaInstallResult.NeedsPermission -> {
                    waitingPermission = true
                    statusView.visibility = View.VISIBLE
                    statusView.text = "Permita \"Instalar apps desconhecidos\" nas configurações e volte para tocar em \"Instalar agora\"."
                    btnPrimary.isEnabled = true
                    btnPrimary.alpha = 1f
                    btnPrimary.text = "Permitir e instalar"
                    btnSecondary.text = "Fechar"
                }
                is OtaInstallResult.Error -> {
                    statusView.visibility = View.VISIBLE
                    statusView.text = res.message
                    onStatusChanged(res.message)
                    btnPrimary.isEnabled = true
                    btnPrimary.alpha = 1f
                    btnPrimary.text = "Tentar novamente"
                    btnSecondary.text = "Fechar"
                }
            }
        }

        btnSecondary.setOnClickListener {
            downloadJob?.cancel()
            OtaUpdateChecker.cleanupOldDownloads(activity)
            dialog.dismiss()
        }

        dialog.setOnCancelListener {
            if (downloadJob?.isActive == true) {
                downloadJob?.cancel()
                OtaUpdateChecker.cleanupOldDownloads(activity)
            }
        }

        dialog.setOnDismissListener {
            if (downloadJob?.isActive == true) {
                downloadJob?.cancel()
                OtaUpdateChecker.cleanupOldDownloads(activity)
            }
        }

        btnPrimary.setOnClickListener {
            // Case 1: Release has no direct APK asset -> open browser as fallback
            if (release.apkDownloadUrl.isBlank()) {
                if (release.downloadUrl.isNotBlank()) {
                    runCatching {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.downloadUrl)))
                    }
                }
                dialog.dismiss()
                return@setOnClickListener
            }

            // Case 2: Already downloaded, waiting for "Unknown sources" permission
            val readyApk = downloadedApk
            if (readyApk != null && readyApk.exists()) {
                if (waitingPermission) {
                    if (activity.packageManager.canRequestPackageInstalls()) {
                        waitingPermission = false
                        attemptInstall(readyApk)
                    } else {
                        OtaUpdateChecker.openUnknownSourcesSettings(activity)
                        btnPrimary.text = "Instalar agora"
                    }
                } else {
                    attemptInstall(readyApk)
                }
                return@setOnClickListener
            }

            // Case 3: Start download (single-file overwrite with automatic cleanup)
            btnPrimary.isEnabled = false
            btnPrimary.alpha = 0.65f
            btnPrimary.text = "Baixando..."
            btnSecondary.text = "Cancelar"
            dialog.setCancelable(false)
            statusView.visibility = View.VISIBLE
            statusView.text = "Limpando downloads antigos e iniciando..."
            progressBar.visibility = View.VISIBLE
            progressBar.isIndeterminate = release.apkSizeBytes <= 0L

            downloadJob = activity.lifecycleScope.launch {
                val dlResult = OtaUpdateChecker.downloadApk(
                    context = activity,
                    release = release
                ) { downloaded, total ->
                    activity.runOnUiThread {
                        if (total > 0L) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            progressBar.isIndeterminate = false
                            progressBar.progress = pct
                            statusView.text = "Baixando: ${OtaUpdateChecker.formatBytes(downloaded)} / ${OtaUpdateChecker.formatBytes(total)} ($pct%)"
                        } else {
                            progressBar.isIndeterminate = true
                            statusView.text = "Baixando: ${OtaUpdateChecker.formatBytes(downloaded)}..."
                        }
                    }
                }

                dlResult.fold(
                    onSuccess = { apkFile ->
                        downloadedApk = apkFile
                        dialog.setCancelable(true)
                        progressBar.isIndeterminate = false
                        progressBar.progress = 100
                        statusView.text = "Download concluído (${OtaUpdateChecker.formatBytes(apkFile.length())}). Abrindo instalador..."
                        onStatusChanged("Download da v${release.latestVersion} concluído.")
                        attemptInstall(apkFile)
                    },
                    onFailure = { err ->
                        dialog.setCancelable(true)
                        progressBar.visibility = View.GONE
                        val msg = "Falha no download: ${err.message ?: "erro desconhecido"}"
                        statusView.text = msg
                        onStatusChanged(msg)
                        btnPrimary.isEnabled = true
                        btnPrimary.alpha = 1f
                        btnPrimary.text = "Tentar novamente"
                        btnSecondary.text = "Fechar"
                    }
                )
            }
        }
    }
}
