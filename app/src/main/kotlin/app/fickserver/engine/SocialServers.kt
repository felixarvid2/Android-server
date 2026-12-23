package app.fickserver.engine

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

private suspend fun ApplicationCall.bodyText(max: Long): String = receiveChannel().readBuffer(max).readByteArray().decodeToString()

// ---------- Anslagstavla ----------

private const val NOTES = "anslag"

/** En enda per fil, så att en lapp från appen och en från webben aldrig skriver över varandra. */
private val boards = ConcurrentHashMap<File, JsonStore>()
private fun board(folder: File?) = if (folder == null) JsonStore(null) else boards.computeIfAbsent(File(folder, "anslag.json")) { JsonStore(it) }

private fun JsonStore.addNote(text: String): JsonObject? {
    if (count(NOTES) >= 500) return null
    return put(NOTES, null, JsonObject(mapOf("text" to JsonPrimitive(text), "time" to JsonPrimitive(System.currentTimeMillis()))))
}

/** Sätter upp en lapp från telefonen. Går lika bra när servern är avstängd. Falskt om tavlan är full. */
fun addNote(folder: File, text: String): Boolean = board(folder).addNote(text.trim().take(20_000)) != null

internal fun Route.notesRoutes(env: ServerEnv) {
    val store = board(env.dataDir)
    get("/") { call.respondPage("notes.html") }
    get("/api/notes") { call.respondJson(JsonArray(store.all(NOTES).asReversed()).toString()) }
    post("/api/notes") {
        if (call.rejectForeign()) return@post
        val text = call.bodyText(20_000).trim()
        if (text.isEmpty()) return@post call.respondText("Lappen är tom", status = HttpStatusCode.BadRequest)
        val saved = withContext(Dispatchers.IO) { store.addNote(text) }
            ?: return@post call.respondText("Tavlan är full. Ta bort något först.", status = HttpStatusCode.InsufficientStorage)
        env.log.add(call.client, "satte upp en lapp")
        call.respondJson(saved.toString())
    }
    delete("/api/notes/{id}") {
        if (call.rejectForeign()) return@delete
        withContext(Dispatchers.IO) { store.remove(NOTES, call.parameters["id"]!!) }
        call.respondJson("{}")
    }
}

// ---------- Omröstning ----------

@Serializable
private class PollView(val question: String, val options: List<String>, val votes: List<Int>, val mine: Int?)

/** Rösterna hör ihop med frågan. Ändras frågan eller alternativen börjar räkningen om. */
internal class Poll(question: String, options: String, private val store: JsonStore) {
    val question = question.ifBlank { "Vad ska vi äta?" }
    val options = options.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(20)
        .ifEmpty { listOf("Pizza", "Tacos", "Sushi") }
    private val key = JsonPrimitive((listOf(this.question) + this.options).joinToString("\n"))

    // Räknas en gång vid starten och hålls sedan aktuell, så att många som tittar samtidigt inte kostar något.
    private val counts = IntArray(this.options.size)

    init {
        store.all(VOTES).forEach { vote -> optionOf(vote)?.let { counts[it]++ } }
    }

    private fun optionOf(vote: JsonObject?) = vote?.takeIf { it["fraga"] == key }?.get("val")?.toString()?.toIntOrNull()?.takeIf { it in counts.indices }

    @Synchronized
    fun votes(): List<Int> = counts.toList()

    fun voteOf(voter: String) = optionOf(store.get(VOTES, voter))

    val voters @Synchronized get() = counts.sum()

    @Synchronized
    fun vote(voter: String, option: Int) {
        val before = voteOf(voter)
        store.put(VOTES, voter, JsonObject(mapOf("fraga" to key, "val" to JsonPrimitive(option))))
        before?.let { counts[it]-- }
        counts[option]++
    }
}

private const val VOTES = "roster"
private const val MAX_VOTERS = 10_000
private const val VOTER = "fickserver_rostare"

