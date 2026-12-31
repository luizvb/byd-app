package br.com.songplus.companion.ui

import android.app.Activity
import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.NavBarButton
import br.com.songplus.companion.data.NavBarButtonType
import br.com.songplus.companion.data.NavBarPreset
import br.com.songplus.companion.data.NavBarRepository
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.split.InstalledAppsCatalog

/**
 * Dual-template (Oceano Translúcido & Obsidian Graphite) dialog to customize the replacement
 * Android bottom navigation bar: presets, button order/add/remove, height, labels, and hide mode.
 */
object NavBarConfigDialog {

    fun show(
        context: Context,
        prefs: AppPrefs,
        navBarRepo: NavBarRepository,
        onChanged: () -> Unit
    ) {
        val p = ObsidianTokens.palette(context)
        fun dp(v: Int): Int = HmiUiUtils.dp(context, v)

        val buttons = navBarRepo.loadAll()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(4))
        }

        root.addView(sectionTitle(context, p, "Predefinições rápidas"))
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(10))
        }
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun saveAndRefresh() {
            navBarRepo.saveAll(buttons)
            onChanged()
        }

        fun rebuildButtonList() {
            listContainer.removeAllViews()
            buttons.forEachIndexed { idx, btn ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(6), dp(6), dp(6))
                    background = ObsidianDialogs.cardSurface(context, elevated = false)
                    val subtitle = if (btn.type == NavBarButtonType.LAUNCH_APP && btn.targetPackage.isNotBlank()) {
                        "${btn.label} (${btn.targetPackage})"
                    } else {
                        "${btn.label} · ${btn.type.name}"
                    }
                    addView(
                        TextView(context).apply {
                            text = "${idx + 1}. $subtitle"
                            setTextColor(p.onSurface)
                            typeface = HmiFonts.SANS_MEDIUM
                            fontFeatureSettings = "tnum"
                            textSize = 12f
                            maxLines = 1
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    )
                    addView(miniBtn(context, "↑", p.onSurfaceVariant) {
                        if (idx > 0) {
                            val item = buttons.removeAt(idx)
                            buttons.add(idx - 1, item)
                            saveAndRefresh()
                            rebuildButtonList()
                        }
                    })
                    addView(miniBtn(context, "↓", p.onSurfaceVariant) {
                        if (idx < buttons.lastIndex) {
                            val item = buttons.removeAt(idx)
                            buttons.add(idx + 1, item)
                            saveAndRefresh()
                            rebuildButtonList()
                        }
                    })
                    addView(miniBtn(context, "✕", p.error) {
                        if (buttons.size > 1) {
                            buttons.removeAt(idx)
                            saveAndRefresh()
                            rebuildButtonList()
                        } else {
                            notify(context, "Mantenha ao menos 1 botão na barra.")
                        }
                    })
                }
                listContainer.addView(
                    row,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(5) }
                )
            }
        }

        NavBarPreset.entries.forEach { preset ->
            val shortName = when (preset) {
                NavBarPreset.BYD_DRIVER_8 -> "Driver 8"
                NavBarPreset.BYD_FULL -> "Completa BYD"
                NavBarPreset.ANDROID_CLASSIC_3 -> "3 Botões"
                NavBarPreset.DRIVER_MINIMAL -> "Minimalista"
            }
            presetRow.addView(
                pillButton(context, p, shortName, active = false) {
                    val next = navBarRepo.applyPreset(preset)
                    buttons.clear()
                    buttons.addAll(next)
                    rebuildButtonList()
                    onChanged()
                },
                LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
            )
        }
        root.addView(presetRow)

        root.addView(sectionTitle(context, p, "Altura e legendas"))
        val heightRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(10))
        }
        val heightOptions = listOf(48 to "Compacta 48dp", 56 to "Padrão 56dp", 64 to "Grande 64dp")
        val heightViews = mutableListOf<Pair<Int, TextView>>()
        fun styleHeightPills() {
            heightViews.forEach { (h, tv) ->
                stylePill(context, p, tv, prefs.customNavBarHeightDp == h)
            }
        }
        heightOptions.forEach { (h, title) ->
            val tv = pillButton(context, p, title, prefs.customNavBarHeightDp == h) {
                prefs.customNavBarHeightDp = h
                styleHeightPills()
                onChanged()
            }
            heightViews.add(h to tv)
            heightRow.addView(
                tv,
                LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
            )
        }
        root.addView(heightRow)

        val toggleLabelsBtn = pillButton(
            context,
            p,
            if (prefs.customNavBarShowLabels) "Legendas abaixo dos ícones: SIM" else "Legendas abaixo dos ícones: NÃO",
            prefs.customNavBarShowLabels
        ) {}
        toggleLabelsBtn.setOnClickListener {
            prefs.customNavBarShowLabels = !prefs.customNavBarShowLabels
            toggleLabelsBtn.text =
                if (prefs.customNavBarShowLabels) "Legendas abaixo dos ícones: SIM" else "Legendas abaixo dos ícones: NÃO"
            stylePill(context, p, toggleLabelsBtn, prefs.customNavBarShowLabels)
            onChanged()
        }
        root.addView(
            toggleLabelsBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                bottomMargin = dp(10)
            }
        )

        root.addView(sectionTitle(context, p, "Modo de ocultar barra original do Android"))
        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(10))
        }
        val modeOptions = listOf(
            SystemNavBarController.HIDE_MODE_IMMERSIVE to "Imersivo (Rec.)",
            SystemNavBarController.HIDE_MODE_OVERSCAN to "Overscan BYD",
            SystemNavBarController.HIDE_MODE_OVERLAY_ONLY to "Apenas Sobrepor"
        )
        val modeViews = mutableListOf<Pair<String, TextView>>()
        fun styleModePills() {
            modeViews.forEach { (m, tv) ->
                stylePill(context, p, tv, prefs.systemNavBarHideMode.equals(m, ignoreCase = true))
            }
        }
        modeOptions.forEach { (mode, title) ->
            val tv = pillButton(context, p, title, prefs.systemNavBarHideMode == mode) {
                prefs.systemNavBarHideMode = mode
                styleModePills()
                onChanged()
            }
            modeViews.add(mode to tv)
            modeRow.addView(
                tv,
                LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) }
            )
        }
        root.addView(modeRow)

        val btnHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
            addView(
                sectionTitle(context, p, "Botões da barra inferior"),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(
                pillButton(context, p, "+ Adicionar botão", active = true) {
                    showAddButtonDialog(context) { newBtn ->
                        buttons.add(newBtn)
                        saveAndRefresh()
                        rebuildButtonList()
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44))
            )
        }
        root.addView(btnHeader)
        rebuildButtonList()
        root.addView(listContainer)

        ObsidianDialogs.showCustom(
            context = context,
            title = "Personalizar Botões Inferiores",
            subtitle = "Predefinições, ordem, altura e modo de ocultar barra original",
            content = root,
            negativeText = null,
            positiveText = "Concluir",
            widthFraction = 0.68f,
            maxWidthDp = 760
        )
    }

    private fun showAddButtonDialog(context: Context, onAdded: (NavBarButton) -> Unit) {
        val p = ObsidianTokens.palette(context)
        val types = NavBarButtonType.entries
        val options = types.map { type ->
            if (type == NavBarButtonType.LAUNCH_APP) {
                ObsidianDialogs.Option(
                    title = "Atalho de App instalado...",
                    subtitle = "Escolha qualquer app disponível no DiLink",
                    badge = "APP",
                    badgeColor = p.cyan
                )
            } else {
                ObsidianDialogs.Option(
                    title = type.defaultLabel,
                    subtitle = type.name,
                    badge = "AÇÃO",
                    badgeColor = p.mint
                )
            }
        }

        ObsidianDialogs.showOptionList(
            context = context,
            title = "Adicionar botão na barra inferior",
            subtitle = "Selecione uma ação do sistema ou atalho de app",
            options = options,
            cancelText = "Cancelar"
        ) { which ->
            val chosen = types[which]
            if (chosen == NavBarButtonType.LAUNCH_APP) {
                InstalledAppsCatalog.showPickerDialog(
                    context = context,
                    title = "Escolher aplicativo",
                    allowManualPackage = false
                ) { pkg ->
                    val label = InstalledAppsCatalog.getAppLabel(context, pkg).take(10)
                    onAdded(NavBarButton(type = NavBarButtonType.LAUNCH_APP, label = label, targetPackage = pkg))
                }
            } else {
                onAdded(NavBarButton(type = chosen, label = chosen.defaultLabel))
            }
        }
    }

    private fun sectionTitle(context: Context, p: HmiPalette, text: String): TextView = TextView(context).apply {
        this.text = text.uppercase()
        setTextColor(if (p.isOcean) p.cyan else p.onSurfaceVariant)
        textSize = 10.5f
        letterSpacing = 0.06f
        typeface = HmiFonts.SANS_BOLD
    }

    private fun pillButton(
        context: Context,
        p: HmiPalette,
        text: String,
        active: Boolean,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        val padH = HmiUiUtils.dp(context, 12)
        val padV = HmiUiUtils.dp(context, 6)
        this.text = text
        gravity = Gravity.CENTER
        textSize = 11.5f
        minimumHeight = HmiUiUtils.dp(context, 44)
        setPadding(padH, padV, padH, padV)
        stylePill(context, p, this, active)
        setOnClickListener { onClick() }
    }

    private fun stylePill(context: Context, p: HmiPalette, tv: TextView, active: Boolean) {
        tv.background = ObsidianDialogs.pillSurface(context, active = active)
        tv.setTextColor(if (active) p.onPrimary else p.onSurfaceVariant)
        tv.typeface = if (active) HmiFonts.SANS_BOLD else HmiFonts.SANS_MEDIUM
    }

    private fun miniBtn(
        context: Context,
        symbol: String,
        color: Int,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        val d44 = HmiUiUtils.dp(context, 44)
        val p10 = HmiUiUtils.dp(context, 10)
        val p6 = HmiUiUtils.dp(context, 6)
        text = symbol
        contentDescription = when (symbol) {
            "↑" -> "Mover botão para cima"
            "↓" -> "Mover botão para baixo"
            "✕" -> "Remover botão"
            else -> symbol
        }
        gravity = Gravity.CENTER
        textSize = 14f
        minimumWidth = d44
        minimumHeight = d44
        typeface = HmiFonts.SANS_BOLD
        setTextColor(color)
        setPadding(p10, p6, p10, p6)
        setOnClickListener { onClick() }
    }

    private fun notify(context: Context, msg: String) {
        if (context is Activity) AppToast.show(context, msg)
        else Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }
}
