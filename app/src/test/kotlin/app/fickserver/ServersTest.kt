package app.fickserver

import app.fickserver.engine.*
import kotlinx.coroutines.flow.MutableSharedFlow
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Startar riktiga servrar på lediga portar och pratar med dem över nätverket. */
class ServersTest {
    @get:Rule val temp = TemporaryFolder()
    private val http = HttpClient.newHttpClient()
    private val log = ActivityLog()
    private var running: RunningServer? = null
    private var port = 0

    @After fun stop() { running?.stop() }

    private fun start(type: ServerType, camera: FrameSource? = null, config: (ServerConfig) -> ServerConfig = { it }): File {
        port = ServerSocket(0).use { it.localPort }
        val root = File(temp.root, "delat")
        running = startServer(
            ServerEnv(type, config(ServerConfig(port)), log, "hemlighet", FileStorage(root), temp.root, camera),
        )
        return root
    }

    private fun request(method: String, path: String, body: String? = null, vararg headers: String): HttpResponse<String> {
        val publisher = body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).method(method, publisher)
        if (headers.isNotEmpty()) builder.headers(*headers)
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun HttpResponse<String>.header(name: String) = headers().firstValue(name).orElse("")

    @Test fun listAndDownloadFilesInParts() {
        val root = start(ServerType.FILES)
        File(root, "Åsas lista.txt").writeText("0123456789")
        File(root, ".dold").writeText("x")
        val list = request("GET", "/api/list?path=").body()
        assertTrue(list, "Åsas lista.txt" in list)
        assertFalse(".dold" in list)
        assertEquals("0123456789", request("GET", "/fil/%C3%85sas%20lista.txt").body())
        val part = request("GET", "/fil/%C3%85sas%20lista.txt", null, "Range", "bytes=2-4")
        assertEquals(206, part.statusCode())
        assertEquals("234", part.body())
        assertEquals("bytes 2-4/10", part.header("Content-Range"))
        assertEquals("789", request("GET", "/fil/%C3%85sas%20lista.txt", null, "Range", "bytes=-3").body())
        assertEquals(404, request("GET", "/fil/saknas.txt").statusCode())
    }

    @Test fun nobodyCanLeaveTheSharedFolder() {
        val root = start(ServerType.FILES) { it.copy(allowDelete = true) }
        File(temp.root, "hemligt.txt").writeText("hemligt")
        File(root, "ok.txt").writeText("ok")
        for (path in listOf("/fil/%2e%2e/hemligt.txt", "/fil/..%2Fhemligt.txt", "/fil/..%5Chemligt.txt", "/api/list?path=../", "/zip?path=..")) {
            val answer = request("GET", path)
            assertTrue("$path gav ${answer.statusCode()}", answer.statusCode() in 400..499)
            assertFalse("hemligt" in answer.body())
        }
        request("POST", "/api/delete?path=../hemligt.txt", null, APP_HEADER, "1")
        request("POST", "/api/delete?path=", null, APP_HEADER, "1")
        request("PUT", "/api/upload?path=&name=..%2Fute.txt", "x", APP_HEADER, "1")
        assertTrue(File(temp.root, "hemligt.txt").exists())
        assertTrue(File(root, "ok.txt").exists())
        assertFalse(File(temp.root, "ute.txt").exists())
    }

    @Test fun uploadNeverOverwritesAndNeedsHeader() {
        val root = start(ServerType.FILES)
        assertEquals(403, request("PUT", "/api/upload?path=&name=a.txt", "x").statusCode())
        assertEquals(200, request("PUT", "/api/upload?path=&name=a.txt", "ett", APP_HEADER, "1").statusCode())
        assertEquals(200, request("PUT", "/api/upload?path=&name=a.txt", "två", APP_HEADER, "1").statusCode())
        assertEquals("ett", File(root, "a.txt").readText())
        assertEquals("två", File(root, "a (1).txt").readText())
        assertEquals(403, request("POST", "/api/delete?path=a.txt", null, APP_HEADER, "1").statusCode())
        assertTrue(File(root, "a.txt").exists())
    }

