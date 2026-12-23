package app.fickserver.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.fickserver.R
import app.fickserver.app
import app.fickserver.engine.Activity
import app.fickserver.engine.ServerType
import app.fickserver.ui.MainActivity
import app.fickserver.ui.info
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private const val CHANNEL = "handelser"
private const val QUIET = 60_000L

/** Säger till när något händer i de servrar där det är påslaget. Körs så länge någon server är igång. */
suspend fun Context.watchForAlerts() = coroutineScope {
    ServerType.entries.forEach { type ->
        launch {
            val activity = app.servers.log(type).activity
            var before = activity.value
            var lastSound = 0L
            activity.collect { now ->
                val news = newsIn(before, now)
                before = now
                if (news == null || !app.settings.config(type).notify) return@collect
                val time = SystemClock.elapsedRealtime()
                // Hämtar någon hundra filer ska telefonen inte plinga hundra gånger.
                val quiet = lastSound != 0L && time - lastSound < QUIET
                if (!quiet) lastSound = time
                alert(type, news, quiet)
                // Android slutar visa notiser från en app som uppdaterar dem för ofta. Bara det senaste behövs.
                delay(1_500)
            }
        }
    }
}

/** Det som har hänt sedan sist, eller null om det inte är något att berätta. Telefonens egna besök räknas inte. */
internal fun newsIn(before: Activity, now: Activity): String? {
    val line = now.lines.firstOrNull()
    if (line != null && line !== before.lines.firstOrNull() && line.client != PHONE) return "${line.client} ${line.text}"
    val visitor = (now.clients - before.clients).firstOrNull { it != PHONE } ?: return null
    return "Ny besökare: $visitor"
}

private const val PHONE = "127.0.0.1"

@SuppressLint("MissingPermission")
private fun Context.alert(type: ServerType, text: String, quiet: Boolean) {
    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    val manager = NotificationManagerCompat.from(this)
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "När något händer", NotificationManager.IMPORTANCE_DEFAULT))
    val open = Intent(this, MainActivity::class.java).putExtra(MainActivity.SHOW, type.id).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
    manager.notify(
        type.id, 2,
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF4A6E9F.toInt())
            .setContentTitle(type.info.name)
            .setContentText(text)
            .setContentIntent(PendingIntent.getActivity(this, 100 + type.ordinal, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .setOnlyAlertOnce(quiet)
            .build(),
    )
}
