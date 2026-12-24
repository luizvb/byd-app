package br.com.songplus.companion.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.NavBarButton
import br.com.songplus.companion.data.NavBarButtonType
import br.com.songplus.companion.data.NavBarPreset
import br.com.songplus.companion.data.NavBarRepository
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.split.InstalledAppsCatalog

/**
 * Dark Obsidian dialog to customize the replacement Android bottom navigation bar:
 * presets, button order/add/remove (including any installed app), height, labels, and hide mode.
 */
object NavBarConfigDialog {

    fun show(
        context: Context,
        prefs: AppPrefs,
        navBarRepo: NavBarRepository,
        onChanged: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val buttons = navBarRepo.loadAll()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }

        // Section: Presets
        root.addView(sectionTitle(context, "Predefinições rápidas"))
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
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#1D2025"))
                        cornerRadius = dp(10).toFloat()
                        setStroke(1, Color.parseColor("#26FFFFFF"))
                    }
                    val subtitle = if (btn.type == NavBarButtonType.LAUNCH_APP && btn.targetPackage.isNotBlank()) {
                        "${btn.label} (${btn.targetPackage})"
                    } else {
                        "${btn.label} · ${btn.type.name}"
                    }
                    addView(
                        TextView(context).apply {
                            text = "${idx + 1}. $subtitle"
                            setTextColor(Color.parseColor("#E1E2E9"))
                            textSize = 12f
                            maxLines = 1
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    )
                    addView(miniBtn(context, "↑") {
                        if (idx > 0) {
                            val item = buttons.removeAt(idx)
                            buttons.add(idx - 1, item)
                            saveAndRefresh()
                            rebuildButtonList()
                        }
                    })
                    addView(miniBtn(context, "↓") {
                        if (idx < buttons.lastIndex) {
                            val item = buttons.removeAt(idx)
                            buttons.add(idx + 1, item)
                            saveAndRefresh()
                            rebuildButtonList()
                        }
                    })
                    addView(miniBtn(context, "✕", "#F43F5E") {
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
                NavBarPreset.BYD_FULL -> "Completa BYD"
                NavBarPreset.ANDROID_CLASSIC_3 -> "3 Botões"
                NavBarPreset.DRIVER_MINIMAL -> "Minimalista"
            }
            presetRow.addView(
                pillButton(context, shortName, active = false) {
                    val next = navBarRepo.applyPreset(preset)
                    buttons.clear()
                    buttons.addAll(next)
                    rebuildButtonList()
                    onChanged()
                },
                LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) }
            )
        }
        root.addView(presetRow)

        // Section: Height & Labels
        root.addView(sectionTitle(context, "Altura e legendas"))
        val heightRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(10))
        }
        val heightOptions = listOf(48 to "Compacta 48dp", 56 to "Padrão 56dp", 64 to "Grande 64dp")
        val heightViews = mutableListOf<Pair<Int, TextView>>()
        fun styleHeightPills() {
            heightViews.forEach { (h, tv) ->
                stylePill(tv, prefs.customNavBarHeightDp == h)
            }
        }
        heightOptions.forEach { (h, title) ->
            val tv = pillButton(context, title, prefs.customNavBarHeightDp == h) {
                prefs.customNavBarHeightDp = h
                styleHeightPills()
                onChanged()
            }
            heightViews.add(h to tv)
            heightRow.addView(
                tv,
                LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) }
            )
        }
        root.addView(heightRow)

        val toggleLabelsBtn = pillButton(
            context,
            if (prefs.customNavBarShowLabels) "Legendas abaixo dos ícones: SIM" else "Legendas abaixo dos ícones: NÃO",
            prefs.customNavBarShowLabels
        ) {}
        toggleLabelsBtn.setOnClickListener {
            prefs.customNavBarShowLabels = !prefs.customNavBarShowLabels
            toggleLabelsBtn.text =
                if (prefs.customNavBarShowLabels) "Legendas abaixo dos ícones: SIM" else "Legendas abaixo dos ícones: NÃO"
            stylePill(toggleLabelsBtn, prefs.customNavBarShowLabels)
            onChanged()
        }
        root.addView(
            toggleLabelsBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)).apply {
                bottomMargin = dp(10)
            }
        )

        // Section: Hide Mode
        root.addView(sectionTitle(context, "Modo de ocultar barra original do Android"))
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
                stylePill(tv, prefs.systemNavBarHideMode.equals(m, ignoreCase = true))
            }
        }
        modeOptions.forEach { (mode, title) ->
            val tv = pillButton(context, title, prefs.systemNavBarHideMode == mode) {
                prefs.systemNavBarHideMode = mode
                styleModePills()
                onChanged()
            }
            modeViews.add(mode to tv)
            modeRow.addView(
                tv,
                LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) }
            )
        }
        root.addView(modeRow)

        // Section: Active Buttons
        val btnHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
            addView(
                sectionTitle(context, "Botões da barra inferior"),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(
                pillButton(context, "+ Adicionar botão", active = true) {
                    showAddButtonDialog(context) { newBtn ->
                        buttons.add(newBtn)
                        saveAndRefresh()
                        rebuildButtonList()
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30))
            )
        }
        root.addView(btnHeader)
        rebuildButtonList()
        root.addView(listContainer)

        AlertDialog.Builder(context)
            .setTitle("Personalizar Botões Inferiores")
            .setView(ScrollView(context).apply { addView(root) })
            .setPositiveButton("Concluir", null)
            .show()
    }

    private fun showAddButtonDialog(context: Context, onAdded: (NavBarButton) -> Unit) {
        val types = NavBarButtonType.entries
        val labels = types.map { type ->
            if (type == NavBarButtonType.LAUNCH_APP) "Atalho de App instalado..." else "${type.defaultLabel} (${type.name})"
        }.toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("Adicionar botão na barra inferior")
            .setItems(labels) { _, which ->
                val chosen = types[which]
                if (chosen == NavBarButtonType.LAUNCH_APP) {
                    showPickAppDialog(context) { label, pkg ->
                        onAdded(NavBarButton(type = NavBarButtonType.LAUNCH_APP, label = label, targetPackage = pkg))
                    }
                } else {
                    onAdded(NavBarButton(type = chosen, label = chosen.defaultLabel))
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showPickAppDialog(context: Context, onPicked: (label: String, pkg: String) -> Unit) {
        val apps = runCatching { InstalledAppsCatalog.loadApps(context) }.getOrDefault(emptyList())
        if (apps.isEmpty()) {
            notify(context, "Nenhum aplicativo encontrado.")
            return
        }
        val names = apps.map { "${it.label} (${it.packageName})" }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle("Escolher aplicativo")
            .setItems(names) { _, which ->
                val app = apps[which]
                onPicked(app.label.take(10), app.packageName)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun sectionTitle(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text.uppercase()
        setTextColor(Color.parseColor("#A9ABB2"))
        textSize = 10.5f
        letterSpacing = 0.06f
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun pillButton(
        context: Context,
        text: String,
        active: Boolean,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        this.text = text
        gravity = Gravity.CENTER
        textSize = 11f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(16, 6, 16, 6)
        stylePill(this, active)
        setOnClickListener { onClick() }
    }

    private fun stylePill(tv: TextView, active: Boolean) {
        tv.background = GradientDrawable().apply {
            setColor(if (active) Color.parseColor("#4EDEA3") else Color.parseColor("#272A30"))
            cornerRadius = 18f
        }
        tv.setTextColor(if (active) Color.parseColor("#003824") else Color.parseColor("#A9ABB2"))
    }

    private fun miniBtn(
        context: Context,
        symbol: String,
        colorHex: String = "#A9ABB2",
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = symbol
        gravity = Gravity.CENTER
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.parseColor(colorHex))
        setPadding(18, 6, 18, 6)
        setOnClickListener { onClick() }
    }

    private fun notify(context: Context, msg: String) {
        if (context is Activity) AppToast.show(context, msg)
        else Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }
}
