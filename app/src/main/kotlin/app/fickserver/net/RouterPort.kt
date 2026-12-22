package app.fickserver.net

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI

class NoRouterException : IOException("Ingen router svarade")

/** Routern har själv ingen egen adress på internet, vanligt på mobilt bredband och en del fiber. */
class SharedAddressException(val address: String) : IOException("Routern delar adress: $address")

class RouterException(val code: Int, message: String) : IOException(message)

/** Öppnar och stänger portar i hemmets router med UPnP. */
class Router private constructor(private val control: String, private val service: String, private val local: InetAddress) {

    /** Adressen som resten av internet ser. */
    fun publicAddress(): String {
        val address = ask("GetExternalIPAddress").let { tag(it, "NewExternalIPAddress") }.orEmpty()
        if (!address.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) throw NoRouterException()
        if (isShared(address)) throw SharedAddressException(address)
        return address
    }

    /** Öppnar [port] mot telefonen. Upphör av sig själv efter [seconds] om den inte förnyas. */
    fun open(port: Int, seconds: Int = LEASE) {
        try {
            add(port, seconds)
        } catch (e: RouterException) {
            // 725 betyder att routern bara klarar öppningar utan sluttid.
            if (e.code == 725) add(port, 0) else throw e
        }
    }

    fun close(port: Int) {
        ask("DeletePortMapping", "NewRemoteHost" to "", "NewExternalPort" to "$port", "NewProtocol" to "TCP")
    }

    private fun add(port: Int, seconds: Int) = ask(
        "AddPortMapping", "NewRemoteHost" to "", "NewExternalPort" to "$port", "NewProtocol" to "TCP", "NewInternalPort" to "$port",
        "NewInternalClient" to local.hostAddress!!, "NewEnabled" to "1", "NewPortMappingDescription" to "Fickserver", "NewLeaseDuration" to "$seconds",
    )

    private fun ask(action: String, vararg arguments: Pair<String, String>): String {
        val body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"$service\">" +
            arguments.joinToString("") { (name, value) -> "<$name>$value</$name>" } + "</u:$action></s:Body></s:Envelope>"
        val connection = connect(control)
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        connection.setRequestProperty("SOAPAction", "\"$service#$action\"")
        connection.outputStream.use { it.write(body.toByteArray()) }
        if (connection.responseCode == 200) return read(connection)
        val answer = connection.errorStream?.use { it.readNBytesCompat(MAX_ANSWER).decodeToString() }.orEmpty()
        throw RouterException(tag(answer, "errorCode")?.toIntOrNull() ?: connection.responseCode, tag(answer, "errorDescription") ?: "Routern sa nej")
    }

    companion object {
        const val LEASE = 3600
        private const val MAX_ANSWER = 256 * 1024
        private val multicast = InetSocketAddress("239.255.255.250", 1900)
        private val services = listOf("WANIPConnection:1", "WANIPConnection:2", "WANPPPConnection:1").map { "urn:schemas-upnp-org:service:$it" }

        /** Letar efter en router på samma nät som [local]. */
        fun find(local: InetAddress, search: InetSocketAddress = multicast, wait: Int = 3_000): Router {
            val locations = LinkedHashSet<String>()
            DatagramSocket(InetSocketAddress(local, 0)).use { socket ->
                val targets = listOf("urn:schemas-upnp-org:device:InternetGatewayDevice:1", "urn:schemas-upnp-org:device:InternetGatewayDevice:2") + services
                targets.forEach { target ->
                    val question = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $target\r\n\r\n".toByteArray()
                    socket.send(DatagramPacket(question, question.size, search))
                }
                val end = System.nanoTime() + wait * 1_000_000L
                val buffer = ByteArray(4_096)
                while (true) {
                    val left = (end - System.nanoTime()) / 1_000_000
                    // När någon har svarat räcker det att vänta en kort stund på fler.
                    if (left <= 0) break
                    socket.soTimeout = if (locations.isEmpty()) left.toInt() else minOf(left.toInt(), 400).coerceAtLeast(1)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val location = String(packet.data, 0, packet.length).lines()
                        .firstOrNull { it.startsWith("location:", ignoreCase = true) }?.substringAfter(':')?.trim() ?: continue
                    // Adressen måste höra till den som svarade, så att ingen kan skicka appen någon annanstans.
                    if (runCatching { URI(location).host }.getOrNull() == packet.address.hostAddress) locations += location
                }
            }
            return locations.firstNotNullOfOrNull { location ->
                try {
                    describe(location, local)
                } catch (_: IOException) {
                    null
                }
            } ?: throw NoRouterException()
        }

        private fun describe(location: String, local: InetAddress): Router? {
            val description = read(connect(location))
            return Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL).findAll(description).firstNotNullOfOrNull { match ->
                val service = tag(match.value, "serviceType")?.takeIf { it in services } ?: return@firstNotNullOfOrNull null
                val control = tag(match.value, "controlURL") ?: return@firstNotNullOfOrNull null
                val base = URI(location)
                val address = base.resolve(control)
                if (address.host == base.host) Router(address.toString(), service, local) else null
            }
        }

        private fun connect(url: String) = (URI(url).toURL().openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = 4_000
            readTimeout = 8_000
            instanceFollowRedirects = false
        }

        private fun read(connection: HttpURLConnection) =
            connection.inputStream.use { it.readNBytesCompat(MAX_ANSWER).decodeToString() }

        private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8_192)
            while (out.size() < max) {
                val n = read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }

        private fun tag(xml: String, name: String) =
            Regex("<$name(?:\\s[^>]*)?>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.trim()
    }
}

/** Privata adresser och 100.64.0.0/10, som operatörer använder när flera kunder delar på en adress. */
internal fun isShared(address: String): Boolean {
    val (a, b) = address.split('.').map { it.toInt() }
    return a == 10 || a == 0 || a == 127 || a == 192 && b == 168 || a == 172 && b in 16..31 || a == 169 && b == 254 || a == 100 && b in 64..127
}
