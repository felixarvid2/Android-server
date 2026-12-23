package app.fickserver

import app.fickserver.engine.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Mäter hastigheten. Körs bara med MATNING=1, och skriver resultatet till build/hastighet.txt. */
class SpeedTest {
    @get:Rule val temp = TemporaryFolder()
    private val http = HttpClient.newHttpClient()
    private var port = 0

    @Before fun onlyWhenAsked() = assumeTrue(System.getenv("MATNING") == "1")

    /** Mediantid i millisekunder per gång, efter uppvärmning. */
    private fun measure(name: String, times: Int, warmup: Int = times / 3, block: (Int) -> Unit) {
        repeat(warmup) { block(-1 - it) }
        val each = LongArray(times) { i -> System.nanoTime().also { block(i) }.let { System.nanoTime() - it } }.sorted()
        report(name, each[times / 2] / 1e6)
    }

    private fun report(name: String, ms: Double) {
        File("build/hastighet.txt").appendText("%-44s %12.4f ms\n".format(java.util.Locale.US, name, ms))
    }

    private fun <T> server(type: ServerType, root: File, block: () -> T): T {
        port = ServerSocket(0).use { it.localPort }
        val server = startServer(ServerEnv(type, ServerConfig(port), ActivityLog(), "hemlighet", FileStorage(root), temp.root))
        try { return block() } finally { server.stop() }
    }

    private fun get(path: String): Int {
        val answer = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofByteArray())
        check(answer.statusCode() == 200) { "$path ${answer.statusCode()}" }
        return answer.body().size
    }

    @Test fun databas() {
        for (count in listOf(1_000, 20_000)) {
            val file = File(temp.root, "db$count.json")
            // Startdatan skrivs direkt, för att spara 20 000 gånger tar för lång tid med den gamla koden.
            val body = JsonObject(mapOf("namn" to JsonPrimitive("Sensor i köket"), "varde" to JsonPrimitive(21.5), "tid" to JsonPrimitive(1_700_000_000)))
            file.writeText("""{"varden":{${(1..count).joinToString(",") { "\"$it\":" + JsonObject(mapOf("id" to JsonPrimitive("$it")) + body) }}}}""")
            val store = JsonStore(file)
            measure("databas: spara, $count poster", 60) { store.put("varden", null, body) }
        }
    }

    @Test fun mapp() {
        val root = File(temp.root, "stor").apply { mkdirs() }
        repeat(5_000) { File(root, "IMG_%05d.jpg".format(it)).writeText("x") }
        val storage = FileStorage(root)
        measure("mapp: lista 5000 filer", 30) { storage.list("") }
        server(ServerType.FILES, root) { measure("webb: lista 5000 filer", 30) { get("/api/list?path=") } }
        server(ServerType.WEBDAV, root) {
            measure("natverksenhet: lista 5000 filer", 20) {
                val r = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/")).header("Depth", "1").method("PROPFIND", HttpRequest.BodyPublishers.noBody()).build()
                check(http.send(r, HttpResponse.BodyHandlers.ofByteArray()).statusCode() == 207)
            }
        }
    }

    @Test fun sokning() {
        val root = File(temp.root, "arkiv")
        repeat(200) { m -> File(root, "mapp $m").mkdirs(); repeat(100) { File(root, "mapp $m/bild ${m * 100 + it}.jpg").writeText("x") } }
        // Varje bokstav man skriver är en ny sökning.
        val words = "bild 1234".let { all -> (3..all.length).map { all.take(it).replace(" ", "%20") } }
        server(ServerType.FILES, root) { measure("sok bland 20 000 filer, nasta bokstav", 30) { get("/api/search?path=&q=${words[Math.floorMod(it, words.size)]}") } }
    }

    @Test fun sidor() = server(ServerType.FILES, File(temp.root, "sidor").apply { mkdirs() }) {
        measure("sida: startsidan", 500) { get("/") }
        measure("sida: typsnitt", 500) { get("/_fickserver/font-400.woff2") }
    }

    @Test fun overforing() {
        val root = File(temp.root, "film").apply { mkdirs() }
        File(root, "film.mp4").writeBytes(Random(1).nextBytes(100_000_000))
        server(ServerType.FILES, root) {
            measure("hamta 100 MB", 7) { get("/fil/film.mp4") }
            measure("zip med 100 MB film", 5, 1) { get("/zip?path=") }
        }
    }

    @Test fun mqtt() = server(ServerType.MQTT, File(temp.root, "m").apply { mkdirs() }) {
        val options = MqttConnectOptions().apply { maxInflight = 2_000 }
        val latch = CountDownLatch(20_000)
        val clients = (0 until 20).map { n ->
            MqttClient("tcp://127.0.0.1:$port", "lyssnare$n", MemoryPersistence()).apply {
                connect(options)
                setCallback(null)
                subscribe(Array(50) { "hem/rum$n/sensor$it/+" }, IntArray(50))
            }
        }
        clients[3].subscribe("hem/rum3/#", 0) { _, _ -> latch.countDown() }
        val sender = MqttClient("tcp://127.0.0.1:$port", "sandare", MemoryPersistence()).apply { connect(options) }
        val start = System.nanoTime()
        // I omgångar, för kön till en mottagare har ett tak.
        repeat(20) { round ->
            repeat(1_000) { sender.publish("hem/rum3/sensor${it % 50}/temp", MqttMessage("21.5".toByteArray()).apply { qos = 0 }) }
            while (latch.count > 20_000 - (round + 1) * 1_000L && System.nanoTime() - start < 60e9) Thread.sleep(1)
        }
        check(latch.await(5, TimeUnit.SECONDS))
        report("mqtt: ett meddelande", (System.nanoTime() - start) / 1e6 / 20_000)
        (clients + sender).forEach { it.disconnectForcibly(0, 100) }
    }
}
