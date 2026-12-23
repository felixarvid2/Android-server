package app.fickserver.engine

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.method
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import java.io.FileNotFoundException
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.UUID
import kotlin.concurrent.thread

/*
 * Tv-apparater hittar bilder och film med DLNA (UPnP MediaServer 1). Tv:n ropar på nätverket, får adressen till
 * en beskrivning och bläddrar sedan med SOAP-anrop. En tv kan inte skriva in någon kod.
 */

private const val TV = "/tv"
private const val SERVER = "urn:schemas-upnp-org:device:MediaServer:1"
private const val CONTENT = "urn:schemas-upnp-org:service:ContentDirectory:1"
private const val CONNECTION = "urn:schemas-upnp-org:service:ConnectionManager:1"

/** OP=01 betyder att det går att spola, och flaggorna att filen kan strömmas eller hämtas i bakgrunden. */
private const val FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"

internal val ServerEnv.deviceId: String get() = UUID.nameUUIDFromBytes("$secret tv".toByteArray()).toString()

/** Sant för anrop från en tv på det egna nätverket, när användaren har slagit på det. De släpps in utan kod. */
internal fun isTv(env: ServerEnv, call: ApplicationCall): Boolean = env.config.tv && !env.isPublic() && call.request.path().startsWith("$TV/") &&
    fromHome(call.peer, call.request.header(HttpHeaders.Host).orEmpty(), call.request.header(HttpHeaders.XForwardedFor))

internal fun fromHome(peer: String, host: String, forwarded: String?): Boolean {
    // Via en internetlänk går det inte att veta vem som egentligen frågar.
    if (forwarded != null) return false
    // En tv använder alltid telefonens ip-adress. Med ett namn kan det vara en webbsida som försöker lura sig in.
    if (host.isEmpty() || host.any { it != '.' && it != ':' && !it.isDigit() }) return false
    return peer.isNotEmpty() && peer.all { it == '.' || it.isDigit() } && InetAddress.getByName(peer).isSiteLocalAddress
}

internal fun Route.tvRoutes(env: ServerEnv) {
    if (!env.config.tv) return
    val storage = checkNotNull(env.storage) { "Servern saknar mapp" }

    route(TV) {
        get("/enhet.xml") { call.respondXml(description(env)) }
        get("/innehall.xml") { call.respondXml(contentActions) }
        get("/anslutning.xml") { call.respondXml(connectionActions) }

        post("/innehall") {
            val body = call.receiveChannel().readBuffer(64 * 1024L).readByteArray().decodeToString()
            val base = "http://${call.request.header(HttpHeaders.Host)}$TV"
            when (call.request.header("SOAPACTION").orEmpty().trim('"').substringAfter('#')) {
                "Browse" -> {
                    val answer = withContext(Dispatchers.IO) { browse(storage, body, base) }
                    if (answer == null) call.soapError(701, "No such object") else call.soap(CONTENT, "Browse", answer)
                }
                "GetSystemUpdateID" -> call.soap(CONTENT, "GetSystemUpdateID", "<Id>1</Id>")
                "GetSearchCapabilities" -> call.soap(CONTENT, "GetSearchCapabilities", "<SearchCaps></SearchCaps>")
                "GetSortCapabilities" -> call.soap(CONTENT, "GetSortCapabilities", "<SortCaps></SortCaps>")
                else -> call.soapError(401, "Invalid Action")
            }
        }
        post("/anslutning") {
            when (call.request.header("SOAPACTION").orEmpty().trim('"').substringAfter('#')) {
                "GetProtocolInfo" -> call.soap(CONNECTION, "GetProtocolInfo", "<Source>http-get:*:image/jpeg:*,http-get:*:video/mp4:*,http-get:*:audio/mpeg:*,http-get:*:*:*</Source><Sink></Sink>")
                "GetCurrentConnectionIDs" -> call.soap(CONNECTION, "GetCurrentConnectionIDs", "<ConnectionIDs>0</ConnectionIDs>")
                else -> call.soapError(401, "Invalid Action")
            }
        }

        // Vissa tv-apparater vägrar visa servern om de inte får prenumerera på ändringar. Det skickas aldrig några.
        method(HttpMethod("SUBSCRIBE")) {
            route("/handelser") {
                handle {
                    call.response.header("SID", call.request.header("SID") ?: "uuid:${UUID.randomUUID()}")
                    call.response.header("TIMEOUT", "Second-1800")
                    call.respondText("")
                }
            }
        }
        method(HttpMethod("UNSUBSCRIBE")) { route("/handelser") { handle { call.respondText("") } } }

        get("/fil/{path...}") {
            val path = cleanPath(call.parameters.getAll("path").orEmpty().joinToString("/"))
            val entry = withContext(Dispatchers.IO) { storage.peek(path, 5_000) }
            // Bara det som går att bläddra fram får hämtas utan kod.
            if (entry == null || !onTv(entry) || entry.isDir || path.split('/').any { it.startsWith(".") }) return@get call.respond(HttpStatusCode.NotFound)
            call.response.header("contentFeatures.dlna.org", FEATURES)
            call.response.header("transferMode.dlna.org", call.request.header("transferMode.dlna.org") ?: if (contentTypeOf(entry.name).contentType == "image") "Interactive" else "Streaming")
            if (call.request.header(HttpHeaders.Range)?.startsWith("bytes=0-") != false) env.log.add(call.client, "visar ${entry.name} på tv:n")
            call.respondFile(storage, path, entry, download = false)
        }
        get("/tumme/{path...}") {
            val path = cleanPath(call.parameters.getAll("path").orEmpty().joinToString("/"))
            val bytes = if (path.split('/').any { it.startsWith(".") }) null else withContext(Dispatchers.IO) { env.thumbnail(path) }
            if (bytes == null) call.respond(HttpStatusCode.NotFound) else call.respondBytes(bytes, ContentType.Image.JPEG)
        }
    }
}

