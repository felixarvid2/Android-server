package app.fickserver.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException

object LocalNetwork {
    /**
     * Telefonens adress på det lokala nätet, eller null. Frågar om med jämna mellanrum, för Android
     * säger inte till när telefonens egen surfzon slås på. Körs bara medan appen syns.
     */
    val address = flow {
        while (true) {
            emit(find())
            delay(3_000)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun find(): String? = try {
        NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
            .filter { it.isUp && !it.isLoopback && rank(it.name) != null }
            .sortedBy { rank(it.name) }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    } catch (_: SocketException) {
        null
    }

    /** Wifi först, sedan surfzon och kabel. Mobilnätet (rmnet, ccmni) och VPN går inte att nå hemifrån. */
    private fun rank(name: String) = when {
        name.startsWith("wlan") -> 0
        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 1
        name.startsWith("eth") -> 2
        name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("bt-pan") -> 3
        else -> null
    }
}
