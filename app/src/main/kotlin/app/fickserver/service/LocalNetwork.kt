package app.fickserver.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException

/** [local] är adressen på wifi, [tailscale] den privata adressen om Tailscale är påslaget. */
data class PhoneAddresses(val local: String? = null, val tailscale: String? = null)

object LocalNetwork {
    /**
     * Frågar om med jämna mellanrum, för Android säger inte till när telefonens egen surfzon slås på.
     * Körs bara medan appen syns.
     */
    val addresses = flow {
        while (true) {
            emit(PhoneAddresses(findAddress(), findTailscale()))
            delay(3_000)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    fun findAddress(): String? = addresses { rank(it) }.firstOrNull { it.isSiteLocalAddress }?.hostAddress

    /** Tailscale använder 100.64.0.0/10 på en VPN-anslutning. */
    private fun findTailscale(): String? = addresses { if (it.startsWith("tun")) 0 else null }.firstOrNull {
        val (a, b) = it.address.map { byte -> byte.toInt() and 255 }
        a == 100 && b in 64..127
    }?.hostAddress

    private fun addresses(rank: (String) -> Int?): Sequence<Inet4Address> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback && rank(it.name) != null }
            .sortedBy { rank(it.name) }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().asSequence()
    } catch (_: SocketException) {
        emptySequence()
    }

    /** Wifi först, sedan surfzon och kabel. Mobilnätet (rmnet, ccmni) går inte att nå hemifrån. */
    private fun rank(name: String) = when {
        name.startsWith("wlan") -> 0
        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 1
        name.startsWith("eth") -> 2
        name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("bt-pan") -> 3
        else -> null
    }
}
