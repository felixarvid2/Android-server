package app.fickserver.engine

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLDecodeException
import io.ktor.http.content.OutgoingContent
import io.ktor.http.decodeURLPart
import io.ktor.http.defaultForFilePath
import io.ktor.http.encodeURLPathPart
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.request.accept
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** Sidor och filer som hör till Fickserver ligger under den här adressen, så de krockar inte med användarens. */
internal const val INTERNAL = "/_fickserver"

/** Skickas av våra egna sidor. Andra webbplatser kan inte sätta den, så de kan inte ändra något i smyg. */
internal const val APP_HEADER = "X-Fickserver"

/** Kontrollerar att porten är ledig innan något startas, så att felet blir begripligt. */
internal fun requireFreePort(port: Int) {
    try {
        ServerSocket().use {
            it.reuseAddress = true
            it.bind(InetSocketAddress(port))
        }
    } catch (_: IOException) {
        throw PortInUseException(port)
    }
}

internal fun startHttp(
    env: ServerEnv,
    /** Anrop som släpps in utan kod. */
    isOpen: (ApplicationCall) -> Boolean = { false },
    routes: Route.() -> Unit,
): RunningServer {
    requireFreePort(env.config.port)
    val auth = Auth(env)
    val engine = embeddedServer(CIO, port = env.config.port, host = "0.0.0.0") {
        install(PartialContent)
        install(AutoHeadResponse)
        install(WebSockets) {
            pingPeriodMillis = 20_000
            timeoutMillis = 40_000
            maxFrameSize = 64 * 1024
        }
        intercept(ApplicationCallPipeline.Plugins) {
            if (HomeNetwork.isOutsider(call.peer)) {
                call.respondText("", status = HttpStatusCode.Forbidden)
                return@intercept finish()
            }
            // En adress utan inledande snedstreck finns bara i egenhändigt skrivna anrop, och kan tolkas olika av olika delar.
            if (!call.request.path().startsWith("/") && call.request.httpMethod != HttpMethod.Options) {
                call.respondText("Ogiltig adress", status = HttpStatusCode.BadRequest)
                return@intercept finish()
            }
            // Utan kod är adressen det enda skyddet mot en webbsida som låtsas att dess eget namn leder till telefonen.
            if (auth.isOff && env.type != ServerType.WEBSITE && !env.isPublic() && !isHomeName(call.request.header(HttpHeaders.Host))) {
                call.respondText("Öppna sidan med telefonens ip-adress i stället.", status = HttpStatusCode.Forbidden)
                return@intercept finish()
            }
            val asset = isPublicAsset(call)
            if (!asset) env.log.seen(call.client)
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Referrer-Policy", "same-origin")
            // Webbläsare frågar om lov med OPTIONS utan att skicka med koden. Svaret avslöjar inget.
            val open = asset || call.request.httpMethod == HttpMethod.Options || isOpen(call)
            if (!open && !auth.check(call)) finish()
        }
        intercept(ApplicationCallPipeline.Call) {
            try {
                proceed()
            } catch (_: BadPathException) {
                if (!call.isHandled) call.respondText("Ogiltig sökväg", status = HttpStatusCode.BadRequest)
            } catch (e: IOException) {
                // Till exempel en mapp som togs bort eller ett minneskort som drogs ut. Har svaret börjat går det inte att rädda.
                if (call.isHandled) throw e
                call.respondText("Mappen eller filen går inte att nå just nu", status = if (e is FileNotFoundException) HttpStatusCode.NotFound else HttpStatusCode.ServiceUnavailable)
            }
        }
        routing {
            get("$INTERNAL/{file}") {
                val file = call.parameters["file"].orEmpty()
                val asset = (if (file in publicAssets) WebAssets.get(file) else null) ?: return@get call.respond(HttpStatusCode.NotFound)
                // Utseendet kan ändras när appen uppdateras. Typsnitten gör det aldrig.
                call.respondAsset(asset, if (file.endsWith(".woff2")) "max-age=2592000" else "no-cache")
            }
            post("$INTERNAL/login") { auth.login(call) }
            routes()
        }
    }
    engine.start(wait = false)
    return object : RunningServer {
        override fun stop() = engine.stop(200, 1_000)
    }
}

