package app.fickserver

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.core.content.getSystemService
import app.fickserver.data.Settings
import app.fickserver.engine.ServerType
import app.fickserver.service.ProgramManager
import app.fickserver.service.PublicAccess
import app.fickserver.service.ServerManager
import app.fickserver.ui.Incoming
import kotlinx.coroutines.flow.MutableStateFlow

class App : Application() {
    val settings by lazy { Settings(this) }
    val publicAccess by lazy { PublicAccess(settings).also(::watchNetwork) }
    val servers by lazy { ServerManager(this, settings, publicAccess) }

    /** Det som någon har delat med appen och som väntar på ett svar i delningsrutan. */
    val incoming = MutableStateFlow<Incoming?>(null)
    /** Sidan som en notis ska öppna. */
    val show = MutableStateFlow<String?>(null)
    val programs by lazy { ProgramManager(this, settings, publicAccess) }

    /** Det som var igång när telefonen stängde appen utan att starta den igen. */
    val interrupted = MutableStateFlow(Interrupted())
    private var lookedForInterruption = false

    /** Många telefoner stänger appar för att spara batteri. Den som öppnar appen ska få veta det, inte bara se att allt är av. */
    fun noticeInterruption() {
        if (lookedForInterruption) return
        lookedForInterruption = true
        if (servers.active.isNotEmpty() || programs.active.isNotEmpty()) return
        // Skärmdelning kräver ett nytt godkännande, så den startas för hand.
        interrupted.value = Interrupted(settings.active - ServerType.SCREEN, settings.activePrograms.filterTo(HashSet()) { settings.program(it) != null })
        // Sägs bara en gång.
        settings.active = emptySet()
        settings.activePrograms = emptySet()
    }

    override fun onCreate() {
        super.onCreate()
        // Tar minnet slut i en bakgrundstråd ska bara den tråden sluta. Annars kan en enda besökare stänga alla servrar.
        val standard = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            if (e is VirtualMachineError && thread != mainLooper.thread) Log.e("Fickserver", "Minnet tog slut i ${thread.name}", e)
            else standard?.uncaughtException(thread, e)
        }
    }

    private fun watchNetwork(access: PublicAccess) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var last: Network? = null

            override fun onAvailable(network: Network) {
                // Det första beskedet är bara det nät som redan används.
                if (last != null && last != network) access.networkChanged()
                last = network
            }
        }
        // Utan bevakningen fungerar allt ändå, bara långsammare efter ett nätbyte.
        runCatching { getSystemService<ConnectivityManager>()?.registerDefaultNetworkCallback(callback) }
    }
}

class Interrupted(val servers: Set<ServerType> = emptySet(), val programs: Set<String> = emptySet())

val Context.app get() = applicationContext as App
