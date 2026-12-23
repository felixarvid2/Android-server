package app.fickserver.data

import android.content.Context
import androidx.core.content.edit
import app.fickserver.engine.ServerConfig
import app.fickserver.engine.ServerType
import app.fickserver.net.SshKey
import app.fickserver.programs.Program
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.SecureRandom

/** En egen server på internet som telefonen kan nås genom. */
@Serializable
data class OwnServer(
    val host: String = "",
    val port: Int = 22,
    val user: String = "",
    /** Tomt om appens egen nyckel ska användas. */
    val password: String = "",
    /** Serverns nyckel, när användaren har godkänt den. */
    val fingerprint: String? = null,
)

/** Allt som ska finnas kvar till nästa gång appen öppnas. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("installningar", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val state = MutableStateFlow(ServerType.entries.associateWith(::load))
    val configs = state.asStateFlow()

    val secret: String = prefs.getString("hemlighet", null) ?: randomHex().also { prefs.edit { putString("hemlighet", it) } }

    /** Servrar som var igång senast. Används om Android stänger appen och sedan startar tjänsten igen. */
    var active: Set<ServerType>
        get() = prefs.getStringSet("igang", null).orEmpty().mapNotNull { ServerType.byId(it) }.toSet()
        set(value) = prefs.edit { putStringSet("igang", value.map { it.id }.toSet()) }

    /** Det som var igång innan allt stängdes av. */
    val last: Set<ServerType> get() = prefs.getStringSet("senast", null).orEmpty().mapNotNull { ServerType.byId(it) }.toSet()
    val lastPrograms: Set<String> get() = prefs.getStringSet("program_senast", null).orEmpty().filterTo(HashSet()) { program(it) != null }

    fun rememberLast(servers: Set<ServerType>, programs: Set<String>) {
        if (servers.isEmpty() && programs.isEmpty()) return
        prefs.edit {
            putStringSet("senast", servers.map { it.id }.toSet())
            putStringSet("program_senast", programs)
        }
    }

    /** När en server ska stängas av. Sparas så att tiden inte börjar om ifall Android startar om appen. */
    fun stopTime(type: ServerType): Long? = prefs.getLong("slutar_${type.id}", 0).takeIf { it > 0 }
    fun setStopTime(type: ServerType, time: Long?) = prefs.edit { if (time == null) remove("slutar_${type.id}") else putLong("slutar_${type.id}", time) }

    /** Program ur Docker-avbilder, i den ordning de lades till. */
    private val programState = MutableStateFlow(
        prefs.getString("program", null)?.let { runCatching { json.decodeFromString<List<Program>>(it) }.getOrNull() }.orEmpty(),
    )
    val programs = programState.asStateFlow()

    fun program(id: String) = programs.value.firstOrNull { it.id == id }

    fun updatePrograms(change: (List<Program>) -> List<Program>) {
        val updated = programState.updateAndGet(change)
        prefs.edit { putString("program", json.encodeToString(updated)) }
    }

    var activePrograms: Set<String>
        get() = prefs.getStringSet("program_igang", null).orEmpty().toSet()
        set(value) = prefs.edit { putStringSet("program_igang", value) }

    private val ownServerState = MutableStateFlow(
        prefs.getString("egen_server", null)?.let { runCatching { json.decodeFromString<OwnServer>(it) }.getOrNull() } ?: OwnServer(),
    )
    val ownServer = ownServerState.asStateFlow()

    fun saveOwnServer(server: OwnServer) {
        ownServerState.value = server
        prefs.edit { putString("egen_server", json.encodeToString(server)) }
    }

    /** Skapas första gången den behövs. Tar en stund, så anropa inte från gränssnittets tråd. */
    @get:Synchronized
    val sshKey: SshKey
        get() {
            val private = prefs.getString("ssh_privat", null)
            val public = prefs.getString("ssh_publik", null)
            if (private != null && public != null) return SshKey(private.toByteArray(), public)
            return SshKey.generate().also {
                prefs.edit { putString("ssh_privat", it.private.decodeToString()).putString("ssh_publik", it.public) }
            }
        }

    var askedForNotifications: Boolean
        get() = prefs.getBoolean("fragat_notiser", false)
        set(value) = prefs.edit { putBoolean("fragat_notiser", value) }

    fun config(type: ServerType) = state.value.getValue(type)

    fun update(type: ServerType, change: (ServerConfig) -> ServerConfig) {
        val updated = state.updateAndGet { it + (type to change(it.getValue(type))) }
        save(type, updated.getValue(type))
    }

    private fun load(type: ServerType): ServerConfig =
        prefs.getString(type.id, null)?.let { runCatching { json.decodeFromString<ServerConfig>(it) }.getOrNull() }
            ?: ServerConfig(
                port = type.defaultPort,
                // Det som kan visa något privat är låst från början. Det som är till för att delas med andra är öppet på det egna nätverket.
                password = if (type in setOf(ServerType.WEBSITE, ServerType.CHAT, ServerType.POLL, ServerType.NOTES)) null else newCode(),
            ).also { save(type, it) }

    private fun save(type: ServerType, config: ServerConfig) = prefs.edit { putString(type.id, json.encodeToString(config)) }

    companion object {
        private val random = SecureRandom()

        /** Kort kod för det egna nätverket. */
        fun newCode() = (100_000 + random.nextInt(900_000)).toString()

        /** Lång kod för internet, där vem som helst kan gissa. Utan tecken som är lätta att förväxla. */
        fun newStrongCode(): String {
            val letters = "abcdefghjkmnpqrstuvwxyz23456789"
            fun part() = String(CharArray(5) { letters[random.nextInt(letters.length)] })
            return "${part()}-${part()}"
        }

        fun isStrong(code: String) = code.length >= 8

        private fun randomHex() = ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    }
}
