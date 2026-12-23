package br.com.songplus.companion.extras

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot

data class ClusterInfo(
    val hasSecondaryDisplay: Boolean,
    val displayIds: List<Int>,
    val summary: String
)

/**
 * Detects secondary instrument-cluster displays on DiLink 3.0.
 * Note: some Brazilian Song Plus DM-i 13.1.32 units are single-OS and do not expose a secondary cluster display.
 */
class ClusterProjectionManager(
    private val context: Context,
    private val adb: LocalAdbClient,
    private val prefs: AppPrefs
) {
    fun detectLocalDisplays(): ClusterInfo {
        val dm = runCatching { context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager }.getOrNull()
        val displays = dm?.displays.orEmpty()
        val secondary = displays.filter { it.displayId != Display.DEFAULT_DISPLAY }
        return if (secondary.isNotEmpty()) {
            ClusterInfo(
                hasSecondaryDisplay = true,
                displayIds = secondary.map { it.displayId },
                summary = "Cluster secundário detectado (IDs: ${secondary.joinToString { it.displayId.toString() }})"
            )
        } else {
            ClusterInfo(
                hasSecondaryDisplay = false,
                displayIds = emptyList(),
                summary = "Apenas 1 display detectado (unidade possivelmente single-OS, comum no Song Plus DM-i Brasil 13.1.32)."
            )
        }
    }

    suspend fun detectClusterViaAdb(): ClusterInfo {
        val res = adb.shell("dumpsys display | grep -iE 'DisplayDeviceInfo|displayId|mDisplayInfo'", prefs.adbHost, prefs.adbPort)
        // Ignore VIRTUAL third-party displays (e.g., YoldasCubuk virtual bar on displayId 23)
        val nonVirtualLines = res.output.lineSequence()
            .filterNot { it.contains("type VIRTUAL", ignoreCase = true) || it.contains("virtual:", ignoreCase = true) }
            .joinToString("\n")
        val ids = Regex("""mDisplayId=(\d+)|displayId=(\d+)""")
            .findAll(nonVirtualLines)
            .mapNotNull { (it.groupValues[1].ifBlank { it.groupValues[2] }).toIntOrNull() }
            .distinct()
            .filter { it != Display.DEFAULT_DISPLAY }
            .toList()
        return if (ids.isNotEmpty() && !res.output.contains("mViewports=[DisplayViewport{type=INTERNAL, valid=true, displayId=0")) {
            ClusterInfo(true, ids, "Cluster detectado via ADB (IDs: ${ids.joinToString()})")
        } else {
            detectLocalDisplays()
        }
    }

    suspend fun launchAppOnDisplay(packageName: String, displayId: Int): Boolean {
        val res = adb.shell(
            "am start --display $displayId -p $packageName",
            prefs.adbHost,
            prefs.adbPort
        )
        return res.isSuccess
    }
}

class ClusterTelemetryPresentation(
    context: Context,
    display: Display,
    private val snapshot: VehicleSnapshot
) : Presentation(context, display) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#070B12"))
            addView(TextView(context).apply {
                text = "BYD Song Plus DM-i · ${snapshot.socPercent}% · ${snapshot.evRangeKm} km EV"
                setTextColor(Color.parseColor("#00D4FF"))
                textSize = 26f
                gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = "Modo ${snapshot.driveMode} · ${snapshot.evHevMode} · ${"%.1f".format(snapshot.consumptionKwhPer100)} kWh/100km"
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 18f
                gravity = Gravity.CENTER
            })
        }
        setContentView(layout)
    }
}
