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
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Serializable
private class Listing(
    val path: String, val canUpload: Boolean, val canDelete: Boolean, val items: List<Item>,
    /** Besökare ser inte vad som finns, de kan bara lämna in. */
    val hidden: Boolean = false,
    val free: Long? = null,
    /** Det fanns fler träffar än som fick plats. */
    val more: Boolean = false,
    /** Det finns något i papperskorgen. */
    val trash: Boolean = false,
)

@Serializable
private class Item(
    val name: String, val dir: Boolean, val size: Long, val modified: Long, val kind: String,
    /** Mappen den ligger i. Finns bara i sökresultat. */
    val folder: String? = null,
)

private fun itemOf(entry: Entry, folder: String? = null) = Item(entry.name, entry.isDir, entry.size, entry.modified, kindOf(entry), folder)
private val folderOrder = compareByDescending<Entry> { it.isDir }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }

internal fun kindOf(entry: Entry) = if (entry.isDir) "folder" else when (contentTypeOf(entry.name).contentType) {
    "image" -> "image"
    "video" -> "video"
    "audio" -> "audio"
    else -> "file"
}

internal val ServerEnv.files get() = checkNotNull(storage) { "Servern saknar mapp" }

internal fun ApplicationCall.queryPath() = visible(cleanPath(request.queryParameters["path"].orEmpty()))
internal fun ApplicationCall.urlPath() = visible(cleanPath(parameters.getAll("path").orEmpty().joinToString("/")))

/** Det som har tagits bort ska inte gå att hämta med den gamla adressen lite ändrad. */
private fun visible(path: String) = if (inTrash(path)) throw BadPathException() else path

internal suspend fun ApplicationCall.notFound() = respondText("Filen finns inte", status = HttpStatusCode.NotFound)

internal suspend fun ApplicationCall.refuse(text: String) = respondText(text, status = HttpStatusCode.Forbidden)

private fun Route.listing(env: ServerEnv, include: (Entry) -> Boolean) = get("/api/list") {
    val path = call.queryPath()
    val hidden = env.config.onlyReceive
    val body = withContext(Dispatchers.IO) {
        val entries = try {
            if (hidden) emptyList() else env.files.list(path)
        } catch (_: FileNotFoundException) {
            return@withContext null
        }
        val items = entries.filter { !it.name.startsWith(".") && include(it) }.sortedWith(folderOrder).map { itemOf(it) }
        val free = if (env.config.allowUpload) env.files.free() else null
        json.encodeToString(Listing.serializer(), Listing(if (hidden) "" else path, env.config.allowUpload, env.config.allowDelete && !hidden, items, hidden, free, trash = env.config.allowDelete && !hidden && env.files.hasTrash()))
    }
    if (body == null) call.notFound() else call.respondJson(body)
}

private const val MAX_FOUND = 500
private const val MAX_SEARCH_TIME = 8_000L

/**
 * Letar i en mapp och alla mappar under den. Sidan söker på nytt för varje bokstav, så innehållet är kvar i minnet
 * en kort stund i stället för att läsas från lagringen varje gång.
 */
