package app.fickserver.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.fickserver.app
import app.fickserver.engine.ServerType
import app.fickserver.ui.MainActivity
import app.fickserver.ui.info
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Snabbknappen i telefonens panel. Slår på det som var igång senast, eller av allt. */
class ServerTile : TileService() {
    private val scope: CoroutineScope = MainScope()
    private var watcher: Job? = null

    /** Det som startas. Kamera, ljud och skärm kräver att appen är öppen. */
    private fun next(): Set<ServerType> = app.settings.last.filterNot { it.needsScreen }.toSet()
        .ifEmpty { if (app.settings.lastPrograms.isEmpty()) setOf(ServerType.FILES) else emptySet() }

    override fun onStartListening() {
        watcher?.cancel()
        watcher = scope.launch {
            combine(app.servers.states, app.programs.states) { _, _ -> app.servers.active.size + app.programs.active.size }.collect(::show)
        }
    }

    override fun onStopListening() {
        watcher?.cancel()
    }

    private fun show(running: Int) {
        val tile = qsTile ?: return
        tile.state = if (running > 0) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = when (running) {
            0 -> (next().map { it.info.name } + app.settings.lastPrograms.mapNotNull { app.settings.program(it)?.name }).let { it.singleOrNull() ?: "${it.size} servrar" }
            1 -> "1 igång"
            else -> "$running igång"
        }
        tile.updateTile()
    }

    override fun onClick() {
        if (app.servers.active.isNotEmpty() || app.programs.active.isNotEmpty()) {
            app.servers.stopAll()
            app.programs.stopAll()
        } else unlockAndRun {
            // Den som har hittat telefonen ska inte kunna dela ut filerna i den.
            val servers = next()
            val programs = app.settings.lastPrograms
            servers.forEach { app.servers.start(it) }
            programs.forEach { app.programs.start(it) }
            if (servers.any { app.servers.states.value.getValue(it) is ServerState.Failed }) openApp()
        }
    }

    /** Android kan säga nej till att starta i bakgrunden, och då får appen visa varför. */
    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated") // Den nya varianten finns först i Android 14.
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 2, intent, PendingIntent.FLAG_IMMUTABLE))
        else startActivityAndCollapse(intent)
    }

    override fun onDestroy() {
        watcher?.cancel()
    }
}