    @Test fun abortedUploadLeavesNoPartialFile() {
        val root = start(ServerType.FILES)
        Socket("127.0.0.1", port).use {
            it.getOutputStream().write("PUT /api/upload?path=&name=halv.bin HTTP/1.1\r\nHost: x\r\n$APP_HEADER: 1\r\nContent-Length: 1000\r\n\r\nabc".toByteArray())
            it.getOutputStream().flush()
            Thread.sleep(300)
        }
        repeat(30) { if (root.list()!!.isNotEmpty()) Thread.sleep(100) }
        assertEquals(emptyList<String>(), root.list()!!.toList())
    }

    @Test fun largeFileSurvivesRoundTrip() {
        val root = start(ServerType.FILES)
        val data = ByteArray(20_000_000) { (it * 31).toByte() }
        val put = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/upload?path=&name=stor.bin")).header(APP_HEADER, "1")
            .PUT(HttpRequest.BodyPublishers.ofByteArray(data)).build()
        assertEquals(200, http.send(put, HttpResponse.BodyHandlers.ofString()).statusCode())
        assertArrayEquals(data, File(root, "stor.bin").readBytes())
        val get = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/fil/stor.bin")).build()
        assertArrayEquals(data, http.send(get, HttpResponse.BodyHandlers.ofByteArray()).body())
    }

    @Test fun folderCanBeDownloadedAsZip() {
        val root = start(ServerType.FILES)
        File(root, "resa/dag 1").mkdirs()
        File(root, "resa/dag 1/brev.txt").writeText("hej")
        val get = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/zip?path=resa")).build()
        val zip = ZipInputStream(http.send(get, HttpResponse.BodyHandlers.ofInputStream()).body())
        assertEquals("dag 1/", zip.nextEntry!!.name)
        assertEquals("dag 1/brev.txt", zip.nextEntry!!.name)
        assertEquals("hej", zip.readBytes().decodeToString())
    }

    @Test fun visitorHtmlIsNeverRenderedOnOurOrigin() {
        val root = start(ServerType.FILES)
        for (name in listOf("x.html", "x.svg")) {
            File(root, name).writeText("<script>1</script>")
            assertTrue(request("GET", "/fil/$name").header("Content-Disposition").startsWith("attachment"))
        }
    }

    @Test fun passwordProtectsAndGuessingIsBlocked() {
        val root = start(ServerType.FILES) { it.copy(password = "123456") }
        File(root, "a.txt").writeText("innehåll")
        assertEquals(401, request("GET", "/fil/a.txt").statusCode())
        assertEquals(401, request("PUT", "/api/upload?path=&name=b.txt", "x", APP_HEADER, "1").statusCode())
        assertTrue("Skriv koden" in request("GET", "/", null, "Accept", "text/html").body())
        assertEquals(200, request("GET", "/fil/a.txt", null, "Authorization", "Bearer 123456").statusCode())

        val login = request("POST", "$INTERNAL/login", "kod=123456&next=/", "Content-Type", "application/x-www-form-urlencoded")
        assertEquals(302, login.statusCode())
        val cookie = login.header("Set-Cookie").substringBefore(';')
        assertEquals("innehåll", request("GET", "/fil/a.txt", null, "Cookie", cookie).body())

        val qr = request("GET", "/?kod=123456", null, "Accept", "text/html")
        assertEquals(302, qr.statusCode())
        assertEquals("/", qr.header("Location"))

        val evil = request("POST", "$INTERNAL/login", "kod=123456&next=//ond.se", "Content-Type", "application/x-www-form-urlencoded")
        assertEquals("/", evil.header("Location"))

        repeat(5) { request("GET", "/fil/a.txt", null, "Authorization", "Bearer fel") }
        assertEquals(401, request("GET", "/fil/a.txt", null, "Authorization", "Bearer 123456").statusCode())
        assertEquals("den som redan loggat in påverkas inte", 200, request("GET", "/fil/a.txt", null, "Cookie", cookie).statusCode())
    }

    @Test fun loginGuardReleasesAfterAMinute() {
        var now = 0L
        val guard = LoginGuard { now }
        repeat(5) { guard.failed("a") }
        assertTrue(guard.blocked("a"))
        assertFalse(guard.blocked("b"))
        now = 60_001
        assertFalse(guard.blocked("a"))
    }

