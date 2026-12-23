package app.fickserver.service

import android.annotation.SuppressLint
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
import app.fickserver.engine.PublicMethod
import app.fickserver.engine.RunningServer
import app.fickserver.engine.ServerConfig
import app.fickserver.engine.ServerEnv
import app.fickserver.engine.ServerType
import app.fickserver.engine.Storage
import app.fickserver.engine.freeName
import app.fickserver.engine.safeFileName
import app.fickserver.engine.startServer
import app.fickserver.engine.write
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

sealed interface ServerState {
    data object Off : ServerState
    data object Starting : ServerState
    data object Running : ServerState
    data class Failed(val message: String) : ServerState

    val active get() = this is Starting || this is Running
}

/** Startar och stoppar servrar. [HostService] håller appen vid liv så länge någon är igång. */
class ServerManager(private val context: Context, private val settings: Settings, private val publicAccess: PublicAccess) {
    // Ett oväntat fel i en server får inte stänga hela appen.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Oväntat fel", e) })
    private val locks = ServerType.entries.associateWith { Mutex() }
    private val instances = ConcurrentHashMap<ServerType, RunningServer>()
    private val sources = ConcurrentHashMap<ServerType, PhoneSource>()
    private var screenConsent: Intent? = null

    /** Servrar som tjänsten just nu håller i förgrunden. Kamera, mikrofon och skärm får inte öppnas innan dess. */
    val foreground = MutableStateFlow<Set<ServerType>>(emptySet())

    private val logs = ServerType.entries.associateWith { ActivityLog() }

    private val state = MutableStateFlow(ServerType.entries.associateWith<ServerType, ServerState> { ServerState.Off })
    val states = state.asStateFlow()

    fun log(type: ServerType) = logs.getValue(type)

    val active get() = states.value.filterValues { it.active }.keys

    /** [resume] är sant när telefonen eller Android startar servern igen, och då återupptas även internetlänken. */
    fun start(type: ServerType, resume: Boolean = false) {
        if (states.value.getValue(type).active) return
        // Något som startas för hand ska aldrig hamna på internet av misstag.
        if (!resume) settings.update(type) { it.copy(publicBy = null) }
        set(type, ServerState.Starting)
        try {
            ContextCompat.startForegroundService(context, Intent(context, HostService::class.java))
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Tjänsten fick inte starta", e)
            return set(type, ServerState.Failed("Android tillät inte att servern startades i bakgrunden. Öppna appen och försök igen."))
        }
        sync(type)
    }

    /** Skärmdelning kräver ett nytt ja från användaren varje gång. */
    fun startScreen(consent: Intent) {
        screenConsent = consent
        start(ServerType.SCREEN)
    }

    fun stop(type: ServerType) {
        settings.update(type) { it.copy(publicBy = null) }
        set(type, ServerState.Off)
        sync(type)
    }

    fun stopAll() = active.forEach(::stop)

    /** Sparar en ändrad inställning. En server som är igång startas om så att ändringen gäller direkt. */
    fun configure(type: ServerType, change: (ServerConfig) -> ServerConfig) {
        val before = settings.config(type)
        settings.update(type, change)
        if (!states.value.getValue(type).active) return
        val sameServer = settings.config(type).copy(autoStart = before.autoStart, publicBy = before.publicBy) == before
        sync(type, restart = !sameServer)
    }

    /** Gör servern nåbar från internet, eller kopplar bort den om [method] är null. */
    fun publish(type: ServerType, method: PublicMethod?) = configure(type) {
        val weak = it.password?.let(Settings::isStrong)?.not() ?: !type.mayBeOpen
        it.copy(publicBy = method, password = if (method != null && weak) Settings.newStrongCode() else it.password)
    }

    fun retryPublish(type: ServerType) = publicAccess.update(type, settings.config(type), retry = true)

    /** Får verkligheten att stämma med önskat läge. Ordningen på snabba tryck spelar därför ingen roll. */
    private fun sync(type: ServerType, restart: Boolean = false) = scope.launch {
        locks.getValue(type).withLock {
            val wanted = states.value.getValue(type).active
            // Ett ja till skärmdelning gäller en gång, så den källan måste överleva en omstart av servern.
            if (!wanted || restart) close(type, keepSource = wanted && type == ServerType.SCREEN)
            if (wanted && instances[type] == null) open(type)
            // Användaren kan ha tryckt på stopp under starten. Då ligger redan en ny avstämning på kö.
            state.update { if (instances[type] != null && it.getValue(type).active) it + (type to ServerState.Running) else it }
            publicAccess.update(type, settings.config(type).takeIf { instances[type] != null })
        }
    }