/**
 * Adressens delar så som den tolkas när den som ska svara väljs. Jämför alltid med de här, för samma adress kan
 * skrivas på många sätt, till exempel med %61 i stället för a. Null om den inte går att tolka.
 */
internal val ApplicationCall.pathParts: List<String>? get() = try {
    request.path().takeIf { it.startsWith("/") }?.split('/')?.drop(1)?.map { it.decodeURLPart() }
} catch (_: URLDecodeException) {
    null
}

/** Sant för ip-adresser och namn som bara kan finnas på det egna nätverket. */
internal fun isHomeName(host: String?): Boolean {
    val name = host.orEmpty().trim().lowercase()
    if (name.startsWith("[")) return true
    val plain = name.substringBefore(':').removeSuffix(".")
    return '.' !in plain || plain.all { it == '.' || it.isDigit() } ||
        listOf(".local", ".localhost", ".lan", ".home", ".internal", ".home.arpa", ".localdomain", ".fritz.box", ".attlocal.net", ".mshome.net", ".ts.net").any(plain::endsWith)
}

/** Bara precis det som inloggningen behöver släpps in utan kod. Resten av adresserna under [INTERNAL] kan vara vanliga filer. */
private fun isPublicAsset(call: ApplicationCall): Boolean {
    val parts = call.pathParts ?: return false
    if (parts.size != 2 || "/${parts[0]}" != INTERNAL) return false
    return when (call.request.httpMethod) {
        HttpMethod.Get, HttpMethod.Head -> parts[1] in publicAssets
        HttpMethod.Post -> parts[1] == "login"
        else -> false
    }
}

/** Det som inloggningssidan behöver, och som därför visas utan kod. */
internal val publicAssets = setOf("style.css", "font-400.woff2", "font-700.woff2", "bild-docker.svg") +
    ServerType.entries.filter { it.isWeb }.map { "bild-${it.id}.svg" }

/** Den som faktiskt anslöt. Går inte att förfalska, så spärrar ska bygga på den här. */
internal val ApplicationCall.peer: String get() = request.origin.remoteAddress

/**
 * Avsändaren som den visas i händelselistan. Besök via en internetlänk ser ut att komma från telefonen
 * själv, och då står den riktiga adressen i en rubrik som tunneltjänsten lägger till.
 */
internal val ApplicationCall.client: String get() {
    val forwarded = request.header(HttpHeaders.XForwardedFor)?.substringBefore(',')?.trim()?.take(45)
    return if (forwarded != null && peer in loopback) "Internet $forwarded" else peer
}

private val loopback = setOf("127.0.0.1", "0:0:0:0:0:0:0:1", "::1")

private val types = ConcurrentHashMap<String, ContentType>()

internal fun contentTypeOf(name: String): ContentType {
    val end = name.substringAfterLast('.', "").lowercase()
    return types[end] ?: findType(end).also { if (types.size < 1_000) types[end] = it }
}

private fun findType(end: String): ContentType {
    val type = when (end) {
        "heic" -> ContentType("image", "heic")
        "webp" -> ContentType("image", "webp")
        "webm" -> ContentType("video", "webm")
        "mkv" -> ContentType("video", "x-matroska")
        "m4a" -> ContentType("audio", "mp4")
        "opus" -> ContentType("audio", "ogg")
        "js", "mjs" -> ContentType("text", "javascript")
        "svg" -> ContentType("image", "svg+xml")
        "woff2" -> ContentType("font", "woff2")
        "webmanifest" -> ContentType("application", "manifest+json")
        else -> ContentType.defaultForFilePath("fil.$end")
    }
    return if (type.contentType == "text") type.withCharset(Charsets.UTF_8) else type
}