private val xmlType = ContentType.parse("text/xml; charset=\"utf-8\"")
private const val XML = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"

private suspend fun ApplicationCall.respondXml(body: String, status: HttpStatusCode = HttpStatusCode.OK) {
    response.header("EXT", "")
    respondText(XML + body, xmlType, status)
}

private suspend fun ApplicationCall.envelope(body: String, status: HttpStatusCode) = respondXml(
    "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>$body</s:Body></s:Envelope>",
    status,
)

private suspend fun ApplicationCall.soap(service: String, action: String, body: String) =
    envelope("<u:${action}Response xmlns:u=\"$service\">$body</u:${action}Response>", HttpStatusCode.OK)

private suspend fun ApplicationCall.soapError(code: Int, text: String) = envelope(
    "<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">" +
        "<errorCode>$code</errorCode><errorDescription>$text</errorDescription></UPnPError></detail></s:Fault>",
    HttpStatusCode.InternalServerError,
)

/** Svg-bilder kan innehålla program som körs i webbläsaren, så de lämnas inte ut här. */
private fun onTv(entry: Entry) = !entry.name.startsWith(".") && (entry.isDir || contentTypeOf(entry.name).let { it.contentType in setOf("image", "video", "audio") && it.contentSubtype != "svg+xml" })

/** Mappar och filer får sin sökväg som id. Den kodas, för en del apparater klarar inte å, ä och ö i ett id. */
private fun idOf(path: String) = if (path.isEmpty()) "0" else "m" + Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray())

private fun pathOf(id: String): String? = if (id == "0") "" else try {
    cleanPath(Base64.getUrlDecoder().decode(id.removePrefix("m")).decodeToString())
} catch (_: IllegalArgumentException) {
    null
} catch (_: BadPathException) {
    null
}

private fun argument(body: String, name: String) =
    Regex("<(?:\\w+:)?$name(?:\\s[^>]*)?>([^<]*)</").find(body)?.groupValues?.get(1)?.trim().orEmpty()

/** Svarar på Browse. Returnerar null om det tv:n frågar om inte finns. */
private fun browse(storage: Storage, body: String, base: String): String? {
    val path = pathOf(argument(body, "ObjectID"))?.takeIf { p -> p.split('/').none { it.startsWith(".") } } ?: return null
    val metadata = argument(body, "BrowseFlag") == "BrowseMetadata"
    val all = if (metadata) listOf(parentPath(path) to (storage.stat(path)?.takeIf(::onTv) ?: return null).copy(name = fileName(path)))
    else try {
        storage.list(path).filter(::onTv).sortedWith(compareByDescending<Entry> { it.isDir }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }).map { path to it }
    } catch (_: FileNotFoundException) {
        return null
    }
    val start = argument(body, "StartingIndex").toIntOrNull()?.coerceAtLeast(0) ?: 0
    // Noll betyder "så många som möjligt".
    val count = argument(body, "RequestedCount").toIntOrNull()?.takeIf { it in 1..1_000 } ?: 1_000
    val shown = all.drop(start).take(count)
    val list = buildString {
        append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">")
        shown.forEach { (parent, entry) -> describe(if (metadata) path else childPath(parent, entry.name), if (path.isEmpty() && metadata) "-1" else idOf(parent), entry, base) }
        append("</DIDL-Lite>")
    }
    return "<Result>${escapeHtml(list)}</Result><NumberReturned>${shown.size}</NumberReturned><TotalMatches>${all.size}</TotalMatches><UpdateID>1</UpdateID>"
}