internal fun Route.pollRoutes(env: ServerEnv) {
    val poll = Poll(env.config.title, env.config.text, JsonStore(env.dataDir?.let { File(it, "roster.json") }))
    // Numret är signerat, så att ingen kan hitta på egna och rösta hur många gånger som helst med ett enda skript.
    fun sign(id: String) = "$id.${loginToken(env.secret, "rost", id).take(32)}"
    // Nummer från tiden före signaturen gäller bara för den som redan har röstat.
    fun voter(call: ApplicationCall) = call.request.cookies[VOTER]?.let { cookie ->
        cookie.substringBefore('.').takeIf { sameSecret(cookie, sign(it)) || poll.voteOf(cookie) != null }
    }

    get("/") {
        if (voter(call) == null) call.response.cookies.append(
            Cookie(VOTER, sign(UUID.randomUUID().toString()), path = "/", httpOnly = true, maxAge = 365 * 24 * 3600, extensions = mapOf("SameSite" to "Lax")),
        )
        call.respondPage("poll.html", mapOf("title" to poll.question))
    }
    get("/api/poll") {
        val view = PollView(poll.question, poll.options, poll.votes(), voter(call)?.let(poll::voteOf))
        call.respondJson(json.encodeToString(PollView.serializer(), view))
    }
    post("/api/vote") {
        if (call.rejectForeign()) return@post
        val voter = voter(call) ?: return@post call.respondText("Tillåt kakor för att rösta", status = HttpStatusCode.BadRequest)
        val option = call.request.queryParameters["option"]?.toIntOrNull()?.takeIf { it in poll.options.indices }
            ?: return@post call.respondText("Alternativet finns inte", status = HttpStatusCode.BadRequest)
        if (poll.voteOf(voter) == null && poll.voters >= MAX_VOTERS) return@post call.respondText("Omröstningen är full", status = HttpStatusCode.InsufficientStorage)
        withContext(Dispatchers.IO) { poll.vote(voter, option) }
        env.log.add(call.client, "röstade")
        call.respondJson("{}")
    }
}

// ---------- Ljudvakt ----------

/** Ljudet är 16 bitars PCM, en kanal, med den här takten. */
const val SOUND_RATE = 16_000

/** WAV-huvud med största möjliga längd, för ljud som aldrig tar slut. */
internal fun endlessWavHeader(): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
    put("RIFF".toByteArray()).putInt(Int.MAX_VALUE).put("WAVEfmt ".toByteArray()).putInt(16)
    putShort(1).putShort(1).putInt(SOUND_RATE).putInt(SOUND_RATE * 2).putShort(2).putShort(16)
    put("data".toByteArray()).putInt(Int.MAX_VALUE - 36)
}.array()

internal fun Route.soundRoutes(env: ServerEnv) {
    val microphone = checkNotNull(env.live) { "Servern saknar mikrofon" }
    get("/") { call.respondPage("sound.html") }
    webSocket("/ws") {
        if (call.fromOtherSite()) return@webSocket close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Fel adress"))
        env.log.add(call.client, "började lyssna")
        microphone.frames.collect { send(Frame.Binary(true, it)) }
    }
    // För program som VLC.
    get("/ljud.wav") {
        env.log.add(call.client, "började lyssna")
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondBytesWriter(ContentType("audio", "wav")) {
            writeFully(endlessWavHeader())
            microphone.frames.conflate().collect {
                writeFully(it)
                flush()
            }
        }
    }
}

// ---------- Telefonstatus ----------

