package app.fickserver.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import java.io.Closeable
import java.io.File
import java.io.IOException

enum class ServerType(val id: String, val defaultPort: Int, val scheme: String = "http") {
    FILES("filer", 8080),
    WEBSITE("webb", 8081),
    MEDIA("media", 8082),
    CAMERA("kamera", 8083),
    CHAT("chatt", 8084),
    FTP("ftp", 2121, "ftp"),
    API("api", 8085),
    NOTES("anslag", 8086),
    POLL("rost", 8087),
    SOUND("ljud", 8088),
    SCREEN("skarm", 8089),
    STATUS("status", 8090),
    WEBDAV("webdav", 8091),
    WEBHOOK("webhook", 8092),
    MQTT("mqtt", 1883, "mqtt");

    val isWeb get() = scheme == "http"
    val usesFolder get() = this in setOf(FILES, WEBSITE, MEDIA, FTP, WEBDAV)
    val canReceiveFiles get() = this in setOf(FILES, FTP, WEBDAV)

    /** Servrar som bara går att starta medan appen syns, för att Android kräver det. */
    val needsScreen get() = this == CAMERA || this == SOUND || this == SCREEN

    /** Gjorda för att visas för vem som helst. Alla andra måste ha kod innan de når internet. */
    val mayBeOpen get() = this == WEBSITE || this == POLL

    companion object {
        fun byId(id: String?) = entries.firstOrNull { it.id == id }
    }
}

@Serializable
data class ServerConfig(
    val port: Int,
    /** null betyder att servern är öppen för alla på nätverket. */
    val password: String? = null,
    /** Adress till en mapp som användaren valt, eller null för appens egen mapp. */
    val folder: String? = null,
    val allowUpload: Boolean = true,
    val allowDelete: Boolean = false,
    /** Besökare kan lämna in filer men inte se vad som finns. Bara Fildelning. */
    val onlyReceive: Boolean = false,
    val title: String = "",
    val text: String = "",
    /** Tv-apparater på det egna nätverket släpps in utan kod. Bara Bilder och film. */
    val tv: Boolean = false,
    val frontCamera: Boolean = false,
    val highQuality: Boolean = false,
    /** Kameran sparar en bild när något rör sig. */
    val motion: Boolean = false,
    /** Så många minuter efter starten stängs servern av, eller null om den ska vara igång tills någon stoppar den. */
    val stopAfter: Int? = null,
    /** Telefonen går att ringa, lysa och tala med. Bara Telefonstatus. */
    val remote: Boolean = false,
    /** Visar en notis när någon ansluter eller gör något. */
    val notify: Boolean = false,
    val autoStart: Boolean = false,
    /** Hur servern nås från internet just nu, eller null om den bara finns på det egna nätverket. */
    val publicBy: PublicMethod? = null,
)

enum class PublicMethod { LOCALHOST_RUN, SERVEO, ROUTER, OWN_SERVER }

data class LogLine(val time: Long, val client: String, val text: String)

data class Activity(val lines: List<LogLine> = emptyList(), val clients: Set<String> = emptySet())

/** Det som visas under "Senaste händelser" i appen. */
class ActivityLog {
    private val state = MutableStateFlow(Activity())
    val activity: StateFlow<Activity> = state.asStateFlow()

    fun seen(client: String) {
        val known = state.value.clients
        if (client !in known && known.size < MAX_CLIENTS) state.update { it.copy(clients = it.clients + client) }
    }

    fun add(client: String, text: String) = state.update {
        Activity((listOf(LogLine(System.currentTimeMillis(), client, text)) + it.lines).take(40), if (it.clients.size < MAX_CLIENTS) it.clients + client else it.clients)
    }

    /** Något som servern själv vill berätta. Räknas inte som en besökare. */
    fun note(text: String, by: String = "Servern") = state.update { it.copy(lines = (listOf(LogLine(System.currentTimeMillis(), by, text)) + it.lines).take(40)) }

    private companion object {
        /** Via en internetlänk går det att hitta på hur många avsändare som helst. */
        const val MAX_CLIENTS = 1_000
    }
}

/** Bilder (JPEG) eller ljud (PCM) direkt från telefonen. Källan behöver bara arbeta medan någon lyssnar. */
interface LiveSource {
    val frames: SharedFlow<ByteArray>
}

/** Det som Telefonstatus kan få telefonen att göra. Svarar false om det inte gick. */
interface PhoneActions : Closeable {
    val hasTorch: Boolean
    val torchOn: Boolean
    fun ring(): Boolean
    fun silence()
    fun torch(on: Boolean): Boolean
    fun say(text: String): Boolean
}

/** Allt en server behöver från appen. */
class ServerEnv(
    val type: ServerType,
    val config: ServerConfig,
    val log: ActivityLog,
    /** Hemlighet som signerar inloggningskakor, så att man slipper logga in igen efter omstart. */
    val secret: String,
    val storage: Storage? = null,
    /** Appens privata mapp, för servrar som sparar egna data. */
    val dataDir: File? = null,
    val live: LiveSource? = null,
    val thumbnail: (path: String) -> ByteArray? = { null },
    /** Mätvärden om telefonen, som namn och JSON-värde. */
    val status: () -> Map<String, JsonPrimitive> = { emptyMap() },
    /** Namnet som syns på tv:n. */
    val deviceName: String = "Fickserver",
    /** Sant medan servern går att nå från internet. */
    val isPublic: () -> Boolean = { false },
    val motion: MotionLog? = null,
    /** Null om fjärrkontrollen är avstängd. */
    val actions: PhoneActions? = null,
)

interface RunningServer {
    fun stop()
}

class PortInUseException(val port: Int) : Exception("Port $port används redan")

fun startServer(env: ServerEnv): RunningServer = when (env.type) {
    ServerType.FILES -> startHttp(env, isOpen = ::isSharedLink) { filesRoutes(env) }
    ServerType.WEBSITE -> startHttp(env) { websiteRoutes(env) }
    ServerType.MEDIA -> startHttp(env, isOpen = { isTv(env, it) }) {
        mediaRoutes(env)
        tvRoutes(env)
    }.withBeacon(env)
    ServerType.CAMERA -> startHttp(env) { videoRoutes(env, "Kamera") }
    ServerType.SCREEN -> startHttp(env) { videoRoutes(env, "Skärm") }
    ServerType.SOUND -> startHttp(env) { soundRoutes(env) }
    ServerType.NOTES -> startHttp(env) { notesRoutes(env) }
    ServerType.POLL -> startHttp(env) { pollRoutes(env) }
    ServerType.STATUS -> startHttp(env) { statusRoutes(env) }
    ServerType.WEBDAV -> startHttp(env) { webdavRoutes(env) }
    ServerType.WEBHOOK -> startHttp(env, isOpen = ::isHook) { webhookRoutes(env) }
    ServerType.CHAT -> startHttp(env) { chatRoutes(env) }
    ServerType.API -> startHttp(env) { apiRoutes(env) }
    ServerType.FTP -> FtpServer(env).also { it.start() }
    ServerType.MQTT -> MqttBroker(env).also { it.start() }
}

/** Går det inte att ropa på nätverket fungerar allt annat ändå. */
private fun RunningServer.withBeacon(env: ServerEnv): RunningServer {
    if (!env.config.tv) return this
    val beacon = TvBeacon(env)
    try {
        beacon.start()
    } catch (_: IOException) {
        env.log.note("kunde inte visa sig för tv-apparater")
        return this
    }
    return object : RunningServer {
        override fun stop() {
            beacon.stop()
            this@withBeacon.stop()
        }
    }
}