internal suspend fun ApplicationCall.respondJson(body: String, status: HttpStatusCode = HttpStatusCode.OK) {
    response.header(HttpHeaders.CacheControl, "no-store")
    // Långa listor blir ungefär en tiondel så stora, och det märks på ett trådlöst nät.
    if (body.length < 2_000 || !acceptsGzip) return respondText(body, ContentType.Application.Json, status)
    response.header(HttpHeaders.ContentEncoding, "gzip")
    respondBytes(gzip(body.toByteArray(), Deflater.BEST_SPEED), ContentType.Application.Json, status)
}

internal suspend fun ApplicationCall.respondPage(
    page: String,
    values: Map<String, String> = emptyMap(),
    status: HttpStatusCode = HttpStatusCode.OK,
) {
    // En sida utan egna värden är alltid likadan, så webbläsaren får spara den och bara fråga om den har ändrats.
    if (values.isEmpty() && status == HttpStatusCode.OK) return respondAsset(WebAssets.get(page)!!, "no-cache")
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(WebAssets.page(page, values), ContentType.Text.Html.withCharset(Charsets.UTF_8), status)
}

/** Svarar nej och returnerar true om en ändring inte kommer från vår egen sida. */
internal suspend fun ApplicationCall.rejectForeign(): Boolean {
    if (request.header(APP_HEADER) != null) return false
    respondText("Saknar $APP_HEADER", status = HttpStatusCode.Forbidden)
    return true
}

private val ApplicationCall.acceptsGzip get() = request.header(HttpHeaders.AcceptEncoding)?.contains("gzip") == true

private fun gzip(bytes: ByteArray, level: Int): ByteArray {
    val out = ByteArrayOutputStream(bytes.size / 4 + 64)
    object : GZIPOutputStream(out, 8 * 1024) {
        init {
            def.setLevel(level)
        }
    }.use { it.write(bytes) }
    return out.toByteArray()
}

/** En färdig fil i minnet, även packad om det lönar sig. */
internal class Asset(val bytes: ByteArray, val type: ContentType) {
    val packed: ByteArray? by lazy {
        if (bytes.size < 1_000 || !isText(type)) null
        else gzip(bytes, Deflater.BEST_COMPRESSION)
    }
    val tag: String by lazy { "\"${MessageDigest.getInstance("SHA-256").digest(bytes).take(9).joinToString("") { "%02x".format(it) }}\"" }
}

private fun isText(type: ContentType) =
    type.contentType == "text" || type.contentSubtype in setOf("json", "svg+xml", "javascript", "xml", "manifest+json")

/** Svarar med något ur minnet. Har besökaren redan samma version skickas bara ett "oförändrad". */
internal suspend fun ApplicationCall.respondAsset(asset: Asset, cache: String) {
    response.header(HttpHeaders.CacheControl, cache)
    response.header(HttpHeaders.ETag, asset.tag)
    if (hasVersion(asset.tag)) return respond(HttpStatusCode.NotModified)
    val packed = asset.packed ?: return respondBytes(asset.bytes, asset.type)
    response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
    // Den som ber om en del av filen ska få den opackade.
    if (!acceptsGzip || request.header(HttpHeaders.Range) != null) {
        return respondBytes(asset.bytes, asset.type)
    }
    response.header(HttpHeaders.ContentEncoding, "gzip")
    respondBytes(packed, asset.type)
}

internal fun ApplicationCall.hasVersion(tag: String) =
    request.header(HttpHeaders.IfNoneMatch)?.split(',')?.any { it.trim().removePrefix("W/") == tag } == true

/** Appens egna sidor. De läses ur installationsfilen en gång och ligger sedan i minnet. */
internal object WebAssets {
    private val assets = ConcurrentHashMap<String, Asset>()
    private val templates = ConcurrentHashMap<String, List<String>>()
    private val slot = Regex("\\{\\{(\\w+)\\}\\}")

