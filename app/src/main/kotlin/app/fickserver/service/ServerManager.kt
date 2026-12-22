package app.fickserver.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import app.fickserver.data.Settings
import app.fickserver.engine.ActivityLog
import app.fickserver.engine.FileStorage
import app.fickserver.engine.PortInUseException
import app.fickserver.engine.RunningServer
import app.fickserver.engine.ServerConfig
import app.fickserver.engine.ServerEnv
import app.fickserver.engine.ServerType
import app.fickserver.engine.Storage
import app.fickserver.engine.freeName
import app.fickserver.engine.safeFileName
import app.fickserver.engine.startServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

sealed interface ServerState {
    data object Off : ServerState
    data object Starting : ServerState
    data object Running : ServerState
    data class Failed(val message: String) : ServerState

    val active get() = this is Starting || this is Running
}

/** Startar och stoppar servrar. [HostService] håller appen vid liv så länge någon är igång. */
class ServerManager(private val context: Context, private val settings: Settings) {
    private class Instance(val server: RunningServer, val camera: CameraSource?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val locks = ServerType.entries.associateWith { Mutex() }
    private val instances = ConcurrentHashMap<ServerType, Instance>()
    private val logs = ServerType.entries.associateWith { ActivityLog() }

    private val state = MutableStateFlow(ServerType.entries.associateWith<ServerType, ServerState> { ServerState.Off })
    val states = state.asStateFlow()

    fun log(type: ServerType) = logs.getValue(type)

    val active get() = states.value.filterValues { it.active }.keys

    fun start(type: ServerType) {
        if (states.value.getValue(type).active) return
        set(type, ServerState.Starting)
        try {
            ContextCompat.startForegroundService(context, Intent(context, HostService::class.java))
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Tjänsten fick inte starta", e)
            return set(type, ServerState.Failed("Android tillät inte att servern startades i bakgrunden. Öppna appen och försök igen."))
        }
        sync(type)
    }

    fun stop(type: ServerType) {
        set(type, ServerState.Off)
        sync(type)
    }

    fun stopAll() = active.forEach(::stop)

    /** Sparar en ändrad inställning. En server som är igång startas om så att ändringen gäller direkt. */
    fun configure(type: ServerType, change: (ServerConfig) -> ServerConfig) {
        val before = settings.config(type)
        settings.update(type, change)
        val sameServer = settings.config(type).copy(autoStart = before.autoStart) == before
        if (sameServer || !states.value.getValue(type).active) return
        sync(type, restart = true)
    }

    /** Får verkligheten att stämma med önskat läge. Ordningen på snabba tryck spelar därför ingen roll. */
    private fun sync(type: ServerType, restart: Boolean = false) = scope.launch {
        locks.getValue(type).withLock {
            val wanted = states.value.getValue(type).active
            if (!wanted || restart) close(type)
            if (wanted && instances[type] == null) open(type)
            // Användaren kan ha tryckt på stopp under starten. Då ligger redan en ny avstämning på kö.
            state.update { if (instances[type] != null && it.getValue(type).active) it + (type to ServerState.Running) else it }
        }
    }

    private suspend fun open(type: ServerType) {
        val config = settings.config(type)
        var camera: CameraSource? = null
        try {
            val storage = if (type.usesFolder) storage(type) else null
            if (storage != null && storage.stat("") == null) throw IOException("Mappen saknas")
            if (type == ServerType.CAMERA) {
                camera = CameraSource(context)
                camera.open(config.frontCamera, config.highQuality)
            }
            val thumbnails = if (type == ServerType.MEDIA) thumbnails(type, storage!!) else null
            val env = ServerEnv(
                type, config, log(type), settings.secret, storage, context.filesDir, camera,
                thumbnail = { thumbnails?.get(it) },
            )
            instances[type] = Instance(startServer(env), camera)
        } catch (e: Exception) {
            Log.w(TAG, "${type.id} kunde inte starta", e)
            camera?.close()
            state.update { if (it.getValue(type).active) it + (type to ServerState.Failed(explain(e))) else it }
        }
    }

    private suspend fun close(type: ServerType) {
        val instance = instances.remove(type) ?: return
        instance.server.stop()
        instance.camera?.close()
    }

    private fun set(type: ServerType, new: ServerState) = state.update { it + (type to new) }

    private fun explain(e: Exception) = when (e) {
        is PortInUseException -> "Port ${e.port} används redan av något annat. Välj en annan port under Inställningar."
        is NoCameraException -> "Telefonen har ingen kamera som går att använda."
        is SecurityException -> "Appen saknar tillåtelse. Kontrollera appens behörigheter i telefonens inställningar."
        is IOException -> "Mappen går inte att nå. Välj den igen under Inställningar."
        else -> "Servern kunde inte starta. ${e.message.orEmpty()}".trim()
    }

    /** Appens egen mapp för den här sortens server. Syns när telefonen kopplas till en dator med kabel. */
    private fun ownFolder(type: ServerType): File {
        val name = when (type) {
            ServerType.WEBSITE -> "Webbplats"
            ServerType.MEDIA -> "Media"
            else -> "Filer"
        }
        return File(context.getExternalFilesDir(null) ?: context.filesDir, name)
    }

    private fun storage(type: ServerType): Storage =
        settings.config(type).folder?.let { SafStorage(context, it.toUri()) } ?: FileStorage(ownFolder(type))

    private fun thumbnails(type: ServerType, storage: Storage) = Thumbnails(context, storage) { path ->
        if (storage is SafStorage) storage.uri(path) else File(ownFolder(type), path).toUri()
    }

    /** Kopierar valda filer till serverns mapp. Returnerar hur många som gick bra. */
    suspend fun addFiles(type: ServerType, files: List<Uri>): Int = withContext(Dispatchers.IO) {
        val storage = storage(type)
        files.count { uri ->
            try {
                val name = safeFileName(displayName(uri)) ?: "fil"
                // En ny version av webbplatsens index.html ska ersätta den gamla.
                val target = if (type == ServerType.WEBSITE) name else storage.freeName("", name)
                context.contentResolver.openInputStream(uri)!!.use { input -> storage.create(target).use { input.copyTo(it) } }
                true
            } catch (e: IOException) {
                Log.w(TAG, "Filen kunde inte läggas till", e)
                false
            }
        }
    }

    private fun displayName(uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "fil"

    private companion object {
        const val TAG = "Fickserver"
    }
}
