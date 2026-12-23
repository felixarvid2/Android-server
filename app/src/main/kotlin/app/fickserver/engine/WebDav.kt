package app.fickserver.engine

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.http.encodeURLPathPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.utils.io.discard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

private val multiStatus = HttpStatusCode(207, "Multi-Status")
private const val METHODS = "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, PROPPATCH, MKCOL, COPY, MOVE, LOCK, UNLOCK"

/** WebDAV (RFC 4918), så att mappen kan kopplas som en nätverksenhet i datorn. */
internal fun Route.webdavRoutes(env: ServerEnv) {
    val storage = checkNotNull(env.storage) { "Servern saknar mapp" }
    route("/{path...}") {
        handle {
            try {
                WebDavCall(env, storage, call).handle()
            } catch (e: BadPathException) {
                throw e
            } catch (_: FileNotFoundException) {
                call.respondText("Finns inte", status = HttpStatusCode.NotFound)
            } catch (e: IOException) {
                call.respondText(e.message ?: "Det gick inte", status = HttpStatusCode.Conflict)
            }
        }
    }
}

private class WebDavCall(private val env: ServerEnv, private val storage: Storage, private val call: ApplicationCall) {
    private val path = cleanPath(call.parameters.getAll("path").orEmpty().joinToString("/"))
    private suspend fun <T> io(block: suspend () -> T) = withContext(Dispatchers.IO) { block() }
    private suspend fun answer(status: HttpStatusCode, text: String = "") = call.respondText(text, status = status)

    suspend fun handle() {
        when (call.request.httpMethod.value) {
            "OPTIONS" -> {
                call.response.header("DAV", "1, 2")
                call.response.header("MS-Author-Via", "DAV")
                call.response.header(HttpHeaders.Allow, METHODS)
                answer(HttpStatusCode.OK)
            }
            "PROPFIND" -> propfind()
            "GET", "HEAD" -> download()
            "PUT" -> allowed(env.config.allowUpload) { upload() }
            "MKCOL" -> allowed(env.config.allowUpload) {
                if (io { storage.stat(path) } != null) return@allowed answer(HttpStatusCode.MethodNotAllowed)
                io { storage.mkdir(path) }
                answer(HttpStatusCode.Created)
            }
            "DELETE" -> allowed(env.config.allowDelete && path.isNotEmpty()) {
                io { storage.stat(path) ?: throw FileNotFoundException(path) }
                io { storage.delete(path) }
                env.log.add(call.client, "tog bort ${fileName(path)}")
                answer(HttpStatusCode.NoContent)
            }
            "MOVE" -> allowed(env.config.allowDelete && path.isNotEmpty()) { relocate(copy = false) }
            "COPY" -> allowed(env.config.allowUpload && path.isNotEmpty()) { relocate(copy = true) }
            "LOCK" -> lock()
            "UNLOCK" -> answer(HttpStatusCode.NoContent)
            // Datorer vill spara egna tidsstämplar. De sparas inte, men ett nej får Windows att avbryta kopieringen.
            "PROPPATCH" -> call.respondText(
                "$XML<D:multistatus xmlns:D=\"DAV:\"><D:response><D:href>${href(path, false)}</D:href>" +
                    "<D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>",
                xmlType, multiStatus,
            )
            else -> answer(HttpStatusCode.MethodNotAllowed)
        }
    }

    private suspend fun allowed(yes: Boolean, block: suspend () -> Unit) =
        if (yes) block() else answer(HttpStatusCode.Forbidden, "Avstängt i appens inställningar")

    private suspend fun propfind() {
        val entry = io { storage.stat(path) } ?: throw FileNotFoundException(path)
        val children = if (entry.isDir && call.request.header("Depth") != "0") io { storage.list(path) } else emptyList()
        val body = buildString {
            append(XML).append("<D:multistatus xmlns:D=\"DAV:\">")
            describe(href(path, entry.isDir), entry)
            val base = href(path, true)
            children.forEach { if (!isPartial(it.name)) describe(base + escapeHtml(it.name.encodeURLPathPart()) + if (it.isDir) "/" else "", it) }
            append("</D:multistatus>")
        }
        call.respondText(body, xmlType, multiStatus)
    }

    private fun StringBuilder.describe(href: String, entry: Entry) {
        append("<D:response><D:href>$href</D:href><D:propstat><D:prop>")
        append("<D:displayname>${escapeHtml(entry.name)}</D:displayname>")
        if (entry.isDir) append("<D:resourcetype><D:collection/></D:resourcetype>") else {
            append("<D:resourcetype/><D:getcontentlength>${entry.size}</D:getcontentlength>")
            append("<D:getcontenttype>${contentTypeOf(entry.name)}</D:getcontenttype>")
            append("<D:getetag>${entry.tag}</D:getetag>")
        }
        append("<D:getlastmodified>${httpDate(entry.modified)}</D:getlastmodified>")
        append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
    }

