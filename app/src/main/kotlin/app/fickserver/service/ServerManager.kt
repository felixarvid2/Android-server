package app.fickserver.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import app.fickserver.data.Settings
import app.fickserver.engine.ActivityLog
import app.fickserver.engine.FileStorage
import app.fickserver.engine.MotionLog
import app.fickserver.engine.PortInUseException
import app.fickserver.engine.PublicMethod
import app.fickserver.engine.RunningServer
import app.fickserver.engine.ServerConfig
import app.fickserver.engine.ServerEnv
import app.fickserver.engine.ServerType
import app.fickserver.engine.addNote
import app.fickserver.engine.Storage
import app.fickserver.engine.Trash
import app.fickserver.engine.dropOldPartials
import app.fickserver.engine.safeFileName
import app.fickserver.engine.startServer
import app.fickserver.engine.unzip
import app.fickserver.engine.write
import app.fickserver.engine.writeNew
import app.fickserver.ui.Incoming
import app.fickserver.ui.info
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    private val discovery = Discovery(context)
    private val multicast = context.getSystemService<WifiManager>()?.createMulticastLock("fickserver:tv")?.apply { setReferenceCounted(false) }
    private val timers = ConcurrentHashMap<ServerType, Job>()
    private var remote: RemoteControl? = null
    private var screenConsent: Intent? = null

    /** När servrar stängs av automatiskt, i millisekunder. */
    private val stops = MutableStateFlow<Map<ServerType, Long>>(emptyMap())
    val stopTimes = stops.asStateFlow()

    private val motionLog by lazy { MotionLog(File(context.filesDir, "rorelse")) }

    /** Servrar som tjänsten just nu håller i förgrunden. Kamera, mikrofon och skärm får inte öppnas innan dess. */
    val foreground = MutableStateFlow<Set<ServerType>>(emptySet())

    private val logs = ServerType.entries.associateWith { ActivityLog() }

    private val state = MutableStateFlow(ServerType.entries.associateWith<ServerType, ServerState> { ServerState.Off })
    val states = state.asStateFlow()

    fun log(type: ServerType) = logs.getValue(type)

    val active get() = states.value.filterValues { it.active }.keys

    /**
     * [resume] är sant när telefonen eller Android startar servern igen, och då återupptas även internetlänken.
     * Med [keepTime] fortsätter tiden till den automatiska avstängningen att räknas från förra starten.
     */
    fun start(type: ServerType, resume: Boolean = false, keepTime: Boolean = false) {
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
        setTimer(type, keepTime)
        sync(type)
    }

    /** Stänger av servern när tiden är ute. Räknas från att den startades, eller från att tiden ändrades. */
    private fun setTimer(type: ServerType, keep: Boolean = false) {
        timers.remove(type)?.cancel()
        val minutes = settings.config(type).stopAfter?.takeIf { states.value.getValue(type).active }
        if (minutes == null) {
            settings.setStopTime(type, null)
            return stops.update { it - type }
        }
        val now = System.currentTimeMillis()
        // Har klockan ställts om kan den sparade tiden ligga orimligt långt bort.
        val end = settings.stopTime(type)?.takeIf { keep && it <= now + minutes * 60_000L } ?: (now + minutes * 60_000L)
        settings.setStopTime(type, end)
        stops.update { it + (type to end) }
        timers[type] = scope.launch {
            delay(end - now)
            if (!states.value.getValue(type).active) return@launch
            log(type).note("stängdes av när tiden var ute")
            stop(type)
        }
    }

    /** Skärmdelning kräver ett nytt ja från användaren varje gång. */
    fun startScreen(consent: Intent) {
        screenConsent = consent
        start(ServerType.SCREEN)
    }

    fun stop(type: ServerType) {
        settings.update(type) { it.copy(publicBy = null) }
        set(type, ServerState.Off)
        setTimer(type)
        sync(type)
    }

    fun stopAll() = active.forEach(::stop)

    /** Sparar en ändrad inställning. En server som är igång startas om så att ändringen gäller direkt. */
    fun configure(type: ServerType, change: (ServerConfig) -> ServerConfig) {
        val before = settings.config(type)
        settings.update(type, change)
        if (!states.value.getValue(type).active) return
        if (settings.config(type).stopAfter != before.stopAfter) setTimer(type)
        val sameServer = settings.config(type).copy(autoStart = before.autoStart, publicBy = before.publicBy, stopAfter = before.stopAfter, notify = before.notify) == before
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
                if (states.value.getValue(type) != ServerState.Running || answers(type)) {
                    silent.remove(type)
                    continue
                }
                // En gång kan vara en tillfällighet, till exempel att telefonen är mycket upptagen.
                if (silent.merge(type, 1, Int::plus)!! < 2) continue
                silent.remove(type)
                log(type).note("startades om för att den slutat svara")
                sync(type, restart = true)
            }
        }
    }

    /** Att det går att ansluta räcker inte, för det sköter Android även när servern har hängt sig. Den måste svara också. */
    private fun answers(type: ServerType) = try {
        Socket().use {
            it.connect(InetSocketAddress("127.0.0.1", settings.config(type).port), 5_000)
            it.soTimeout = 15_000
            if (type.isWeb) it.getOutputStream().write("GET /_fickserver/style.css HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
            // MQTT väntar på att vi ska börja, och stänger direkt när det första inte är en inloggning.
            if (type == ServerType.MQTT) it.getOutputStream().write(byteArrayOf(0xC0.toByte(), 0))
            // En webbserver svarar på frågan och en FTP-server hälsar. Stänger den direkt är den bara full, och det är
            // också ett livstecken.
            it.getInputStream().read()
        }
        true
    } catch (_: IOException) {
        false
    }

    private suspend fun open(type: ServerType) {
        val config = settings.config(type)
        try {
            val storage = if (type.usesFolder) storage(type) else null
            if (storage != null && storage.stat("") == null) throw IOException("Mappen saknas")
            // Rester efter filer som aldrig kom fram.
            if (storage != null) scope.launch { runCatching { storage.dropOldPartials("") }; runCatching { Trash(storage).clean() } }
            if (type.needsScreen) withTimeout(10_000) { foreground.first { type in it } }
            val source = sources[type] ?: openSource(type, config)?.also { sources[type] = it }
            // Utan det här släpper telefonen inte igenom det som tv-apparater ropar ut.
            if (type == ServerType.MEDIA && config.tv) multicast?.acquire()
            val thumbnails = if (type == ServerType.MEDIA || type == ServerType.FILES) thumbnails(type, storage!!) else null
            instances[type] = startServer(
                ServerEnv(
                    type, config, log(type), settings.secret, storage, context.filesDir, source,
                    thumbnail = { thumbnails?.get(it) },
                    status = { phoneStatus(context) },
                    deviceName = "Fickserver på ${Build.MODEL}",
                    isPublic = { settings.config(type).publicBy != null },
                    motion = if (type == ServerType.CAMERA) motionLog else null,
                    actions = if (type == ServerType.STATUS && config.remote) RemoteControl(context).also { remote = it } else null,
                ),
            )
            discovery.show(type, type.info.name, config.port)
        } catch (e: Exception) {
            Log.w(TAG, "${type.id} kunde inte starta", e)
            sources.remove(type)?.close()
            if (type == ServerType.MEDIA) releaseMulticast()
            if (type == ServerType.STATUS) releaseRemote()
            state.update { if (it.getValue(type).active) it + (type to ServerState.Failed(explain(e))) else it }
            setTimer(type)
        }
    }

    @SuppressLint("MissingPermission") // Gränssnittet frågar innan servern startas, och ett nej blir ett vanligt fel här.
    private suspend fun openSource(type: ServerType, config: ServerConfig): PhoneSource? = when (type) {
        ServerType.CAMERA -> CameraSource(context, if (config.motion) ::saveMotion else null).also { it.openOrClose { open(config.frontCamera, config.highQuality) } }
        ServerType.SOUND -> MicrophoneSource().also { it.openOrClose { open() } }
        ServerType.SCREEN -> {
            val consent = screenConsent ?: throw SecurityException("Skärmdelning är inte godkänd")
            screenConsent = null
            ScreenSource(context, consent) { stop(ServerType.SCREEN) }.also { it.openOrClose { open() } }
        }
        else -> null
    }

    private fun saveMotion(picture: ByteArray) {
        log(ServerType.CAMERA).note("såg en rörelse", by = "Kameran")
        try {
            motionLog.add(picture)
        } catch (e: IOException) {
            Log.w(TAG, "Bilden kunde inte sparas", e)
        }
    }

    private suspend fun <T : PhoneSource> T.openOrClose(open: suspend T.() -> Unit) = try {
        open()
    } catch (e: Exception) {
        close()
        throw e
    }

    private suspend fun close(type: ServerType, keepSource: Boolean = false) {
        discovery.hide(type)
        if (type == ServerType.MEDIA) releaseMulticast()
        if (type == ServerType.STATUS) releaseRemote()
        try {
            instances.remove(type)?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "${type.id} stoppades inte rent", e)
        }
        if (!keepSource) sources.remove(type)?.close()
    }

    /** Tystnar och släcker, så att inget fortsätter när servern har stoppats. */
    private fun releaseRemote() {
        remote?.close()
        remote = null
    }

    private fun releaseMulticast() {
        if (multicast?.isHeld == true) multicast.release()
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

    // En per mapp, så att det som läggs till från telefonen och det som kommer från nätet vet om varandra.
    private val chosenFolders = ConcurrentHashMap<String, SafStorage>()
    private fun storage(type: ServerType): Storage =
        settings.config(type).folder?.let { chosenFolders.getOrPut(it) { SafStorage(context, it.toUri()) } } ?: FileStorage(ownFolder(type))

    private fun thumbnails(type: ServerType, storage: Storage) = Thumbnails(context, storage) { path ->
        if (storage is SafStorage) storage.uri(path) else File(ownFolder(type), path).toUri()
    }

    /** Tar emot något från en annan app. Fortsätter även om delningsrutan stängs eller telefonen vrids. */
    fun receive(type: ServerType, incoming: Incoming) {
        if (!incoming.progress.compareAndSet(Incoming.Progress.Waiting, Incoming.Progress.Copying(type))) return
        scope.launch {
            var added = 0
            try {
                added = if (incoming.text != null) (if (addText(type, incoming.text)) 1 else 0) else addFiles(type, incoming.files)
            } finally {
                incoming.progress.value = Incoming.Progress.Done(type, added)
            }
        }
    }

    /** Kopierar valda filer till serverns mapp. Returnerar hur många som gick bra. */
    suspend fun addFiles(type: ServerType, files: List<Uri>): Int = withContext(Dispatchers.IO) {
        val storage = storage(type)
        files.count { uri ->
            try {
                val name = safeFileName(displayName(uri)) ?: "fil"
                fun open() = context.contentResolver.openInputStream(uri) ?: throw IOException("Tom fil")
                // En hel webbplats är lättast att flytta som en zip-fil.
                if (type == ServerType.WEBSITE && name.endsWith(".zip", ignoreCase = true)) return@count storage.unzip(::open) > 0
                open().use {
                    // En ny version av webbplatsens index.html ska ersätta den gamla.
                    if (type == ServerType.WEBSITE) storage.write(name) { out -> it.copyTo(out, 64 * 1024) }
                    else storage.writeNew("", name) { out -> it.copyTo(out, 64 * 1024) }
                }
                true
            } catch (e: Exception) {
                // Appen som filen kommer från kan svara med nästan vilket fel som helst.
                if (e !is IOException && e !is RuntimeException || e is CancellationException) throw e
                Log.w(TAG, "Filen kunde inte läggas till", e)
                false
            }
        }
    }

    /** Sätter upp en text på anslagstavlan, eller sparar den som en fil med de första orden som namn. */
    suspend fun addText(type: ServerType, text: String): Boolean = withContext(Dispatchers.IO) {
        val title = text.trim().lineSequence().first().substringAfter("://").replace('/', ' ').take(40).trim()
        try {
            if (type == ServerType.NOTES) return@withContext addNote(context.filesDir, text)
            val storage = storage(type)
            storage.writeNew("", (safeFileName(title) ?: "Text") + ".txt") { it.write(text.toByteArray()) }
            true
        } catch (e: IOException) {
            Log.w(TAG, "Texten kunde inte läggas till", e)
            false
        }
    }

    private fun displayName(uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment ?: "fil"

    private companion object {
        const val TAG = "Fickserver"
    }
}
