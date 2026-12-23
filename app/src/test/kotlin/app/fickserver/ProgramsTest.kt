package app.fickserver

import app.fickserver.engine.ActivityLog
import app.fickserver.programs.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

class ProgramsTest {
    @get:Rule val temp = TemporaryFolder()
    private val cleanup = ArrayList<() -> Unit>()

    @After fun stop() = cleanup.forEach { it() }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    // --- docker run ---

    @Test fun avbildens_namn() {
        assertEquals(ImageName("registry-1.docker.io", "library/nginx", "latest"), ImageName.parse("nginx"))
        assertEquals(ImageName("registry-1.docker.io", "gitea/gitea", "1.24"), ImageName.parse("gitea/gitea:1.24"))
        assertEquals(ImageName("ghcr.io", "a/b/c", "v1"), ImageName.parse("ghcr.io/a/b/c:v1"))
        assertEquals(ImageName("127.0.0.1:5000", "x", "latest"), ImageName.parse("127.0.0.1:5000/x"))
        val digest = "sha256:" + "a".repeat(64)
        assertEquals(ImageName("registry-1.docker.io", "library/redis", digest), ImageName.parse("docker.io/redis:7@$digest"))
        listOf("", "Nginx", "a b", "a/../b", "x:", "-x", "nginx:a/b").forEach { assertNull(it, ImageName.parse(it)) }
    }

    @Test fun docker_run_fran_en_guide() {
        val run = parseRunCommand(
            """
            sudo docker run -d \
              --name=min-server --restart unless-stopped \
              -p 127.0.0.1:8080:80/tcp -p443:443 \
              -e "HEJ=två ord" --env TOM= \
              -v ./data:/data:ro -v /var/run/docker.sock:/var/run/docker.sock \
              --mount type=bind,source=/a,target=/b --privileged \
              nginx:alpine nginx -g 'daemon off;'
            """.trimIndent(),
        )
        assertEquals("nginx:alpine", run.image)
        assertEquals("min-server", run.name)
        assertEquals(80, run.innerPort)
        assertEquals(8080, run.port)
        assertEquals(listOf("nginx", "-g", "daemon off;"), run.command)
        assertEquals(mapOf("HEJ" to "två ord", "TOM" to ""), run.env)
        assertEquals(listOf("/data", "/b"), run.data)
        assertEquals(listOf("--privileged", "-p 443"), run.ignored)
    }

    @Test fun docker_run_som_inte_gar() {
        assertEquals("redis", parseRunCommand("redis").image)
        listOf("", "docker ps", "docker compose up", "docker run -p", "docker run --hittepa x nginx", "docker run 'nginx").forEach {
            try { parseRunCommand(it); fail(it) } catch (e: BadCommandException) { assertTrue(e.message!!.isNotBlank()) }
        }
    }

    // --- lager ---

    private class Tar {
        private val out = ByteArrayOutputStream()
        fun add(name: String, type: Char = '0', content: ByteArray = ByteArray(0), link: String = "", mode: Int = 420): Tar {
            val h = ByteArray(512)
            fun put(at: Int, text: String) = text.toByteArray().copyInto(h, at)
            put(0, name.take(100)); put(100, "%07o".format(mode)); put(124, "%011o".format(content.size)); put(156, type.toString()); put(157, link)
            put(257, "ustar"); put(263, "00")
            out.write(h); out.write(content); out.write(ByteArray((512 - content.size % 512) % 512))
            return this
        }
        fun pax(vararg values: Pair<String, String>): Tar {
            val body = values.joinToString("") { (k, v) ->
                val rest = " $k=$v\n".toByteArray().size
                var n = rest + 1
                while (n != rest + n.toString().length) n = rest + n.toString().length
                "$n $k=$v\n"
            }
            return add("pax", 'x', body.toByteArray())
        }
        fun bytes() = out.toByteArray() + ByteArray(1024)
    }

    private fun File.unpack(tar: Tar) = LayerUnpacker(this).unpack(tar.bytes().inputStream())

