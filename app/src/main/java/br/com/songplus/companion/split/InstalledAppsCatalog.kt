package br.com.songplus.companion.split

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import br.com.songplus.companion.ui.HmiFonts
import br.com.songplus.companion.ui.HmiUiUtils
import br.com.songplus.companion.ui.ObsidianDialogs
import br.com.songplus.companion.ui.ObsidianTokens

data class InstalledAppEntry(
    val packageName: String,
    val label: String,
    val isLaunchable: Boolean,
    val isSystemApp: Boolean,
    val launchComponent: String? = null
)

/**
 * Discovers installed applications on BYD DiLink 3.0 (Android 10) for arbitrary Freeform split.
 */
object InstalledAppsCatalog {

    private val EXCLUDED_EMPTY_LABEL_PREFIXES = listOf("android.auto_generated_")

    fun loadApps(context: Context, includeAllInstalled: Boolean = false): List<InstalledAppEntry> {
        val pm = context.packageManager
        val entriesByPkg = linkedMapOf<String, InstalledAppEntry>()

        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        runCatching { pm.queryIntentActivities(launcherIntent, 0) }.getOrDefault(emptyList()).forEach { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@forEach
            if (entriesByPkg.containsKey(pkg)) return@forEach
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg).ifBlank { pkg }
            val isSys = (ri.activityInfo.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0
            entriesByPkg[pkg] = InstalledAppEntry(
                packageName = pkg,
                label = label,
                isLaunchable = true,
                isSystemApp = isSys,
                launchComponent = "$pkg/${ri.activityInfo.name}"
            )
        }

        val leanbackIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        runCatching { pm.queryIntentActivities(leanbackIntent, 0) }.getOrDefault(emptyList()).forEach { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@forEach
            if (entriesByPkg.containsKey(pkg)) return@forEach
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg).ifBlank { pkg }
            val isSys = (ri.activityInfo.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0
            entriesByPkg[pkg] = InstalledAppEntry(
                packageName = pkg,
                label = label,
                isLaunchable = true,
                isSystemApp = isSys,
                launchComponent = "$pkg/${ri.activityInfo.name}"
            )
        }

        if (includeAllInstalled) {
            val allApps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
            for (appInfo in allApps) {
                val pkg = appInfo.packageName ?: continue
                if (entriesByPkg.containsKey(pkg)) continue
                if (EXCLUDED_EMPTY_LABEL_PREFIXES.any { pkg.startsWith(it) }) continue
                val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val launchIntent = runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull()
                val comp = launchIntent?.component?.let { "${it.packageName}/${it.className}" }
                val label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrDefault(pkg).ifBlank { pkg }
                entriesByPkg[pkg] = InstalledAppEntry(
                    packageName = pkg,
                    label = label,
                    isLaunchable = comp != null,
                    isSystemApp = isSys,
                    launchComponent = comp
                )
            }
        }

        return entriesByPkg.values.sortedWith(
            compareByDescending<InstalledAppEntry> { it.isLaunchable }
                .thenBy { it.label.lowercase() }
                .thenBy { it.packageName.lowercase() }
        )
    }

    fun resolveLaunchComponent(context: Context, packageName: String): String? {
        val pkg = packageName.trim()
        if (pkg.isBlank()) return null
        val pm = context.packageManager

        val launcher = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            `package` = pkg
        }
        runCatching { pm.queryIntentActivities(launcher, 0).firstOrNull() }.getOrNull()?.let {
            return "${it.activityInfo.packageName}/${it.activityInfo.name}"
        }

