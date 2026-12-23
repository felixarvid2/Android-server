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
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
class PublicAccess(private val settings: Settings) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e("Fickserver", "Oväntat fel i en länk", e) })

    /** Räknas upp när telefonen får ett nytt nät. */
    private val network = MutableStateFlow(0)

    /** En önskan om att nås från internet. Behöver bara scheme för att kunna visa adressen. */
    data class Wish(val method: PublicMethod, val port: Int, val scheme: String)

    private class Link(val wish: Wish, val job: Job, val tunnel: Holder)
    private class Holder(@Volatile var current: Closeable? = null)

    private val links = HashMap<String, Link>()
    private val state = MutableStateFlow(emptyMap<String, PublicState>())
    val states = state.asStateFlow()

    fun update(type: ServerType, config: ServerConfig?, retry: Boolean = false) =
        update(type.id, config?.publicBy?.let { Wish(it, config.port, type.scheme) }, retry)

    /** Anropas när något startat, ändrats eller stoppats. [wish] är null om det inte är igång eller inte ska nås utifrån. */
    @Synchronized
    fun update(key: String, wish: Wish?, retry: Boolean = false) {
        val old = links[key]
        if (old?.wish == wish && !retry) return
        if (old != null) {
            old.job.cancel()
            old.tunnel.current?.close()
            links.remove(key)
        }
        if (wish == null) return state.update { it - key }
        set(key, PublicState.Connecting())
        val holder = Holder()
        val job = scope.launch {
            old?.job?.join()
            if (wish.method == PublicMethod.ROUTER) keepRouterOpen(key, wish) else keepTunnelOpen(key, wish, holder)
        }
        links[key] = Link(wish, job, holder)
    }

    /**
     * Telefonen har bytt nät eller kommit tillbaka på nätet. Gamla anslutningar är då döda, men det märks inte av
     * sig självt på en minut eller två. Stäng dem och anslut igen direkt.
     */
    @Synchronized
    fun networkChanged() {
        network.update { it + 1 }
        links.values.forEach { link -> link.tunnel.current?.let { scope.launch { it.close() } } }
    }

    /** Väntar en stund, men inte längre än tills nätet har ändrats. */
    private suspend fun pause(millis: Long, since: Int) {
        withTimeoutOrNull(millis) { network.first { it != since } }
        // Låt det nya nätet komma igång.
        delay(500)
    }

    private fun set(key: String, new: PublicState) = state.update { it + (key to new) }

    private suspend fun keepTunnelOpen(key: String, wish: Wish, holder: Holder) {
        var pause = 2_000L
        while (true) {
            val job = coroutineContext
            val seen = network.value
            try {
                val tunnel = SshTunnel(target(wish), wish.port, settings.sshKey)
                holder.current = tunnel
                job.ensureActive()
                tunnel.run { url ->
                    if (job.isActive) set(key, PublicState.Open(url))
                    pause = 2_000L
                }
            } catch (e: Exception) {
                job.ensureActive()
                Log.w("Fickserver", "Tunneln bröts", e)
                explain(e)?.let { return set(key, it) }
            }
            job.ensureActive()
            // Tjänsten kopplade ner eller nätet försvann. Försök igen med allt längre mellanrum.
            set(key, PublicState.Connecting(retrying = true))
            pause(pause, seen)
            pause = if (network.value != seen) 2_000L else minOf(pause * 2, 60_000L)
        }
    }

    private fun target(wish: Wish) = when (wish.method) {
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
                url = "${wish.scheme}://${it.host}:${wish.port}",
            )
        }
    }

    /** Fel som inte går över av sig själva. Null betyder att det är värt att försöka igen. */
    private fun explain(e: Exception) = when (e) {
        is UnknownServerException -> PublicState.Failed("Jämför nyckeln med den som servern visar när du kör ssh-keygen -lf på dess publika nyckel.", e.fingerprint)
        is ChangedServerException -> PublicState.Failed(
            "Servern har en annan nyckel än väntat. Någon kan försöka läsa trafiken, så anslutningen avbröts.",
        )
        is WrongLoginException -> PublicState.Failed("Servern godkände inte inloggningen.")
        else -> null
    }

    private suspend fun keepRouterOpen(key: String, wish: Wish) {
        var router: Router? = null
        try {
            while (true) {
                val seen = network.value
                try {
                    val local = LocalNetwork.findAddress() ?: throw NoRouterException()
                    val found = Router.find(InetAddress.getByName(local))
                    val address = found.publicAddress()
                    found.open(wish.port)
                    router = found
                    coroutineContext.ensureActive()
                    set(key, PublicState.Open("${wish.scheme}://$address:${wish.port}"))
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    Log.w("Fickserver", "Routern", e)
                    // Var länken redan igång kan det vara ett tillfälligt avbrott.
                    if (router == null) return set(key, PublicState.Failed(explainRouter(e)))
                    set(key, PublicState.Connecting(retrying = true))
                    pause(60_000, seen)
                    continue
                }
                // Öppningen gäller en timme. Förnya i god tid, och upptäck om adressen har bytts.
                pause(Router.LEASE * 1_000L / 3, seen)
            }
        } finally {
            withContext(NonCancellable) { router?.let { runCatching { it.close(wish.port) } } }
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
