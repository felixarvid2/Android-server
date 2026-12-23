package app.fickserver

import app.fickserver.engine.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Skickar skräp, halva anrop och avbrott till alla servrar. De ska fortsätta svara och aldrig gå sönder inuti. */
class GarbageTest {
    @get:Rule val temp = TemporaryFolder()

    private val names = listOf("", "/", "a", "..", "../x", "%2e%2e%2f", "%00", "%zz", "åäö", "a/b/c", ".dold", "a\\b", "con", "x".repeat(300), "\"<>", "-1", "0", "9".repeat(30), "null", "[]", "{}", "1.5", "NaN")
    private val paths = listOf(
        "/", "/fil/", "/zip?path=", "/miniatyr?path=", "/lank/", "/ladda", "/api/list?path=", "/api/search?q=", "/api/text?path=", "/api/upload?path=", "/api/link?hours=1&path=", "/api/delete?path=",
        "/api/move?to=b&path=", "/api/folder?path=", "/api/messages?since=", "/api/notes/", "/api/notes?", "/api/poll", "/api/vote?option=", "/api/status", "/api/ring", "/api/sag?text=", "/api/ficklampa?pa=",
        "/api/webhooks", "/api/", "/saker/", "/saker?limit=", "/hook/", "/ws", "/chatt", "/live", "/beskrivning.xml", "/styr/innehall", "/_fickserver/login", "/_fickserver/style.css",
    )
    private val methods = listOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "PROPFIND", "PROPPATCH", "MKCOL", "MOVE", "COPY", "LOCK", "UNLOCK", "SUBSCRIBE", "BREW")
    private val headers = listOf(
        "$APP_HEADER: 1", "Range: bytes=5-2", "Range: bytes=-", "Range: bytes=0-0,1-1,2-", "Range: bytes=99999999999999999999-", "Depth: infinity", "Depth: x", "Destination: /../../x", "Destination: http://[",
        "If: (<x>)", "Overwrite: F", "Content-Type: application/json", "Content-Type: ;;;", "Content-Type: multipart/form-data", "Cookie: a=b; =; fickserver_rostare=\"", "Authorization: Basic !!!", "Authorization: Bearer",
        "Upgrade: websocket", "Connection: Upgrade", "Sec-WebSocket-Key: x", "Sec-WebSocket-Version: 99", "Origin: ://", "X-Forwarded-For: ,,,", "Accept-Encoding: gzip;q=x", "If-None-Match: \"", "If-Modified-Since: igår",
        "SOAPAction: \"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"", "Expect: 100-continue", "Transfer-Encoding: chunked", "Lock-Token: <", "Timeout: Second-x",
    )
    private val bodies = listOf("", "{", "[]", "{\"text\":1}", "{\"text\":\"\\ud800\"}", "null", "[".repeat(5_000), "<", "<a xmlns:x=\"", "<!DOCTYPE a [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><a>&x;</a>", "a=b&c=%", "\u0000\u0001", "5\r\nhej", "zz\r\n")

    private fun Random.of(list: List<String>) = list[nextInt(list.size)]

    private fun Random.web(): ByteArray {
        val body = of(bodies).toByteArray()
        val length = when (nextInt(6)) { 0 -> "-5"; 1 -> "99999"; 2 -> "x"; else -> "${body.size}" }
        val lines = List(nextInt(5)) { of(headers) } + "Content-Length: $length"
        val text = "${of(methods)} ${of(paths)}${of(names)} HTTP/1.1\r\nHost: 127.0.0.1\r\n${lines.joinToString("\r\n")}\r\n\r\n".toByteArray() + body
        return spoil(text)
    }

    private fun Random.ftp() = spoil(List(12) {
        of(listOf("USER", "PASS", "CWD", "LIST", "MLSD", "RETR", "STOR", "PASV", "EPSV", "PORT", "EPRT", "REST", "RNFR", "RNTO", "DELE", "MKD", "SIZE", "MDTM", "MFMT", "OPTS", "FEAT", "TYPE", "ABOR", "HEJ")) + " " +
            of(names + listOf("1,2,3", "127,0,0,1,0,1", "|1|x|", "fickserver", "20200101000000 a", "99999999999999 a"))
    }.joinToString("\r\n", "USER x\r\nPASS 123456\r\n", "\r\n").toByteArray())

    private fun Random.mqtt(): ByteArray {
        val hello = byteArrayOf(0x10, 19, 0, 4, 77, 81, 84, 84, 4, 0x82.toByte(), 0, 60, 0, 1, 97, 0, 6, 49, 50, 51, 52, 53, 54).let { it[1] = (it.size - 2).toByte(); it }
        val packets = List(6) {
            val payload = ByteArray(nextInt(30)).also(::nextBytes)
            byteArrayOf(nextInt(256).toByte(), (if (nextInt(4) == 0) nextInt(256) else payload.size).toByte()) + payload
        }
        return spoil(packets.fold(hello) { all, one -> all + one })
    }

    /** Ibland helt, ibland avhugget, ibland med trasiga byte. */
    private fun Random.spoil(bytes: ByteArray): ByteArray = when (nextInt(5)) {
        0 -> bytes.copyOf(nextInt(bytes.size + 1))
        1 -> bytes.clone().also { copy -> repeat(3) { copy[nextInt(copy.size)] = nextInt(256).toByte() } }
        else -> bytes
    }

    @Test fun allaServrarTalSkrap() {
        val rounds = System.getenv("SKRAP")?.toInt() ?: 150
        val leaks = Collections.synchronizedList(ArrayList<String>())
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e -> leaks += "Kraschade ${thread.name}: ${e.stackTraceToString().take(900)}" }
        File(temp.root, "hemligt.txt").writeText("orörd")
        try {
            for (type in ServerType.entries.filter { !it.needsScreen }) for (code in listOf(null, "123456")) {
                val root = File(temp.newFolder(), "delat").apply { mkdirs() }
                File(root, "a").writeText("hej")
                val port = ServerSocket(0).use { it.localPort }
                val config = ServerConfig(port, password = code, allowDelete = true, remote = true)
                val server = startServer(ServerEnv(type, config, ActivityLog(), "hemlighet", FileStorage(root), root.parentFile!!, status = { emptyMap() }))
                val pool = Executors.newFixedThreadPool(12)
                repeat(rounds) { round ->
                    pool.execute {
                        val random = Random(round * 31L + type.ordinal)
                        val sent = when (type) { ServerType.FTP -> random.ftp(); ServerType.MQTT -> random.mqtt(); else -> random.web() }
                        runCatching {
                            Socket("127.0.0.1", port).use {
                                it.soTimeout = 400
                                it.getOutputStream().write(sent)
                                if (random.nextInt(4) == 0) return@use
                                val answer = ByteArray(200)
                                val got = it.getInputStream().read(answer)
                                val first = String(answer, 0, maxOf(got, 0), Charsets.ISO_8859_1).lineSequence().first()
                                if (first.startsWith("HTTP/1.1 5") && !first.startsWith("HTTP/1.1 501")) leaks += "$type kod=$code: $first\n${String(sent, Charsets.ISO_8859_1).take(400)}"
                            }
                        }
                    }
                }
                pool.shutdown()
                assertTrue("$type hängde sig", pool.awaitTermination(120, TimeUnit.SECONDS))
                Socket("127.0.0.1", port).use {
                    it.soTimeout = 5_000
                    it.getOutputStream().write(if (type == ServerType.MQTT) byteArrayOf(0xC0.toByte(), 0) else "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                    val answer = runCatching { it.getInputStream().read() }
                    assertTrue("$type svarar inte längre: $answer", answer.isSuccess && (type == ServerType.MQTT || answer.getOrThrow() > 0))
                }
                server.stop()
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
        assertEquals("orörd", File(temp.root, "hemligt.txt").readText())
        assertEquals("${leaks.size} fel:\n" + leaks.distinctBy { it.take(60) }.take(12).joinToString("\n---\n"), 0, leaks.size)
    }
}
