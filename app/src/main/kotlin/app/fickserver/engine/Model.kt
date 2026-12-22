package app.fickserver.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import java.io.File

enum class ServerType(val id: String, val defaultPort: Int, val scheme: String = "http") {
    FILES("filer", 8080),
    WEBSITE("webb", 8081),
    MEDIA("media", 8082),
    CAMERA("kamera", 8083),
    CHAT("chatt", 8084),
    FTP("ftp", 2121, "ftp"),
    API("api", 8085);

    val usesFolder get() = this == FILES || this == WEBSITE || this == MEDIA || this == FTP
    val canReceiveFiles get() = this == FILES || this == FTP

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
    val title: String = "",
    val text: String = "",
    val frontCamera: Boolean = false,
    val highQuality: Boolean = false,
    val autoStart: Boolean = false,
)

data class LogLine(val time: Long, val client: String, val text: String)

data class Activity(val lines: List<LogLine> = emptyList(), val clients: Set<String> = emptySet())

/** Det som visas under "Senaste händelser" i appen. */
class ActivityLog {
    private val state = MutableStateFlow(Activity())
    val activity: StateFlow<Activity> = state.asStateFlow()

    fun seen(client: String) {
        if (client !in state.value.clients) state.update { it.copy(clients = it.clients + client) }
    }

    fun add(client: String, text: String) = state.update {
        Activity((listOf(LogLine(System.currentTimeMillis(), client, text)) + it.lines).take(40), it.clients + client)
    }
}

/** JPEG-bilder från kameran. Källan behöver bara koda bilder medan någon lyssnar. */
interface FrameSource {
    val frames: SharedFlow<ByteArray>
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
    val camera: FrameSource? = null,
    val thumbnail: (path: String) -> ByteArray? = { null },
)

interface RunningServer {
    fun stop()
}

class PortInUseException(val port: Int) : Exception("Port $port används redan")

fun startServer(env: ServerEnv): RunningServer = when (env.type) {
    ServerType.FILES -> startHttp(env) { filesRoutes(env) }
    ServerType.WEBSITE -> startHttp(env) { websiteRoutes(env) }
    ServerType.MEDIA -> startHttp(env) { mediaRoutes(env) }
    ServerType.CAMERA -> startHttp(env) { cameraRoutes(env) }
    ServerType.CHAT -> startHttp(env) { chatRoutes(env) }
    ServerType.API -> startHttp(env) { apiRoutes(env) }
    ServerType.FTP -> FtpServer(env).also { it.start() }
}
