package lk.smartdata.manager.monitor

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import lk.smartdata.manager.SmartDataApp
import lk.smartdata.manager.container
import lk.smartdata.manager.ui.formatBytes
import java.util.concurrent.TimeUnit

/** Keeps network callbacks alive. All decisions happen in [Coordinator]. */
class MonitorService : LifecycleService() {
    private var collecting = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val notifier = container.notifier
        ServiceCompat.startForeground(
            this, Notifier.ONGOING_ID, notifier.ongoing("Smart Data Manager", "Monitoring connections"), serviceType(),
        )
        if (!collecting) {
            collecting = true
            container.watcher.start()
            observe()
        }
        return START_STICKY
    }

    /** The location type lets Wi-Fi names stay readable when the app is closed; it needs the permission first. */
    private fun serviceType(): Int {
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val mayUse = fine && ((application as SmartDataApp).isVisible || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        val location = if (mayUse) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        val special = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        return location or special
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    @OptIn(FlowPreview::class)
    private fun observe() {
        val coordinator = container.coordinator
        lifecycleScope.launch(Dispatchers.Default) {
            // Signal strength changes constantly and must not trigger a cycle.
            container.watcher.snapshot
                .map { listOf(it.ready, it.defaultIsWifi, it.defaultIsCell, it.wifi?.copy(rssi = null), it.cell) }
                .distinctUntilChanged()
                .debounce(1_500)
                .collect { coordinator.cycle() }
        }
        lifecycleScope.launch(Dispatchers.Default) {
            while (true) {
                val state = coordinator.state.value
                val toChange = state.nextChange?.at?.toInstant()?.toEpochMilli()?.minus(System.currentTimeMillis())?.plus(1_000)
                val wait = if (state.pendingTarget != null) 15_000L else 60_000L
                delay(if (toChange != null && toChange > 0) minOf(wait, toChange) else wait)
                coordinator.cycle()
            }
        }
        lifecycleScope.launch {
            coordinator.state.collect { state ->
                if (state.updatedAt == null) return@collect
                val config = container.repository.config.first()
                val title = state.active?.let { config.connection(it).name }
                    ?: if (state.unrecognisedWifi) "Unrecognised Wi-Fi" else "No connection"
                val left = state.active?.let { state.connections[it]?.remainingBytes }
                container.notifier.updateOngoing(title, left?.let { "${formatBytes(it)} left" } ?: "No limit applies now")
                BoundaryAlarm.schedule(this@MonitorService, state.nextChange?.at?.toInstant()?.toEpochMilli())
            }
        }
    }

    override fun onDestroy() {
        container.watcher.stop()
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, MonitorService::class.java))
            } catch (e: IllegalStateException) {
                // Android 12+ may refuse a start from the background. CheckWorker still covers the basics.
                Log.w("MonitorService", "Start refused: ${e.message}")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }
}

private suspend fun Context.cycleInBackground() {
    val container = container
    container.watcher.start()
    withTimeoutOrNull(5_000) { container.watcher.snapshot.first { it.ready } }
    container.coordinator.cycle()
}

/** Safety net: runs in Doze maintenance windows and revives the service if the system killed it. */
class CheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!applicationContext.container.repository.monitoringEnabled.first()) return Result.success()
        MonitorService.start(applicationContext)
        applicationContext.cycleInBackground()
        return Result.success()
    }

    companion object {
        private const val NAME = "connection-check"

        fun schedule(context: Context, intervalSec: Int) {
            // 15 minutes is WorkManager's minimum period.
            val minutes = (intervalSec / 60L).coerceAtLeast(15)
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                NAME, ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<CheckWorker>(minutes, TimeUnit.MINUTES).build(),
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(NAME)
        }
    }
}

/** Wakes the phone near 12 AM / 8 AM. Inexact on purpose: it needs no special permission. */
object BoundaryAlarm {
    fun schedule(context: Context, at: Long?) {
        val intent = PendingIntent.getBroadcast(
            context, 0, Intent(context, SystemEventReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val alarms = context.getSystemService(AlarmManager::class.java)
        if (at == null) alarms.cancel(intent) else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at + 1_000, intent)
    }
}

/** Handles boot, app update and the schedule alarm. */
class SystemEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val result = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                if (app.container.repository.monitoringEnabled.first()) {
                    MonitorService.start(app)
                    withTimeoutOrNull(8_000) { app.cycleInBackground() }
                }
            } finally {
                result.finish()
            }
        }
    }
}
