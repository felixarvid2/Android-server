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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
        val programs = app.programs
        val resume = if (intent == null) app.settings.active.filterNot { it.needsScreen }.toSet() else emptySet()
        val resumePrograms = if (intent == null) app.settings.activePrograms else emptySet()
        try {
            goForeground(servers.active + resume, programs.active + resumePrograms)
        } catch (e: IllegalStateException) {
            // Från Android 12 kan systemet neka en omstart i bakgrunden. Då får servrarna vänta tills appen öppnas.
            Log.w("Fickserver", "Tjänsten fick inte visa sin notis", e)
            servers.stopAll()
            programs.stopAll()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == STOP_ALL) {
            servers.stopAll()
            programs.stopAll()
        }
        // Android har startat om tjänsten efter att appen stängts. Kamera, ljud och skärm får inte startas från bakgrunden.
        resume.forEach { servers.start(it, resume = true, keepTime = true) }
        resumePrograms.forEach { programs.start(it, resume = true) }

        if (watcher == null) {
            scope.launch(Dispatchers.Default) { watchForAlerts() }
            watcher = scope.launch {
                combine(servers.states, programs.states) { _, _ -> servers.active to programs.active }.distinctUntilChanged().collect { (active, activePrograms) ->
                    app.settings.active = active
                    app.settings.activePrograms = programs.started
                    app.settings.rememberLast(active, programs.started)
                    if (active.isEmpty() && activePrograms.isEmpty()) stopSelf(lastStartId) else goForeground(active, activePrograms)
                }
            }
        } else if (servers.active.isEmpty() && programs.active.isEmpty()) {
            stopSelf(startId)
        }
        return START_STICKY
    }

    private fun goForeground(active: Set<ServerType>, programs: Set<String>) {
        holdLocks()
        val notification = notification(active, programs)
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

    private fun notification(active: Set<ServerType>, programs: Set<String>): android.app.Notification {
        val names = active.sorted().map { it.info.name } + programs.mapNotNull { app.settings.program(it)?.name }
        val channel = NotificationChannel(CHANNEL, "Servrar som är igång", NotificationManager.IMPORTANCE_LOW)
        getSystemService<NotificationManager>()!!.createNotificationChannel(channel)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, HostService::class.java).setAction(STOP_ALL), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF4A6E9F.toInt())
            .setContentTitle(if (names.size == 1) "En server är igång" else "${names.size} servrar är igång")
            .setContentText(names.joinToString(", "))
            .setContentIntent(open)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, if (names.size == 1) "Stoppa" else "Stoppa alla", stop)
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
