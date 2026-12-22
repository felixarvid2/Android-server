package app.fickserver.service

import android.util.Log
import app.fickserver.data.Settings
import app.fickserver.engine.PublicMethod
import app.fickserver.engine.ServerConfig
import app.fickserver.engine.ServerType
import app.fickserver.net.ChangedServerException
import app.fickserver.net.NoRouterException
import app.fickserver.net.Router
import app.fickserver.net.RouterException
import app.fickserver.net.SharedAddressException
import app.fickserver.net.SshTarget
import app.fickserver.net.SshTunnel
import app.fickserver.net.UnknownServerException
import app.fickserver.net.WrongLoginException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import kotlin.coroutines.coroutineContext

sealed interface PublicState {
    data object Off : PublicState
    data class Connecting(val retrying: Boolean = false) : PublicState
    data class Open(val url: String) : PublicState

    /** [fingerprint] finns när användaren behöver godkänna en ny server. */
    data class Failed(val message: String, val fingerprint: String? = null) : PublicState
}

/** Håller servrarnas adresser på internet vid liv, och stänger dem när de inte ska finnas längre. */
class PublicAccess(private val settings: Settings, private val scope: CoroutineScope) {
    private data class Wish(val method: PublicMethod, val port: Int)
    private class Link(val wish: Wish, val job: Job, val tunnel: Holder)
    private class Holder(@Volatile var current: Closeable? = null)

    private val links = HashMap<ServerType, Link>()
    private val state = MutableStateFlow(ServerType.entries.associateWith<ServerType, PublicState> { PublicState.Off })
    val states = state.asStateFlow()

    /** Anropas när en server startat, ändrats eller stoppats. [config] är null om den inte är igång. */
    @Synchronized
    fun update(type: ServerType, config: ServerConfig?, retry: Boolean = false) {
        val wish = config?.publicBy?.let { Wish(it, config.port) }
        val old = links[type]
        if (old?.wish == wish && !retry) return
        if (old != null) {
            old.job.cancel()
            old.tunnel.current?.close()
            links.remove(type)
        }
        if (wish == null) return set(type, PublicState.Off)
        set(type, PublicState.Connecting())
        val holder = Holder()
        val job = scope.launch {
            old?.job?.join()
            if (wish.method == PublicMethod.ROUTER) keepRouterOpen(type, wish.port) else keepTunnelOpen(type, wish, holder)
        }
        links[type] = Link(wish, job, holder)
    }

    private fun set(type: ServerType, new: PublicState) = state.update { it + (type to new) }

    private suspend fun keepTunnelOpen(type: ServerType, wish: Wish, holder: Holder) {
        var pause = 2_000L
        while (true) {
            val job = coroutineContext
            try {
                val tunnel = SshTunnel(target(wish, type), wish.port, settings.sshKey)
                holder.current = tunnel
                job.ensureActive()
                tunnel.run { url ->
                    if (job.isActive) set(type, PublicState.Open(url))
                    pause = 2_000L
                }
            } catch (e: IOException) {
                job.ensureActive()
                Log.w("Fickserver", "Tunneln bröts", e)
                explain(e)?.let { return set(type, it) }
            }
            job.ensureActive()
            // Tjänsten kopplade ner eller nätet försvann. Försök igen med allt längre mellanrum.
            set(type, PublicState.Connecting(retrying = true))
            delay(pause)
            pause = minOf(pause * 2, 60_000L)
        }
    }

    private fun target(wish: Wish, type: ServerType) = when (wish.method) {
        // Nycklarna är publicerade på https://localhost.run/docs/security och https://serveo.net/docs/.
        PublicMethod.LOCALHOST_RUN -> SshTarget(
            "localhost.run", 22, "nokey", "", 80,
            setOf("SHA256:pG6qrBxubYfWa1Zadu/V0NUgjEDiBds/7e2xzte/QNM", "SHA256:FV8IMJ4IYjYUTnd6on7PqbRjaZf4c1EhhEBgeUdE94I"),
        )
        PublicMethod.SERVEO -> SshTarget(
            "serveo.net", 22, "fickserver", "", 80, setOf("SHA256:GnmVK+70U6GqbupoV+gg7LnHHUsW1IjrK0cLqvDJxIk"),
        )
        else -> settings.ownServer.value.let {
            SshTarget(
                it.host, it.port, it.user, it.password.ifEmpty { null }, wish.port, setOfNotNull(it.fingerprint),
                url = "${type.scheme}://${it.host}:${wish.port}",
            )
        }
    }

    /** Fel som inte går över av sig själva. Null betyder att det är värt att försöka igen. */
    private fun explain(e: IOException) = when (e) {
        is UnknownServerException -> PublicState.Failed("Kontrollera att det här är din servers nyckel innan du godkänner den.", e.fingerprint)
        is ChangedServerException -> PublicState.Failed(
            "Servern har en annan nyckel än väntat. Någon kan försöka läsa trafiken, så anslutningen avbröts.",
        )
        is WrongLoginException -> PublicState.Failed("Servern godkände inte inloggningen.")
        else -> null
    }

    private suspend fun keepRouterOpen(type: ServerType, port: Int) {
        var router: Router? = null
        try {
            while (true) {
                try {
                    val local = LocalNetwork.findAddress() ?: throw NoRouterException()
                    val found = Router.find(InetAddress.getByName(local))
                    val address = found.publicAddress()
                    found.open(port)
                    router = found
                    coroutineContext.ensureActive()
                    set(type, PublicState.Open("${type.scheme}://$address:$port"))
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    Log.w("Fickserver", "Routern", e)
                    // Var länken redan igång kan det vara ett tillfälligt avbrott.
                    if (router == null) return set(type, PublicState.Failed(explainRouter(e)))
                    set(type, PublicState.Connecting(retrying = true))
                    delay(60_000)
                    continue
                }
                // Öppningen gäller en timme. Förnya i god tid, och upptäck om adressen har bytts.
                delay(Router.LEASE * 1_000L / 3)
            }
        } finally {
            withContext(NonCancellable) { router?.let { runCatching { it.close(port) } } }
        }
    }

    private fun explainRouter(e: IOException) = when (e) {
        is NoRouterException -> "Ingen router svarade. Slå på UPnP i routerns inställningar, eller välj ett annat sätt."
        is SharedAddressException -> "Din operatör delar en adress mellan flera kunder, så routern kan inte nås utifrån. Välj Snabb länk i stället."
        is RouterException -> if (e.code == 718) "Porten är redan öppen mot en annan enhet. Byt port under Inställningar."
        else "Routern sa nej. Kontrollera att UPnP är påslaget i routerns inställningar."
        else -> "Routern svarade inte. Försök igen, eller välj ett annat sätt."
    }
}