internal class Search(private val storage: Storage, private val include: (Entry) -> Boolean, private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private class Place(val folder: String, val entry: Entry)
    private class Memory(val start: String, val places: List<Place>, val readAt: Long)
    class Result(val found: List<Pair<String, Entry>>, val more: Boolean)

    @Volatile private var memory: Memory? = null
    private val changes = AtomicInteger()

    /** Något har ändrats, så nästa sökning måste läsa om allt. */
    fun forget() {
        changes.incrementAndGet()
        memory = null
    }

    /** [stillWanted] kastar ett undantag om ingen väntar på svaret längre. */
    fun find(start: String, words: List<String>, stillWanted: () -> Unit = {}): Result {
        val found = ArrayList<Pair<String, Entry>>()
        fun look(place: Place): Boolean {
            if (words.all { place.entry.name.contains(it, ignoreCase = true) }) found += place.folder to place.entry
            return found.size <= MAX_FOUND
        }
        memory?.takeIf { it.start == start && now() - it.readAt < REMEMBER }?.let { known ->
            val all = known.places.all(::look)
            return Result(found.take(MAX_FOUND), !all)
        }

        val version = changes.get()
        val began = now()
        val places = ArrayList<Place>()
        var enough = false
        var complete = true
        val queue = ArrayDeque(listOf(start))
        while (queue.isNotEmpty()) {
            stillWanted()
            val folder = queue.removeFirst()
            val entries = try {
                storage.list(folder)
            } catch (_: IOException) {
                continue
            }
            for (entry in entries.sortedWith(folderOrder)) {
                if (entry.name.startsWith(".") || !include(entry)) continue
                if (entry.isDir) queue += childPath(folder, entry.name)
                val place = Place(folder, entry)
                if (places.size < MAX_REMEMBERED) places += place else complete = false
                if (!enough) enough = !look(place)
            }
            // Med tillräckligt många träffar läses resten bara klart om det går fort, för nästa bokstavs skull.
            val spent = now() - began
            if (queue.isNotEmpty() && (spent > MAX_SEARCH_TIME || enough && (spent > 300 || !complete))) {
                complete = false
                enough = true
                break
            }
        }
        if (complete && version == changes.get()) memory = Memory(start, places, now())
        return Result(found.take(MAX_FOUND), enough)
    }

    private companion object {
        const val REMEMBER = 10_000L
        const val MAX_REMEMBERED = 50_000
    }
}

private fun Route.search(env: ServerEnv, search: Search) = get("/api/search") {
    if (env.config.onlyReceive) return@get call.refuse(HIDDEN)
    val start = call.queryPath()
    val words = call.request.queryParameters["q"].orEmpty().trim().split(' ').filter { it.isNotEmpty() }.take(10)
    val result = if (words.isEmpty()) Search.Result(emptyList(), false) else withContext(Dispatchers.IO) { search.find(start, words) { ensureActive() } }
    val body = Listing(start, env.config.allowUpload, env.config.allowDelete, result.found.map { (folder, entry) -> itemOf(entry, folder) }, more = result.more)
    call.respondJson(json.encodeToString(Listing.serializer(), body))
}

private fun Route.fileDownload(env: ServerEnv, include: (Entry) -> Boolean = { true }) = get("/fil/{path...}") {
    if (env.config.onlyReceive) return@get call.refuse(HIDDEN)
    val path = call.urlPath()
    val entry = withContext(Dispatchers.IO) { env.files.stat(path) }
    if (entry == null || entry.isDir || !include(entry)) return@get call.notFound()
    val download = !isViewable(entry.name) || call.request.queryParameters["ladda"] != null
    val firstPart = call.request.headers[HttpHeaders.Range]?.startsWith("bytes=0-") ?: true
    if (firstPart) env.log.add(call.client, if (download) "hämtade ${entry.name}" else "öppnade ${entry.name}")
    call.respondFile(env.files, path, entry, download)
}

/** HTML och SVG från besökare får aldrig köras på vår adress, så bara ofarliga typer visas direkt. */
internal fun isViewable(name: String): Boolean {
    val type = contentTypeOf(name)
    return type.contentType in setOf("image", "video", "audio") && type.contentSubtype != "svg+xml" ||
        type.match(ContentType.Application.Pdf) || type.match(ContentType.Text.Plain)
}

/** Androids egna appar slutar fungera när lagringen är helt full. */
private const val KEEP_FREE = 100_000_000L
private const val MAX_TEXT = 1024 * 1024L
internal const val HIDDEN = "Här kan du bara lämna in filer"
private const val UPLOAD_OFF = "Uppladdning är avstängd"
private const val DELETE_OFF = "Ändringar är avstängda"