    private suspend fun download() {
        val entry = io { storage.stat(path) } ?: throw FileNotFoundException(path)
        if (entry.isDir) return answer(HttpStatusCode.OK, "Den här adressen ska öppnas som nätverksenhet, inte i en webbläsare.")
        env.log.add(call.client, "öppnade ${entry.name}")
        call.respondFile(storage, path, entry, download = true)
    }

    private suspend fun upload() {
        val name = fileName(path)
        if (safeFileName(name) != name) return answer(HttpStatusCode.BadRequest)
        val existing = io { storage.stat(path) }
        if (existing?.isDir == true) return answer(HttpStatusCode.MethodNotAllowed)
        if (existing == null && io { storage.stat(parentPath(path)) }?.isDir != true) return answer(HttpStatusCode.Conflict)
        // Windows skapar en tom fil först och fyller den sedan. Det räknas inte som att skriva över.
        if (existing != null && existing.size > 0 && !env.config.allowDelete) return answer(HttpStatusCode.Forbidden)
        if (!io { saveBody(call, storage, path) { env.config.allowDelete || it.size == 0L } }) return answer(HttpStatusCode.InsufficientStorage)
        env.log.add(call.client, "sparade $name")
        answer(if (existing == null) HttpStatusCode.Created else HttpStatusCode.NoContent)
    }

    private suspend fun relocate(copy: Boolean) {
        val header = call.request.header("Destination") ?: return answer(HttpStatusCode.BadRequest)
        val target = cleanPath(header.substringAfter("://").let { if (header.contains("://")) it.substringAfter('/', "") else it }.decodeURLPart())
        val source = io { storage.stat(path) } ?: throw FileNotFoundException(path)
        if (target.isEmpty() || target == path || target.startsWith("$path/")) return answer(HttpStatusCode.Forbidden)
        val existing = io { storage.stat(target) }
        // Målet får inte vara en mapp som källan ligger i, för då försvinner även källan.
        if (path.startsWith("$target/", ignoreCase = true)) return answer(HttpStatusCode.Forbidden)
        // Bara stora och små bokstäver skiljer, så målet är filen själv.
        val same = existing != null && io { storage.isSame(path, target) }
        if (same && copy) return answer(HttpStatusCode.Forbidden)
        if (existing != null && !same) {
            if (call.request.header("Overwrite") == "F") return answer(HttpStatusCode.PreconditionFailed)
            if (!env.config.allowDelete) return answer(HttpStatusCode.Forbidden)
        }
        io {
            when {
                existing == null || same -> place(copy, source, target)
                !source.isDir && !existing.isDir -> if (copy) place(true, source, target) else storage.replace(path, target)
                else -> {
                    // Det gamla flyttas undan och tas bort först när det nya är på plats.
                    val aside = childPath(parentPath(target), partialName(UUID.randomUUID().toString()))
                    storage.rename(target, aside)
                    try {
                        place(copy, source, target)
                    } catch (e: IOException) {
                        runCatching { if (storage.stat(target) != null) storage.delete(target) }
                        storage.rename(aside, target)
                        throw e
                    }
                    storage.delete(aside)
                }
            }
        }
        answer(if (existing == null) HttpStatusCode.Created else HttpStatusCode.NoContent)
    }

    private fun place(copy: Boolean, source: Entry, target: String) = if (copy) copy(source, path, target) else storage.rename(path, target)

    private fun copy(source: Entry, from: String, to: String) {
        if (!source.isDir) return storage.open(from).use { input -> storage.write(to) { input.copyTo(it, 64 * 1024) } }
        // Läs innehållet först, annars kan en kopia hamna i sin egen lista.
        val children = storage.list(from)
        storage.mkdir(to)
        children.filterNot { isPartial(it.name) }.forEach { copy(it, childPath(from, it.name), childPath(to, it.name)) }
    }

    /** Windows och macOS vägrar skriva utan lås. Alla får det de ber om, eftersom hemmabruk sällan krockar. */
    private suspend fun lock() {
        if (!env.config.allowUpload) return answer(HttpStatusCode.Forbidden)
        call.receiveChannel().discard(64 * 1024)
        val token = "opaquelocktoken:${UUID.randomUUID()}"
        call.response.header("Lock-Token", "<$token>")
        call.respondText(
            "$XML<D:prop xmlns:D=\"DAV:\"><D:lockdiscovery><D:activelock><D:locktype><D:write/></D:locktype>" +
                "<D:lockscope><D:exclusive/></D:lockscope><D:depth>0</D:depth><D:timeout>Second-3600</D:timeout>" +
                "<D:locktoken><D:href>$token</D:href></D:locktoken></D:activelock></D:lockdiscovery></D:prop>",
            xmlType,
        )
    }

    private fun href(path: String, dir: Boolean): String {
        val encoded = path.split('/').joinToString("/") { it.encodeURLPathPart() }
        // & är tillåtet i adresser men inte i XML.
        return escapeHtml("/$encoded" + if (dir && encoded.isNotEmpty()) "/" else "")
    }

    private companion object {
        const val XML = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
        val xmlType = ContentType.parse("application/xml; charset=utf-8")
    }
}
