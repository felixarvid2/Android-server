package app.fickserver.data

import android.content.Context
import androidx.core.content.edit
import app.fickserver.engine.ServerConfig
import app.fickserver.engine.ServerType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.json.Json
import java.security.SecureRandom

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
                // Det som kan visa något privat är låst från början. Webbplats och chatt är till för andra.
                password = if (type == ServerType.WEBSITE || type == ServerType.CHAT) null else newCode(),
            ).also { save(type, it) }

    private fun save(type: ServerType, config: ServerConfig) = prefs.edit { putString(type.id, json.encodeToString(config)) }

    companion object {
        private val random = SecureRandom()
        fun newCode() = (100_000 + random.nextInt(900_000)).toString()
        private fun randomHex() = ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    }
}
