package app.fickserver.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.getSystemService
import app.fickserver.R
import app.fickserver.app
import app.fickserver.engine.ServerType
import app.fickserver.ui.MainActivity
import app.fickserver.ui.info
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Förgrundstjänsten som visar notisen och håller telefonen vaken så länge någon server är igång. */
class HostService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val servers = app.servers
        val resume = if (intent == null) app.settings.active.filterNot { it.needsScreen }.toSet() else emptySet()
        goForeground(servers.active + resume)
        if (intent?.action == STOP_ALL) servers.stopAll()
        // Android har startat om tjänsten efter att appen stängts. Kamera, ljud och skärm får inte startas från bakgrunden.
        resume.forEach { servers.start(it, resume = true) }

        if (watcher == null) {
            watcher = scope.launch {
                servers.states.map { servers.active }.distinctUntilChanged().collect { active ->
                    app.settings.active = active
                    if (active.isEmpty()) stopSelf(lastStartId) else goForeground(active)
                }
            }
        } else if (servers.active.isEmpty()) {
            stopSelf(startId)
        }
        return START_STICKY
    }

    private fun goForeground(active: Set<ServerType>) {
        holdLocks()
        val notification = notification(active)
        var types = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val base = types
        if (Build.VERSION.SDK_INT >= 30) {
            if (ServerType.CAMERA in active) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (ServerType.SOUND in active) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (Build.VERSION.SDK_INT >= 29 && ServerType.SCREEN in active) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        try {
            ServiceCompat.startForeground(this, NOTIFICATION, notification, types)
            app.servers.foreground.value = active
        } catch (e: SecurityException) {
            Log.w("Fickserver", "Tillåtelse saknas för kamera, mikrofon eller skärm", e)
            ServiceCompat.startForeground(this, NOTIFICATION, notification, base)
            app.servers.foreground.value = active.filterNot { it.needsScreen }.toSet()
        }
    }

    private fun notification(active: Set<ServerType>): android.app.Notification {
        val channel = NotificationChannel(CHANNEL, "Servrar som är igång", NotificationManager.IMPORTANCE_LOW)
        getSystemService<NotificationManager>()!!.createNotificationChannel(channel)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, HostService::class.java).setAction(STOP_ALL), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (active.size == 1) "En server är igång" else "${active.size} servrar är igång")
            .setContentText(active.sorted().joinToString(", ") { it.info.name })
            .setContentIntent(open)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, if (active.size == 1) "Stoppa" else "Stoppa alla", stop)
            .build()
    }

    /** Utan låsen somnar processorn och wifi när skärmen släcks, och då slutar servrarna svara. */
    private fun holdLocks() {
        if (wakeLock != null) return
        wakeLock = getSystemService<PowerManager>()!!
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fickserver:server").apply { acquire() }
        @Suppress("DEPRECATION")
        wifiLock = getSystemService<WifiManager>()
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "fickserver:wifi")?.apply { acquire() }
    }

    override fun onDestroy() {
        scope.cancel()
        app.servers.foreground.value = emptySet()
        wakeLock?.release()
        wifiLock?.release()
    }

    private companion object {
        const val STOP_ALL = "app.fickserver.STOP_ALL"
        const val CHANNEL = "servrar"
        const val NOTIFICATION = 1
    }
}
