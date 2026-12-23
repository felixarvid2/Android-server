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

    private fun start(type: ServerType, camera: LiveSource? = null, config: (ServerConfig) -> ServerConfig = { it }): File {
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

    @Test fun brokenUploadContinuesWhereItStopped() {
        val root = start(ServerType.FILES)
        val id = "0123456789abcdef"
        val data = "abcdefghij"
        Socket("127.0.0.1", port).use {
            it.getOutputStream().write("PUT /api/upload?path=&name=film.mp4&id=$id&offset=0&total=10 HTTP/1.1\r\nHost: x\r\n$APP_HEADER: 1\r\nContent-Length: 10\r\n\r\n${data.take(4)}".toByteArray())
            it.getOutputStream().flush()
            Thread.sleep(300)
        }
        val state = request("GET", "/api/upload?path=&id=$id").body()
        assertEquals("""{"received":4,"done":false}""", state)
        // Halva filer syns inte för någon.
        assertFalse("fickserver" in request("GET", "/api/list?path=").body())
        assertEquals(409, request("PUT", "/api/upload?path=&name=film.mp4&id=$id&offset=2&total=10", data.drop(2), APP_HEADER, "1").statusCode())
        val rest = request("PUT", "/api/upload?path=&name=film.mp4&id=$id&offset=4&total=10", data.drop(4), APP_HEADER, "1")
        assertEquals("""{"name":"film.mp4"}""", rest.body())
        assertEquals(listOf("film.mp4"), root.list()!!.toList())
        assertEquals(data, File(root, "film.mp4").readText())
        assertTrue("\"done\":true" in request("GET", "/api/upload?path=&id=$id").body())
    }

    @Test fun theNewestConnectionOwnsAnUpload() {
        val root = start(ServerType.FILES)
        val id = "aaaabbbbccccdddd"
        val head = "PUT /api/upload?path=&name=a.txt&id=$id&offset=0&total=6 HTTP/1.1\r\nHost: x\r\n$APP_HEADER: 1\r\nContent-Length: 6\r\n\r\n"
        Socket("127.0.0.1", port).use { old ->
            old.getOutputStream().write((head + "abc").toByteArray())
            Thread.sleep(300)
            assertTrue("\"received\":3" in request("GET", "/api/upload?path=&id=$id").body())
            // Den gamla anslutningen vaknar till liv igen. Den får inte skriva något.
            old.getOutputStream().write("XXX".toByteArray())
            Thread.sleep(300)
            assertEquals(200, request("PUT", "/api/upload?path=&name=a.txt&id=$id&offset=3&total=6", "def", APP_HEADER, "1").statusCode())
        }
        assertEquals("abcdef", File(root, "a.txt").readText())
        assertEquals(1, root.list()!!.size)
    }

    @Test fun oldPartialsAreRemoved() {
        val root = start(ServerType.FILES)
        val old = File(root, partialName("gammal")).apply { writeText("x"); setLastModified(System.currentTimeMillis() - 48 * 3600_000L) }
        val new = File(root, partialName("nyss")).apply { writeText("x") }
        request("PUT", "/api/upload?path=&name=a.txt", "x", APP_HEADER, "1")
        assertFalse(old.exists())
        assertTrue(new.exists())
    }

    @Test fun filesCanBeRenamedMovedAndFound() {
        val root = start(ServerType.FILES) { it.copy(allowDelete = true) }
        File(root, "resa/dag 1").mkdirs()
        File(root, "resa/dag 1/Båten på sjön.jpg").writeText("x")
        File(root, "a.txt").writeText("a")
        File(root, "b.txt").writeText("b")
        fun move(query: String) = request("POST", "/api/move?$query", null, APP_HEADER, "1").statusCode()
        assertEquals(200, move("path=a.txt&name=c.txt"))
        assertEquals(409, move("path=b.txt&name=c.txt"))
        assertEquals(200, move("path=c.txt&to=resa"))
        assertEquals("a", File(root, "resa/c.txt").readText())
        assertEquals("b", File(root, "b.txt").readText())
        assertEquals(409, move("path=resa&to=resa/dag%201"))
        assertEquals(400, move("path=&to=resa"))
        assertEquals(400, move("path=b.txt&to=../"))
        assertEquals(403, request("POST", "/api/move?path=b.txt&name=x").statusCode())
        val found = request("GET", "/api/search?path=&q=b%C3%A5t%20sj%C3%B6").body()
        assertTrue(found, "Båten på sjön.jpg" in found && "\"folder\":\"resa/dag 1\"" in found)
        assertTrue("\"items\":[]" in request("GET", "/api/search?path=&q=finnsinte").body())
    }

    @Test fun onlyReceiveHidesEverything() {
        val root = start(ServerType.FILES) { it.copy(onlyReceive = true, allowDelete = true) }
        File(root, "hemligt.txt").writeText("hemligt")
        assertFalse("hemligt" in request("GET", "/api/list?path=").body())
        for (path in listOf("/fil/hemligt.txt", "/zip?path=", "/api/search?path=&q=hem", "/tumme/hemligt.txt")) assertEquals(path, 403, request("GET", path).statusCode())
        for (path in listOf("/api/delete?path=hemligt.txt", "/api/move?path=hemligt.txt&name=x", "/api/mkdir?path=&name=x")) {
            assertEquals(path, 403, request("POST", path, null, APP_HEADER, "1").statusCode())
        }
        assertEquals(200, request("PUT", "/api/upload?path=finns/inte&name=svar.txt", "42", APP_HEADER, "1").statusCode())
        assertEquals("42", File(root, "svar.txt").readText())
    }

    @Test fun chosenFilesAndPackedFormatsInZip() {
        val root = start(ServerType.FILES)
        val picture = ByteArray(300_000) { (it * 7).toByte() }
        File(root, "a.jpg").writeBytes(picture)
        File(root, "b.txt").writeText("b".repeat(10_000))
        File(root, "c.txt").writeText("c")
        val get = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/zip?path=&fil=a.jpg&fil=b.txt")).build()
        val files = HashMap<String, ByteArray>()
        ZipInputStream(http.send(get, HttpResponse.BodyHandlers.ofInputStream()).body()).use { while (true) files[(it.nextEntry ?: break).name] = it.readBytes() }
        assertEquals(setOf("a.jpg", "b.txt"), files.keys)
        assertArrayEquals(picture, files["a.jpg"])
        assertEquals(10_000, files["b.txt"]!!.size)
    }

    @Test fun unchangedFilesAreNotSentAgain() {
        val root = start(ServerType.WEBSITE)
        File(root, "index.html").writeText("<h1>ett</h1>".repeat(200))
        val first = request("GET", "/")
        assertEquals(304, request("GET", "/", null, "If-None-Match", first.header("ETag")).statusCode())
        val packed = request("GET", "/", null, "Accept-Encoding", "gzip")
        assertEquals("gzip", packed.header("Content-Encoding"))
        assertTrue(packed.body().length < 500)
        File(root, "index.html").writeText("<h1>två</h1>")
        assertEquals("<h1>två</h1>", request("GET", "/", null, "If-None-Match", first.header("ETag")).body())
    }

    @Test fun continuedDownloadStartsOverIfTheFileChanged() {
        val root = start(ServerType.FILES)
        File(root, "a.txt").writeText("0123456789")
        val tag = request("GET", "/fil/a.txt").header("ETag")
        assertEquals("56789", request("GET", "/fil/a.txt", null, "Range", "bytes=5-", "If-Range", tag).body())
        File(root, "a.txt").writeText("helt ny text")
        assertEquals("helt ny text", request("GET", "/fil/a.txt", null, "Range", "bytes=5-", "If-Range", tag).body())
    }

    @Test fun freeNamesAreFoundQuickly() {
        val storage = FileStorage(temp.root)
        assertEquals("a.jpg", storage.freeName("", "a.jpg"))
        File(temp.root, "a.jpg").writeText("x")
        assertEquals("a (1).jpg", storage.freeName("", "a.jpg"))
        (1..9).forEach { File(temp.root, "a ($it).jpg").writeText("x") }
        assertEquals("a (10).jpg", storage.freeName("", "a.jpg"))
        assertTrue(safeFileName("å".repeat(300) + ".txt")!!.toByteArray().size <= 200)
        assertNull(safeFileName(partialName("x")))
    }

    @Test fun databaseSurvivesPowerLossAndGrows() {
        val file = File(temp.root, "db.json")
        val value = kotlinx.serialization.json.JsonObject(mapOf("a" to kotlinx.serialization.json.JsonPrimitive("x".repeat(500))))
        JsonStore(file).apply { repeat(2_000) { put("saker", null, value) }; remove("saker", "7") }
        // Strömmen gick mitt i en rad.
        File(temp.root, "db.json.logg").appendText("{\"n\":\"saker\",\"i\":\"99")
        JsonStore(file).apply {
            assertEquals(1_999, count("saker"))
            assertNull(get("saker", "7"))
            assertEquals("\"2001\"", put("saker", null, value)["id"].toString())
        }
        assertEquals(2_000, JsonStore(file).count("saker"))
        assertFalse(File(temp.root, "db.json.ny").exists())
    }

    @Test fun topicTreeMatchesLikeTheStandard() {
        val tree = TopicTree<String>()
        val filters = listOf("hem/+/temp", "hem/#", "#", "+/kök/temp", "hem/kök/temp", "\$SYS/#", "+", "hem/kök/+")
        filters.forEach { tree.add(it, it, 0) }
        for (topic in listOf("hem/kök/temp", "hem", "hem/sal/temp", "\$SYS/tid", "x", "hem//temp", "a/b/c/d")) {
            assertEquals(topic, filters.filter { matches(it, topic) }.toSet(), tree.find(topic).keys)
        }
        filters.forEach { tree.remove(it, it) }
        assertTrue(tree.find("hem/kök/temp").isEmpty())
    }

    private fun browse(id: String, flag: String = "BrowseDirectChildren", start: Int = 0, count: Int = 0) = request(
        "POST", "/tv/innehall",
        "<s:Envelope xmlns:s=\"x\"><s:Body><u:Browse xmlns:u=\"y\"><ObjectID>$id</ObjectID><BrowseFlag>$flag</BrowseFlag><StartingIndex>$start</StartingIndex><RequestedCount>$count</RequestedCount></u:Browse></s:Body></s:Envelope>",
        "SOAPACTION", "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"",
    )

    @Test fun tvBrowsesAndPlays() {
        val root = start(ServerType.MEDIA) { it.copy(tv = true) }
        File(root, "Resa & sol").mkdirs()
        File(root, "Resa & sol/Båt.mp4").writeText("0123456789")
        File(root, "a.jpg").writeText("x")
        File(root, "hemligt.txt").writeText("x")
        File(root, ".dold.jpg").writeText("x")
        fun parse(text: String) = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(text.byteInputStream())

        val device = parse(request("GET", "/tv/enhet.xml").body())
        val urls = (0 until 2).map { device.getElementsByTagName("SCPDURL").item(it).textContent }
        urls.forEach { assertEquals("scpd", parse(request("GET", it).body()).documentElement.tagName) }

        val answer = parse(browse("0").body())
        assertEquals("2", answer.getElementsByTagName("TotalMatches").item(0).textContent)
        val list = parse(answer.getElementsByTagName("Result").item(0).textContent)
        val folder = list.getElementsByTagName("container").item(0)
        assertEquals("Resa & sol", folder.textContent.removeSuffix("object.container.storageFolder"))
        val id = folder.attributes.getNamedItem("id").textContent
        val inside = parse(parse(browse(id).body()).getElementsByTagName("Result").item(0).textContent)
        assertEquals("0", folder.attributes.getNamedItem("parentID").textContent)
        assertEquals(id, inside.getElementsByTagName("item").item(0).attributes.getNamedItem("parentID").textContent)
        val res = inside.getElementsByTagName("res").item(0)
        assertTrue(res.attributes.getNamedItem("protocolInfo").textContent.startsWith("http-get:*:video/mp4:DLNA.ORG_OP=01"))
        val film = res.textContent.substringAfter(":$port")
        val part = request("GET", film, null, "Range", "bytes=3-5")
        assertEquals("345", part.body())
        assertEquals("Streaming", part.header("transferMode.dlna.org"))
        assertEquals(200, request("HEAD", film).statusCode())

        assertEquals("1", parse(browse("0", start = 1, count = 1).body()).getElementsByTagName("NumberReturned").item(0).textContent)
        assertTrue("-1" in browse("0", "BrowseMetadata").body())
        assertEquals(500, browse("finnsinte").statusCode())
        for (path in listOf("/tv/fil/hemligt.txt", "/tv/fil/.dold.jpg", "/tv/tumme/.dold.jpg")) assertEquals(path, 404, request("GET", path).statusCode())
        assertEquals("Second-1800", request("SUBSCRIBE", "/tv/handelser").header("TIMEOUT"))
        assertEquals("ssdp:all", ssdpSearch("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nst: ssdp:all\r\n\r\n"))
        assertNull(ssdpSearch("NOTIFY * HTTP/1.1\r\nNT: x\r\n"))
    }

    @Test fun onlyTvOnTheHomeNetworkSkipsTheCode() {
        start(ServerType.MEDIA) { it.copy(tv = true, password = "123456") }
        // Den här datorn räknas som en tunnel och inte som en tv.
        assertEquals(401, request("GET", "/tv/enhet.xml").statusCode())
        assertEquals(401, request("GET", "/tv/fil/x.jpg").statusCode())
        assertTrue(fromHome("192.168.1.7", "192.168.1.24:8082", null))
        assertTrue(fromHome("10.0.0.3", "10.0.0.2:8082", null))
        assertFalse("tunnel", fromHome("127.0.0.1", "192.168.1.24:8082", null))
        assertFalse("tunnel", fromHome("192.168.1.7", "192.168.1.24:8082", "8.8.8.8"))
        assertFalse("internet", fromHome("8.8.8.8", "192.168.1.24:8082", null))
        assertFalse("tailscale", fromHome("100.80.1.2", "100.80.1.1:8082", null))
        assertFalse("webbsida", fromHome("192.168.1.7", "elak.se:8082", null))
        assertFalse(fromHome("fe80::1", "192.168.1.24:8082", null))
    }

    @Test fun tvIsPausedWhileOnTheInternet() {
        port = ServerSocket(0).use { it.localPort }
        val env = ServerEnv(ServerType.MEDIA, ServerConfig(port, "123456", tv = true), log, "h", FileStorage(temp.root), temp.root, isPublic = { true })
        running = startServer(env)
        assertEquals(401, request("GET", "/tv/enhet.xml").statusCode())
        assertEquals(200, request("GET", "/tv/enhet.xml", null, "Authorization", "Bearer 123456").statusCode())
    }

    @Test fun motionIsSeenButNotLightChanges() {
        val detector = MotionDetector(432)
        val random = java.util.Random(1)
        fun frame(light: Float = 100f, person: Int? = null) = FloatArray(432) {
            light + random.nextGaussian().toFloat() * 2 + if (person != null && it % 24 in person..person + 3 && it / 24 in 6..14) 50f else 0f
        }
        repeat(50) { assertFalse(detector.feed(frame())) }
        // Någon tänder lampan.
        repeat(20) { assertFalse(detector.feed(frame(150f))) }
        val seen = (0 until 5).map { detector.feed(frame(150f, 4 + it * 2)) }
        assertEquals(listOf(false, true, true, true, true), seen)
        // En sak som ställs i bilden slutar räknas.
        repeat(60) { detector.feed(frame(150f, 10)) }
        repeat(20) { assertFalse(detector.feed(frame(150f, 10))) }
    }

    @Test fun motionLogKeepsTheLatest() {
        val folder = File(temp.root, "rorelse")
        MotionLog(folder, keep = 3).apply { (1L..5L).forEach { add(byteArrayOf(it.toByte()), it) } }
        MotionLog(folder, keep = 3).apply {
            assertEquals(listOf(5L, 4L, 3L), all())
            assertArrayEquals(byteArrayOf(4), get(4))
            assertNull(get(1))
            clear()
        }
        assertEquals(0, folder.list()!!.size)
    }

    @Test fun notesFromThePhoneShareTheBoard() {
        start(ServerType.NOTES)
        assertTrue(addNote(temp.root, " från telefonen "))
        assertEquals(200, request("POST", "/api/notes", "från webben", APP_HEADER, "1").statusCode())
        assertTrue(addNote(temp.root, "sist"))
        val texts = Regex("\"text\":\"([^\"]*)\"").findAll(request("GET", "/api/notes").body()).map { it.groupValues[1] }.toList()
        assertEquals(listOf("sist", "från webben", "från telefonen"), texts)
    }

    /** På Android stänger ett ohanterat fel i en tråd hela appen, så skräp från nätet får aldrig nå dit. */
    @Test fun garbageNeverEscapesFromAThread() {
        val escaped = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> escaped += e }
        try {
            val random = java.util.Random(1)
            val connect = byteArrayOf(0x10, 13, 0, 4, 'M'.code.toByte(), 'Q'.code.toByte(), 'T'.code.toByte(), 'T'.code.toByte(), 4, 2, 0, 60, 0, 1, 'a'.code.toByte())
            start(ServerType.MQTT)
            // Ett ämne med tusentals nivåer.
            val deep = "/".repeat(60_000).toByteArray()
            val body = byteArrayOf(0, 1, (deep.size shr 8).toByte(), deep.size.toByte()) + deep + 0
            val size = byteArrayOf((body.size % 128 or 128).toByte(), (body.size / 128 % 128 or 128).toByte(), (body.size / 16_384).toByte())
            java.net.Socket("127.0.0.1", port).use {
                it.soTimeout = 2_000
                it.getOutputStream().write(connect + byteArrayOf(0x82.toByte()) + size + body)
                it.shutdownOutput()
                runCatching { it.getInputStream().readBytes() }
            }
            stop()
            for (type in listOf(ServerType.MQTT, ServerType.FTP, ServerType.FILES)) {
                start(type)
                repeat(150) { round ->
                    val junk = ByteArray(1 + random.nextInt(60)).also(random::nextBytes)
                    if (round % 2 == 0) junk[0] = (((round / 2) % 15 + 1) shl 4).toByte()
                    if (junk.size > 1) junk[1] = (junk.size - 2).toByte()
                    java.net.Socket("127.0.0.1", port).use {
                        it.soTimeout = 200
                        if (type == ServerType.MQTT && round % 3 != 0) it.getOutputStream().write(connect)
                        it.getOutputStream().write(junk)
                        if (type != ServerType.MQTT) it.getOutputStream().write("\r\n".toByteArray())
                        it.shutdownOutput()
                        runCatching { it.getInputStream().read(ByteArray(500)) }
                    }
                }
                stop()
            }
            Thread.sleep(300)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
        assertEquals(emptyList<Throwable>(), escaped.toList())
    }

    @Test fun theCodeCannotBeWalkedAround() {
        val root = start(ServerType.WEBDAV) { it.copy(password = "hemlig", allowDelete = true) }
        File(root, "viktig.txt").writeText("kvar")
        for ((method, path) in listOf("MKCOL" to "/_fickserver/", "MKCOL" to "/_fickserver", "PUT" to "/_fickserver/e.txt", "PUT" to "/_fickserver/style.css",
            "PROPFIND" to "/_fickserver/..", "DELETE" to "/_fickserver/../viktig.txt", "PUT" to "/%5Ffickserver/style.css", "GET" to "/_fickserver/x", "GET" to "/_fickserver/style.css/")) {
            val answer = request(method, path, if (method == "PUT") "x" else null, "Destination", "/planterad.txt")
            assertEquals("$method $path", 401, answer.statusCode())
        }
        assertEquals(200, request("GET", "/_fickserver/style.css").statusCode())
        assertEquals(listOf("viktig.txt"), root.list()!!.toList())
        stop()
        start(ServerType.WEBHOOK) { it.copy(password = "hemlig") }
        request("POST", "/hook", "nyckel=1")
        for (path in listOf("/api/anrop", "/api/%61nrop", "/%61pi/anrop", "//api/anrop", "/api//anrop", "/api/anrop/", "/")) {
            assertFalse(path, "nyckel=1" in request("GET", path).body())
            assertEquals(path, 401, request("DELETE", path, null, APP_HEADER, "1").statusCode())
        }
        assertTrue("nyckel=1" in request("GET", "/api/anrop", null, "Authorization", "Bearer hemlig").body())
    }

    /** Lagring där läsningen bryts och där det inte går att byta namn, som hos en del molnappar. */
    private class Shaky(private val inner: Storage, var breakAt: String? = null, var failWrites: Boolean = false) : Storage by inner {
        override fun open(path: String) = inner.open(path).let { real ->
            if (fileName(path) != breakAt) real else object : java.io.FilterInputStream(real) {
                var left = 100_000
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (left <= 0) throw java.io.IOException("Kortet drogs ut")
                    return super.read(b, off, minOf(len, left)).also { left -= it }
                }
            }
        }
        override fun create(path: String): java.io.OutputStream {
            if (failWrites && !isPartial(fileName(path))) return inner.create(path).also { it.close() }
            return inner.create(path)
        }
        override fun rename(from: String, to: String) = throw java.io.IOException("Går inte")
        override fun replace(from: String, to: String) = throw java.io.IOException("Går inte")
        override fun peek(path: String, maxAge: Long) = inner.stat(path)
        override fun free() = inner.free()
    }

    @Test fun aFailedOverwriteKeepsOneWholeFile() {
        val root = File(temp.root, "skakig")
        val storage = Shaky(FileStorage(root))
        storage.write("a.txt") { it.write("gammal".toByteArray()) }
        storage.write("a.txt") { it.write("ny".toByteArray()) }
        assertEquals("ny", File(root, "a.txt").readText())
        storage.failWrites = true
        assertThrows(java.io.IOException::class.java) { storage.write("a.txt") { it.write("nyast".toByteArray()) } }
        assertTrue(root.listFiles()!!.any { it.readText() == "nyast" })
        assertThrows(java.io.IOException::class.java) { storage.write("b.txt") { it.write("helt ny".toByteArray()) } }
        assertFalse(File(root, "b.txt").exists())
        assertEquals(2, root.list()!!.size)
    }

    @Test fun aBrokenFileIsMentionedInTheZip() {
        val root = File(temp.root, "zipmapp").apply { mkdirs() }
        listOf("a.bin", "b.bin", "c.bin").forEach { File(root, it).writeBytes(ByteArray(300_000)) }
        port = ServerSocket(0).use { it.localPort }
        running = startServer(ServerEnv(ServerType.FILES, ServerConfig(port), log, "hemlighet", Shaky(FileStorage(root), breakAt = "b.bin"), temp.root))
        val answer = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/zip?path=")).build(), HttpResponse.BodyHandlers.ofByteArray())
        val sizes = HashMap<String, Int>()
        ZipInputStream(answer.body().inputStream()).use { zip -> while (true) { val entry = zip.nextEntry ?: break; sizes[entry.name] = zip.readBytes().size } }
        assertEquals(300_000, sizes["a.bin"])
        assertEquals(300_000, sizes["c.bin"])
        assertTrue(sizes.toString(), "Filer som inte kunde läsas.txt" in sizes)
    }

    @Test fun movingOntoSomethingKeepsItUntilTheEnd() {
        val root = start(ServerType.WEBDAV) { it.copy(allowDelete = true) }
        File(root, "a.txt").writeText("a")
        File(root, "b.txt").writeText("b")
        assertEquals(204, request("MOVE", "/a.txt", null, "Destination", "/b.txt").statusCode())
        assertEquals("a", File(root, "b.txt").readText())
        File(root, "mapp").mkdir(); File(root, "mapp/x").writeText("x"); File(root, "annan").mkdir(); File(root, "annan/y").writeText("y")
        assertEquals(204, request("COPY", "/mapp", null, "Destination", "/annan").statusCode())
        assertEquals(listOf("x"), File(root, "annan").list()!!.toList())
        assertEquals(403, request("MOVE", "/mapp/x", null, "Destination", "/MAPP").statusCode())
        assertEquals(setOf("annan", "b.txt", "mapp"), root.list()!!.toSet())
    }

    @Test fun hugeIdsDoNotBreakTheNumbering() {
        val store = JsonStore(null)
        store.put("x", Long.MAX_VALUE.toString(), kotlinx.serialization.json.JsonObject(emptyMap()))
        repeat(3) { store.put("x", null, kotlinx.serialization.json.JsonObject(emptyMap())) }
        assertEquals(4, store.count("x"))
    }

    private fun zipOf(vararg files: Pair<String, String>) = ByteArrayOutputStream().also { out ->
        java.util.zip.ZipOutputStream(out).use { zip -> files.forEach { (name, text) -> zip.putNextEntry(java.util.zip.ZipEntry(name)); zip.write(text.toByteArray()) } }
    }.toByteArray()

    @Test fun aWebsiteCanArriveAsZip() {
        val storage = FileStorage(File(temp.root, "webb"))
        val site = zipOf("sida/index.html" to "ny", "sida/bild/å.svg" to "<svg/>", "__MACOSX/sida/._index.html" to "x", "sida/.DS_Store" to "x")
        storage.write("index.html") { it.write("gammal".toByteArray()) }
        assertEquals(2, storage.unzip { site.inputStream() })
        assertEquals("ny", File(temp.root, "webb/index.html").readText())
        assertEquals("<svg/>", File(temp.root, "webb/bild/å.svg").readText())
        assertThrows(java.io.IOException::class.java) { storage.unzip { zipOf("a.txt" to "a", "../ute.txt" to "x").inputStream() } }
        assertFalse(File(temp.root, "ute.txt").exists())
        assertThrows(java.io.IOException::class.java) { storage.unzip { "inte en zip".byteInputStream() } }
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

        repeat(100) { request("GET", "/fil/a.txt", null, "Authorization", "Bearer fel") }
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
        start(ServerType.CAMERA, object : LiveSource { override val frames = frames })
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

    @Test fun notesAreSharedAndSaved() {
        start(ServerType.NOTES)
        assertEquals(403, request("POST", "/api/notes", "hej").statusCode())
        request("POST", "/api/notes", "första", APP_HEADER, "1")
        request("POST", "/api/notes", "<b>andra</b>", APP_HEADER, "1")
        val list = request("GET", "/api/notes").body()
        assertTrue(list, list.indexOf("andra") < list.indexOf("första"))
        request("DELETE", "/api/notes/1", null, APP_HEADER, "1")
        assertFalse("första" in request("GET", "/api/notes").body())
        assertEquals(400, request("POST", "/api/notes", "  ", APP_HEADER, "1").statusCode())
    }

    @Test fun pollCountsOneVotePerVisitor() {
        start(ServerType.POLL) { it.copy(title = "Kaffe <eller> te?", text = "Kaffe\n\nTe\nTe") }
        val page = request("GET", "/")
        assertTrue("Kaffe &lt;eller&gt; te?" in page.body())
        val anna = page.header("Set-Cookie").substringBefore(';')
        val bo = request("GET", "/").header("Set-Cookie").substringBefore(';')
        assertEquals(400, request("POST", "/api/vote?option=0", null, APP_HEADER, "1").statusCode())
        assertEquals(400, request("POST", "/api/vote?option=2", null, APP_HEADER, "1", "Cookie", anna).statusCode())
        request("POST", "/api/vote?option=0", null, APP_HEADER, "1", "Cookie", anna)
        request("POST", "/api/vote?option=1", null, APP_HEADER, "1", "Cookie", anna)
        request("POST", "/api/vote?option=1", null, APP_HEADER, "1", "Cookie", bo)
        val result = request("GET", "/api/poll", null, "Cookie", anna).body()
        assertTrue(result, "\"votes\":[0,2],\"mine\":1" in result)
        val changed = Poll("Ny fråga", "Kaffe\nTe", JsonStore(File(temp.root, "roster.json")))
        assertEquals(listOf(0, 0), changed.votes())
    }

    @Test fun soundIsStreamedToBrowsersAndPlayers() {
        val frames = MutableSharedFlow<ByteArray>(replay = 1).apply { tryEmit(ByteArray(640) { 7 }) }
        start(ServerType.SOUND, object : LiveSource { override val frames = frames })
        val stream = URI("http://127.0.0.1:$port/ljud.wav").toURL().openStream()
        val head = ByteArray(44).also { java.io.DataInputStream(stream).readFully(it) }
        assertEquals("RIFF", String(head, 0, 4))
        assertEquals(7, stream.read())
        stream.close()
        val got = LinkedBlockingQueue<Int>()
        http.newWebSocketBuilder().buildAsync(URI("ws://127.0.0.1:$port/ws"), object : WebSocket.Listener {
            override fun onBinary(webSocket: WebSocket, data: java.nio.ByteBuffer, last: Boolean): CompletionStage<*>? {
                got += data.remaining()
                return null
            }
        }).get(5, TimeUnit.SECONDS)
        assertEquals(640, got.poll(5, TimeUnit.SECONDS))
    }

    @Test fun webhooksAreOpenButTheListIsProtected() {
        start(ServerType.WEBHOOK) { it.copy(password = "123456") }
        assertEquals(200, request("POST", "/hook?a=1", """{"ok":true}""", "X-Test", "ja").statusCode())
        assertEquals(200, request("GET", "/annat").statusCode())
        assertEquals(401, request("GET", "/api/anrop").statusCode())
        assertEquals(401, request("DELETE", "/api/anrop", null, APP_HEADER, "1").statusCode())
        val list = request("GET", "/api/anrop", null, "Authorization", "Bearer 123456").body()
        assertTrue(list, "/hook?a=1" in list && "X-Test" in list && "{\\\"ok\\\":true}" in list)
        repeat(130) { request("POST", "/hook", "$it") }
        val many = request("GET", "/api/anrop", null, "Authorization", "Bearer 123456").body()
        assertEquals(100, Regex("\"id\":").findAll(many).count())
    }

    @Test fun webdavSupportsTheWholeFileCycle() {
        val root = start(ServerType.WEBDAV) { it.copy(password = "123456", allowDelete = true) }
        val auth = arrayOf("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString("mobil:123456".toByteArray()))
        fun dav(method: String, path: String, body: String? = null, vararg more: String) = request(method, path, body, *auth, *more)
        assertEquals(401, request("PROPFIND", "/").statusCode())
        assertTrue("2" in request("OPTIONS", "/").header("DAV"))
        assertEquals(201, dav("MKCOL", "/Mina%20filer").statusCode())
        assertEquals(405, dav("MKCOL", "/Mina%20filer").statusCode())
        assertEquals(201, dav("PUT", "/Mina%20filer/%C3%A5%20%26%20b.txt", "innehåll").statusCode())
        assertEquals(204, dav("PUT", "/Mina%20filer/%C3%A5%20%26%20b.txt", "nytt").statusCode())
        val list = dav("PROPFIND", "/Mina%20filer/", null, "Depth", "1")
        assertEquals(207, list.statusCode())
        assertTrue(list.body(), "å &amp; b.txt" in list.body() && "<D:getcontentlength>4<" in list.body())
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(list.body().byteInputStream())
        assertEquals(1, Regex("<D:response>").findAll(dav("PROPFIND", "/Mina%20filer/", null, "Depth", "0").body()).count())
        assertTrue(dav("LOCK", "/x.txt", "<lock/>").header("Lock-Token").startsWith("<opaquelocktoken:"))
        val target = "http://127.0.0.1:$port/kopia"
        assertEquals(201, dav("COPY", "/Mina%20filer", null, "Destination", target).statusCode())
        assertEquals("nytt", File(root, "kopia/å & b.txt").readText())
        assertEquals(412, dav("MOVE", "/Mina%20filer", null, "Destination", target, "Overwrite", "F").statusCode())
        assertEquals(204, dav("MOVE", "/Mina%20filer", null, "Destination", target).statusCode())
        assertEquals(listOf("kopia"), root.list()!!.toList())
        assertEquals(403, dav("MOVE", "/kopia", null, "Destination", "$target/inuti").statusCode())
        assertTrue(dav("MOVE", "/kopia", null, "Destination", "http://x/%2e%2e/ute").statusCode() in 400..499)
        assertEquals(204, dav("DELETE", "/kopia").statusCode())
        assertEquals(404, dav("PROPFIND", "/kopia").statusCode())
        assertEquals(403, dav("DELETE", "/").statusCode())
    }

    @Test fun webdavProtectsExistingFilesWhenDeleteIsOff() {
        val root = start(ServerType.WEBDAV)
        File(root, "a.txt").writeText("a")
        File(root, "tom.txt").writeText("")
        assertEquals(403, request("PUT", "/a.txt", "b").statusCode())
        assertEquals(403, request("DELETE", "/a.txt").statusCode())
        assertEquals(403, request("MOVE", "/a.txt", null, "Destination", "/b.txt").statusCode())
        assertEquals(204, request("PUT", "/tom.txt", "fylld").statusCode())
        assertEquals("a", File(root, "a.txt").readText())
    }

    private fun mqtt(id: String, password: String = "123456"): org.eclipse.paho.client.mqttv3.MqttClient {
        val client = org.eclipse.paho.client.mqttv3.MqttClient("tcp://127.0.0.1:$port", id, org.eclipse.paho.client.mqttv3.persist.MemoryPersistence())
        client.timeToWait = 5_000
        client.connect(org.eclipse.paho.client.mqttv3.MqttConnectOptions().apply {
            userName = "mobil"
            this.password = password.toCharArray()
            // Klientens egen räknare hinner inte alltid med, och då vägrar den skicka fast servern har svarat.
            maxInflight = 1_000
            setWill("status/$id", "borta".toByteArray(), 1, false)
        })
        return client
    }

    @Test fun mqttDeliversRetainsAndSendsWills() {
        start(ServerType.MQTT) { it.copy(password = "123456") }
        assertThrows(org.eclipse.paho.client.mqttv3.MqttException::class.java) { mqtt("fel", "fel") }
        val got = LinkedBlockingQueue<String>()
        val lamp = mqtt("lampa")
        val panel = mqtt("panel")
        for (qos in 0..2) panel.publish("hem/kök/temp", "2$qos".toByteArray(), qos, true)
        lamp.subscribe("hem/+/temp", 1) { topic, message -> got += "$topic=$message" }
        assertEquals("hem/kök/temp=22", got.poll(5, TimeUnit.SECONDS))
        lamp.subscribe("status/#", 0) { topic, message -> got += "$topic=$message" }
        panel.publish("hem/hall/temp", ByteArray(100_000) { 65 }, 1, false)
        assertEquals(100_000 + "hem/hall/temp=".length, got.poll(5, TimeUnit.SECONDS)!!.length)
        // Bryt utan att säga hej då, så att testamentet skickas.
        panel.disconnectForcibly(0, 1, false)
        assertEquals("status/panel=borta", got.poll(5, TimeUnit.SECONDS))
        lamp.disconnect()
        assertTrue(matches("#", "a/b") && matches("a/#", "a") && matches("+/b", "a/b"))
        assertFalse(matches("a/+", "a") || matches("a", "a/b") || matches("#", "\$SYS/x"))
    }

    @Test fun visitorsThroughATunnelAreLoggedWithTheirOwnAddress() {
        start(ServerType.CHAT)
        request("GET", "/", null, "X-Forwarded-For", "203.0.113.9, 10.0.0.1")
        assertEquals(setOf("Internet 203.0.113.9"), log.activity.value.clients)
    }

    // --- fynden i den andra säkerhetsgranskningen ---

    /** Ett anrop precis som det skrivs, för sådant som vanliga webbläsare aldrig skickar. */
    private fun raw(text: String, wait: Int = 2_000): String = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = wait
        val out = ByteArrayOutputStream()
        try {
            s.getOutputStream().write(text.replace("\n", "\r\n").toByteArray())
            s.getInputStream().copyTo(out)
        } catch (_: java.io.IOException) { }
        out.toString()
    }

    @Test fun adressUtanSnedstreckKommerInteForbiKoden() {
        start(ServerType.WEBHOOK) { it.copy(password = "hemlig") }
        request("POST", "/hook", "nyckel=1")
        for (method in listOf("GET", "DELETE", "HEAD", "POST")) {
            val answer = raw("$method api/anrop HTTP/1.1\nHost: x\n$APP_HEADER: 1\nConnection: close\nContent-Length: 0\n\n")
            assertFalse(answer, "200 OK" in answer.lineSequence().first() || "nyckel=1" in answer)
        }
        assertTrue("nyckel=1" in request("GET", "/api/anrop", null, "Authorization", "Bearer hemlig").body())
    }

    @Test fun inloggningenLaserBaraSmaFormular() {
        start(ServerType.FILES) { it.copy(password = "123456") }
        assertEquals(413, request("POST", "/_fickserver/login", "kod=" + "a".repeat(200_000), "Content-Type", "application/x-www-form-urlencoded").statusCode())
        assertEquals(302, request("POST", "/_fickserver/login", "kod=123456&next=%2F", "Content-Type", "application/x-www-form-urlencoded").statusCode())
    }

    @Test fun ftpBryterVidOrimligtLangaRader() {
        start(ServerType.FTP)
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5_000
            val sent = runCatching { repeat(200) { s.getOutputStream().write(ByteArray(10_000) { 'a'.code.toByte() }) } }
            val end = runCatching { while (s.getInputStream().read() >= 0) Unit }
            assertTrue("$sent $end", end.exceptionOrNull() !is java.net.SocketTimeoutException)
        }
        val ftp = FTPClient().apply { connect("127.0.0.1", port) }
        assertTrue(ftp.login("mobil", ""))
        ftp.disconnect()
    }

    @Test fun enEnhetKanInteTaAllaPlatserIFtp() {
        start(ServerType.FTP)
        val silent = List(30) { Socket("127.0.0.1", port) }
        try {
            Thread.sleep(500)
            // Minst hälften ska ha stängts, så att det finns plats kvar åt andra.
            val open = silent.map { s -> s.soTimeout = 200; runCatching { s.getInputStream().readAllBytes() }.exceptionOrNull() is java.net.SocketTimeoutException }
            assertEquals(15, open.count { it })
            // De senaste är de som lever. De äldsta kan ha blivit kvar från ett nät som försvann.
            assertTrue("$open", open.takeLast(15).all { it })
        } finally {
            silent.forEach { it.close() }
        }
    }

    @Test fun webhookSparrarStoraRubriker() {
        start(ServerType.WEBHOOK)
        val big = (1..40).joinToString("") { "X-$it: ${"b".repeat(7_000)}\n" }
        repeat(3) { raw("GET /hook$it HTTP/1.1\nHost: x\n${big}Connection: close\n\n") }
        val list = request("GET", "/api/anrop").body()
        assertTrue("/hook2" in list)
        assertTrue("${list.length}", list.length < 3 * 20_000)
    }

    @Test fun databasenHarEttTak() {
        val store = JsonStore(File(temp.root, "liten.json"), limit = 20_000)
        val value = kotlinx.serialization.json.JsonObject(mapOf("a" to kotlinx.serialization.json.JsonPrimitive("x".repeat(1_000))))
        val ids = ArrayList<String>()
        assertThrows(StoreFullException::class.java) { repeat(100) { ids += (store.put("p", null, value)["id"] as kotlinx.serialization.json.JsonPrimitive).content } }
        assertTrue("${ids.size}", ids.size in 5..10)
        // Att skriva över går, och det som tas bort ger plats, även efter en omstart.
        store.put("p", ids[0], value)
        val again = JsonStore(File(temp.root, "liten.json"), limit = 20_000)
        assertEquals(ids.size, again.count("p"))
        assertThrows(StoreFullException::class.java) { again.put("p", null, value) }
        again.remove("p", ids[1])
        again.put("p", null, value)
    }

    @Test fun mqttHallerMinnetUnderKontroll() {
        start(ServerType.MQTT) { it.copy(password = "123456") }
        val sender = mqtt("sändare")
        repeat(30) { sender.publish("stor/$it", ByteArray(1_000_000), 1, true) }
        val got = java.util.concurrent.atomic.AtomicInteger()
        val reader = mqtt("läsare")
        reader.subscribe("stor/#", 0) { _, _ -> got.incrementAndGet() }
        // 24 MB får sparas, och allt som sparades ska komma fram trots att det är mer än kön rymmer.
        for (i in 1..100) if (got.get() < 23) Thread.sleep(50)
        Thread.sleep(300)
        assertEquals(23, got.get())
        assertTrue(reader.isConnected)
        assertEquals(1, log.activity.value.lines.count { "inte plats" in it.text })
        listOf(sender, reader).forEach { runCatching { it.disconnectForcibly(100, 100) }; runCatching { it.close(true) } }
    }

    @Test fun mqttSkickarAllaSparadeIEttStortHem() {
        start(ServerType.MQTT) { it.copy(password = "123456") }
        val sender = mqtt("sändare")
        val reader = mqtt("läsare")
        repeat(3_000) { sender.publish("hem/$it", byteArrayOf(1), 0, true) }
        val small = java.util.concurrent.atomic.AtomicInteger()
        Thread.sleep(500)
        reader.subscribe("hem/#", 0) { _, _ -> small.incrementAndGet() }
        for (i in 1..100) if (small.get() < 3_000) Thread.sleep(50)
        assertEquals(3_000, small.get())
        assertTrue(reader.isConnected)
        listOf(sender, reader).forEach { runCatching { it.disconnectForcibly(100, 100) }; runCatching { it.close(true) } }
    }

    @Test fun rosterKraverEttNummerFranServern() {
        start(ServerType.POLL) { it.copy(title = "Glass?", text = "Ja\nNej") }
        val fake = "a".repeat(36)
        assertEquals(400, request("POST", "/api/vote?option=0", null, APP_HEADER, "1", "Cookie", "fickserver_rostare=$fake").statusCode())
        val real = request("GET", "/").header("Set-Cookie").substringBefore(';')
        assertEquals(200, request("POST", "/api/vote?option=0", null, APP_HEADER, "1", "Cookie", real).statusCode())
        assertTrue("\"mine\":0" in request("GET", "/api/poll", null, "Cookie", real).body().replace(" ", "") || "0" in request("GET", "/api/poll", null, "Cookie", real).body())
    }

    @Test fun utanKodDugerBaraTelefonensEgnaAdresser() {
        start(ServerType.NOTES)
        fun get(host: String) = raw("GET /api/notes HTTP/1.1\nHost: $host\nConnection: close\n\n").substringBefore('\r')
        assertTrue("403" in get("ond.example"))
        assertTrue("403" in get("ond.example:8080"))
        for (host in listOf("127.0.0.1:$port", "192.168.1.5", "fickserver.local:$port", "localhost", "[fe80::1]:$port")) assertTrue(host, "200" in get(host))
        stop()
        // Med kod skyddar den, och då får man använda vilket namn man vill.
        start(ServerType.NOTES) { it.copy(password = "123456") }
        assertTrue("200" in raw("GET /api/notes HTTP/1.1\nHost: min.example\nAuthorization: Bearer 123456\nConnection: close\n\n").substringBefore('\r'))
    }

    @Test fun skrivaOverKraverLovAvenNarFilenDykerUppUnderTiden() {
        val root = start(ServerType.FTP)
        val ftp = FTPClient().apply { connect("127.0.0.1", port); login("mobil", ""); enterLocalPassiveMode(); setFileType(FTP.BINARY_FILE_TYPE) }
        val out = ftp.storeFileStream("rapport.txt")
        out.write("mitt".toByteArray()); out.flush()
        File(root, "rapport.txt").writeText("någon annans")
        out.close()
        assertFalse(ftp.completePendingCommand())
        assertEquals("någon annans", File(root, "rapport.txt").readText())
        ftp.disconnect()
        assertEquals("Inga rester", listOf("rapport.txt"), root.list()!!.toList())
    }

    @Test fun webdavSkriverInteOverNagonAnnansFil() {
        val root = start(ServerType.WEBDAV) { it.copy(password = "123456") }
        Socket("127.0.0.1", port).use { s ->
            val code = java.util.Base64.getEncoder().encodeToString("m:123456".toByteArray())
            s.soTimeout = 5_000
            s.getOutputStream().write("PUT /rapport.txt HTTP/1.1\r\nHost: x\r\nAuthorization: Basic $code\r\nConnection: close\r\nContent-Length: 4\r\n\r\nmi".toByteArray())
            Thread.sleep(500)
            File(root, "rapport.txt").writeText("någon annans")
            s.getOutputStream().write("tt".toByteArray())
            assertFalse("HTTP/1.1 20" in runCatching { s.getInputStream().readBytes().decodeToString() }.getOrDefault(""))
        }
        assertEquals("någon annans", File(root, "rapport.txt").readText())
    }

    @Test fun gallerietLamnarBaraUtDetSomVisas() {
        val root = start(ServerType.MEDIA)
        File(root, "lon.docx").writeText("hemligt"); File(root, ".dold.jpg").writeText("x"); File(root, "bild.jpg").writeText("x")
        assertEquals(404, request("GET", "/fil/lon.docx").statusCode())
        assertEquals(404, request("GET", "/fil/.dold.jpg").statusCode())
        assertEquals(200, request("GET", "/fil/bild.jpg").statusCode())
    }

    @Test fun formularFranAnnanServerITelefonenSparasInte() {
        start(ServerType.API) { it.copy(password = "123456") }
        val login = request("POST", "/_fickserver/login", "kod=123456&next=%2F", "Content-Type", "application/x-www-form-urlencoded")
        val cookie = login.header("Set-Cookie").substringBefore(';')
        fun post(vararg headers: String) = request("POST", "/data/p", "{\"a\":1}", *headers).statusCode()
        assertEquals(403, post("Cookie", cookie, "Origin", "http://127.0.0.1:8080"))
        assertEquals(201, post("Cookie", cookie, "Origin", "http://127.0.0.1:$port"))
        assertEquals(201, post("Authorization", "Bearer 123456", "Origin", "https://min-app.example"))
    }

    @Test fun enSomGissarStangerInteUteAndra() {
        start(ServerType.API) { it.copy(password = "ett-langt-ord") }
        fun ask(code: String, from: String) = request("GET", "/data", null, "Authorization", "Bearer $code", "X-Forwarded-For", from).statusCode()
        repeat(8) { ask("fel$it", "203.0.113.1") }
        assertEquals("Den som gissar är spärrad", 401, ask("ett-langt-ord", "203.0.113.1"))
        assertEquals("Andra kommer in", 200, ask("ett-langt-ord", "203.0.113.2"))
        // Byter någon adress hela tiden tar det gemensamma taket vid, även om andra lyckas emellanåt.
        repeat(110) { ask("fel$it", "198.51.100.$it"); if (it % 50 == 0) ask("ett-langt-ord", "203.0.113.2") }
        assertEquals(401, ask("ett-langt-ord", "203.0.113.3"))
    }

    @Test fun ipv6SlappsBaraInFranDetEgnaNatverket() {
        val own = listOf(java.net.InetAddress.getByName("2001:db8:1:2:aaaa::1").address)
        fun outsider(text: String) = HomeNetwork.isOutsider(java.net.InetAddress.getByName(text)) { own }
        for (home in listOf("192.168.1.5", "::1", "fe80::1", "fd7a:115c:a1e0::1", "2001:db8:1:2:bbbb::7")) assertFalse(home, outsider(home))
        for (away in listOf("2001:db8:1:3::1", "2a00:1450::5")) assertTrue(away, outsider(away))
        assertTrue(HomeNetwork.isOutsider("2a00:1450:0:0:0:0:0:5"))
        assertFalse(HomeNetwork.isOutsider("fe80:0:0:0:0:0:0:1%wlan0"))

        // Den som byter adress inom nätverket stoppas ändå till slut.
        val guard = LoginGuard { 0 }
        repeat(5) { guard.failed(guardKey("fe80:0:0:0:0:0:0:1")) }
        assertTrue(guard.blocked(guardKey("fe80:0:0:0:0:0:0:1")))
        assertFalse(guard.blocked(guardKey("fe80:0:0:0:0:0:0:2")))
        repeat(100) { guard.failed(guardKey("fe80:0:0:0:0:0:1:$it")) }
        assertTrue(guard.blocked(guardKey("fe80:0:0:0:0:0:0:2")))
    }

    // --- delningslänkar och textfiler ---

    @Test fun lankGerBaraDetSomDelades() {
        val root = start(ServerType.FILES) { it.copy(password = "123456") }
        File(root, "Resor").mkdir()
        File(root, "Resor/å & b.txt").writeText("hej"); File(root, "Resor/annan.txt").writeText("hemligt"); File(root, "topp.txt").writeText("hemligt")
        val code = arrayOf("Authorization", "Bearer 123456", APP_HEADER, "1")
        fun link(path: String, hours: Int = 1) = request("POST", "/api/link?path=${java.net.URLEncoder.encode(path, "UTF-8")}&hours=$hours", null, *code)
        assertEquals(401, request("POST", "/api/link?path=topp.txt&hours=1", null, APP_HEADER, "1").statusCode())
        val file = link("Resor/å & b.txt").body()
        val page = request("GET", file)
        assertEquals(200, page.statusCode())
        assertTrue("å &amp; b.txt" in page.body() && "3 byte" in page.body())
        assertEquals("hej", request("GET", "$file?ladda=1").body())
        val token = file.split('/')[2]
        for (other in listOf("/lank/$token/topp.txt", "/lank/$token/Resor", "/lank/$token/Resor/annan.txt", "/lank/$token/", "/lank/x/topp.txt", "/lank/99999999-abc/topp.txt")) {
            val answer = request("GET", "$other?ladda=1")
            assertTrue(other, answer.statusCode() in setOf(401, 404) && "hemligt" !in answer.body())
        }
        assertEquals(400, request("GET", "/lank/$token/Resor/../topp.txt?ladda=1").statusCode())
        assertEquals("Länken öppnar inget annat", 401, request("GET", "/api/list?path=").statusCode())
        assertEquals(401, request("DELETE", file).statusCode())

        val names = ArrayList<String>()
        val folder = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port${link("Resor").body()}?ladda=1")).build(), HttpResponse.BodyHandlers.ofInputStream())
        ZipInputStream(folder.body()).use { zip -> while (true) names += (zip.nextEntry ?: break).name }
        assertEquals(setOf("annan.txt", "å & b.txt"), names.toSet())
        assertEquals(404, link("finns-inte").statusCode())
        assertEquals(400, link("topp.txt", 100_000).statusCode())
        stop()
        // Byts koden slutar länken att gälla.
        start(ServerType.FILES) { it.copy(password = "654321") }
        assertEquals(404, request("GET", "$file?ladda=1").statusCode())
    }

    @Test fun lankGarUt() {
        var now = 1_000_000_000L
        val links = SharedLinks(ServerEnv(ServerType.FILES, ServerConfig(1, password = "x"), log, "s")) { now }
        val token = links.create("a/b", 1).split('/')[2]
        assertTrue(links.isValid(token, "a/b"))
        val until = token.substringBefore('-').toLong()
        assertFalse("Tiden går inte att ändra", links.isValid("${until + 1}-${token.substringAfter('-')}", "a/b"))
        now += 61 * 60_000
        assertFalse(links.isValid(token, "a/b"))
    }

    @Test fun textfilerKanAndrasUtanAttSkrivaOverAndra() {
        val root = start(ServerType.FILES) { it.copy(allowDelete = true) }
        val file = File(root, "lista.txt").apply { writeText("ett") }
        fun save(text: String, modified: Long, path: String = "lista.txt") = request("PUT", "/api/text?path=$path&modified=$modified", text, APP_HEADER, "1")
        val opened = file.lastModified()
        assertEquals(200, save("två", opened).statusCode())
        assertEquals("två", file.readText())
        file.setLastModified(opened + 5_000)
        assertEquals(409, save("tre", opened).statusCode())
        assertEquals("två", file.readText())
        assertEquals(404, save("x", 0, "finns-inte.txt").statusCode())
        // Nätet bryts mitt i. Den gamla texten ska vara kvar.
        for (finish in listOf(true, false)) Socket("127.0.0.1", port).use { c ->
            c.getOutputStream().write("PUT /api/text?path=lista.txt&modified=${file.lastModified()} HTTP/1.1\r\nHost: x\r\n$APP_HEADER: 1\r\nContent-Length: 5000\r\n\r\nbara b".toByteArray())
            Thread.sleep(200)
            if (finish) { c.shutdownOutput(); c.soTimeout = 2_000; runCatching { c.getInputStream().read() } }
        }
        Thread.sleep(300)
        assertEquals("två", file.readText())
        assertEquals(413, save("x".repeat(1_100_000), file.lastModified()).statusCode())
        assertEquals(403, request("PUT", "/api/text?path=lista.txt&modified=1", "x").statusCode())
        stop()
        start(ServerType.FILES)
        assertEquals(403, save("tre", file.lastModified()).statusCode())
    }

    @Test fun notiserBerattarBaraDetSomArNytt() {
        val log = ActivityLog()
        fun news(change: () -> Unit): String? { val before = log.activity.value; change(); return app.fickserver.service.newsIn(before, log.activity.value) }
        assertEquals("Ny besökare: 192.168.1.5", news { log.seen("192.168.1.5") })
        assertNull(news { log.seen("192.168.1.5") })
        assertEquals("192.168.1.5 laddade upp cv.pdf", news { log.add("192.168.1.5", "laddade upp cv.pdf") })
        assertNull("Telefonens egna besök", news { log.add("127.0.0.1", "öppnade a.txt") })
        assertEquals("Internet 203.0.113.1 öppnade a.txt", news { log.add("Internet 203.0.113.1", "öppnade a.txt") })
        assertEquals("Servern stängdes av", news { log.note("stängdes av") })
        val before = log.activity.value
        log.add("127.0.0.1", "laddade upp b.txt")
        assertEquals("Någon laddade upp b.txt", app.fickserver.service.newsIn(before, log.activity.value, public = true))
    }

    @Test fun sokningenMinnsMenSerAndringar() {
        val root = start(ServerType.FILES) { it.copy(allowDelete = true) }
        File(root, "Resor/Rom").mkdirs(); File(root, "Resor/Rom/karta rom.pdf").writeText("x")
        fun search(q: String, path: String = "") = Regex("\"name\":\"([^\"]+)").findAll(request("GET", "/api/search?path=$path&q=$q").body()).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("Rom", "karta rom.pdf"), search("rom"))
        assertEquals(setOf("karta rom.pdf"), search("rom%20kar"))
        assertEquals(setOf("karta rom.pdf"), search("kar", "Resor/Rom"))
        // Det besökaren själv ändrar ska synas direkt.
        request("PUT", "/api/upload?path=Resor&name=romantik.txt", "x", APP_HEADER, "1")
        assertEquals(setOf("Rom", "karta rom.pdf", "romantik.txt"), search("rom"))
        request("POST", "/api/delete?path=Resor/romantik.txt", null, APP_HEADER, "1")
        assertEquals(setOf("Rom", "karta rom.pdf"), search("rom"))

        var reads = 0
        var now = 0L
        val counting = object : Storage by FileStorage(root) { override fun list(path: String) = FileStorage(root).list(path).also { reads++ } }
        val index = Search(counting, { true }) { now }
        repeat(5) { assertEquals(2, index.find("", listOf("rom")).found.size) }
        assertEquals(3, reads)
        File(root, "rom igen.txt").writeText("x")
        now += 10_001
        assertEquals("Ändringar utifrån syns efter en stund", 3, index.find("", listOf("rom")).found.size)
    }

    @Test fun fjarrkontrollenGorSomManSager() {
        val did = ArrayList<String>()
        val phone = object : PhoneActions {
            override val hasTorch = true
            override var torchOn = false
            override fun ring() = did.add("ring")
            override fun silence() { did += "tyst" }
            override fun torch(on: Boolean): Boolean { torchOn = on; return did.add("lampa $on") }
            override fun say(text: String) = text != "trasig" && did.add("sag $text")
            override fun close() = Unit
        }
        fun open(actions: PhoneActions?, code: String? = "123456") {
            stop()
            port = ServerSocket(0).use { it.localPort }
            running = startServer(ServerEnv(ServerType.STATUS, ServerConfig(port, password = code), log, "h", actions = actions))
        }
        val code = arrayOf("Authorization", "Bearer 123456")
        open(null)
        assertEquals("Avstängd från början", 403, request("POST", "/api/ring", null, *code).statusCode())
        assertFalse("fjarrkontroll" in request("GET", "/api/status", null, *code).body())
        open(phone)
        assertEquals(401, request("POST", "/api/ring", null, APP_HEADER, "1").statusCode())
        assertTrue("\"ficklampa\":false" in request("GET", "/api/status", null, *code).body())
        for (what in listOf("ring", "ficklampa?pa=1", "ficklampa", "sag?text=Hej%20d%C3%A4r", "tyst")) assertEquals(what, 200, request("POST", "/api/$what", null, *code).statusCode())
        assertEquals(200, request("POST", "/api/sag", "Maten är klar", *code).statusCode())
        assertEquals(409, request("POST", "/api/sag?text=trasig", null, *code).statusCode())
        assertEquals(404, request("POST", "/api/annat", null, *code).statusCode())
        assertEquals(listOf("ring", "lampa true", "lampa false", "sag Hej där", "tyst", "sag Maten är klar"), did)
        // Utan kod får en främmande webbsida ändå inte styra telefonen.
        open(phone, code = null)
        assertEquals(403, request("POST", "/api/ring").statusCode())
        assertEquals(403, request("POST", "/api/ring", null, "Authorization", "Basic eDp5").statusCode())
        assertEquals(200, request("POST", "/api/ring", null, APP_HEADER, "1").statusCode())
    }

    @Test fun mqttGerAldrigGammaltEfterNytt() {
        start(ServerType.MQTT) { it.copy(password = "123456") }
        val sender = mqtt("sändare")
        repeat(12) { sender.publish("hem/$it", ByteArray(700_000), 1, true) }
        val last = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val reader = mqtt("läsare")
        val subscribed = Thread { reader.subscribe("hem/#", 0) { topic, m -> Thread.sleep(40); last[topic] = m.payload.size } }.apply { start() }
        Thread.sleep(150)
        repeat(12) { sender.publish("hem/$it", byteArrayOf(1), 1, true) }
        subscribed.join(20_000)
        for (i in 1..200) if (last.size < 12 || last.values.any { it != 1 }) Thread.sleep(50)
        assertEquals(List(12) { 1 }, last.values.toList())
        listOf(sender, reader).forEach { runCatching { it.disconnectForcibly(100, 100) }; runCatching { it.close(true) } }
    }

    @Test fun databasenVagerSmaTalRatt() {
        val numbers = kotlinx.serialization.json.JsonArray(List(1_000) { kotlinx.serialization.json.JsonPrimitive(1) })
        assertTrue("Tusen tal är inte två kilobyte i minnet", weightOf(numbers) > 50_000)
    }

    @Test fun gammalRostGallerEfterUppdateringen() {
        val old = "0b8f4c1e-1111-4222-8333-444455556666"
        val poll = Poll("Glass?", "Ja\nNej", JsonStore(File(temp.root, "roster.json")))
        poll.vote(old, 1)
        start(ServerType.POLL) { it.copy(title = "Glass?", text = "Ja\nNej") }
        fun vote(id: String) = request("POST", "/api/vote?option=0", null, APP_HEADER, "1", "Cookie", "fickserver_rostare=$id").statusCode()
        assertEquals(400, vote(old.reversed()))
        assertEquals("Får ändra sin röst men inte rösta igen", 200, vote(old))
        assertTrue(request("GET", "/api/poll").body().replace(" ", "").contains("\"votes\":[1,0]"))
    }

    @Test fun papperskorgenGerTillbaka() {
        val root = start(ServerType.FILES) { it.copy(allowDelete = true) }
        File(root, "Resor/2024").mkdirs()
        val file = File(root, "Resor/2024/kvitto.txt").apply { writeText("först") }
        fun post(path: String) = request("POST", path, null, APP_HEADER, "1")
        assertFalse("\"trash\":true" in request("GET", "/api/list").body())
        val id = post("/api/delete?path=Resor/2024/kvitto.txt").body()
        assertFalse(file.exists())
        assertTrue("\"trash\":true" in request("GET", "/api/list").body())
        assertFalse("papperskorg" in request("GET", "/api/list").body())
        assertTrue("\"path\":\"Resor/2024/kvitto.txt\"" in request("GET", "/api/trash").body())
        // Den gamla filen går inte att hämta förbi papperskorgen.
        for (path in listOf("/fil/.papperskorg/$id/Resor/2024/kvitto.txt", "/api/list?path=.PAPPERSKORG", "/zip?path=.papperskorg")) assertTrue(path, request("GET", path).statusCode() in 400..404)
        assertEquals(403, request("POST", "/api/trash/restore?id=$id").statusCode())
        for (wrong in listOf("", "..", "../..", "1234567890123", "$id/..")) assertEquals(wrong, 409, post("/api/trash/restore?id=$wrong").statusCode())

        // Mappen har hunnit försvinna, och kommer tillbaka tillsammans med filen.
        post("/api/delete?path=Resor")
        assertEquals(200, post("/api/trash/restore?id=$id").statusCode())
        assertEquals("först", file.readText())
        // En ny fil med samma namn skrivs aldrig över.
        val again = post("/api/delete?path=Resor/2024/kvitto.txt").body()
        file.writeText("nytt")
        post("/api/trash/restore?id=$again")
        assertEquals("nytt", file.readText())
        assertEquals("först", File(root, "Resor/2024/kvitto (1).txt").readText())
        post("/api/trash/empty")
        assertFalse(File(root, ".papperskorg").exists())
        assertEquals(404, post("/api/delete?path=finns-inte").statusCode())
        assertEquals(200, post("/api/delete?forever=1&path=Resor").statusCode())
        assertEquals(listOf<String>(), root.list()!!.toList())
    }

    @Test fun papperskorgenGarInteAttForstora() {
        val root = start(ServerType.FILES) { it.copy(allowDelete = true) }
        fun post(path: String) = request("POST", path, null, APP_HEADER, "1")
        for (name in listOf("a.txt", "b.txt")) File(root, name).writeText(name)
        File(root, "Bilder").mkdir()
        // Ingen får lägga något eget där, varken genom att ladda upp, skapa, flytta eller byta namn.
        for (name in listOf(".papperskorg", ".PAPPERSKORG", ".papperskorg%E2%80%8B")) {
            assertEquals(name, 400, request("PUT", "/api/upload?path=&name=$name", "x", APP_HEADER, "1").statusCode())
            assertEquals(name, 400, post("/api/mkdir?path=&name=$name").statusCode())
            assertEquals(name, 400, post("/api/move?path=Bilder&name=$name").statusCode())
            assertTrue(name, post("/api/move?path=a.txt&to=$name/1234567890123").statusCode() in 400..404)
        }
        // En dator kan lämna egna filer i mappen. De får inte förväxlas med det som togs bort.
        val id = post("/api/delete?path=a.txt").body()
        File(root, ".papperskorg/$id/.DS_Store").writeText("skräp")
        assertEquals(200, post("/api/trash/restore?id=$id").statusCode())
        assertEquals("a.txt", File(root, "a.txt").readText())
        // Tömningen rör bara det som papperskorgen själv har lagt dit.
        File(root, ".papperskorg/eget.txt").writeText("spara")
        post("/api/delete?path=b.txt")
        post("/api/trash/empty")
        assertEquals(listOf("eget.txt"), File(root, ".papperskorg").list()!!.toList())
    }

    @Test fun samtidigaAndringarTapparIngetIPapperskorgen() {
        val root = temp.newFolder()
        // Två servrar kan dela på mappen, precis som fildelningen och nätverksenheten gör.
        val trashes = List(4) { Trash(FileStorage(root)) }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        repeat(400) { File(root, "f$it").writeText("$it") }
        val done = List(400) { i -> pool.submit { trashes[i % 4].let { it.restore(it.put("f$i")) } } }
        val moves = List(400) { i -> pool.submit { runCatching { FileStorage(root).rename("f$i", "f${(i + 1) % 400}") } } }
        (done + moves).forEach { runCatching { it.get() } }
        pool.shutdown()
        val left = root.walk().filter { it.isFile && it.name != "$" && !it.name.endsWith(".txt") }.map { it.readText() }.toSet()
        assertEquals(400, left.size)
    }

    @Test fun papperskorgenTomsEfterTvaVeckor() {
        val root = temp.newFolder()
        var now = 1_800_000_000_000
        val trash = Trash(FileStorage(root)) { now }
        File(root, "a").writeText("a"); File(root, "b").writeText("b"); File(root, "c").writeText("c")
        trash.put("a")
        now += 8 * 24 * 3600_000L
        val b = trash.put("b")
        assertEquals(listOf("b", "a"), trash.list().items.map { it.path })
        now += 7 * 24 * 3600_000L
        trash.put("c")
        assertEquals(listOf("c", "b"), trash.list().items.map { it.path })
        trash.restore(b)
        assertEquals("b", File(root, "b").readText())
    }

    @Test fun mqttGlommerVardenSomInteFarPlats() {
        start(ServerType.MQTT) { it.copy(password = "123456") }
        val sender = mqtt("sändare")
        sender.publish("lampa", "AV".toByteArray(), 1, true)
        repeat(30) { sender.publish("full/$it", ByteArray(1_000_000), 1, true) }
        sender.publish("lampa", ByteArray(1_000_000), 1, true)
        val got = LinkedBlockingQueue<Int>()
        val reader = mqtt("läsare")
        reader.subscribe("lampa", 0) { _, m -> got += m.payload.size }
        // Hellre inget än det gamla.
        assertEquals(null, got.poll(700, TimeUnit.MILLISECONDS))
        listOf(sender, reader).forEach { runCatching { it.disconnectForcibly(100, 100) }; runCatching { it.close(true) } }
    }
}
