package app.fickserver.engine

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Serializable
private class Listing(val path: String, val canUpload: Boolean, val canDelete: Boolean, val items: List<Item>)

@Serializable
private class Item(val name: String, val dir: Boolean, val size: Long, val modified: Long, val kind: String)

private fun kindOf(entry: Entry) = if (entry.isDir) "folder" else when (contentTypeOf(entry.name).contentType) {
    "image" -> "image"
    "video" -> "video"
    "audio" -> "audio"
    else -> "file"
}

private val ServerEnv.files get() = checkNotNull(storage) { "Servern saknar mapp" }

private fun ApplicationCall.queryPath() = cleanPath(request.queryParameters["path"].orEmpty())
private fun ApplicationCall.urlPath() = cleanPath(parameters.getAll("path").orEmpty().joinToString("/"))

private suspend fun ApplicationCall.notFound() = respondText("Filen finns inte", status = HttpStatusCode.NotFound)

private fun Route.listing(env: ServerEnv, include: (Entry) -> Boolean) = get("/api/list") {
    val path = call.queryPath()
    val entries = withContext(Dispatchers.IO) {
        if (env.files.stat(path)?.isDir == true) env.files.list(path) else null
    } ?: return@get call.notFound()
    val items = entries.filter { !it.name.startsWith(".") && include(it) }
        .sortedWith(compareByDescending<Entry> { it.isDir }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        .map { Item(it.name, it.isDir, it.size, it.modified, kindOf(it)) }
    val body = Listing(path, env.config.allowUpload, env.config.allowDelete, items)
    call.respondJson(json.encodeToString(Listing.serializer(), body))
}

private fun Route.fileDownload(env: ServerEnv) = get("/fil/{path...}") {
    val path = call.urlPath()
    val entry = withContext(Dispatchers.IO) { env.files.stat(path) }
    if (entry == null || entry.isDir) return@get call.notFound()
    // HTML och SVG från besökare får aldrig köras på vår adress, så bara ofarliga typer visas direkt.
    val type = contentTypeOf(entry.name)
    val viewable = type.contentType in setOf("image", "video", "audio") && type.contentSubtype != "svg+xml" ||
        type.match(ContentType.Application.Pdf) || type.match(ContentType.Text.Plain)
    val download = !viewable || call.request.queryParameters["ladda"] != null
    val firstPart = call.request.headers[HttpHeaders.Range]?.startsWith("bytes=0-") ?: true
    if (firstPart) env.log.add(call.client, if (download) "hämtade ${entry.name}" else "öppnade ${entry.name}")
    call.respondFile(env.files, path, entry, download)
}

internal fun Route.filesRoutes(env: ServerEnv) {
    val storage = env.files
    get("/") { call.respondPage("files.html") }
    listing(env) { true }
    fileDownload(env)

    get("/zip") {
        val path = call.queryPath()
        val folder = withContext(Dispatchers.IO) { storage.stat(path) }
        if (folder?.isDir != true) return@get call.notFound()
        val name = if (path.isEmpty()) "Filer" else fileName(path)
        env.log.add(call.client, "hämtade mappen $name som zip")
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename*=UTF-8''${name.encodeURLPathPart()}.zip")
        call.respondOutputStream(ContentType.Application.Zip) {
            ZipOutputStream(this).use { zip ->
                zip.setLevel(Deflater.BEST_SPEED)
                addToZip(zip, storage, path, "")
            }
        }
    }

    put("/api/upload") {
        if (call.rejectForeign()) return@put
        if (!env.config.allowUpload) return@put call.respondText("Uppladdning är avstängd", status = HttpStatusCode.Forbidden)
        val folder = call.queryPath()
        val wanted = safeFileName(call.request.queryParameters["name"].orEmpty())
            ?: return@put call.respondText("Filen saknar namn", status = HttpStatusCode.BadRequest)
        val problem = receiveFile(call, storage, folder, wanted) { env.log.add(call.client, "laddade upp $it") }
        if (problem == null) call.respondJson("{}") else call.respondText(problem, status = HttpStatusCode.InsufficientStorage)
    }

    post("/api/mkdir") {
        if (call.rejectForeign()) return@post
        if (!env.config.allowUpload) return@post call.respondText("Uppladdning är avstängd", status = HttpStatusCode.Forbidden)
        val name = safeFileName(call.request.queryParameters["name"].orEmpty())
            ?: return@post call.respondText("Mappen saknar namn", status = HttpStatusCode.BadRequest)
        val path = childPath(call.queryPath(), name)
        change(call, "En mapp med det namnet finns redan") { storage.mkdir(path) }
    }

    post("/api/delete") {
        if (call.rejectForeign()) return@post
        if (!env.config.allowDelete) return@post call.respondText("Borttagning är avstängd", status = HttpStatusCode.Forbidden)
        val path = call.queryPath()
        change(call, "Det gick inte att ta bort") {
            storage.delete(path)
            env.log.add(call.client, "tog bort ${fileName(path)}")
        }
    }
}

private suspend fun change(call: ApplicationCall, problem: String, block: () -> Unit) {
    try {
        withContext(Dispatchers.IO) { block() }
        call.respondJson("{}")
    } catch (e: IOException) {
        if (e is BadPathException) throw e
        call.respondText(problem, status = HttpStatusCode.Conflict)
    }
}

/** Tar emot en ny fil under ett ledigt namn. Returnerar en felbeskrivning, eller null om allt gick bra. */
private suspend fun receiveFile(
    call: ApplicationCall,
    storage: Storage,
    folder: String,
    wanted: String,
    done: (String) -> Unit,
): String? = withContext(Dispatchers.IO) {
    val name = storage.freeName(folder, wanted)
    if (!saveBody(call, storage, childPath(folder, name))) return@withContext "Filen kunde inte sparas. Är telefonens lagring full?"
    done(name)
    null
}

/** Skriver anropets innehåll direkt till en fil. Returnerar false om det inte gick, och lämnar då ingen halv fil. */
internal suspend fun saveBody(call: ApplicationCall, storage: Storage, path: String): Boolean {
    val expected = call.request.contentLength()
    val body = call.receiveChannel()
    var complete = false
    try {
        var received = 0L
        storage.create(path).use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = body.readAvailable(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                received += n
            }
        }
        complete = expected == null || received == expected
    } catch (e: IOException) {
        if (e is BadPathException) throw e
    } finally {
        if (!complete) withContext(NonCancellable) { runCatching { storage.delete(path) } }
    }
    return complete
}