    fun get(name: String): Asset? = assets[name] ?: read(name)?.let { Asset(it, contentTypeOf(name)) }?.also { assets[name] = it }

    private fun read(name: String) = javaClass.classLoader!!.getResourceAsStream("web/$name")?.use { it.readBytes() }

    /** Fyller i {{namn}} i en sida. Värdena görs ofarliga för HTML. */
    fun page(name: String, values: Map<String, String>): String {
        // Varannan bit är text och varannan namnet på ett värde.
        val parts = templates.getOrPut(name) {
            val text = get(name)!!.bytes.decodeToString()
            buildList {
                var at = 0
                slot.findAll(text).forEach {
                    add(text.substring(at, it.range.first))
                    add(it.groupValues[1])
                    at = it.range.last + 1
                }
                add(text.substring(at))
            }
        }
        return buildString {
            parts.forEachIndexed { i, part -> append(if (i % 2 == 0) part else values[part]?.let(::escapeHtml) ?: "{{$part}}") }
        }
    }
}

/** Små filer som hämtas ofta, till exempel på en webbplats, hålls i minnet tills de ändras. */
internal class FileCache(private val storage: Storage, private val limit: Int = 12_000_000) {
    private class Saved(val modified: Long, val size: Long, val asset: Asset)

    private var used = 0
    private val files = LinkedHashMap<String, Saved>(64, 0.75f, true)

    fun get(path: String, entry: Entry): Asset? {
        if (entry.size > 512 * 1024) return null
        synchronized(files) { files[path] }?.let { if (it.modified == entry.modified && it.size == entry.size) return it.asset }
        val asset = Asset(storage.open(path).use { it.readBytes() }, contentTypeOf(entry.name))
        // Ändras filen precis nu är det bättre att läsa om den nästa gång.
        if (asset.bytes.size.toLong() != entry.size) return asset
        synchronized(files) {
            files.put(path, Saved(entry.modified, entry.size, asset))?.let { used -= it.asset.bytes.size }
            used += asset.bytes.size
            val oldest = files.entries.iterator()
            while (used > limit && oldest.hasNext()) {
                used -= oldest.next().value.asset.bytes.size
                oldest.remove()
            }
        }
        return asset
    }
}

internal fun escapeHtml(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;").replace("'", "&#39;")

/** Skickar en fil ur [storage]. PartialContent-pluginen använder readFrom(range) för spolning i ljud och video. */
internal class StorageContent(
    private val storage: Storage,
    private val path: String,
    private val entry: Entry,
) : OutgoingContent.ReadChannelContent() {
    override val contentLength get() = entry.size
    override val contentType get() = contentTypeOf(entry.name)

    // De ligger här för att den som fortsätter en avbruten hämtning ska få hela filen om den har ändrats.
    override val headers = headersOf(HttpHeaders.ETag to listOf(entry.tag), HttpHeaders.LastModified to listOf(httpDate(entry.modified)))

    override fun readFrom() = read(0, entry.size)
    override fun readFrom(range: LongRange) = read(range.first, range.last - range.first + 1)

    private fun read(offset: Long, length: Long): ByteReadChannel =
        CoroutineScope(Dispatchers.IO).writer {
            storage.open(path).use { input ->
                input.skipFully(offset)
                val buffer = ByteArray(64 * 1024)
                var left = length
                while (left > 0) {
                    val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    if (n < 0) throw IOException("Filen blev kortare under överföringen")
                    channel.writeFully(buffer, 0, n)
                    left -= n
                }
            }
        }.channel
}

internal fun InputStream.skipFully(count: Long) {
    var left = count
    while (left > 0) {
        val n = skip(left)
        if (n > 0) left -= n else if (read() >= 0) left-- else throw IOException("Förbi slutet på filen")
    }
}

internal suspend fun ApplicationCall.respondFile(storage: Storage, path: String, entry: Entry, download: Boolean) {
    if (download) {
        response.header(HttpHeaders.ContentDisposition, "attachment; filename*=UTF-8''${entry.name.encodeURLPathPart()}")
    }
    if (hasVersion(entry.tag)) {
        response.header(HttpHeaders.ETag, entry.tag)
        return respond(HttpStatusCode.NotModified)
    }
    respond(StorageContent(storage, path, entry))
}

internal val Entry.tag get() = "\"${size.toString(16)}-${modified.toString(16)}\""

private val httpDateFormat = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)
internal fun httpDate(time: Long): String = httpDateFormat.format(Instant.ofEpochMilli(time))