    @Test fun lager_laggs_ovanpa_varandra() {
        val root = temp.newFolder("r")
        val long = "mapp/" + "x".repeat(150)
        root.unpack(
            Tar().add("./usr/", '5', mode = 365).add("usr/lib/", '5').add("lib", '2', link = "usr/lib").add("usr/lib/a.so", content = "a".toByteArray(), mode = 493)
                .add("hard", '1', link = "usr/lib/a.so").add("bort", content = "x".toByteArray()).add("mapp/gammal", content = "x".toByteArray())
                .pax("path" to long, "mtime" to "1.5").add("kort", content = "lång".toByteArray()).add("dev/null", '3'),
        )
        assertEquals("a", File(root, "hard").readText())
        assertTrue(File(root, "usr/lib/a.so").canExecute())
        assertEquals("lång", File(root, long).readText())
        assertFalse(File(root, "dev/null").exists())
        root.unpack(
            // /lib är en länk, så b.so hamnar i /usr/lib. Mappen lib/ i arkivet får inte ersätta länken.
            Tar().add("lib/", '5').add("lib/b.so", content = "b".toByteArray()).add(".wh.bort").add("mapp/ny", content = "n".toByteArray()).add("mapp/.wh..wh..opq"),
        )
        assertTrue(Files.isSymbolicLink(File(root, "lib").toPath()))
        assertEquals("b", File(root, "usr/lib/b.so").readText())
        assertFalse(File(root, "bort").exists())
        assertEquals(listOf("ny"), File(root, "mapp").list()!!.toList())
    }

    @Test fun ett_elakt_lager_kommer_inte_ut() {
        val outside = temp.newFolder("utanfor").also { File(it, "viktig").writeText("orörd") }
        val root = temp.newFolder("rot")
        root.unpack(
            Tar().add("../../flykt", content = "1".toByteArray()).add("ut", '2', link = outside.path).add("ut/viktig", content = "2".toByteArray())
                .add("upp", '2', link = "../../..").add("upp/fil", content = "3".toByteArray()).add("h", '1', link = "../utanfor/viktig")
                .add("ut/.wh.viktig").add("..", '5').add("cirkel", '2', link = "cirkel"),
        )
        assertEquals("orörd", File(outside, "viktig").readText())
        assertEquals(setOf("utanfor", "rot"), temp.root.list()!!.toSet())
        assertEquals("1", File(root, "flykt").readText())
        assertEquals("3", File(root, "fil").readText())
        // Borttagning följer inte heller länkar ut.
        deleteTree(root.toPath())
        assertEquals("orörd", File(outside, "viktig").readText())
    }

    @Test fun avklippt_arkiv_ger_fel() {
        val bytes = Tar().add("a", content = ByteArray(5000)).bytes()
        assertThrows(IOException::class.java) { LayerUnpacker(temp.newFolder()).unpack(bytes.copyOf(2000).inputStream()) }
    }

    // --- register ---

