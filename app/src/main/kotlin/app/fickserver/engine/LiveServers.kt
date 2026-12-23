package app.fickserver.engine

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// ---------- Kamera och skärm ----------

internal fun Route.videoRoutes(env: ServerEnv, title: String) {
    val camera = checkNotNull(env.live) { "Servern saknar bildkälla" }
    get("/") { call.respondPage("camera.html", mapOf("title" to title, "server" to env.type.id)) }

    get("/bild.jpg") {
        val frame = withTimeoutOrNull(8_000) { camera.frames.first() }
            ?: return@get call.respondText("Ingen bild just nu", status = HttpStatusCode.ServiceUnavailable)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondBytes(frame, ContentType.Image.JPEG)
    }

    // MJPEG: en oändlig följd av bilder. Fungerar i alla webbläsare och i program som VLC.
    get("/strom") {
        env.log.add(call.client, "började titta")
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondBytesWriter(ContentType.parse("multipart/x-mixed-replace; boundary=bild")) {
            camera.frames.conflate().collect { frame ->
                writeStringUtf8("--bild\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n")
                writeFully(frame)
                writeStringUtf8("\r\n")
                flush()
            }
        }
    }

    val motion = env.motion ?: return
    get("/api/rorelse") { call.respondJson(motion.all().joinToString(",", """{"on":${env.config.motion},"times":[""", "]}")) }
    get("/rorelse/{time}") {
        val time = call.parameters["time"]!!.removeSuffix(".jpg").toLongOrNull()
        val picture = time?.let { withContext(Dispatchers.IO) { motion.get(it) } } ?: return@get call.respondText("Finns inte", status = HttpStatusCode.NotFound)
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.respondBytes(picture, ContentType.Image.JPEG)
    }
    delete("/api/rorelse") {
        if (call.rejectForeign()) return@delete
        withContext(Dispatchers.IO) { motion.clear() }
        call.respondJson("{}")
    }
}

// ---------- Chatt ----------

@Serializable
private class ChatOut(val type: String, val name: String = "", val text: String = "", val time: Long = 0, val online: Int = 0)

@Serializable
private class ChatIn(val type: String, val name: String = "", val text: String = "")

private class ChatRoom {
    // Redan omgjorda till text, så att det bara sker en gång oavsett hur många som är med.
    private val history = ArrayDeque<String>()
    private val members = ConcurrentHashMap<Any, Channel<String>>()

    fun join(key: Any): Channel<String> {
        val inbox = Channel<String>(256)
        synchronized(history) {
            history.forEach { inbox.trySend(it) }
            members[key] = inbox
        }
        return inbox
    }

    fun leave(key: Any) {
        members.remove(key)?.close()
    }

    fun say(name: String, text: String) = synchronized(history) {
        val message = encode(ChatOut("message", name, text, System.currentTimeMillis()))
        history.addLast(message)
        if (history.size > 200) history.removeFirst()
        members.values.forEach { it.trySend(message) }
    }

    fun announce() {
        val message = encode(ChatOut("online", online = members.size))
        members.values.forEach { it.trySend(message) }
    }

    private fun encode(message: ChatOut) = json.encodeToString(ChatOut.serializer(), message)
}

internal fun Route.chatRoutes(env: ServerEnv) {
    val room = ChatRoom()
    get("/") { call.respondPage("chat.html") }
    webSocket("/ws") {
        // Webbläsare tillåter websocket från främmande sidor, så avsändaren måste kontrolleras här.
        if (call.fromOtherSite()) return@webSocket close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Fel adress"))
        chat(env, room)
    }
}

/** Tunneltjänster kan byta ut Host. En webbsida kan inte sätta X-Forwarded-Host, så den går också att lita på här. */
internal fun ApplicationCall.fromOtherSite(): Boolean {
    val origin = request.header(HttpHeaders.Origin)?.substringAfter("://") ?: return false
    return origin != request.header(HttpHeaders.Host) && origin != request.header(HttpHeaders.XForwardedHost)
}