internal fun Route.filesRoutes(env: ServerEnv) {
    val storage = env.files
    val uploads = Uploads(storage)
    get("/") { call.respondPage("files.html") }
    listing(env) { true }
    val search = Search(storage, { true })
    val trash = Trash(storage)
    search(env, search)
    suspend fun change(call: ApplicationCall, problem: String, block: () -> Unit) = try {
        tryChange(call, problem, block)
    } finally {
        search.forget()
    }
    fileDownload(env)
    thumbnails(env)
    sharedLinkRoutes(env)

    // Sparar en textfil som har ändrats på sidan. "modified" är tiden filen hade när den öppnades.
    put("/api/text") {
        if (call.rejectForeign()) return@put
        if (!env.config.allowUpload || !env.config.allowDelete || env.config.onlyReceive) return@put call.refuse(DELETE_OFF)
        val path = call.queryPath()
        val opened = call.request.queryParameters["modified"]?.toLongOrNull()
        // En del molnappar vet inte när en fil ändrades. Då är storleken det enda som avslöjar det.
        val openedSize = call.request.queryParameters["size"]?.toLongOrNull()
        val bytes = call.receiveChannel().readBuffer(MAX_TEXT + 1).readByteArray()
        if (bytes.size > MAX_TEXT) return@put call.respondText("Texten är för lång", status = HttpStatusCode.PayloadTooLarge)
        // Bryts nätet på vägen kommer bara början fram, och den får inte ersätta hela filen.
        val length = call.request.contentLength()
        if (length != null && length != bytes.size.toLong()) return@put call.respondText("Allt kom inte fram", status = HttpStatusCode.BadRequest)
        val saved = try {
            withContext(Dispatchers.IO) {
                if (storage.stat(path)?.isDir != false) return@withContext null
                var now: Entry? = null
                storage.write(path, { it.modified == opened && (openedSize == null || it.size == openedSize) }, { now = storage.stat(path) }) { it.write(bytes) }
                now
            }
        } catch (_: ExistsException) {
            return@put call.respondText("Någon annan har ändrat filen under tiden. Kopiera din text och öppna filen igen.", status = HttpStatusCode.Conflict)
        }
        search.forget()
        if (saved == null) return@put call.notFound()
        env.log.add(call.client, "ändrade ${saved.name}")
        call.respondJson("""{"modified":${saved.modified},"size":${saved.size}}""")
    }

    get("/zip") {
        if (env.config.onlyReceive) return@get call.refuse(HIDDEN)
        val path = call.queryPath()
        val folder = withContext(Dispatchers.IO) { storage.stat(path) }
        if (folder?.isDir != true) return@get call.notFound()
        // Med ett eller flera "fil" blir det bara de valda, annars hela mappen.
        val chosen = call.request.queryParameters.getAll("fil")?.map { fileName(cleanPath(it)) }?.toSet()
        val name = if (path.isEmpty()) "Filer" else fileName(path)
        env.log.add(call.client, if (chosen == null) "hämtade mappen $name som zip" else "hämtade ${chosen.size} valda som zip")
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename*=UTF-8''${name.encodeURLPathPart()}.zip")
        call.respondOutputStream(ContentType.Application.Zip) { zipTo(this, storage, path, chosen) }
    }

    get("/api/upload") {
        if (!env.config.allowUpload) return@get call.refuse(UPLOAD_OFF)
        val folder = call.uploadFolder(env)
        val key = call.uploadKey() ?: return@get call.respondText("Felaktigt id", status = HttpStatusCode.BadRequest)
        val done = uploads.isDone(folder, key)
        val received = if (done) 0 else withContext(Dispatchers.IO) { uploads.received(folder, key) }
        call.respondJson("""{"received":$received,"done":$done}""")
    }

    put("/api/upload") {
        if (call.rejectForeign()) return@put
        if (!env.config.allowUpload) return@put call.refuse(UPLOAD_OFF)
        val folder = call.uploadFolder(env)
        val name = safeFileName(call.request.queryParameters["name"].orEmpty())
            ?: return@put call.respondText("Filen saknar namn", status = HttpStatusCode.BadRequest)
        val length = call.request.contentLength()
        val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0
        val total = call.request.queryParameters["total"]?.toLongOrNull() ?: length
        val result = uploads.receive(folder, name, call.uploadKey(), offset, length, total, call.receiveChannel())
        when (result) {
            is Uploads.Result.Done -> {
                search.forget()
                env.log.add(call.client, "laddade upp ${result.name}")
                // I inlämningsläget skulle "cv (1).pdf" avslöja att det redan finns en cv.pdf.
                call.respondJson(json.encodeToString(Saved.serializer(), Saved(if (env.config.onlyReceive) name else result.name)))
            }
            // Besökaren frågar då hur mycket som kom fram och skickar resten.
            Uploads.Result.Partial -> call.respondText("Allt har inte kommit fram", status = HttpStatusCode.Conflict)
            Uploads.Result.Failed -> call.respondText("Filen kunde inte sparas. Är telefonens lagring full?", status = HttpStatusCode.InsufficientStorage)
        }
    }

    post("/api/mkdir") {
        if (call.rejectForeign()) return@post
        if (!env.config.allowUpload || env.config.onlyReceive) return@post call.refuse(UPLOAD_OFF)
        val name = safeFileName(call.request.queryParameters["name"].orEmpty())
            ?: return@post call.respondText("Mappen saknar namn", status = HttpStatusCode.BadRequest)
        val path = childPath(call.queryPath(), name)
        change(call, "En mapp med det namnet finns redan") { storage.mkdir(path) }
    }

    post("/api/delete") {
        if (call.rejectForeign()) return@post
        if (!env.config.allowDelete || env.config.onlyReceive) return@post call.refuse(DELETE_OFF)
        val path = call.queryPath()
        if (call.request.queryParameters["forever"] == "1") {
            return@post change(call, "Det gick inte att ta bort") {
                storage.delete(path)
                env.log.add(call.client, "tog bort ${fileName(path)}")
            }
        }
        val id = try {
            withContext(Dispatchers.IO) { trash.put(path) }
        } catch (_: FileNotFoundException) {
            return@post call.notFound()
        } catch (e: IOException) {
            if (e is BadPathException) throw e
            // Alla molnappar kan inte flytta filer. Sidan frågar då om det får tas bort på riktigt.
            return@post call.respondText("Den här mappen klarar ingen papperskorg", status = HttpStatusCode.FailedDependency)
        } finally {
            search.forget()
        }
        env.log.add(call.client, "tog bort ${fileName(path)}")
        call.respondText(id)
    }

    get("/api/trash") {
        if (!env.config.allowDelete || env.config.onlyReceive) return@get call.refuse(DELETE_OFF)
        val items = withContext(Dispatchers.IO) { trash.clean(); trash.items() }
        call.respondJson(json.encodeToString(ListSerializer(Thrown.serializer()), items))
    }

    post("/api/trash/restore") {
        if (call.rejectForeign()) return@post
        if (!env.config.allowDelete || env.config.onlyReceive) return@post call.refuse(DELETE_OFF)
        change(call, "Det gick inte att lägga tillbaka") {
            env.log.add(call.client, "lade tillbaka ${fileName(trash.restore(call.request.queryParameters["id"].orEmpty()))}")
        }
    }

    post("/api/trash/empty") {
        if (call.rejectForeign()) return@post
        if (!env.config.allowDelete || env.config.onlyReceive) return@post call.refuse(DELETE_OFF)
        change(call, "Det gick inte att tömma papperskorgen") {
            trash.empty()
            env.log.add(call.client, "tömde papperskorgen")
        }
    }

    // Byter namn med "name" eller flyttar till mappen "to".
    post("/api/move") {
        if (call.rejectForeign()) return@post
        if (!env.config.allowDelete || env.config.onlyReceive) return@post call.refuse(DELETE_OFF)
        val path = call.queryPath()
        val folder = call.request.queryParameters["to"]?.let(::cleanPath) ?: parentPath(path)
        val name = safeFileName(call.request.queryParameters["name"] ?: fileName(path))
            ?: return@post call.respondText("Namnet går inte att använda", status = HttpStatusCode.BadRequest)
        val target = childPath(folder, name)
        if (path.isEmpty() || "$folder/".startsWith("$path/")) {
            return@post call.respondText("En mapp kan inte flyttas in i sig själv", status = HttpStatusCode.Conflict)
        }
        if (target == path) return@post call.respondJson("{}")
        change(call, "Det finns redan något som heter så") {
            storage.rename(path, target)
            env.log.add(call.client, "flyttade ${fileName(path)} till $target")
        }
    }
}

