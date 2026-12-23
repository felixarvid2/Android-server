package app.fickserver.programs

import app.fickserver.engine.ActivityLog
import app.fickserver.engine.COOKIE_DAYS
import app.fickserver.engine.INTERNAL
import app.fickserver.engine.HomeNetwork
import app.fickserver.engine.LoginGuard
import app.fickserver.engine.TOO_MANY_TRIES
import app.fickserver.engine.WRONG_CODE
import app.fickserver.engine.WebAssets
import app.fickserver.engine.codeInHeader
import app.fickserver.engine.contentTypeOf
import app.fickserver.engine.guardKey
import app.fickserver.engine.isHomeName
import app.fickserver.engine.loginToken
import app.fickserver.engine.publicAssets
import app.fickserver.engine.requireFreePort
import app.fickserver.engine.safeNext
import app.fickserver.engine.sameSecret
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore

/**
 * Står framför ett webbprogram och släpper bara in den som har koden. Programmen kommer ur främmande
 * avbilder och har ofta ingen egen inloggning, så de ska inte behöva stå öppna mot nätverket.
 *
 * Varje anrop får en egen anslutning. Då kan ingen smita in efter någon annans anrop på samma anslutning.
 */
class Gate(
    private val id: String,
    private val port: Int,
    private val innerPort: Int,
    private val password: String?,
    secret: String,
    private val log: ActivityLog,
    /** Programmets egna formulär säger inte varifrån de kommer. */
    private val hidesOrigin: Boolean = false,
    private val isPublic: () -> Boolean = { false },
) : Closeable {
    private val threads = Executors.newCachedThreadPool { Thread(it, "grind-$id").apply { isDaemon = true } }
    private val room = Semaphore(200)
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    private val guard = LoginGuard()
    private val cookieName = "fickserver_$id"
    private val token = password?.let { loginToken(secret, id, it) }
    private val server = ServerSocket()

    private class Head(val method: String, val target: String, val version: String, val headers: List<Pair<String, String>>) {
        fun all(name: String) = headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }
        operator fun get(name: String) = all(name).firstOrNull()
        val path get() = target.substringBefore('?')
    }

    fun start() {
        requireFreePort(port)
        server.reuseAddress = true
        server.bind(InetSocketAddress(port))
        threads.execute {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    // Telefonen kan ha slut på filer en kort stund. Det får inte stänga grinden för gott.
                    if (!server.isClosed) runCatching { Thread.sleep(200) }
                    continue
                }
                if (HomeNetwork.isOutsider(client.inetAddress) || !room.tryAcquire()) { client.close(); continue }
                open += client
                try {
                    threads.execute { serve(client) }
                } catch (_: Throwable) {
                    // Stängd, eller slut på minne eller trådar. Nästa anslutning kan gå bättre.
                    finished(client)
                }
            }
        }
    }

    override fun close() {
        server.close()
        open.forEach { runCatching { it.close() } }
        threads.shutdownNow()
    }

    private fun finished(client: Socket) {
        runCatching { client.close() }
        if (open.remove(client)) room.release()
    }

    private fun serve(client: Socket) {
        try {
            client.soTimeout = 30_000
            client.tcpNoDelay = true
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()
            val head = readHead(input) ?: return
            val address = client.inetAddress.hostAddress.orEmpty()
            val peer = guardKey(address, head["X-Forwarded-For"])
            val name = head["X-Forwarded-For"]?.substringBefore(',')?.trim()?.take(45)
                ?.takeIf { client.inetAddress.isLoopbackAddress }?.let { "Internet $it" } ?: address
            log.seen(name)
            when {
                head.path == "$INTERNAL/login" && head.method == "POST" -> login(head, input, output, peer, name)
                head.path.startsWith("$INTERNAL/") -> asset(head, output)
                password == null && !isPublic() && !isHomeName(head["Host"]) ->
                    respond(output, "403 Forbidden", "text/plain; charset=utf-8", "Öppna sidan med telefonens ip-adress i stället.".toByteArray())
                allowed(head, peer, name) -> if (isForeign(head)) respond(output, "403 Forbidden", "text/plain", ByteArray(0)) else forward(client, head, input, output, address)
                else -> refuse(head, output, if (codeInHeader(head["Authorization"]) == null) "" else wrongCode(peer), head.target)
            }
        } catch (_: IOException) {
            // Besökaren stängde, eller så gjorde programmet det.
        } catch (_: RejectedExecutionException) {
            // Grinden stängdes medan anropet var på väg in.
        } catch (_: Throwable) {
            // Ett konstigt anrop får bara stoppa sig självt, även om minnet tar slut. Ett fel som smiter ut ur tråden stänger hela appen.
        } finally {
            finished(client)
        }
    }

    /**
     * Webbsidor på andra adresser får inte ändra något eller öppna en WebSocket. Programmen kontrollerar det sällan
     * själva, och en terminal utan kontroll är en öppen dörr. Med koden i Authorization är det ett eget program som frågar.
     */
    private fun isForeign(head: Head): Boolean {
        val origin = head["Origin"]?.substringAfter("://") ?: return false
        if (head["Upgrade"] == null && head.method in setOf("GET", "HEAD", "OPTIONS")) return false
        // Sidor som inte vill berätta varifrån man kommer, till exempel Gitea, skickar "null" även från sina egna formulär.
        // Kakan följer inte med från andra webbplatser, så med kod är det ofarligt. Utan kod går det inte att skilja från
        // en främmande sida, och då släpps det bara fram till program som kontrollerar sina formulär själva.
        // En WebSocket säger alltid rätt adress.
        if (head["Origin"] == "null" && head["Upgrade"] == null) return when (head["Sec-Fetch-Site"]) {
            "same-origin" -> false
            null -> password == null && !hidesOrigin
            else -> true
        }
        if (password != null && head["Authorization"]?.startsWith("Bearer ", ignoreCase = true) == true) return false
        return !origin.equals(head["Host"], ignoreCase = true) && !origin.equals(head["X-Forwarded-Host"], ignoreCase = true)
    }

    private fun allowed(head: Head, peer: String, name: String): Boolean {
        if (password == null || token == null) return true
        if (cookies(head).any { (key, value) -> key == cookieName && sameSecret(value, token) }) return true
        val given = codeInHeader(head["Authorization"]) ?: return false
        if (guard.blocked(peer)) return false
        if (sameSecret(given, password)) return true.also { guard.succeeded(peer) }
        failed(peer, name)
        return false
    }

    private fun cookies(head: Head) = head.all("Cookie").flatMap { it.split(';') }.map { it.trim() }
        .map { it.substringBefore('=') to it.substringAfter('=', "") }

    private fun failed(peer: String, name: String) {
        guard.failed(peer)
        log.add(name, "skrev fel kod")
    }

    private fun wrongCode(peer: String) = if (guard.blocked(peer)) TOO_MANY_TRIES else WRONG_CODE

    private fun login(head: Head, input: InputStream, output: OutputStream, peer: String, name: String) {
        val length = head["Content-Length"]?.toIntOrNull()?.takeIf { it in 0..10_000 } ?: return respond(output, "400 Bad Request", "text/plain", ByteArray(0))
        val body = ByteArray(length)
        var got = 0
        while (got < length) got += input.read(body, got, length - got).also { if (it < 0) return }
        val form = body.decodeToString().split('&').associate {
            it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }.getOrDefault("")
        }
        val next = safeNext(form["next"])
        when {
            password == null || token == null -> redirect(output, next)
            guard.blocked(peer) -> refuse(head, output, wrongCode(peer), next)
            sameSecret(form["kod"].orEmpty().trim(), password) -> {
                guard.succeeded(peer)
                log.add(name, "loggade in")
                redirect(output, next, "Set-Cookie: $cookieName=$token; Path=/; Max-Age=${COOKIE_DAYS * 24 * 3600}; HttpOnly; SameSite=Lax\r\n")
            }
            else -> {
                failed(peer, name)
                refuse(head, output, wrongCode(peer), next)
            }
        }
    }

    private fun redirect(output: OutputStream, next: String, extra: String = "") = respond(output, "302 Found", "text/plain", ByteArray(0), "Location: $next\r\n$extra")

    private fun asset(head: Head, output: OutputStream) {
        val file = head.path.removePrefix("$INTERNAL/")
        val bytes = (if (file in publicAssets) WebAssets.get(file) else null)?.bytes ?: return respond(output, "404 Not Found", "text/plain", ByteArray(0))
        respond(output, "200 OK", contentTypeOf(file).toString(), bytes, "Cache-Control: max-age=3600\r\n")
    }

    private fun refuse(head: Head, output: OutputStream, message: String, next: String) {
        if (head["Accept"]?.contains("text/html") == true) {
            val page = WebAssets.page("login.html", mapOf("message" to message, "next" to safeNext(next), "server" to "docker"))
            return respond(output, "401 Unauthorized", "text/html; charset=utf-8", page.toByteArray(), "Cache-Control: no-store\r\n")
        }
        respond(
            output, "401 Unauthorized", "text/plain; charset=utf-8", "Koden saknas eller är fel".toByteArray(),
            "WWW-Authenticate: Basic realm=\"Fickserver\", charset=\"UTF-8\"\r\n",
        )
    }

    private fun respond(output: OutputStream, status: String, type: String, body: ByteArray, extra: String = "") {
        output.write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n$extra\r\n".toByteArray())
        output.write(body)
        output.flush()
    }

    private fun forward(client: Socket, head: Head, input: InputStream, output: OutputStream, peer: String) {
        val program = Socket()
        try {
            program.connect(InetSocketAddress("127.0.0.1", innerPort), 5_000)
        } catch (_: IOException) {
            return respond(output, "502 Bad Gateway", "text/plain; charset=utf-8", "Programmet svarar inte just nu.".toByteArray())
        }
        open += program
        try {
            program.tcpNoDelay = true
            val upgrade = head["Upgrade"] != null && head["Connection"].orEmpty().contains("upgrade", ignoreCase = true)
            val toProgram = program.getOutputStream()
            toProgram.write(headFor(head, upgrade, peer))
            toProgram.flush()
            // Strömmar som händelser och WebSocket kan vara tysta länge.
            client.soTimeout = 0
            threads.execute {
                try {
                    if (upgrade) input.copyTo(Flushing(toProgram)) else copyBody(head, input, toProgram)
                } catch (_: IOException) {
                    runCatching { program.close() }
                }
                // När en WebSocket stängs av besökaren ska programmet få veta det.
                if (upgrade) runCatching { program.close() }
            }
            val fromProgram = BufferedInputStream(program.getInputStream())
            // Svar som 100 Continue kommer före det riktiga svaret.
            while (true) {
                val answer = readLines(fromProgram) ?: return
                val status = answer.first().split(' ').getOrNull(1)?.toIntOrNull() ?: return
                val lines = if (status in 100..199) answer
                else answer.filterNot { it.startsWith("Connection:", true) || it.startsWith("Keep-Alive:", true) } + "Connection: close"
                output.write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                output.flush()
                if (status == 101 || status !in 100..199) break
            }
            fromProgram.copyTo(Flushing(output))
        } finally {
            open -= program
            runCatching { program.close() }
        }
    }

    private fun headFor(head: Head, upgrade: Boolean, peer: String): ByteArray {
        val lines = ArrayList<String>()
        lines += "${head.method} ${head.target} ${head.version}"
        head.headers.forEach { (name, value) ->
            when (name.lowercase()) {
                "connection" -> if (upgrade) lines += "$name: $value"
                "keep-alive", "proxy-connection" -> Unit
                // Programmet ska varken få veta koden eller kakan. En annan inloggning är programmets egen.
                "authorization" -> if (password == null || codeInHeader(value) != password) lines += "$name: $value"
                "cookie" -> value.split(';').map { it.trim() }.filterNot { it.startsWith("fickserver_") }.takeIf { it.isNotEmpty() }
                    ?.let { lines += "$name: ${it.joinToString("; ")}" }
                else -> lines += "$name: $value"
            }
        }
        if (!upgrade) lines += "Connection: close"
        if (head["X-Forwarded-For"] == null) lines += "X-Forwarded-For: $peer"
        return (lines.joinToString("\r\n") + "\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
    }

    /** Skickar vidare exakt ett anrops innehåll. Det som kommer efter det når aldrig programmet. */
    private fun copyBody(head: Head, input: InputStream, output: OutputStream) {
        if (head["Transfer-Encoding"] != null) {
            while (true) {
                val line = readLine(input) ?: throw IOException("Avbrutet")
                output.write("$line\r\n".toByteArray(Charsets.ISO_8859_1))
                val size = line.substringBefore(';').trim().toLongOrNull(16)?.takeIf { it >= 0 } ?: throw IOException("Trasig del")
                if (size == 0L) break
                copyExactly(input, output, size + 2)
            }
            while (true) {
                val line = readLine(input) ?: throw IOException("Avbrutet")
                output.write("$line\r\n".toByteArray(Charsets.ISO_8859_1))
                if (line.isEmpty()) break
            }
        } else {
            copyExactly(input, output, head["Content-Length"]?.toLongOrNull() ?: 0)
        }
        output.flush()
    }

    private fun copyExactly(input: InputStream, output: OutputStream, size: Long) {
        val buffer = ByteArray(16 * 1024)
        var left = size
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) throw IOException("Avbrutet")
            output.write(buffer, 0, n)
            left -= n
        }
    }

    private fun readHead(input: InputStream): Head? {
        val lines = readLines(input) ?: return null
        val first = lines.first().split(' ')
        if (first.size != 3 || !first[2].startsWith("HTTP/1.")) return null
        val headers = lines.drop(1).map { line ->
            val name = line.substringBefore(':')
            // Rubriker med blanksteg i namnet tolkas olika av olika program, och kan användas för att smuggla in anrop.
            if (':' !in line || name.isEmpty() || name.any { it.isWhitespace() }) return null
            name to line.substringAfter(':').trim()
        }
        val head = Head(first[0], first[1], first[2], headers)
        val lengths = head.all("Content-Length")
        val coded = head.all("Transfer-Encoding")
        val clear = lengths.size <= 1 && lengths.all { it.toLongOrNull()?.let { n -> n >= 0 } == true } &&
            (coded.isEmpty() || lengths.isEmpty() && coded.size == 1 && coded[0].equals("chunked", ignoreCase = true))
        return head.takeIf { clear }
    }

    private fun readLines(input: InputStream): List<String>? {
        val lines = ArrayList<String>()
        var size = 0
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) return lines.ifEmpty { null }
            size += line.length
            if (size > 64 * 1024) return null
            lines += line
        }
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0 || out.size() > 32 * 1024) return null
            if (b == '\n'.code) return out.toByteArray().toString(Charsets.ISO_8859_1).removeSuffix("\r")
            out.write(b)
        }
    }

    /** Skickar allt direkt, så att strömmar inte fastnar på vägen. */
    private class Flushing(private val out: OutputStream) : OutputStream() {
        override fun write(b: Int) = out.write(b).also { out.flush() }
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len).also { out.flush() }
    }
}
