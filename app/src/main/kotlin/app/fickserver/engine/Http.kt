package app.fickserver.engine

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.defaultForFilePath
import io.ktor.http.encodeURLPathPart
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.request.accept
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveParameters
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
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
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
            env.log.seen(call.client)
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Referrer-Policy", "same-origin")
            val asset = call.request.path().startsWith("$INTERNAL/")
            // Webbläsare frågar om lov med OPTIONS utan att skicka med koden. Svaret avslöjar inget.
            val open = asset || call.request.httpMethod == HttpMethod.Options || isOpen(call)
            if (!open && !auth.check(call)) finish()
        }
        intercept(ApplicationCallPipeline.Call) {
            try {
                proceed()
            } catch (_: BadPathException) {
                if (call.response.status() == null) call.respondText("Ogiltig sökväg", status = HttpStatusCode.BadRequest)
            }
        }
        routing {
            get("$INTERNAL/{file}") {
                val file = call.parameters["file"].orEmpty()
                val bytes = if (file in publicAssets) WebAssets.bytes(file) else null
                if (bytes == null) return@get call.respond(HttpStatusCode.NotFound)
                call.response.header(HttpHeaders.CacheControl, "max-age=3600")
                call.respondBytes(bytes, contentTypeOf(file))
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

internal fun contentTypeOf(name: String): ContentType {
    val type = when (name.substringAfterLast('.', "").lowercase()) {
        "heic" -> ContentType("image", "heic")
        "webp" -> ContentType("image", "webp")
        "webm" -> ContentType("video", "webm")
        "mkv" -> ContentType("video", "x-matroska")
        "m4a" -> ContentType("audio", "mp4")
        "opus" -> ContentType("audio", "ogg")
        "js", "mjs" -> ContentType("text", "javascript")
        "svg" -> ContentType("image", "svg+xml")
        "woff2" -> ContentType("font", "woff2")
        else -> ContentType.defaultForFilePath(name)
    }
    return if (type.contentType == "text") type.withCharset(Charsets.UTF_8) else type
}

internal suspend fun ApplicationCall.respondJson(body: String, status: HttpStatusCode = HttpStatusCode.OK) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(body, ContentType.Application.Json, status)
}

internal suspend fun ApplicationCall.respondPage(
    page: String,
    values: Map<String, String> = emptyMap(),
    status: HttpStatusCode = HttpStatusCode.OK,
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(WebAssets.page(page, values), ContentType.Text.Html.withCharset(Charsets.UTF_8), status)
}

/** Svarar nej och returnerar true om en ändring inte kommer från vår egen sida. */
internal suspend fun ApplicationCall.rejectForeign(): Boolean {
    if (request.header(APP_HEADER) != null) return false
    respondText("Saknar $APP_HEADER", status = HttpStatusCode.Forbidden)
    return true
}

internal object WebAssets {
    fun bytes(name: String): ByteArray? = javaClass.classLoader!!.getResourceAsStream("web/$name")?.use { it.readBytes() }

    /** Fyller i {{namn}} i en sida. Värdena görs ofarliga för HTML. */
    fun page(name: String, values: Map<String, String>): String =
        values.entries.fold(bytes(name)!!.decodeToString()) { html, (key, value) ->
            html.replace("{{$key}}", escapeHtml(value))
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
    respond(StorageContent(storage, path, entry))
}

/** Stoppar den som gissar koder: efter fem fel får enheten vänta en minut. */
internal class LoginGuard(private val now: () -> Long = System::currentTimeMillis) {
    private class Tries(var count: Int, var since: Long)

    private val tries = HashMap<String, Tries>()

    // Alla som kommer via en internetlänk delar adress. De får fler försök, och har alltid en längre kod.
    private fun limit(client: String) = if (client in loopback) 30 else 5

    @Synchronized
    fun blocked(client: String): Boolean {
        val t = tries[client] ?: return false
        if (now() - t.since > 60_000) tries.remove(client)
        return client in tries && t.count >= limit(client)
    }

    @Synchronized
    fun failed(client: String) {
        val t = tries.getOrPut(client) { Tries(0, now()) }
        t.count++
        t.since = now()
    }

    @Synchronized
    fun succeeded(client: String) {
        tries.remove(client)
    }
}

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

internal const val COOKIE_DAYS = 30
internal const val WRONG_CODE = "Koden stämmer inte. Prova igen."
internal const val TOO_MANY_TRIES = "För många försök. Vänta en minut och prova igen."

/** Inloggning med kod: kaka för webbläsare, Basic, Bearer eller ?kod= för program. */
internal class Auth(private val env: ServerEnv) {
    private val password = env.config.password?.takeIf { it.isNotEmpty() }
    private val guard = LoginGuard()

    // Kakor delas mellan portar på samma adress, så varje server behöver ett eget namn.
    private val cookieName = "fickserver_${env.type.id}"
    private val token = password?.let { loginToken(env.secret, env.type.id, it) }

    /** Returnerar true om anropet får fortsätta, annars har ett svar redan skickats. */
    suspend fun check(call: ApplicationCall): Boolean {
        if (password == null || token == null) return true
        call.request.cookies[cookieName]?.let { if (sameSecret(it, token)) return true }
        val client = call.peer
        val given = credentials(call)
        if (given != null && !guard.blocked(client)) {
            if (sameSecret(given, password)) {
                guard.succeeded(client)
                if (call.request.queryParameters["kod"] == null || env.type == ServerType.API) return true
                giveCookie(call)
                call.respondRedirect(call.request.path())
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
        val form = call.receiveParameters()
        val next = safeNext(form["next"])
        val client = call.peer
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
        guard.failed(call.peer)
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
