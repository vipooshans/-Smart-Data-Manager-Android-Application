package lk.smartdata.manager

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import lk.smartdata.manager.monitor.MonitorService
import lk.smartdata.manager.ui.Access
import lk.smartdata.manager.ui.SmartDataNavigation
import lk.smartdata.manager.ui.SmartDataTheme

class MainActivity : ComponentActivity() {
    private var access by mutableStateOf<Access?>(null)
    private var knownLocation: Boolean? = null

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        // Android stops showing the dialog after two refusals; settings are then the only way.
        if (result.isNotEmpty() && result.values.none { it }) openAppSettings()
        refreshAccess()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { SmartDataTheme { access?.let { SmartDataNavigation(it) } } }
    }

    override fun onStart() {
        super.onStart()
        (application as SmartDataApp).isVisible = true
        lifecycleScope.launch {
            // Restarting while visible lets the service regain access to Wi-Fi names.
            if (container.repository.monitoringEnabled.first()) MonitorService.start(this@MainActivity)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAccess()
    }

    override fun onStop() {
        (application as SmartDataApp).isVisible = false
        super.onStop()
    }

    private fun has(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun refreshAccess() {
        val location = has(Manifest.permission.ACCESS_FINE_LOCATION)
        val changed = knownLocation != null && knownLocation != location
        knownLocation = location
        lifecycleScope.launch {
            if (changed && container.repository.monitoringEnabled.first()) {
                MonitorService.start(this@MainActivity)
                container.watcher.restart()
            }
        }
        access = Access(
            location = location,
            backgroundLocation = has(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            notifications = container.notifier.canPost(),
            usage = container.usageTracker.hasUsageAccess(),
            batteryUnrestricted = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
            requestLocation = {
                permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            },
            requestBackgroundLocation = {
                // Android requires the foreground permission first.
                permissions.launch(
                    if (location) arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                )
            },
            requestNotifications = {
                if (Build.VERSION.SDK_INT >= 33) permissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) else openAppSettings()
            },
            openUsageAccess = { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) },
            openBattery = { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) },
        )
    }

    private fun openAppSettings() =
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
}