@Serializable
private class Saved(val name: String)

private fun ApplicationCall.uploadKey() = request.queryParameters["id"]?.takeIf { it.length in 8..64 && it.all { c -> c in 'a'..'z' || c in '0'..'9' } }

/** I inlämningsläget hamnar allt i den översta mappen, så att ingen kan leta efter mappar. */
private fun ApplicationCall.uploadFolder(env: ServerEnv) = if (env.config.onlyReceive) "" else queryPath()

private suspend fun tryChange(call: ApplicationCall, problem: String, block: () -> Unit) {
    try {
        withContext(Dispatchers.IO) { block() }
        call.respondJson("{}")
    } catch (e: IOException) {
        if (e is BadPathException) throw e
        call.respondText(problem, status = HttpStatusCode.Conflict)
    }
}

/**
 * Tar emot filer. De skrivs under ett tillfälligt namn och får sitt riktiga först när allt har kommit fram.
 * Skickar besökaren med ett id kan en avbruten uppladdning fortsätta där den slutade.
 */
internal class Uploads(private val storage: Storage) {
    sealed interface Result {
        class Done(val name: String) : Result
        data object Partial : Result
        data object Failed : Result
    }

    private val writers = ConcurrentHashMap<String, Any>()
    private val cleaned = ConcurrentHashMap.newKeySet<String>()