private suspend fun DefaultWebSocketServerSession.chat(env: ServerEnv, room: ChatRoom) {
    val inbox = room.join(this)
    val sender = launch {
        for (message in inbox) send(Frame.Text(message))
    }
    try {
        room.announce()
        for (frame in incoming) {
            if (frame !is Frame.Text) continue
            val message = try {
                json.decodeFromString(ChatIn.serializer(), frame.readText())
            } catch (_: SerializationException) {
                continue
            }
            val name = message.name.trim().take(30).ifEmpty { "Gäst" }
            val text = message.text.trim().take(2_000)
            when (message.type) {
                "hello" -> env.log.add(call.client, "$name gick med i chatten")
                "message" -> if (text.isNotEmpty()) room.say(name, text)
            }
        }
    } finally {
        room.leave(this)
        room.announce()
        sender.cancel()
    }
}

// ---------- JSON-databas ----------

private const val MAX_JSON = 1024 * 1024L

internal fun Route.apiRoutes(env: ServerEnv) {
    val store = JsonStore(env.dataDir?.let { File(it, "databas.json") })

    // Egna webbappar ska kunna anropa API:t från andra adresser. Kakor följer inte med, bara koden i Authorization.
    fun ApplicationCall.allowAnyOrigin() {
        response.header(HttpHeaders.AccessControlAllowOrigin, "*")
        response.header(HttpHeaders.AccessControlAllowMethods, "GET, POST, PUT, DELETE")
        response.header(HttpHeaders.AccessControlAllowHeaders, "Content-Type, Authorization")
    }

    suspend fun ApplicationCall.readObject(): JsonObject? {
        val bytes = receiveChannel().readBuffer(MAX_JSON + 1).readByteArray()
        val value: JsonElement? = if (bytes.size > MAX_JSON) null else try {
            json.parseToJsonElement(bytes.decodeToString())
        } catch (_: SerializationException) {
            null
        }
        if (value !is JsonObject) problem(HttpStatusCode.BadRequest, "Skicka ett JSON-objekt på högst 1 MB")
        return value as? JsonObject
    }

    get("/") { call.respondPage("api.html") }

    options("/{path...}") {
        call.allowAnyOrigin()
        call.respondText("", status = HttpStatusCode.NoContent)
    }
    get("/data") {
        call.allowAnyOrigin()
        call.respondJson(store.names().toString())
    }
    get("/data/{name}") {
        call.allowAnyOrigin()
        call.respondJson(store.text(call.parameters["name"]!!))
    }
    get("/data/{name}/{id}") {
        call.allowAnyOrigin()
        val found = store.get(call.parameters["name"]!!, call.parameters["id"]!!)
        if (found == null) call.problem(HttpStatusCode.NotFound, "Finns inte") else call.respondJson(found.toString())
    }

    suspend fun save(call: ApplicationCall, status: HttpStatusCode) {
        call.allowAnyOrigin()
        // En sida från en annan server i telefonen kan skicka formulär med besökarens kaka. Den kan inte sätta egna rubriker.
        if (call.fromOtherSite() && call.request.header(HttpHeaders.Authorization)?.startsWith("Bearer ", ignoreCase = true) != true && call.request.header(APP_HEADER) == null && env.config.password != null) {
            return call.problem(HttpStatusCode.Forbidden, "Skicka koden i Authorization")
        }
        val name = call.parameters["name"]!!
        val value = call.readObject() ?: return
        val stored = try {
            withContext(Dispatchers.IO) { store.put(name, call.parameters["id"], value) }
        } catch (e: StoreFullException) {
            return call.problem(HttpStatusCode.InsufficientStorage, e.message!!)
        }
        env.log.add(call.client, "sparade i $name")
        call.respondJson(stored.toString(), status)
    }
    post("/data/{name}") { save(call, HttpStatusCode.Created) }
    put("/data/{name}/{id}") { save(call, HttpStatusCode.OK) }

    delete("/data/{name}/{id}") {
        call.allowAnyOrigin()
        val name = call.parameters["name"]!!
        val removed = withContext(Dispatchers.IO) { store.remove(name, call.parameters["id"]!!) }
        if (!removed) return@delete call.problem(HttpStatusCode.NotFound, "Finns inte")
        env.log.add(call.client, "tog bort ur $name")
        call.respondText("", status = HttpStatusCode.NoContent)
    }
}

private suspend fun ApplicationCall.problem(status: HttpStatusCode, text: String) =
    respondJson(JsonObject(mapOf("fel" to JsonPrimitive(text))).toString(), status)