internal fun Route.statusRoutes(env: ServerEnv) {
    get("/") { call.respondPage("status.html") }
    get("/api/status") {
        call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
        val remote = env.actions?.let { mapOf("fjarrkontroll" to JsonPrimitive(true), "ficklampa" to if (it.hasTorch) JsonPrimitive(it.torchOn) else JsonNull) }.orEmpty()
        call.respondJson(JsonObject(withContext(Dispatchers.IO) { env.status() } + remote).toString())
    }
    post("/api/{what}") {
        // Ett eget program skickar koden i Authorization. En främmande webbsida kan inte göra något av det här.
        if (call.request.header(HttpHeaders.Authorization)?.startsWith("Bearer ", ignoreCase = true) != true && call.rejectForeign()) return@post
        val phone = env.actions ?: return@post call.respondText("Slå på Fjärrkontroll i appen först", status = HttpStatusCode.Forbidden)
        val query = call.request.queryParameters
        val done = withContext(Dispatchers.IO) {
            when (call.parameters["what"]) {
                "ring" -> phone.ring().also { if (it) env.log.add(call.client, "ringde på telefonen") }
                "tyst" -> true.also { phone.silence() }
                "ficklampa" -> when (query["pa"]) {
                    "1", "true" -> phone.torch(true)
                    "0", "false" -> phone.torch(false)
                    else -> phone.torch(!phone.torchOn)
                }.also { if (it) env.log.add(call.client, "ändrade ficklampan") }
                "sag" -> {
                    val text = (query["text"] ?: call.bodyText(2_000)).trim().take(500)
                    text.isNotEmpty() && phone.say(text).also { if (it) env.log.add(call.client, "läste upp ”${text.take(60)}”") }
                }
                else -> null
            }
        }
        when (done) {
            null -> call.respondText("Finns inte", status = HttpStatusCode.NotFound)
            true -> call.respondJson("{}")
            false -> call.respondText("Telefonen kunde inte göra det just nu", status = HttpStatusCode.Conflict)
        }
    }
}

// ---------- Webhook-mottagare ----------

@Serializable
private class Hook(
    val id: Long, val time: Long, val client: String, val method: String, val url: String,
    val headers: List<List<String>>, val body: String, val truncated: Boolean,
) {
    val weight get() = body.length + url.length + headers.sumOf { (name, value) -> name.length + value.length }
}

private const val HOOK_LIST = "/api/anrop"
private const val MAX_HOOK = 64 * 1024L
private const val MAX_HOOK_HEADERS = 16 * 1024

/** Den som skickar en webhook kan sällan ange en kod, så allt utom listan med anrop är öppet. */
internal fun isHook(call: ApplicationCall): Boolean {
    val path = call.pathParts?.filter { it.isNotEmpty() }?.joinToString("/", "/") ?: return false
    return path != "/" && path != HOOK_LIST
}

internal fun Route.webhookRoutes(env: ServerEnv) {
    val hooks = ArrayDeque<Hook>()
    var stored = 0
    var nextId = 1L
    get("/") { call.respondPage("webhook.html") }
    get(HOOK_LIST) {
        val copy = synchronized(hooks) { hooks.toList() }
        call.respondJson(copy.joinToString(",", "[", "]") { json.encodeToString(Hook.serializer(), it) })
    }
    delete(HOOK_LIST) {
        if (call.rejectForeign()) return@delete
        synchronized(hooks) {
            hooks.clear()
            stored = 0
        }
        call.respondJson("{}")
    }
    route("/{path...}") {
        handle {
            if (!isHook(call)) return@handle call.respondText("Skicka till en egen adress, till exempel /hook", status = HttpStatusCode.MethodNotAllowed)
            val body = if (call.request.httpMethod == HttpMethod.Get) ByteArray(0) else call.receiveChannel().readBuffer(MAX_HOOK + 1).readByteArray()
            val text = body.copyOf(minOf(body.size, MAX_HOOK.toInt())).decodeToString()
            var room = MAX_HOOK_HEADERS
            val headers = call.request.headers.entries().flatMap { (name, values) -> values.map { listOf(name.take(200), it.take(4_000)) } }
                .takeWhile { (name, value) -> room -= name.length + value.length; room >= 0 }
            synchronized(hooks) {
                hooks.addFirst(
                    Hook(nextId++, System.currentTimeMillis(), call.client, call.request.httpMethod.value.take(20), call.request.uri.take(4_000), headers, text, body.size > MAX_HOOK),
                )
                // Mottagaren är öppen för alla, så minnet måste ha ett tak.
                stored += hooks.first().weight
                while (hooks.size > 100 || stored > 2_000_000) stored -= hooks.removeLast().weight
            }
            env.log.add(call.client, "skickade ${call.request.httpMethod.value} ${call.request.path().take(60)}")
            call.respondText("OK")
        }
    }
}