private fun StringBuilder.describe(path: String, parent: String, entry: Entry, base: String) {
    val title = "<dc:title>${escapeHtml(if (path.isEmpty()) "Bilder och film" else if (entry.isDir) entry.name else entry.name.substringBeforeLast('.'))}</dc:title>"
    val id = "id=\"${idOf(path)}\" parentID=\"$parent\" restricted=\"1\""
    if (entry.isDir) {
        append("<container $id searchable=\"0\">$title<upnp:class>object.container.storageFolder</upnp:class></container>")
        return
    }
    val type = contentTypeOf(entry.name)
    val kind = when (type.contentType) {
        "image" -> "imageItem.photo"
        "video" -> "videoItem.movie"
        else -> "audioItem.musicTrack"
    }
    val address = path.split('/').joinToString("/") { escapeHtml(it.encodeURLPathPart()) }
    append("<item $id>$title<upnp:class>object.item.$kind</upnp:class>")
    if (entry.modified > 0) append("<dc:date>${java.time.Instant.ofEpochMilli(entry.modified).toString().take(10)}</dc:date>")
    append("<upnp:albumArtURI>$base/tumme/$address</upnp:albumArtURI>")
    append("<res protocolInfo=\"http-get:*:${type.withoutParameters()}:$FEATURES\" size=\"${entry.size}\">$base/fil/$address</res></item>")
}

private fun description(env: ServerEnv) = "<root xmlns=\"urn:schemas-upnp-org:device-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion><device>" +
    "<deviceType>$SERVER</deviceType><friendlyName>${escapeHtml(env.deviceName)}</friendlyName><manufacturer>Fickserver</manufacturer>" +
    "<modelName>Fickserver</modelName><modelNumber>1</modelNumber><UDN>uuid:${env.deviceId}</UDN>" +
    "<dlna:X_DLNADOC xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">DMS-1.50</dlna:X_DLNADOC><serviceList>" +
    listOf(Triple(CONTENT, "ContentDirectory", "innehall"), Triple(CONNECTION, "ConnectionManager", "anslutning")).joinToString("") { (type, name, path) ->
        "<service><serviceType>$type</serviceType><serviceId>urn:upnp-org:serviceId:$name</serviceId><SCPDURL>$TV/$path.xml</SCPDURL>" +
            "<controlURL>$TV/$path</controlURL><eventSubURL>$TV/handelser</eventSubURL></service>"
    } + "</serviceList></device></root>"

/** Beskriver vilka anrop som finns. Varje uppgift är namn, riktning och vilken sorts värde det är. */
private fun actions(all: Map<String, List<Triple<String, String, String>>>): String {
    val arguments = all.entries.joinToString("") { (action, list) ->
        "<action><name>$action</name><argumentList>" + list.joinToString("") { (name, direction, variable) ->
            "<argument><name>$name</name><direction>$direction</direction><relatedStateVariable>$variable</relatedStateVariable></argument>"
        } + "</argumentList></action>"
    }
    val variables = all.values.flatten().map { it.third }.distinct().joinToString("") {
        val number = it.endsWith("Count") || it.endsWith("Index") || it.endsWith("UpdateID")
        val allowed = if (it.endsWith("BrowseFlag")) "<allowedValueList><allowedValue>BrowseMetadata</allowedValue><allowedValue>BrowseDirectChildren</allowedValue></allowedValueList>" else ""
        "<stateVariable sendEvents=\"${if (it == "SystemUpdateID") "yes" else "no"}\"><name>$it</name><dataType>${if (number) "ui4" else "string"}</dataType>$allowed</stateVariable>"
    }
    return "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion>" +
        "<actionList>$arguments</actionList><serviceStateTable>$variables</serviceStateTable></scpd>"
}

private val contentActions = actions(
    mapOf(
        "Browse" to listOf(
            Triple("ObjectID", "in", "A_ARG_TYPE_ObjectID"), Triple("BrowseFlag", "in", "A_ARG_TYPE_BrowseFlag"), Triple("Filter", "in", "A_ARG_TYPE_Filter"),
            Triple("StartingIndex", "in", "A_ARG_TYPE_Index"), Triple("RequestedCount", "in", "A_ARG_TYPE_Count"), Triple("SortCriteria", "in", "A_ARG_TYPE_SortCriteria"),
            Triple("Result", "out", "A_ARG_TYPE_Result"), Triple("NumberReturned", "out", "A_ARG_TYPE_Count"),
            Triple("TotalMatches", "out", "A_ARG_TYPE_Count"), Triple("UpdateID", "out", "A_ARG_TYPE_UpdateID"),
        ),
        "GetSystemUpdateID" to listOf(Triple("Id", "out", "SystemUpdateID")),
        "GetSearchCapabilities" to listOf(Triple("SearchCaps", "out", "SearchCapabilities")),
        "GetSortCapabilities" to listOf(Triple("SortCaps", "out", "SortCapabilities")),
    ),
)

