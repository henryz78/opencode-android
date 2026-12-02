package ai.opencode.feature.system.localserver

import ai.opencode.core.log.AppLog
import ai.opencode.feature.system.R
import ai.opencode.feature.system.notifications.SystemNotificationChannels
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Keeps the process in the foreground while the on-device server installs or runs, with an
 * ongoing notification that stops it. Stops itself once there's nothing to keep alive. Declared
 * only in debug builds (`src/debug/AndroidManifest.xml`), the ones that ship PRoot.
 */
class LocalServerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val runtime = LocalServerClient.runtime
        startForeground(NOTIFICATION_ID, notification(runtime.status.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (intent?.action == ACTION_STOP) runtime.stop()
        if (!observing) {
            observing = true
            scope.launch {
                runtime.status.collectLatest { status ->
                    if (status.isBusy) {
                        holdLocks()
                        getSystemService(android.app.NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(status))
                    } else {
                        releaseLocks()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    /** Keeps the CPU, and Wi-Fi for the model's requests, awake with the screen off while the server works. */
    private fun holdLocks() {
        if (wakeLock?.isHeld != true) {
            wakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenCode:LocalServer")
                ?.apply { setReferenceCounted(false); acquire() }
        }
        if (wifiLock?.isHeld != true) {
            wifiLock = getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "OpenCode:LocalServer")
                ?.apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLocks() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        wifiLock?.takeIf { it.isHeld }?.release()
        wifiLock = null
    }

    private fun notification(status: LocalServerStatus): Notification {
        SystemNotificationChannels.ensure(this)
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val open = launch?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val stop = PendingIntent.getService(
            this, 1, Intent(this, LocalServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = when (status) {
            is LocalServerStatus.Installing -> getString(R.string.system_local_server_notification_installing)
            LocalServerStatus.Starting -> getString(R.string.system_local_server_notification_starting)
            is LocalServerStatus.Running -> getString(R.string.system_local_server_notification_running, status.server.host)
            is LocalServerStatus.BackingUp -> getString(R.string.system_local_server_notification_backup)
            else -> getString(R.string.system_local_server_notification_starting)
        }
        val builder = Notification.Builder(this, SystemNotificationChannels.LOCAL_SERVER)
            .setSmallIcon(R.drawable.ic_opencode_mark)
            .setContentTitle(getString(R.string.system_local_server_notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, getString(R.string.system_local_server_notification_stop), stop).build())
        open?.let(builder::setContentIntent)
        if (status is LocalServerStatus.Installing) {
            val fraction = status.fraction
            builder.setProgress(100, ((fraction ?: 0f) * 100).toInt().coerceIn(0, 100), fraction == null)
        }
        return builder.build()
    }

    companion object {
        private const val NOTIFICATION_ID = 0x10C5
        private const val ACTION_STOP = "ai.opencode.localserver.STOP"

        /** Starts the service; it stays only while the runtime has work. */
        fun keepAlive(context: Context) {
            val component = ComponentName(context, LocalServerService::class.java)
            val declared = try {
                context.packageManager.getServiceInfo(component, 0)
                true
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                false
            }
            if (!declared) return
            try {
                context.startForegroundService(Intent().setComponent(component))
            } catch (error: IllegalStateException) {
                AppLog.app.error("Couldn’t start the local server service: ${error.javaClass.simpleName}")
            }
        }
    }
}