        val leanback = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
            `package` = pkg
        }
        runCatching { pm.queryIntentActivities(leanback, 0).firstOrNull() }.getOrNull()?.let {
            return "${it.activityInfo.packageName}/${it.activityInfo.name}"
        }

        runCatching { pm.getLaunchIntentForPackage(pkg)?.component }.getOrNull()?.let {
            return "${it.packageName}/${it.className}"
        }

        runCatching {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES)
            val act = info.activities?.firstOrNull { it.exported }
            if (act != null) return "$pkg/${act.name}"
        }
        return null
    }

    fun getAppLabel(context: Context, packageName: String): String {
        val pkg = packageName.trim()
        if (pkg.isBlank()) return ""
        val pm = context.packageManager
        val resolved = runCatching {
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString().ifBlank { "" }
        }.getOrDefault("")
        if (resolved.isNotBlank() && resolved != pkg) return resolved
        return knownFriendlyLabel(pkg) ?: pkg
    }

    private fun knownFriendlyLabel(pkg: String): String? = when (pkg) {
        "com.waze" -> "Waze"
        "com.google.android.youtube" -> "YouTube"
        "app.revanced.android.youtube" -> "YouTube ReVanced"
        "app.morphe.android.youtube" -> "YouTube Morphe"
        "com.spotify.music" -> "Spotify"
        "com.google.android.apps.maps" -> "Google Maps"
        "com.netflix.mediaclient" -> "Netflix"
        else -> null
    }

    /**
     * Dual-template (Oceano & Obsidian) searchable picker dialog allowing selection of ANY installed app.
     */
    fun showPickerDialog(
        context: Context,
        title: String,
        allowManualPackage: Boolean = true,
        onSelected: (packageName: String) -> Unit
    ) {
        val pm = context.packageManager
        val p = ObsidianTokens.palette(context)
        val dp: (Int) -> Int = { HmiUiUtils.dp(context, it) }

        val iconCache = mutableMapOf<String, Drawable?>()
        var currentList: List<InstalledAppEntry> = loadApps(context, includeAllInstalled = false)
        var filteredList: List<InstalledAppEntry> = currentList

        var dialog: Dialog? = null

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val etSearch = ObsidianDialogs.styledInput(
            context = context,
            hint = "Buscar por nome ou pacote (ex: Waze, Netflix, BYD)..."
        )
        container.addView(etSearch, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val cbAll = CheckBox(context).apply {
            text = "Mostrar todos os pacotes instalados (incl. sistema / BYD)"
            setTextColor(p.onSurfaceVariant)
            buttonTintList = ColorStateList.valueOf(p.primary)
            typeface = HmiFonts.SANS_REGULAR
            textSize = 12f
            minimumHeight = dp(48)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        container.addView(cbAll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })

        val tvCount = TextView(context).apply {
            setTextColor(p.onSurfaceVariant)
            textSize = 11f
            typeface = HmiFonts.MONO_REGULAR
            fontFeatureSettings = "tnum"
            setPadding(dp(2), dp(2), dp(2), dp(6))
        }
        container.addView(tvCount)

        val rowRadiusPx = HmiUiUtils.dpF(context, p.rowRadiusDp)
        val pillRadiusPx = HmiUiUtils.dpF(context, ObsidianTokens.RADIUS_FULL_DP)

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = filteredList.size
            override fun getItem(position: Int): InstalledAppEntry = filteredList[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val entry = filteredList[position]
                val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(52)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = ObsidianTokens.surfaceDrawable(
                        fillColor = p.surfaceLow,
                        strokeColor = p.outlineVariant,
                        radiusPx = rowRadiusPx,
                        strokeWidthPx = dp(1).coerceAtLeast(1)
                    )
                    val iv = ImageView(context).apply {
                        tag = "icon"
                        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(12) }
                    }
                    val texts = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        addView(TextView(context).apply {
                            tag = "label"
                            setTextColor(p.onSurface)
                            textSize = 13.5f
                            typeface = HmiFonts.SANS_BOLD
                            maxLines = 1
                        })
                        addView(TextView(context).apply {
                            tag = "pkg"
                            setTextColor(p.onSurfaceVariant)
                            textSize = 11f
                            typeface = HmiFonts.MONO_REGULAR
                            maxLines = 1
                        })
                    }
                    val badge = TextView(context).apply {
                        tag = "badge"
                        textSize = 10f
                        typeface = HmiFonts.MONO_BOLD
                        setPadding(dp(8), dp(3), dp(8), dp(3))
                    }
                    addView(iv)
                    addView(texts)
                    addView(badge)
                }

                val iv = row.findViewWithTag<ImageView>("icon")
                val tvLabel = row.findViewWithTag<TextView>("label")
                val tvPkg = row.findViewWithTag<TextView>("pkg")
                val badge = row.findViewWithTag<TextView>("badge")

                val icon = iconCache.getOrPut(entry.packageName) {
                    runCatching { pm.getApplicationIcon(entry.packageName) }.getOrNull()
                }
                if (icon != null) {
                    iv.setImageDrawable(icon)
                } else {
                    iv.setImageResource(android.R.drawable.sym_def_app_icon)
                }
                tvLabel.text = entry.label
                tvPkg.text = entry.packageName

                when {
                    !entry.isLaunchable -> {
                        badge.visibility = View.VISIBLE
                        badge.text = "ADB"
                        badge.setTextColor(p.warning)
                        badge.background = ObsidianTokens.surfaceDrawable(
                            fillColor = ObsidianTokens.withAlpha(p.warning, 32),
                            strokeColor = ObsidianTokens.withAlpha(p.warning, 96),
                            radiusPx = pillRadiusPx,
                            strokeWidthPx = dp(1).coerceAtLeast(1)
                        )
                    }
                    entry.isSystemApp -> {
                        badge.visibility = View.VISIBLE
                        badge.text = "Sistema"
                        badge.setTextColor(p.onSurfaceVariant)
                        badge.background = ObsidianTokens.surfaceDrawable(
                            fillColor = p.surfaceHigh,
                            strokeColor = p.outlineVariant,
                            radiusPx = pillRadiusPx,
                            strokeWidthPx = dp(1).coerceAtLeast(1)
                        )
                    }
                    else -> badge.visibility = View.GONE
                }
                return row
            }
        }

        val listView = ListView(context).apply {
            this.adapter = adapter
            divider = null
            dividerHeight = dp(6)
            setOnTouchListener { v, _ ->
                v.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
            setOnItemClickListener { _, _, position, _ ->
                val picked = filteredList.getOrNull(position) ?: return@setOnItemClickListener
                dialog?.dismiss()
                onSelected(picked.packageName)
            }
        }
        container.addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(300)
        ))

        fun applyFilter() {
            val q = etSearch.text?.toString()?.trim()?.lowercase().orEmpty()
            filteredList = if (q.isBlank()) {
                currentList
            } else {
                currentList.filter {
                    it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
                }
            }
            tvCount.text = "${filteredList.size} aplicativo(s) encontrado(s)"
            adapter.notifyDataSetChanged()
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })

        cbAll.setOnCheckedChangeListener { _, checked ->
            currentList = loadApps(context, includeAllInstalled = checked)
            applyFilter()
        }

        applyFilter()

        dialog = ObsidianDialogs.showCustom(
            context = context,
            title = title,
            subtitle = "Toque em um aplicativo para selecionar",
            content = container,
            neutralText = if (allowManualPackage) "Digitar pacote" else null,
            onNeutral = if (allowManualPackage) {
                {
                    val manualBox = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                    }
                    val input = ObsidianDialogs.styledInput(context, "ex: com.netflix.mediaclient")
                    manualBox.addView(ObsidianDialogs.styledLabel(context, "PACKAGE NAME DO APLICATIVO"))
                    manualBox.addView(input)
                    ObsidianDialogs.showCustom(
                        context = context,
                        title = "Pacote manual",
                        subtitle = "Informe o package name exato do aplicativo",
                        content = manualBox,
                        positiveText = "Usar",
                        negativeText = "Cancelar",
                        widthFraction = 0.50f,
                        maxWidthDp = 540,
                        onPositive = {
                            val pkg = input.text.toString().trim()
                            if (pkg.isNotBlank()) onSelected(pkg)
                        }
                    )
                }
            } else null,
            negativeText = "Cancelar",
            positiveText = null,
            widthFraction = 0.64f,
            maxWidthDp = 700
        )
    }
}