private fun addToZip(zip: ZipOutputStream, storage: Storage, path: String, prefix: String) {
    for (entry in storage.list(path)) {
        if (entry.name.startsWith(".")) continue
        val child = childPath(path, entry.name)
        if (entry.isDir) {
            zip.putNextEntry(ZipEntry("$prefix${entry.name}/"))
            zip.closeEntry()
            addToZip(zip, storage, child, "$prefix${entry.name}/")
        } else {
            zip.putNextEntry(ZipEntry(prefix + entry.name).apply { time = entry.modified })
            storage.open(child).use { it.copyTo(zip, 64 * 1024) }
            zip.closeEntry()
        }
    }
}

internal fun Route.mediaRoutes(env: ServerEnv) {
    get("/") { call.respondPage("media.html") }
    listing(env) { kindOf(it) != "file" }
    fileDownload(env)
    get("/tumme/{path...}") {
        val path = call.urlPath()
        val bytes = withContext(Dispatchers.IO) { env.thumbnail(path) } ?: return@get call.respond(HttpStatusCode.NotFound)
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.respondBytes(bytes, ContentType.Image.JPEG)
    }
}

internal fun Route.websiteRoutes(env: ServerEnv) {
    val storage = env.files
    get("/{path...}") {
        val path = call.urlPath()
        // Dolda filer, till exempel .git, hör inte hemma på en webbplats.
        val hidden = path.split('/').any { it.startsWith(".") }
        val entry = if (hidden) null else withContext(Dispatchers.IO) { storage.stat(path) }
        val url = call.request.uri.substringBefore('?')
        if (entry?.isDir == true && !url.endsWith("/")) return@get call.respondRedirect("$url/")

        val filePath = if (entry?.isDir == true) childPath(path, "index.html") else path
        val file = if (entry?.isDir == true) withContext(Dispatchers.IO) { storage.stat(filePath) } else entry
        when {
            file != null && !file.isDir -> {
                if (contentTypeOf(file.name).match(ContentType.Text.Html)) env.log.add(call.client, "besökte /$path")
                call.respondFile(storage, filePath, file, download = false)
            }
            path.isEmpty() -> {
                env.log.add(call.client, "besökte startsidan")
                val title = env.config.title.ifBlank { "Min webbplats" }
                val text = env.config.text.ifBlank { "Den här sidan ligger på en telefon." }
                call.respondPage("site.html", mapOf("title" to title, "text" to text))
            }
            else -> call.respondPage("notfound.html", status = HttpStatusCode.NotFound)
        }
    }
}
