package br.com.songplus.companion.split

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import br.com.songplus.companion.R

data class InstalledAppEntry(
    val packageName: String,
    val label: String,
    val isLaunchable: Boolean,
    val isSystemApp: Boolean,
    val launchComponent: String? = null
)

/**
 * Discovers installed applications on BYD DiLink 3.0 (Android 10) for arbitrary Freeform split.
 *
 * Includes:
 *  - Standard launcher apps (ACTION_MAIN + CATEGORY_LAUNCHER)
 *  - Leanback / TV / car apps (ACTION_MAIN + CATEGORY_LEANBACK_LAUNCHER)
 *  - Optionally, every installed package with an activity/launch intent (including system/BYD apps)
 */
object InstalledAppsCatalog {

    private val EXCLUDED_EMPTY_LABEL_PREFIXES = listOf("android.auto_generated_")

    fun loadApps(context: Context, includeAllInstalled: Boolean = false): List<InstalledAppEntry> {
        val pm = context.packageManager
        val entriesByPkg = linkedMapOf<String, InstalledAppEntry>()

        // 1. Standard CATEGORY_LAUNCHER activities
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

        // 2. Leanback / Android TV / car launcher activities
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

        // 3. Optional: every installed package (including system/BYD apps & apps without LAUNCHER category)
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

    /**
     * Resolves the best launch component (`pkg/Activity`) for ANY installed package.
     * Checks: CATEGORY_LAUNCHER -> CATEGORY_LEANBACK_LAUNCHER -> getLaunchIntentForPackage
     * -> first exported activity declared by the package.
     */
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

        // Last local fallback: first exported activity in package info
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
        return runCatching {
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString().ifBlank { pkg }
        }.getOrDefault(pkg)
    }

    /**
     * Dark Obsidian searchable picker dialog allowing selection of ANY installed app
     * (with search by name/package, toggle for system/non-launcher apps, and manual package input).
     */
    fun showPickerDialog(
        context: Context,
        title: String,
        allowManualPackage: Boolean = true,
        onSelected: (packageName: String) -> Unit
    ) {
        val pm = context.packageManager
        val density = context.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * density).toInt() }

        val iconCache = mutableMapOf<String, Drawable?>()
        var currentList: List<InstalledAppEntry> = loadApps(context, includeAllInstalled = false)
        var filteredList: List<InstalledAppEntry> = currentList

        lateinit var dialog: AlertDialog

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
            setBackgroundColor(Color.parseColor("#1D2025"))
        }

        val etSearch = EditText(context).apply {
            hint = "Buscar por nome ou pacote (ex: Waze, Netflix, BYD)..."
            setHintTextColor(Color.parseColor("#75777D"))
            setTextColor(Color.parseColor("#E1E2E9"))
            textSize = 13.5f
            isSingleLine = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundResource(R.drawable.bg_input_obsidian)
        }
        container.addView(etSearch, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val cbAll = CheckBox(context).apply {
            text = "Mostrar todos os pacotes instalados (incl. sistema / BYD)"
            setTextColor(Color.parseColor("#A9ABB2"))
            textSize = 12f
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        container.addView(cbAll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })

        val tvCount = TextView(context).apply {
            setTextColor(Color.parseColor("#A9ABB2"))
            textSize = 11f
            setPadding(dp(2), dp(2), dp(2), dp(6))
        }
        container.addView(tvCount)

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = filteredList.size
            override fun getItem(position: Int): InstalledAppEntry = filteredList[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val entry = filteredList[position]
                val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    val iv = ImageView(context).apply {
                        tag = "icon"
                        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(12) }
                    }
                    val texts = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        addView(TextView(context).apply {
                            tag = "label"
                            setTextColor(Color.parseColor("#E1E2E9"))
                            textSize = 13.5f
                            setTypeface(typeface, Typeface.BOLD)
                            maxLines = 1
                        })
                        addView(TextView(context).apply {
                            tag = "pkg"
                            setTextColor(Color.parseColor("#A9ABB2"))
                            textSize = 11f
                            maxLines = 1
                        })
                    }
                    val badge = TextView(context).apply {
                        tag = "badge"
                        textSize = 10f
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
                        badge.setTextColor(Color.parseColor("#F59E0B"))
                        badge.background = GradientDrawable().apply {
                            setColor(Color.parseColor("#2A2112"))
                            cornerRadius = dp(8).toFloat()
                        }
                    }
                    entry.isSystemApp -> {
                        badge.visibility = View.VISIBLE
                        badge.text = "Sistema"
                        badge.setTextColor(Color.parseColor("#A9ABB2"))
                        badge.background = GradientDrawable().apply {
                            setColor(Color.parseColor("#272A30"))
                            cornerRadius = dp(8).toFloat()
                        }
                    }
                    else -> badge.visibility = View.GONE
                }
                return row
            }
        }

        val listView = ListView(context).apply {
            this.adapter = adapter
            dividerHeight = dp(1)
            setOnItemClickListener { _, _, position, _ ->
                val picked = filteredList.getOrNull(position) ?: return@setOnItemClickListener
                dialog.dismiss()
                onSelected(picked.packageName)
            }
        }
        container.addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(320)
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

        val builder = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(container)
            .setNegativeButton("Cancelar", null)

        if (allowManualPackage) {
            builder.setNeutralButton("Digitar pacote") { _, _ ->
                val input = EditText(context).apply {
                    hint = "ex: com.netflix.mediaclient"
                    setTextColor(Color.parseColor("#E1E2E9"))
                    setHintTextColor(Color.parseColor("#75777D"))
                    setSingleLine()
                }
                AlertDialog.Builder(context)
                    .setTitle("Pacote manual")
                    .setView(input)
                    .setPositiveButton("Usar") { _, _ ->
                        val pkg = input.text.toString().trim()
                        if (pkg.isNotBlank()) onSelected(pkg)
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
        }

        dialog = builder.create()
        dialog.show()
    }
}
