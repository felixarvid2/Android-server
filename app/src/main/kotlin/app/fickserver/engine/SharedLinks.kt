package app.fickserver.engine

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

private const val LINK = "lank"
private const val MAX_HOURS = 24 * 30

/**
 * Länkar till en enda fil eller mapp, som fungerar utan kod en begränsad tid. Allt som behövs står i adressen och är
 * signerat, så inget sparas. Byts koden, eller går tiden ut, slutar länken att gälla.
 */
internal class SharedLinks(private val env: ServerEnv, private val now: () -> Long = System::currentTimeMillis) {
    private fun sign(path: String, until: Long) =
        loginToken(env.secret, "$LINK ${env.type.id} $until ${env.config.password.orEmpty()}", path).take(40)

    fun create(path: String, hours: Int): String {
        // Hela minuter, så att adressen blir kortare.
        val until = now() / 60_000 + hours * 60L
        return "/$LINK/$until-${sign(path, until)}/" + path.split('/').joinToString("/") { it.encodeURLPathPart() }
    }

    fun isValid(token: String, path: String): Boolean {
        val until = token.substringBefore('-').toLongOrNull() ?: return false
        return path.isNotEmpty() && now() / 60_000 < until && sameSecret(token, "$until-${sign(path, until)}")
    }
}

/** Länkarna släpps in utan kod. Om de gäller avgörs när de öppnas, så att den som kommer för sent får veta det. */
internal fun isSharedLink(call: ApplicationCall): Boolean =
    call.request.httpMethod in setOf(HttpMethod.Get, HttpMethod.Head) && call.pathParts?.let { it.size > 2 && it[0] == LINK } == true

internal fun Route.sharedLinkRoutes(env: ServerEnv) {
    val links = SharedLinks(env)
    val storage = env.files

    post("/api/link") {
        if (call.rejectForeign()) return@post
        if (env.config.onlyReceive) return@post call.refuse(HIDDEN)
        val path = call.queryPath()
        val hours = call.request.queryParameters["hours"]?.toIntOrNull()?.takeIf { it in 1..MAX_HOURS }
            ?: return@post call.respondText("Ange hur länge länken ska gälla", status = HttpStatusCode.BadRequest)
        if (path.isEmpty() || withContext(Dispatchers.IO) { storage.stat(path) } == null) return@post call.notFound()
        env.log.add(call.client, "skapade en länk till ${fileName(path)}")
        call.respondText(links.create(path, hours))
    }

    get("/$LINK/{token}/{path...}") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        // Sökmotorer och förhandsvisningar ska inte spara något som bara gäller en stund.
        call.response.header("X-Robots-Tag", "noindex")
        val path = call.urlPath()
        val valid = !env.config.onlyReceive && links.isValid(call.parameters["token"].orEmpty(), path)
        val entry = if (valid) withContext(Dispatchers.IO) { storage.stat(path) } else null
        if (entry == null) {
            val values = mapOf("title" to "Länken gäller inte längre", "info" to "Be den som skickade den om en ny.", "href" to "", "kind" to "", "button" to "")
            return@get call.respondPage("link.html", values, HttpStatusCode.NotFound)
        }
        val wanted = call.request.queryParameters
        when {
            wanted["ladda"] == null && wanted["visa"] == null -> call.respondPage(
                "link.html",
                mapOf(
                    "title" to entry.name, "info" to if (entry.isDir) "Mapp" else readableSize(entry.size),
                    "href" to call.request.path(), "kind" to kindOf(entry), "button" to if (entry.isDir) "Hämta som zip" else "Hämta",
                ),
            )
            entry.isDir -> {
                env.log.add(call.client, "hämtade mappen ${entry.name} med en länk")
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename*=UTF-8''${entry.name.encodeURLPathPart()}.zip")
                call.respondOutputStream(ContentType.Application.Zip) { zipTo(this, storage, path, null) }
            }
            else -> {
                val download = wanted["ladda"] != null || !isViewable(entry.name)
                val firstPart = call.request.headers[HttpHeaders.Range]?.startsWith("bytes=0-") ?: true
                if (download && firstPart) env.log.add(call.client, "hämtade ${entry.name} med en länk")
                call.respondFile(storage, path, entry, download)
            }
        }
    }
}

internal fun readableSize(bytes: Long): String {
    if (bytes < 1_000) return "$bytes byte"
    var size = bytes / 1_000.0
    val units = listOf("kB", "MB", "GB")
    var unit = 0
    while (size >= 1_000 && unit < units.lastIndex) { size /= 1_000; unit++ }
    return String.format(Locale.forLanguageTag("sv"), if (size < 10) "%.1f %s" else "%.0f %s", size, units[unit])
}