    // Bryts nätet precis när allt är framme vet inte besökaren om det. Utan minnet skulle filen skickas en gång till.
    private val finished = Collections.synchronizedMap(object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > 500
    })

    private val finishing = Any()

    fun isDone(folder: String, key: String) = finished.containsKey(childPath(folder, partialName(key)))

    fun received(folder: String, key: String): Long {
        val partial = childPath(folder, partialName(key))
        // Den gamla anslutningen kan hänga kvar efter ett avbrott. Den får inte skriva mer nu.
        synchronized(this) { writers.remove(partial) }
        return storage.stat(partial)?.size ?: 0
    }

    suspend fun receive(
        folder: String, name: String, key: String?, offset: Long, length: Long?, total: Long?, body: ByteReadChannel,
    ): Result = withContext(Dispatchers.IO) {
        if (cleaned.add(folder)) runCatching { storage.dropOldPartials(folder) }
        val partial = childPath(folder, partialName(key ?: UUID.randomUUID().toString()))
        val me = Any()
        var received = offset
        var keep = false
        try {
            val free = storage.free()
            if (length != null && free != null && length > free - KEEP_FREE) return@withContext Result.Failed
            synchronized(this@Uploads) { writers[partial] = me }
            if (offset > 0 && storage.stat(partial)?.size != offset) {
                keep = true
                return@withContext Result.Partial
            }
            (if (offset > 0) storage.append(partial) else storage.create(partial)).use { out ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val n = try {
                        body.readAvailable(buffer)
                    } catch (e: IOException) {
                        // Besökaren försvann. Det som hann fram sparas om det går att fortsätta.
                        keep = key != null
                        throw e
                    }
                    if (n < 0) break
                    synchronized(this@Uploads) {
                        if (writers[partial] !== me) {
                            keep = true
                            throw IOException("En ny anslutning tog över")
                        }
                        out.write(buffer, 0, n)
                    }
                    received += n
                }
            }
            if (total != null && received != total) {
                keep = key != null
                return@withContext Result.Partial
            }
            synchronized(finishing) {
                // En tidigare anslutning kan ha hunnit få filen på plats medan den här väntade.
                finished[partial]?.let { return@withContext Result.Done(it) }
                if (writers[partial] !== me) {
                    keep = true
                    return@withContext Result.Partial
                }
                val saved = storage.finishNew(partial, folder, name)
                if (key != null) finished[partial] = saved
                Result.Done(saved)
            }
        } catch (e: BadPathException) {
            throw e
        } catch (e: CancellationException) {
            keep = key != null
            throw e
        } catch (_: IOException) {
            if (keep) Result.Partial else Result.Failed
        } finally {
            val mine = synchronized(this@Uploads) { writers.remove(partial, me) }
            if (!keep && mine) withContext(NonCancellable) { runCatching { if (storage.stat(partial) != null) storage.delete(partial) } }
        }
    }
}

/** Skriver anropets innehåll till en fil. Returnerar false om det inte gick, och då är den gamla filen orörd. */
internal suspend fun saveBody(call: ApplicationCall, storage: Storage, path: String, mayReplace: (Entry) -> Boolean): Boolean {
    val expected = call.request.contentLength()
    val body = call.receiveChannel()
    return try {
        storage.write(path, mayReplace) { out ->
            var received = 0L
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val n = body.readAvailable(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                received += n
            }
            if (expected != null && received != expected) throw IOException("Allt kom inte fram")
        }
        true
    } catch (e: BadPathException) {
        throw e
    } catch (_: IOException) {
        false
    }
}