private val connectionActions = actions(
    mapOf(
        "GetProtocolInfo" to listOf(Triple("Source", "out", "SourceProtocolInfo"), Triple("Sink", "out", "SinkProtocolInfo")),
        "GetCurrentConnectionIDs" to listOf(Triple("ConnectionIDs", "out", "CurrentConnectionIDs")),
    ),
)

/** Svarar när tv-apparater ropar på nätverket (SSDP), och talar själv om när servern kommer och går. */
internal class TvBeacon(private val env: ServerEnv) : RunningServer {
    private val group = InetAddress.getByName("239.255.255.250")
    private val joined = HashSet<Pair<String, Inet4Address>>()
    private val kinds = listOf("upnp:rootdevice", "uuid:${env.deviceId}", SERVER, CONTENT, CONNECTION)
    @Volatile private var open = true
    private lateinit var socket: MulticastSocket

    fun start() {
        socket = MulticastSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(PORT))
            timeToLive = 4
            soTimeout = 1_000
        }
        thread(name = "tv", isDaemon = true) {
            val buffer = ByteArray(2_048)
            var checked = 0L
            var told = 0L
            while (open) {
                val now = System.nanoTime() / 1_000_000
                try {
                    // Telefonen kan byta wifi medan servern är igång.
                    if (checked == 0L || now - checked > 20_000) {
                        checked = now
                        if (join() || now - told > 300_000) {
                            told = now
                            tell("ssdp:alive")
                        }
                    }
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    answer(packet)
                } catch (_: SocketTimeoutException) {
                    // Ingen ropade.
                } catch (_: Exception) {
                    // Nätet försvann, eller så skickade någon skräp. Båda delarna går över.
                    if (open) Thread.sleep(1_000)
                }
            }
        }
    }

    override fun stop() {
        open = false
        // Android tillåter inte nätverk i gränssnittets tråd, och den som stoppar ska inte behöva vänta.
        thread(name = "tv-slut", isDaemon = true) {
            runCatching { tell("ssdp:byebye") }
            socket.close()
        }
    }

    /** Lyssnar på alla lokala nätverk. Returnerar sant om något nytt har tillkommit. */
    private fun join(): Boolean {
        val now = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && !it.isLoopback && it.supportsMulticast() }
            .flatMap { network -> network.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.map { network.name to it } }.toSet()
        synchronized(joined) {
            val new = now - joined
            joined.retainAll(now)
            joined += new
            new.forEach { (name, _) ->
                try {
                    socket.joinGroup(InetSocketAddress(group, PORT), NetworkInterface.getByName(name))
                } catch (_: SocketException) {
                    // Redan med i gruppen på det nätverket.
                }
            }
            return new.isNotEmpty()
        }
    }

    private fun answer(packet: DatagramPacket) {
        val wanted = ssdpSearch(String(packet.data, 0, packet.length)) ?: return
        val from = packet.address
        if (!from.isSiteLocalAddress || env.isPublic()) return
        // Den adress som telefonen själv använder för att nå tv:n är också den som tv:n kan nå.
        val mine = DatagramSocket().use {
            it.connect(from, packet.port)
            it.localAddress.hostAddress
        }
        kinds.filter { wanted == "ssdp:all" || wanted == it }.forEach {
            val text = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\nLOCATION: ${location(mine)}\r\n$PRODUCT\r\nST: $it\r\nUSN: ${usn(it)}\r\n\r\n"
            socket.send(DatagramPacket(text.toByteArray(), text.length, from, packet.port))
        }
    }

    private fun tell(what: String) {
        val now = synchronized(joined) { joined.toList() }
        for ((_, address) in now) DatagramSocket(0, address).use { from ->
            for (kind in kinds) {
                val text = "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:$PORT\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: ${location(address.hostAddress)}\r\n" +
                    "NT: $kind\r\nNTS: $what\r\n$PRODUCT\r\nUSN: ${usn(kind)}\r\n\r\n"
                runCatching { from.send(DatagramPacket(text.toByteArray(), text.length, group, PORT)) }
            }
        }
    }

    private fun location(address: String?) = "http://$address:${env.config.port}$TV/enhet.xml"
    private fun usn(kind: String) = "uuid:${env.deviceId}" + if (kind.startsWith("uuid:")) "" else "::$kind"

    private companion object {
        const val PORT = 1900
        const val PRODUCT = "SERVER: Android/1.0 UPnP/1.0 Fickserver/1.0"
    }
}

/** Vad någon letar efter, eller null om paketet är något annat än en sökning. */
internal fun ssdpSearch(text: String): String? {
    val lines = text.split("\r\n", "\n")
    if (!lines.first().startsWith("M-SEARCH")) return null
    return lines.firstOrNull { it.startsWith("ST:", ignoreCase = true) }?.substring(3)?.trim()
}
