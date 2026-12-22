package app.fickserver.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.fickserver.app
import app.fickserver.engine.ServerType

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.app
        // Android tillåter inte att kamera, ljud och skärm startas utan att appen är öppen.
        ServerType.entries.filter { !it.needsScreen && app.settings.config(it).autoStart }
            .forEach { app.servers.start(it, resume = true) }
        app.settings.programs.value.filter { it.autoStart }.forEach { app.programs.start(it.id, resume = true) }
    }
}