    private fun ByteArray.sha() = "sha256:" + MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }

    @Test fun hamtar_ratt_avbild_med_biljett() {
        val layer = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(Tar().add("hej", content = "hej".toByteArray()).bytes()) } }.toByteArray()
        val config = """{"architecture":"arm64","config":{"Cmd":["/hej"],"Env":["A=b=c"],"User":"1000","WorkingDir":"/w","Volumes":{"/d":{}},"ExposedPorts":{"53/udp":{},"80/tcp":{}}}}""".toByteArray()
        val manifest = """{"config":{"digest":"${config.sha()}"},"layers":[{"mediaType":"x.tar.gzip","digest":"${layer.sha()}","size":${layer.size}}]}""".toByteArray()
        val index = """{"manifests":[{"digest":"sha256:0","platform":{"os":"linux","architecture":"amd64"}},{"digest":"${manifest.sha()}","platform":{"os":"linux","architecture":"arm64","variant":"v8"}}]}"""
        val blobs = mapOf(config.sha() to config, layer.sha() to layer).toMutableMap()
        val http = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = http.address.port
        val leaked = ArrayList<String>()
        http.createContext("/") { x ->
            val path = x.requestURI.path
            fun send(code: Int, body: ByteArray) { x.sendResponseHeaders(code, if (body.isEmpty()) -1 else body.size.toLong()); x.responseBody.use { it.write(body) } }
            when {
                path == "/token" -> send(200, """{"token":"biljett"}""".toByteArray())
                path.startsWith("/lager/") -> { x.requestHeaders.getFirst("Authorization")?.let { leaked += it }; send(200, blobs.getValue(path.removePrefix("/lager/"))) }
                x.requestHeaders.getFirst("Authorization") != "Bearer biljett" -> {
                    x.responseHeaders.add("WWW-Authenticate", """Bearer realm="http://127.0.0.1:$port/token",service="s""""); send(401, ByteArray(0))
                }
                path == "/v2/a/b/manifests/1" -> send(200, index.toByteArray())
                path == "/v2/a/b/manifests/${manifest.sha()}" -> send(200, manifest)
                path.startsWith("/v2/a/b/blobs/") -> { x.responseHeaders.add("Location", "http://localhost:$port/lager/" + path.substringAfterLast('/')); send(307, ByteArray(0)) }
                else -> send(404, ByteArray(0))
            }
        }
        http.start(); cleanup += { http.stop(0) }
        val name = ImageName.parse("127.0.0.1:$port/a/b:1")!!
        val registry = Registry(name, "arm64")
        val image = registry.image()
        assertEquals(ImageConfig(listOf("/hej"), emptyList(), mapOf("A" to "b=c"), "/w", "1000", listOf("/d"), listOf(80)), image.config)
        val root = temp.newFolder()
        var read = 0L
        registry.unpack(image.layers[0], root) { read = it }
        assertEquals("hej", File(root, "hej").readText())
        assertEquals(layer.size.toLong(), read)
        assertEquals("Biljetten får inte följa med till en annan server", emptyList<String>(), leaked)
        assertThrows(WrongProcessorException::class.java) { Registry(name, "arm").image() }
        assertThrows(NoSuchImageException::class.java) { Registry(name.copy(reference = "2"), "arm64").image() }
        // Ett utbytt lager ska upptäckas.
        blobs[layer.sha()] = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(Tar().add("elak").bytes()) } }.toByteArray()
        assertThrows(IOException::class.java) { registry.unpack(image.layers[0], temp.newFolder()) {} }
    }

    /** Mot riktiga Docker Hub. Körs bara när FICKSERVER_ONLINE är satt. */
    @Test fun recepten_finns_pa_docker_hub() {
        assumeTrue(System.getenv("FICKSERVER_ONLINE") != null)
        recipes.distinctBy { it.image }.forEach { recipe ->
            for (arch in listOf("arm64", "amd64", "arm")) {
                val text = try {
                    val image = Registry(ImageName.parse(recipe.image)!!, arch).image()
                    "${image.size / 1_000_000} MB ${image.config}"
                } catch (e: IOException) { e.toString() }
                println("RECEPT ${recipe.id} $arch $text")
            }
        }
        val root = temp.newFolder()
        val registry = Registry(ImageName.parse("alpine:3.22")!!, "arm64")
        registry.image().layers.forEach { registry.unpack(it, root) {} }
        assertTrue(File(root, "bin/busybox").canExecute())
    }

    // --- grinden ---

    private class Seen(val head: String)

    /** Ett program som svarar med det anrop det fick. */
    private fun program(seen: MutableList<Seen>): Int {
        val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")); cleanup += { server.close() }
        thread(isDaemon = true) {
            while (true) {
                val s = try { server.accept() } catch (_: IOException) { break }
                thread(isDaemon = true) {
                    val input = s.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) break; head.append(b.toChar()) }
                    seen += Seen(head.toString())
                    if ("Upgrade: websocket" in head) {
                        s.getOutputStream().write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".toByteArray())
                        while (true) { val b = input.read(); if (b < 0) break; s.getOutputStream().write(b) }
                    } else {
                        val length = Regex("Content-Length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                        val body = String(input.readNBytes(length))
                        s.getOutputStream().write("HTTP/1.1 200 OK\r\nConnection: keep-alive\r\nContent-Length: ${body.length + 3}\r\n\r\nok:$body".toByteArray())
                        // Stänger inte förrän den andra sidan gör det, för att avslöja anrop som smiter med.
                        while (true) { val b = input.read(); if (b < 0) break; seen += Seen("SMET $b") }
                    }
                    s.close()
                }
            }
        }
        return server.localPort
    }

    private fun gate(inner: Int, password: String? = "hemlig-kod", hidesOrigin: Boolean = false): Int {
        val port = freePort()
        val gate = Gate("p1", port, inner, password, "s", ActivityLog(), hidesOrigin)
        gate.start(); cleanup += { gate.close() }
        return port
    }

    private fun raw(port: Int, request: String, wait: Int = 1500): String = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = wait
        s.getOutputStream().write(request.replace("\n", "\r\n").toByteArray())
        val out = ByteArrayOutputStream()
        try { s.getInputStream().copyTo(out) } catch (_: java.net.SocketTimeoutException) { }
        out.toString()
    }

    private fun basic(code: String) = "Basic " + Base64.getEncoder().encodeToString("mobil:$code".toByteArray())

    @Test fun grinden_kraver_kod() {
        val seen = java.util.Collections.synchronizedList(ArrayList<Seen>())
        val port = gate(program(seen))
        assertTrue(raw(port, "GET / HTTP/1.1\nHost: x\n\n").startsWith("HTTP/1.1 401"))
        val page = raw(port, "GET /a?b=1 HTTP/1.1\nHost: x\nAccept: text/html\n\n")
        assertTrue(page.contains("Skriv koden") && page.contains("""value="/a?b=1""""))
        assertTrue(raw(port, "GET /_fickserver/style.css HTTP/1.1\nHost: x\n\n").contains("--lit"))
        assertTrue(raw(port, "GET /_fickserver/login.html HTTP/1.1\nHost: x\n\n").startsWith("HTTP/1.1 404"))
        assertEquals("Inget ska ha nått programmet", 0, seen.size)

        fun login(code: String, next: String = "/a") = "kod=$code&next=$next".let { raw(port, "POST /_fickserver/login HTTP/1.1\nHost: x\nContent-Length: ${it.length}\nAccept: text/html\n\n$it") }
        assertTrue(login("fel").contains("stämmer inte"))
        val ok = login("hemlig-kod")
        assertTrue(ok.contains("Location: /a\r\n"))
        assertTrue(login("hemlig-kod", "//ond.se").contains("Location: /\r\n"))
        assertTrue(login("hemlig-kod", "/a%0d%0aSet-Cookie:x").contains("Location: /\r\n"))
        val cookie = Regex("Set-Cookie: ([^;]+)").find(ok)!!.groupValues[1]
        val answer = raw(port, "POST /x HTTP/1.1\nHost: x\nCookie: egen=1; $cookie\nConnection: keep-alive\nContent-Length: 3\n\nabcGET /smet HTTP/1.1\n\n")
        assertTrue(answer, answer.endsWith("ok:abc") && answer.contains("Connection: close"))
        assertEquals("Bara ett anrop per anslutning", 1, seen.size)
        assertTrue(seen[0].head.contains("Cookie: egen=1\r\n") && "fickserver" !in seen[0].head && "Connection: close" in seen[0].head)

        assertTrue(raw(port, "GET / HTTP/1.1\nHost: x\nAuthorization: ${basic("hemlig-kod")}\n\n").contains("ok:"))
        assertFalse(seen[1].head.contains("Authorization"))
    }

    @Test fun grinden_stoppar_gissningar_och_smuggling() {
        val seen = java.util.Collections.synchronizedList(ArrayList<Seen>())
        val port = gate(program(seen))
        fun ask(code: String, from: String) = raw(port, "GET / HTTP/1.1\nHost: x\nX-Forwarded-For: $from\nAuthorization: ${basic(code)}\n\n")
        repeat(6) { ask("fel$it", "203.0.113.1") }
        assertTrue(ask("hemlig-kod", "203.0.113.1").startsWith("HTTP/1.1 401"))
        assertEquals(0, seen.size)
        assertTrue("Andra ska inte stängas ute", ask("hemlig-kod", "203.0.113.2").contains("ok:"))
        seen.clear()
        val open = gate(program(seen), password = null)
        listOf(
            "Content-Length: 3\nContent-Length: 5", "Content-Length: 3\nTransfer-Encoding: chunked", "Transfer-Encoding: xchunked", "Content-Length : 3", "Content-Length: -1",
        ).forEach { assertEquals(it, "", raw(open, "POST / HTTP/1.1\nHost: x\n$it\n\nabc", 500)) }
        assertEquals(0, seen.size)
    }

    @Test fun grinden_slapper_fram_websocket() {
        val port = gate(program(java.util.Collections.synchronizedList(ArrayList())))
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 3000
            s.getOutputStream().write("GET /ws HTTP/1.1\r\nHost: x\r\nAuthorization: ${basic("hemlig-kod")}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".toByteArray())
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(s.getInputStream().read().toChar())
            assertTrue(head.startsWith("HTTP/1.1 101") && "Connection: Upgrade" in head)
            repeat(3) { i -> s.getOutputStream().write('a'.code + i); assertEquals('a'.code + i, s.getInputStream().read()) }
        }
    }

    @Test fun grinden_stoppar_frammande_webbsidor() {
        val seen = java.util.Collections.synchronizedList(ArrayList<Seen>())
        val open = gate(program(seen), password = null)
        val socket = "GET /ws HTTP/1.1\nHost: 192.168.1.5:9001\nUpgrade: websocket\nConnection: Upgrade\n"
        assertTrue(raw(open, "${socket}Origin: https://ond.example\n\n").startsWith("HTTP/1.1 403"))
        assertTrue(raw(open, "${socket}Origin: http://192.168.1.5:8080\n\n").startsWith("HTTP/1.1 403"))
        assertTrue(raw(open, "POST /x HTTP/1.1\nHost: x\nOrigin: https://ond.example\nContent-Length: 0\n\n").startsWith("HTTP/1.1 403"))
        assertTrue("Omdirigerat namn", raw(open, "GET / HTTP/1.1\nHost: ond.example\n\n").startsWith("HTTP/1.1 403"))
        assertEquals(0, seen.size)
        assertTrue(raw(open, "${socket}Origin: http://192.168.1.5:9001\n\n").startsWith("HTTP/1.1 101"))
        assertTrue(raw(open, "GET / HTTP/1.1\nHost: x\nOrigin: https://annan.example\n\n").contains("ok:"))
        // Giteas formulär säger inte varifrån de kommer.
        val hidden = "POST /x HTTP/1.1\nHost: x\nOrigin: null\nContent-Length: 1\n"
        assertTrue(raw(open, "$hidden\na").startsWith("HTTP/1.1 403"))
        assertTrue(raw(open, "${hidden}Sec-Fetch-Site: same-origin\n\na").contains("ok:a"))
        assertTrue(raw(gate(program(seen), null, hidesOrigin = true), "$hidden\na").contains("ok:a"))
        assertTrue(raw(open, "POST /x HTTP/1.1\nHost: x\nOrigin: null\nSec-Fetch-Site: cross-site\nContent-Length: 0\n\n").startsWith("HTTP/1.1 403"))
        assertTrue(raw(open, "${socket}Origin: null\n\n").startsWith("HTTP/1.1 403"))
    }

    @Test fun grinden_sager_till_nar_programmet_ar_nere() {
        assertTrue(raw(gate(freePort(), null), "GET / HTTP/1.1\nHost: x\n\n").startsWith("HTTP/1.1 502"))
    }

    // --- miljön ---

    @Test fun data_finns_kvar_nar_avbilden_byts() {
        val home = File(temp.newFolder("p"), "x")
        val guest = Guest(home, File("/libs"), File("/finns-inte"), listOf("1.1.1.1"))
        val config = ImageConfig(listOf("run"), listOf("/start"), mapOf("A" to "1"), "/arbete", "app", listOf("/data"))
        fun image(text: String) = guest.prepareInstall().unpack(
            Tar().add("data/", '5').add("data/fil", content = text.toByteArray()).add("etc/passwd", content = "app:x:1000:1001::/hem:/bin/sh\n".toByteArray()),
        )
        image("ett"); guest.finishInstall(config, listOf("/extra"))
        val saved = File(home, "d/data/fil")
        assertEquals("ett", saved.readText())
        saved.writeText("mitt")
        image("två"); guest.finishInstall(config, listOf("/extra"))
        assertEquals("mitt", saved.readText())

        val program = Program("x", "X", "x", port = 9000, innerPort = 80, password = "k", command = listOf("--kod={kod}"), env = mapOf("P" to "{port}"))
        val process = guest.process(program)
        val line = process.command()
        assertEquals(listOf("/start", "--kod=k"), line.takeLast(2))
        assertEquals("1000:1001", line[line.indexOf("-i") + 1])
        assertTrue("${home.path}/d/data:/data" in line && "${home.path}/d/extra:/extra" in line)
        assertEquals("/hem", process.environment()["HOME"])
        assertEquals("9000", process.environment()["P"])
        assertEquals("1", process.environment()["A"])
        // Utan den här tappar git nya objekt, eftersom proot gör om hårda länkar.
        assertEquals("rename", process.environment()["GIT_CONFIG_VALUE_0"])
        assertTrue("createObject = rename" in File(home, "r/etc/gitconfig").readText())
        assertEquals(2080, Guest.realPort(80))
        assertEquals(8080, Guest.realPort(8080))
    }
}
