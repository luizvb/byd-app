package br.com.songplus.companion.extras

import android.content.Context
import android.content.Intent

data class ProjectionAppInfo(
    val name: String,
    val packageName: String,
    val installed: Boolean
)

/**
 * Detects and launches installed CarPlay / Android Auto receivers (DiPlay, DiAuto, CarLink, BYD native).
 */
class CarProjectionHelper(private val context: Context) {

    private val candidates = listOf(
        "DiPlay (CarPlay)" to "com.shihabal3amri.diplay",
        "DiAuto (Android Auto)" to "com.andrerinas.headunitrevived",
        "DiAuto (Android Auto · legado)" to "com.shihabal3amri.diauto",
        "CarLink (CarPlay + AA)" to "com.fenyx.carlink",
        "BYD CarPlay / Auto" to "com.byd.carlink"
    )

    fun detectApps(): List<ProjectionAppInfo> {
        val pm = context.packageManager
        return candidates.map { (name, pkg) ->
            val installed = runCatching { pm.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
            ProjectionAppInfo(name, pkg, installed)
        }
    }

    fun launch(packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
