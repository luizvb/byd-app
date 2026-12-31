package br.com.songplus.companion.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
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
 * Dual-template (Oceano Translúcido & Obsidian Graphite) in-app OTA update flow.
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
                        OtaUpdateChecker.cleanupOldDownloads(activity)
                        val msg = "Já está na versão mais recente (v${release.currentVersion})."
                        onStatusChanged(msg)
                        AppToast.show(activity, msg)
                    } else {
                        val msg = "Nova versão v${release.latestVersion} disponível!"
                        onStatusChanged(msg)
                        showReleaseDialog(activity, release, onStatusChanged)
                    }
                },
                onFailure = { err ->
                    val msg = "Erro ao buscar atualização: ${err.message ?: "sem conexão"}"
                    onStatusChanged(msg)
                    AppToast.show(activity, msg, longDuration = true)
                }
            )
        }
    }

    private fun showReleaseDialog(
        activity: AppCompatActivity,
        release: OtaReleaseInfo,
        onStatusChanged: (String) -> Unit
    ) {
        val p = ObsidianTokens.palette(activity)
        val dp: (Int) -> Int = { HmiUiUtils.dp(activity, it) }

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
            background = ObsidianDialogs.cardSurface(activity, elevated = false)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val notesView = TextView(activity).apply {
            text = release.releaseNotes.ifBlank { "Melhorias gerais e correções de estabilidade." }
            setTextColor(p.onSurfaceVariant)
            typeface = HmiFonts.SANS_REGULAR
            textSize = 12.5f
            maxLines = 12
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        notesBox.addView(notesView)
        root.addView(notesBox)

        // Security verification summary (SHA-256 digest + APK signature check)
        val hasSha = release.apkSha256.isNotBlank()
        val securityCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = ObsidianTokens.surfaceDrawable(
                fillColor = if (hasSha) p.tonalActiveBg else ObsidianTokens.withAlpha(p.warning, 32),
                strokeColor = if (hasSha) ObsidianTokens.withAlpha(p.mint, 120) else ObsidianTokens.withAlpha(p.warning, 140),
                radiusPx = HmiUiUtils.dpF(activity, p.rowRadiusDp),
                strokeWidthPx = dp(1).coerceAtLeast(1)
            )
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }
        securityCard.addView(TextView(activity).apply {
            text = if (hasSha) {
                "✓ SHA-256 publicado: ${release.apkSha256.take(12)}…${release.apkSha256.takeLast(8)}"
            } else {
                "⚠ SHA-256 ausente neste release (validação de digest pendente)"
            }
            setTextColor(if (hasSha) p.mint else p.warning)
            typeface = HmiFonts.MONO_MEDIUM
            fontFeatureSettings = "tnum"
            textSize = 11f
        })
        securityCard.addView(TextView(activity).apply {
            text = "Assinatura APK verificada automaticamente contra o app instalado antes da instalação."
            setTextColor(p.onSurfaceVariant)
            typeface = HmiFonts.SANS_REGULAR
            textSize = 11f
            setPadding(0, dp(2), 0, 0)
        })
        root.addView(securityCard)

        val storageNote = TextView(activity).apply {
            text = "Espaço otimizado: o download anterior é apagado antes de baixar e após a instalação."
            setTextColor(p.outline)
            typeface = HmiFonts.SANS_REGULAR
            textSize = 11.5f
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(storageNote)

        val statusView = TextView(activity).apply {
            text = ""
            setTextColor(p.onSurface)
            typeface = HmiFonts.MONO_REGULAR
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
            progressTintList = ColorStateList.valueOf(p.primary)
            progressBackgroundTintList = ColorStateList.valueOf(p.surfaceHigh)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(10)
            ).apply {
                bottomMargin = dp(14)
            }
        }
        root.addView(progressBar)

        root.addView(View(activity).apply {
            setBackgroundColor(p.outlineVariant)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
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
        var signatureMismatch = false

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
                LinearLayout.LayoutParams.WRAP_CONTENT,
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
                    statusView.text = "Permita \"Instalar apps desconhecidos\" nas configurações e volte para tocar em \"Permitir e instalar\"."
                    btnPrimary.isEnabled = true
                    btnPrimary.alpha = 1f
                    btnPrimary.text = "Permitir e instalar"
                    btnSecondary.text = "Fechar"
                }
                is OtaInstallResult.SignatureMismatch -> {
                    signatureMismatch = true
                    statusView.visibility = View.VISIBLE
                    statusView.setTextColor(p.error)
                    statusView.text = "✕ Assinatura divergente: ${res.message}"
                    onStatusChanged(res.message)
                    btnPrimary.isEnabled = release.downloadUrl.isNotBlank()
                    btnPrimary.alpha = if (btnPrimary.isEnabled) 1f else 0.5f
                    btnPrimary.text = "Abrir release"
                    btnSecondary.text = "Fechar"
                }
                is OtaInstallResult.Error -> {
                    statusView.visibility = View.VISIBLE
                    statusView.setTextColor(p.error)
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
            if (release.apkDownloadUrl.isBlank() || signatureMismatch) {
                if (release.downloadUrl.isNotBlank()) {
                    runCatching {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.downloadUrl)))
                    }
                }
                dialog.dismiss()
                return@setOnClickListener
            }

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
                        if (!dialog.isShowing) return@runOnUiThread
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