/** Stoppar den som gissar koder: efter fem fel får enheten vänta en minut. */
internal class LoginGuard(private val now: () -> Long = System::currentTimeMillis) {
    private class Tries(var count: Int, var since: Long)

    private val tries = HashMap<String, Tries>()

    /**
     * Alla som kommer via en internetlänk delar adress, och koden är då alltid lång. Därför finns ett högt tak för dem
     * tillsammans, och ett lågt för var och en, så att en enda person inte kan stänga ute de andra.
     */
    private fun limit(client: String) = if (isShared(client)) 100 else 5

    private fun isShared(client: String) = client in loopback || client == ALL_IPV6

    private fun all(client: String) = client.substringBefore(' ')

    fun blocked(client: String) = isBlocked(client) || all(client) != client && isBlocked(all(client))

    fun failed(client: String) {
        // Den som redan är spärrad får inte förlänga spärren.
        if (blocked(client)) return
        count(client)
        if (all(client) != client) count(all(client))
    }

    @Synchronized
    private fun isBlocked(client: String): Boolean {
        val t = tries[client] ?: return false
        if (now() - t.since > 60_000) tries.remove(client)
        return client in tries && t.count >= limit(client)
    }

    @Synchronized
    private fun count(client: String) {
        if (tries.size > 1_000) tries.values.removeAll { now() - it.since > 60_000 }
        val t = tries.getOrPut(client) { Tries(0, now()) }
        t.count++
        t.since = now()
    }

    @Synchronized
    fun succeeded(client: String) {
        // Bakom en internetlänk kan den som lyckas vara någon helt annan än den som gissar.
        if (!isShared(all(client))) tries.remove(client)
    }
}

/** En enda enhet kan byta IPv6-adress hur ofta som helst, så de har också ett gemensamt tak. */
private const val ALL_IPV6 = "ipv6"
internal fun guardKey(peer: String) = if (':' in peer && peer !in loopback) "$ALL_IPV6 $peer" else peer

/** Den som spärren räknar. Via en internetlänk går det bara att skilja besökarna åt med det sista ledet i rubriken, som tjänsten skriver. */
internal fun guardKey(peer: String, forwarded: String?): String {
    val last = forwarded?.substringAfterLast(',')?.trim()?.take(45)?.replace(' ', '_')
    return if (peer in loopback && !last.isNullOrEmpty()) "$peer $last" else guardKey(peer)
}
private val ApplicationCall.guardKey get() = guardKey(peer, request.header(HttpHeaders.XForwardedFor))

