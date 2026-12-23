package app.fickserver.engine

import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Android lyssnar alltid på IPv6 också, även när adressen är 0.0.0.0. En telefon med en publik IPv6-adress kan då gå
 * att nå från hela internet, utan att någon har valt det och utan en lång kod. Därför släpps bara IPv6-adresser från
 * det egna nätverket in. Alla val under "Nå från internet" använder IPv4 eller en tunnel, så de påverkas inte.
 */
internal object HomeNetwork {
    private var own = emptyList<ByteArray>()
    private var readAt = 0L

    fun isOutsider(peer: String): Boolean {
        if (':' !in peer) return false
        // Det är alltid en färdig adress, så det blir ingen namnuppslagning.
        val address = runCatching { InetAddress.getByName(peer.substringBefore('%')) }.getOrNull() ?: return true
        return isOutsider(address, ::ownAddresses)
    }

    fun isOutsider(address: InetAddress, own: () -> List<ByteArray> = ::ownAddresses): Boolean {
        if (address !is Inet6Address || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress) return false
        val bytes = address.address
        // fc00::/7 är IPv6-motsvarigheten till 192.168-adresser, och används också av Tailscale.
        if (bytes[0].toInt() and 0xFE == 0xFC) return false
        return own().none { mine -> (0 until 8).all { mine[it] == bytes[it] } }
    }

    @Synchronized
    private fun ownAddresses(): List<ByteArray> {
        val now = System.nanoTime() / 1_000_000
        if (readAt == 0L || now - readAt > 5_000) {
            own = runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                    .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet6Address>().map { it.address }
            }.getOrDefault(emptyList())
            readAt = now
        }
        return own
    }
}