    @Test fun websiteShowsBuiltInPageOrIndexHtml() {
        val root = start(ServerType.WEBSITE) { it.copy(title = "Hej <b>", text = "Välkommen") }
        val page = request("GET", "/").body()
        assertTrue("Hej &lt;b&gt;" in page && "Välkommen" in page)
        File(root, "index.html").writeText("<h1>Min sida</h1>")
        File(root, "om").mkdir()
        File(root, "om/index.html").writeText("Om mig")
        File(root, ".git").mkdir()
        File(root, ".git/config").writeText("hemligt")
        assertEquals("<h1>Min sida</h1>", request("GET", "/").body())
        assertEquals("text/html; charset=UTF-8", request("GET", "/").header("Content-Type"))
        assertEquals("/om/", request("GET", "/om").header("Location"))
        assertEquals("Om mig", request("GET", "/om/").body())
        assertEquals(404, request("GET", "/.git/config").statusCode())
        assertEquals(404, request("GET", "/saknas").statusCode())
        assertEquals(200, request("HEAD", "/").statusCode())
    }

    @Test fun mediaServerOnlyListsMedia() {
        val root = start(ServerType.MEDIA)
        listOf("a.jpg", "b.mp4", "c.mp3", "d.txt", "e.heic").forEach { File(root, it).writeText("x") }
        val list = request("GET", "/api/list?path=").body()
        listOf("a.jpg", "b.mp4", "c.mp3", "e.heic").forEach { assertTrue(it, it in list) }
        assertFalse("d.txt" in list)
        assertEquals(404, request("GET", "/tumme/a.jpg").statusCode())
    }

    @Test fun cameraStreamsFrames() {
        val frames = MutableSharedFlow<ByteArray>(replay = 1).apply { tryEmit("JPEG1".toByteArray()) }
        start(ServerType.CAMERA, object : FrameSource { override val frames = frames })
        assertEquals("JPEG1", request("GET", "/bild.jpg").body())
        val stream = URI("http://127.0.0.1:$port/strom").toURL().openConnection() as HttpURLConnection
        stream.readTimeout = 5_000
        assertTrue(stream.contentType.startsWith("multipart/x-mixed-replace"))
        val reader = stream.inputStream.bufferedReader()
        assertTrue(generateSequence { reader.readLine() }.take(6).any { it == "JPEG1" })
        frames.tryEmit("JPEG2".toByteArray())
        assertTrue(generateSequence { reader.readLine() }.take(6).any { it == "JPEG2" })
        stream.disconnect()
    }