internal fun sameSecret(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

/** Värdet i kakan som visar att någon har skrivit rätt kod. Byts koden slutar gamla kakor att gälla. */
internal fun loginToken(secret: String, server: String, code: String): String {
    val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
    return mac.doFinal("$server:$code".toByteArray()).joinToString("") { "%02x".format(it) }
}

/** Koden ur en Authorization-rubrik, om den har en form vi känner till. */
internal fun codeInHeader(header: String?): String? {
    val value = header?.substringAfter(' ', "")?.trim() ?: return null
    return when (header.substringBefore(' ').lowercase()) {
        "bearer" -> value
        "basic" -> runCatching { Base64.getDecoder().decode(value).decodeToString().substringAfter(':') }.getOrNull()
        else -> null
    }
}

/** Bara adresser på den här servern, annars kan en länk skicka vidare till en främmande sida. */
internal fun safeNext(next: String?) = next?.takeIf { it.startsWith("/") && !it.startsWith("//") && '\\' !in it && it.none(Char::isISOControl) } ?: "/"

private const val MAX_LOGIN = 10_000L
internal const val COOKIE_DAYS = 30
internal const val WRONG_CODE = "Koden stämmer inte. Prova igen."
internal const val TOO_MANY_TRIES = "För många försök. Vänta en minut och prova igen."

/** Inloggning med kod: kaka för webbläsare, Basic, Bearer eller ?kod= för program. */
internal class Auth(private val env: ServerEnv) {
    private val password = env.config.password?.takeIf { it.isNotEmpty() }
    private val guard = LoginGuard()
    val isOff get() = password == null

    // Kakor delas mellan portar på samma adress, så varje server behöver ett eget namn.
    private val cookieName = "fickserver_${env.type.id}"
    private val token = password?.let { loginToken(env.secret, env.type.id, it) }

    /** Returnerar true om anropet får fortsätta, annars har ett svar redan skickats. */
    suspend fun check(call: ApplicationCall): Boolean {
        if (password == null || token == null) return true
        call.request.cookies[cookieName]?.let { if (sameSecret(it, token)) return true }
        val client = call.guardKey
        val given = credentials(call)
        if (given != null && !guard.blocked(client)) {
            if (sameSecret(given, password)) {
                guard.succeeded(client)
                if (call.request.queryParameters["kod"] == null || env.type == ServerType.API) return true
                giveCookie(call)
                call.respondRedirect(safeNext(call.request.path()))
                return false
            }
            failed(call)
        }
        val wantsPage = call.request.httpMethod == HttpMethod.Get && call.request.accept()?.contains("text/html") == true
        if (wantsPage) {
            loginPage(call, if (given == null) "" else wrongCode(client), call.request.path())
        } else {
            if (call.request.header(APP_HEADER) == null) {
                call.response.header(HttpHeaders.WWWAuthenticate, "Basic realm=\"Fickserver\", charset=\"UTF-8\"")
            }
            call.respondText("Koden saknas eller är fel", status = HttpStatusCode.Unauthorized)
        }
        return false
    }

    suspend fun login(call: ApplicationCall) {
        // Formuläret läses innan koden är känd, så det får bara vara litet.
        val body = call.receiveChannel().readBuffer(MAX_LOGIN + 1).readByteArray()
        if (body.size > MAX_LOGIN) return call.respondText("För långt", status = HttpStatusCode.PayloadTooLarge)
        val form = parseQueryString(body.decodeToString())
        val next = safeNext(form["next"])
        val client = call.guardKey
        when {
            password == null -> call.respondRedirect(next)
            guard.blocked(client) -> loginPage(call, wrongCode(client), next)
            sameSecret(form["kod"].orEmpty().trim(), password) -> {
                guard.succeeded(client)
                giveCookie(call)
                env.log.add(call.client, "loggade in")
                call.respondRedirect(next)
            }
            else -> {
                failed(call)
                loginPage(call, wrongCode(client), next)
            }
        }
    }

    private fun failed(call: ApplicationCall) {
        guard.failed(call.guardKey)
        env.log.add(call.client, "skrev fel kod")
    }

    private fun wrongCode(client: String) = if (guard.blocked(client)) TOO_MANY_TRIES else WRONG_CODE

    private fun giveCookie(call: ApplicationCall) = call.response.cookies.append(
        Cookie(cookieName, token!!, path = "/", httpOnly = true, maxAge = COOKIE_DAYS * 24 * 3600, extensions = mapOf("SameSite" to "Lax")),
    )

    private suspend fun loginPage(call: ApplicationCall, message: String, next: String) = call.respondPage(
        "login.html", mapOf("message" to message, "next" to next, "server" to env.type.id), HttpStatusCode.Unauthorized,
    )

    private fun credentials(call: ApplicationCall): String? {
        call.request.queryParameters["kod"]?.let { return it }
        return codeInHeader(call.request.header(HttpHeaders.Authorization))
    }
}
