package app.fickserver.service

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.content.getSystemService
import app.fickserver.engine.ServerType

/** Gör att filhanterare och ftp-program på samma wifi hittar servern själva (mDNS, även kallat Bonjour). */
class Discovery(private val context: Context) {
    private val active = HashMap<ServerType, NsdManager.RegistrationListener>()

    @Synchronized
    fun show(type: ServerType, name: String, port: Int) {
        hide(type)
        val service = NsdServiceInfo().apply {
            serviceName = "$name på ${Build.MODEL}".take(60)
            serviceType = when (type) {
                ServerType.FTP -> "_ftp._tcp"
                ServerType.WEBDAV -> "_webdav._tcp"
                ServerType.MQTT -> "_mqtt._tcp"
                else -> return
            }
            setPort(port)
            if (type != ServerType.MQTT) setAttribute("u", "mobil")
        }
        val listener = Listener()
        // Servern fungerar lika bra även om den inte syns.
        runCatching { context.getSystemService<NsdManager>()?.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { active[type] = listener }.onFailure { Log.w("Fickserver", "Kunde inte visa servern på nätverket", it) }
    }

    @Synchronized
    fun hide(type: ServerType) {
        val listener = active.remove(type) ?: return
        runCatching { context.getSystemService<NsdManager>()?.unregisterService(listener) }
    }

    private class Listener : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) = Unit
        override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
        override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
            Log.w("Fickserver", "Servern syns inte på nätverket, fel $code")
        }
    }
}