    private fun chat(vararg headers: Pair<String, String>): Pair<WebSocket, LinkedBlockingQueue<String>> {
        val inbox = LinkedBlockingQueue<String>()
        val builder = http.newWebSocketBuilder()
        headers.forEach { builder.header(it.first, it.second) }
        val socket = builder.buildAsync(URI("ws://127.0.0.1:$port/ws"), object : WebSocket.Listener {
            override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                inbox += data.toString()
                webSocket.request(1)
                return null
            }
            override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
                inbox += "stängd"
                return null
            }
        }).get(5, TimeUnit.SECONDS)
        return socket to inbox
    }

    private fun LinkedBlockingQueue<String>.await(part: String): String {
        while (true) {
            val text = poll(5, TimeUnit.SECONDS) ?: throw AssertionError("Fick aldrig $part")
            if (part in text) return text
        }
    }

    @Test fun chatReachesEveryoneAndKeepsHistory() {
        start(ServerType.CHAT)
        val (anna, annasInbox) = chat()
        val (_, bosInbox) = chat()
        bosInbox.await("\"online\":2")
        anna.sendText("trasig", true).join()
        anna.sendText("""{"type":"message","name":"Anna","text":"Hej på er"}""", true).join()
        bosInbox.await("Hej på er")
        annasInbox.await("Hej på er")
        chat().second.await("Hej på er")
        chat("Origin" to "http://ond.se").second.await("stängd")
    }

    @Test fun jsonStorePersistsAndSurvivesCorruption() {
        start(ServerType.API)
        assertEquals("""{"id":"1","text":"mjölk"}""", request("POST", "/data/lista", """{"text":"mjölk"}""").body())
        request("PUT", "/data/lista/2", """{"text":"bröd","id":"99"}""")
        assertEquals("""{"id":"3","text":"ost"}""", request("POST", "/data/lista", """{"text":"ost"}""").body())
        assertEquals("""{"lista":3}""", request("GET", "/data").body())
        assertEquals(204, request("DELETE", "/data/lista/1").statusCode())
        assertEquals(404, request("DELETE", "/data/lista/1").statusCode())
        assertEquals(400, request("POST", "/data/lista", "inte json").statusCode())
        assertEquals(400, request("POST", "/data/lista", "[1]").statusCode())
        assertEquals("*", request("GET", "/data").header("Access-Control-Allow-Origin"))
        val saved = JsonStore(File(temp.root, "databas.json"))
        assertEquals("""{"id":"2","text":"bröd"}""", saved.get("lista", "2").toString())
        File(temp.root, "databas.json").writeText("{trasig")
        assertEquals("{}", JsonStore(File(temp.root, "databas.json")).names().toString())
        assertTrue(File(temp.root, "databas.json.trasig").exists())
    }

    @Test fun ftpFullRoundTrip() {
        val root = start(ServerType.FTP) { it.copy(password = "123456", allowDelete = true) }
        File(temp.root, "hemligt.txt").writeText("hemligt")
        val ftp = FTPClient().apply { controlEncoding = "UTF-8"; connect("127.0.0.1", port) }
        assertFalse(ftp.login("mobil", "fel"))
        assertTrue(ftp.login("mobil", "123456"))
        ftp.enterLocalPassiveMode()
        ftp.setFileType(FTP.BINARY_FILE_TYPE)
        assertTrue(ftp.makeDirectory("Mina bilder"))
        assertTrue(ftp.changeWorkingDirectory("Mina bilder"))
        assertEquals("/Mina bilder", ftp.printWorkingDirectory())
        val data = ByteArray(3_000_000) { it.toByte() }
        assertTrue(ftp.storeFile("blå.bin", ByteArrayInputStream(data)))
        assertArrayEquals(data, File(root, "Mina bilder/blå.bin").readBytes())
        val listed = ftp.listFiles().single()
        assertEquals("blå.bin" to 3_000_000L, listed.name to listed.size)
        assertEquals("blå.bin", ftp.mlistDir().single().name)
        ftp.setRestartOffset(2_999_990)
        val tail = ByteArrayOutputStream()
        assertTrue(ftp.retrieveFile("blå.bin", tail))
        assertArrayEquals(data.takeLast(10).toByteArray(), tail.toByteArray())
        ftp.enterLocalPassiveMode()
        assertTrue(ftp.rename("blå.bin", "grön.bin"))
        assertTrue(ftp.changeWorkingDirectory("../../../.."))
        assertEquals("/", ftp.printWorkingDirectory())
        assertFalse(ftp.retrieveFile("../hemligt.txt", ByteArrayOutputStream()))
        assertFalse("mappen är inte tom", ftp.removeDirectory("Mina bilder"))
        assertTrue(ftp.deleteFile("Mina bilder/grön.bin"))
        assertTrue(ftp.removeDirectory("Mina bilder"))
        ftp.logout()
    }

    @Test fun ftpRespectsUploadAndDeleteSettings() {
        val root = start(ServerType.FTP) { it.copy(allowUpload = false) }
        File(root, "a.txt").writeText("a")
        val ftp = FTPClient().apply { connect("127.0.0.1", port) }
        assertTrue(ftp.login("vem", "som helst"))
        ftp.enterLocalPassiveMode()
        assertFalse(ftp.storeFile("b.txt", ByteArrayInputStream(byteArrayOf(1))))
        assertFalse(ftp.deleteFile("a.txt"))
        assertFalse(ftp.rename("a.txt", "b.txt"))
        assertEquals(listOf("a.txt"), root.list()!!.toList())
    }

    @Test fun busyPortFailsClearlyAndIsReleasedOnStop() {
        ServerSocket(0).use { taken ->
            for (type in listOf(ServerType.CHAT, ServerType.FTP)) assertThrows(PortInUseException::class.java) {
                startServer(ServerEnv(type, ServerConfig(taken.localPort), log, "x", FileStorage(temp.root)))
            }
        }
        start(ServerType.CHAT)
        running!!.stop()
        running = startServer(ServerEnv(ServerType.CHAT, ServerConfig(port), log, "x"))
        assertEquals(200, request("GET", "/").statusCode())
    }
}