    init {
        scope.launch {
            // Vaktar bara medan något är igång.
            states.map { it.values.any(ServerState::active) }.distinctUntilChanged().collectLatest { if (it) guard() }
        }
    }

    /** Startar om servrar som står som igång men har slutat svara. */
    private suspend fun guard() {
        val silent = HashMap<ServerType, Int>()
        while (true) {
            delay(30_000)
            for (type in instances.keys) {
                val port = settings.config(type).port
                if (states.value.getValue(type) != ServerState.Running || answers(port)) {
                    silent.remove(type)
                    continue
                }
                // En gång kan vara en tillfällighet, till exempel att telefonen är mycket upptagen.
                if (silent.merge(type, 1, Int::plus)!! < 2) continue
                silent.remove(type)
                log(type).add("Fickserver", "startade om servern för att den slutat svara")
                sync(type, restart = true)
            }
        }
    }

    private fun answers(port: Int) = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 5_000) }
        true
    } catch (_: IOException) {
        false
    }

    private suspend fun open(type: ServerType) {
        val config = settings.config(type)
        try {
            val storage = if (type.usesFolder) storage(type) else null
            if (storage != null && storage.stat("") == null) throw IOException("Mappen saknas")
            if (type.needsScreen) withTimeout(10_000) { foreground.first { type in it } }
            val source = sources[type] ?: openSource(type, config)?.also { sources[type] = it }
            val thumbnails = if (type == ServerType.MEDIA || type == ServerType.FILES) thumbnails(type, storage!!) else null
            instances[type] = startServer(
                ServerEnv(
                    type, config, log(type), settings.secret, storage, context.filesDir, source,
                    thumbnail = { thumbnails?.get(it) },
                    status = { phoneStatus(context) },
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "${type.id} kunde inte starta", e)
            sources.remove(type)?.close()
            state.update { if (it.getValue(type).active) it + (type to ServerState.Failed(explain(e))) else it }
        }
    }

    @SuppressLint("MissingPermission") // Gränssnittet frågar innan servern startas, och ett nej blir ett vanligt fel här.
    private suspend fun openSource(type: ServerType, config: ServerConfig): PhoneSource? = when (type) {
        ServerType.CAMERA -> CameraSource(context).also { it.openOrClose { open(config.frontCamera, config.highQuality) } }
        ServerType.SOUND -> MicrophoneSource().also { it.openOrClose { open() } }
        ServerType.SCREEN -> {
            val consent = screenConsent ?: throw SecurityException("Skärmdelning är inte godkänd")
            screenConsent = null
            ScreenSource(context, consent) { stop(ServerType.SCREEN) }.also { it.openOrClose { open() } }
        }
        else -> null
    }

    private suspend fun <T : PhoneSource> T.openOrClose(open: suspend T.() -> Unit) = try {
        open()
    } catch (e: Exception) {
        close()
        throw e
    }

    private suspend fun close(type: ServerType, keepSource: Boolean = false) {
        try {
            instances.remove(type)?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "${type.id} stoppades inte rent", e)
        }
        if (!keepSource) sources.remove(type)?.close()
    }

    private fun set(type: ServerType, new: ServerState) = state.update { it + (type to new) }

    private fun explain(e: Exception) = when (e) {
        is PortInUseException -> "Port ${e.port} används redan av något annat. Välj en annan port under Inställningar."
        is NoCameraException -> "Telefonen har ingen kamera som går att använda."
        is TimeoutCancellationException -> "Android lät inte appen använda kameran, mikrofonen eller skärmen. Öppna appen och försök igen."
        is SecurityException -> "Appen saknar tillåtelse. Kontrollera appens behörigheter i telefonens inställningar."
        is IOException -> "Mappen går inte att nå. Välj den igen under Inställningar."
        else -> "Servern kunde inte starta. ${e.message.orEmpty()}".trim()
    }

    /** Appens egen mapp för den här sortens server. Syns när telefonen kopplas till en dator med kabel. */
    fun ownFolder(type: ServerType): File {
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
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Tom fil")
                input.use { storage.write(target) { out -> it.copyTo(out, 64 * 1024) } }
                true
            } catch (e: Exception) {
                // Appen som filen kommer från kan svara med nästan vilket fel som helst.
                if (e !is IOException && e !is RuntimeException || e is CancellationException) throw e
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