/** Format som redan är packade. Att packa dem igen tar lång tid och gör dem inte mindre. */
private val packedFiles = setOf(
    "jpg", "jpeg", "png", "gif", "webp", "heic", "avif", "mp4", "m4v", "mov", "mkv", "webm", "avi", "3gp", "mp3", "m4a", "aac", "ogg", "opus", "flac",
    "zip", "7z", "rar", "gz", "xz", "bz2", "zst", "apk", "jar", "docx", "xlsx", "pptx", "odt", "ods", "odp", "epub", "woff2",
)

internal fun zipTo(output: OutputStream, storage: Storage, path: String, chosen: Set<String>?) {
    val missing = ArrayList<String>()
    // Stängs bara när allt har gått bra. Annars skulle en avbruten zip-fil få ett giltigt slut och se hel ut.
    val zip = ZipOutputStream(output.buffered(64 * 1024))
    run {
        val buffer = ByteArray(64 * 1024)
        fun add(folder: String, prefix: String, include: (Entry) -> Boolean) {
            val entries = try {
                storage.list(folder)
            } catch (_: IOException) {
                missing += prefix
                return
            }
            for (entry in entries) {
                if (entry.name.startsWith(".") || !include(entry)) continue
                val child = childPath(folder, entry.name)
                if (entry.isDir) {
                    zip.putNextEntry(ZipEntry("$prefix${entry.name}/"))
                    zip.closeEntry()
                    add(child, "$prefix${entry.name}/") { true }
                    continue
                }
                // Öppnas före posten, så att en fil som inte går att läsa inte förstör resten.
                val input = try {
                    storage.open(child)
                } catch (_: IOException) {
                    missing += prefix + entry.name
                    continue
                }
                input.use {
                    val packed = entry.name.substringAfterLast('.', "").lowercase() in packedFiles
                    zip.setLevel(if (packed) Deflater.NO_COMPRESSION else Deflater.BEST_SPEED)
                    zip.putNextEntry(ZipEntry(prefix + entry.name).apply { time = entry.modified })
                    while (true) {
                        val n = try {
                            it.read(buffer)
                        } catch (_: IOException) {
                            missing += "$prefix${entry.name} (bara början kom med)"
                            break
                        }
                        if (n < 0) break
                        zip.write(buffer, 0, n)
                    }
                    zip.closeEntry()
                }
            }
        }
        add(path, "") { chosen == null || it.name in chosen }
        if (missing.isNotEmpty()) {
            zip.putNextEntry(ZipEntry("Filer som inte kunde läsas.txt"))
            zip.write(missing.joinToString("\r\n").toByteArray())
            zip.closeEntry()
        }
    }
    zip.close()
}

internal fun Route.mediaRoutes(env: ServerEnv) {
    get("/") { call.respondPage("media.html") }
    listing(env) { kindOf(it) != "file" }
    search(env, Search(env.files, { kindOf(it) != "file" }))
    fileDownload(env) { kindOf(it) != "file" && !it.name.startsWith(".") }
    thumbnails(env)
}

private fun Route.thumbnails(env: ServerEnv) = get("/tumme/{path...}") {
    if (env.config.onlyReceive) return@get call.refuse(HIDDEN)
    val path = call.urlPath()
    val bytes = withContext(Dispatchers.IO) { env.thumbnail(path) } ?: return@get call.respond(HttpStatusCode.NotFound)
    // Adressen innehåller bildens datum, så en ändrad bild får en ny adress.
    call.response.header(HttpHeaders.CacheControl, "private, max-age=2592000")
    call.respondBytes(bytes, ContentType.Image.JPEG)
}

internal fun Route.websiteRoutes(env: ServerEnv) {
    val storage = env.files
    val cache = FileCache(storage)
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
                val asset = withContext(Dispatchers.IO) { cache.get(filePath, file) }
                if (asset == null) call.respondFile(storage, filePath, file, download = false) else call.respondAsset(asset, "no-cache")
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
