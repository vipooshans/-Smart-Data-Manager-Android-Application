package lk.smartdata.manager.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import lk.smartdata.core.AlertType
import lk.smartdata.manager.MainActivity
import lk.smartdata.manager.R

class Notifier(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    private enum class Channel(val id: String, val title: String, val importance: Int) {
        MONITOR("monitor", "Monitoring service", NotificationManager.IMPORTANCE_LOW),
        CONNECTION("connection", "Connection changes", NotificationManager.IMPORTANCE_DEFAULT),
        DATA("data", "Data limits", NotificationManager.IMPORTANCE_HIGH),
        ACTION("action", "Action needed", NotificationManager.IMPORTANCE_HIGH),
    }

    init {
        manager.createNotificationChannels(Channel.entries.map { NotificationChannel(it.id, it.title, it.importance) })
    }

    fun canPost() = manager.areNotificationsEnabled() && (
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        )

    fun alert(type: AlertType, title: String, text: String): Boolean {
        if (!canPost()) return false
        val channel = when (type) {
            AlertType.DATA_WARNING, AlertType.DATA_EXHAUSTED -> Channel.DATA
            AlertType.ACTION_NEEDED -> Channel.ACTION
            else -> Channel.CONNECTION
        }
        // Tapping "action needed" opens Android's own internet panel, where the user can switch by hand.
        val intent = if (type == AlertType.ACTION_NEEDED) internetPanel() else openApp()
        val notification = NotificationCompat.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(intent)
            .setAutoCancel(true)
            .build()
        manager.notify(ALERT_BASE_ID + type.ordinal, notification)
        return true
    }

    fun ongoing(title: String, text: String): Notification =
        NotificationCompat.Builder(context, Channel.MONITOR.id)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()

    fun updateOngoing(title: String, text: String) {
        if (canPost()) manager.notify(ONGOING_ID, ongoing(title, text))
    }

    private fun openApp() = pending(0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
    private fun internetPanel() = pending(1, Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    private fun pending(code: Int, intent: Intent) =
        PendingIntent.getActivity(context, code, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    companion object {
        const val ONGOING_ID = 1
        private const val ALERT_BASE_ID = 100
    }
}
