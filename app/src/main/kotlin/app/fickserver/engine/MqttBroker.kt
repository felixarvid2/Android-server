package app.fickserver.engine

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private const val MAX_PACKET = 1024 * 1024
private const val MAX_CLIENTS = 100
private const val MAX_FILTERS = 5_000
private const val MAX_RETAINED = 24_000_000L
private const val MAX_QUEUED = 4_000_000

/** Trädet gås igenom nivå för nivå, så ett ämne med tusentals snedstreck skulle göra slut på stacken. */
private fun isTooDeep(topic: String) = topic.count { it == '/' } > 100

/**
 * En MQTT 3.1.1-server för smarta hem. Klarar QoS 0 och 1, sparade meddelanden, jokertecken och
 * testamenten. Prenumerationer med QoS 2 får QoS 1, vilket standarden tillåter.
 */
internal class MqttBroker(private val env: ServerEnv) : RunningServer {
    private class Retained(val payload: ByteArray, val qos: Int)

    private val guard = LoginGuard()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val clients = ConcurrentHashMap<String, Client>()
    private val retained = ConcurrentHashMap<String, Retained>()
    private var retainedSize = 0L
    private var wasFull = false
    private val subscriptions = TopicTree<Client>()
    private lateinit var listener: ServerSocket

    fun start() {
        requireFreePort(env.config.port)
        listener = ServerSocket(env.config.port)
        thread(name = "mqtt", isDaemon = true) {
            while (!listener.isClosed) {
                val socket = try {
                    listener.accept()
                } catch (_: IOException) {
                    // Till exempel för många öppna filer. Det går över, så servern får inte ge upp.
                    if (!listener.isClosed) Thread.sleep(200)
                    continue
                }
                if (HomeNetwork.isOutsider(socket.inetAddress) || sockets.size >= MAX_CLIENTS) {
                    socket.close()
                    continue
                }
                sockets += socket
                val client = Thread {
                    try {
                        socket.use { Client(it).run() }
                    } catch (_: IOException) {
                        // Klienten försvann.
                    } catch (e: Throwable) {
                        // Ett fel som smiter ut ur tråden skulle stänga hela appen, även när minnet har tagit slut.
                        env.log.note("avbröt en anslutning (${e.javaClass.simpleName})")
                    } finally {
                        sockets -= socket
                    }
                }.apply { name = "mqtt-klient"; isDaemon = true }
                try {
                    client.start()
                } catch (_: Throwable) {
                    // Slut på minne eller trådar. Den här får försöka igen, men servern måste fortsätta ta emot.
                    sockets -= socket
                    runCatching { socket.close() }
                }
            }
        }
    }

    override fun stop() {
        listener.close()
        sockets.forEach { runCatching { it.close() } }
    }

    private fun publish(topic: String, payload: ByteArray, qos: Int, retain: Boolean) {
        if (!retain) return deliver(topic, payload, qos)
        // Sparas och skickas i ett svep, så att en ny prenumerant aldrig får det gamla värdet efter det nya.
        synchronized(retained) {
            save(topic, payload, qos)
            deliver(topic, payload, qos)
        }
    }

    private fun weight(topic: String, payload: ByteArray) = payload.size + topic.length * 2 + 200

    private fun save(topic: String, payload: ByteArray, qos: Int) {
        val others = retainedSize - (retained[topic]?.let { weight(topic, it.payload) } ?: 0)
        if (payload.isEmpty()) {
            retained.remove(topic)
            retainedSize = others
            return
        }
        val fits = others + weight(topic, payload) <= MAX_RETAINED && (retained.containsKey(topic) || retained.size < 5_000)
        if (fits) {
            retained[topic] = Retained(payload, qos)
            retainedSize = others + weight(topic, payload)
        } else {
            // Hellre inget värde än ett som inte stämmer längre.
            retained.remove(topic)
            retainedSize = others
        }
        if (fits == wasFull) {
            wasFull = !fits
            if (wasFull) env.log.note("har inte plats för fler sparade meddelanden")
        }
    }

    private fun deliver(topic: String, payload: ByteArray, qos: Int) {
        // Alla som får meddelandet utan kvittens får exakt samma byte, så de görs bara en gång.
        val plain by lazy(LazyThreadSafetyMode.NONE) { message(topic, payload, 0, 0, retain = false) }
        subscriptions.find(topic).forEach { (client, wanted) ->
            if (minOf(qos, wanted) == 0) client.enqueue(plain) else client.send(topic, payload, 1, retain = false)
        }
    }

    private inner class Client(private val socket: Socket) {
        private val address = socket.inetAddress.hostAddress.orEmpty()
        private val input = DataInputStream(socket.getInputStream().buffered())
        private val outbox = LinkedBlockingQueue<ByteArray>(2_000)
        private val queued = AtomicInteger()
        private val filters = HashSet<String>()
        private var id = ""
        private var packetId = 0
        private var will: (() -> Unit)? = null

        fun run() {
            socket.soTimeout = 10_000
            socket.keepAlive = true
            socket.tcpNoDelay = true
            val first = readPacket() ?: return
            if (first.type != 1 || !connect(Reader(first.body))) return
            val writer = thread(name = "mqtt-skickar", isDaemon = true) {
                try {
                    // Det som redan väntar skickas i ett svep, i stället för ett paket i taget.
                    val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
                    while (true) {
                        val next = outbox.poll() ?: outbox.also { output.flush() }.take()
                        queued.addAndGet(-next.size)
                        output.write(next)
                    }
                } catch (_: IOException) {
                    socket.close()
                } catch (_: InterruptedException) {
                    // Klienten är klar.
                }
            }
            try {
                while (true) {
                    val packet = readPacket() ?: break
                    if (!handle(packet)) break
                }
            } finally {
                clients.remove(id, this)
                filters.forEach { subscriptions.remove(it, this) }
                writer.interrupt()
                will?.invoke()
            }
        }

        private fun connect(body: Reader): Boolean {
            val protocol = body.text()
            val level = body.byte()
            val flags = body.byte()
            val keepAlive = body.short()
            if (protocol != "MQTT" || level != 4) return refuse(1)
            id = body.text().ifEmpty { "klient-${System.nanoTime()}" }
            if (flags and 4 != 0) {
                val topic = body.text()
                val payload = body.binary()
                if (isTooDeep(topic)) return refuse(2)
                will = { publish(topic, payload, (flags shr 3) and 3, flags and 32 != 0) }
            }
            if (flags and 128 != 0) body.text()
            val given = if (flags and 64 != 0) body.binary().decodeToString() else ""
            val password = env.config.password?.takeIf { it.isNotEmpty() }
            if (password != null) {
                if (guard.blocked(guardKey(address)) || !sameSecret(given, password)) {
                    will = null
                    guard.failed(guardKey(address))
                    env.log.add(address, "skrev fel kod")
                    return refuse(4)
                }
                guard.succeeded(guardKey(address))
            }
            socket.soTimeout = if (keepAlive == 0) 0 else keepAlive * 1_500
            env.log.add(address, "anslöt som $id")
            socket.getOutputStream().write(byteArrayOf(0x20, 2, 0, 0))
            // Samma id två gånger betyder att klienten kommit tillbaka. Då gäller den nya anslutningen.
            clients.put(id, this)?.socket?.close()
            return true
        }

        private fun refuse(code: Int): Boolean {
            socket.getOutputStream().write(byteArrayOf(0x20, 2, 0, code.toByte()))
            return false
        }

        private fun handle(packet: Packet): Boolean {
            val body = Reader(packet.body)
            when (packet.type) {
                3 -> {
                    val qos = (packet.flags shr 1) and 3
                    val topic = body.text()
                    if (topic.isEmpty() || '#' in topic || '+' in topic || isTooDeep(topic)) return false
                    val packetId = if (qos > 0) body.short() else 0
                    publish(topic, body.rest(), minOf(qos, 1), packet.flags and 1 != 0)
                    if (qos == 1) enqueue(ack(0x40, packetId))
                    if (qos == 2) enqueue(ack(0x50, packetId))
                }
                4 -> Unit
                6 -> enqueue(ack(0x70, body.short()))
                8 -> {
                    val packetId = body.short()
                    val granted = ArrayList<Pair<String, Int>>()
                    while (body.hasMore) granted += body.text() to minOf(body.byte(), 1)
                    if (filters.size + granted.size > MAX_FILTERS || granted.any { isTooDeep(it.first) }) return false
                    granted.forEach { (filter, qos) ->
                        filters += filter
                        subscriptions.add(filter, this, qos)
                    }
                    enqueue(packet(0x90, short(packetId) + granted.map { it.second.toByte() }.toByteArray()))
                    granted.forEach { (filter, qos) ->
                        retained.keys.forEach { topic ->
                            if (!matches(filter, topic)) return@forEach
                            waitForRoom()
                            // Värdet kan ha ändrats medan vi väntade.
                            synchronized(retained) {
                                retained[topic]?.let { send(topic, it.payload, minOf(qos, it.qos), retain = true) }
                            }
                        }
                    }
                }
                10 -> {
                    val packetId = body.short()
                    while (body.hasMore) body.text().let {
                        filters -= it
                        subscriptions.remove(it, this)
                    }
                    enqueue(ack(0xB0, packetId))
                }
                12 -> enqueue(byteArrayOf(0xD0.toByte(), 0))
                14 -> {
                    will = null
                    return false
                }
                else -> return false
            }
            return true
        }

        fun send(topic: String, payload: ByteArray, qos: Int, retain: Boolean) =
            enqueue(message(topic, payload, qos, if (qos > 0) nextPacketId() else 0, retain))

        @Synchronized
        private fun nextPacketId(): Int {
            packetId = packetId % 0xFFFF + 1
            return packetId
        }

        /** En klient som inte hinner ta emot kopplas bort, så att den inte fyller minnet. */
        fun enqueue(bytes: ByteArray) {
            // Ett ensamt stort meddelande ska alltid gå fram, men en klient som inte läser får inte fylla minnet.
            if (queued.getAndAdd(bytes.size) > MAX_QUEUED || !outbox.offer(bytes)) socket.close()
        }

        /** Sparade meddelanden kan vara hur många som helst. De skickas i klientens egen tråd, så här går det att vänta in den. */
        private fun waitForRoom() {
            var before = queued.get()
            var since = System.nanoTime()
            while (queued.get() > MAX_QUEUED / 4 || outbox.size > 1_000) {
                Thread.sleep(2)
                val now = queued.get()
                if (now < before) since = System.nanoTime()
                before = now
                if (socket.isClosed || System.nanoTime() - since > 30_000_000_000) throw IOException("Klienten tar inte emot")
            }
        }

        private fun readPacket(): Packet? {
            val head = input.read()
            if (head < 0) return null
            var length = 0
            var shift = 0
            do {
                if (shift > 21) throw IOException("Ogiltig längd")
                val byte = input.readUnsignedByte()
                length = length or ((byte and 127) shl shift)
                shift += 7
            } while (byte and 128 != 0)
            if (length > MAX_PACKET) throw IOException("För stort meddelande")
            return Packet(head shr 4, head and 15, ByteArray(length).also(input::readFully))
        }
    }

    private class Packet(val type: Int, val flags: Int, val body: ByteArray)

    private class Reader(private val bytes: ByteArray) {
        private var at = 0
        val hasMore get() = at < bytes.size
        fun byte(): Int = if (hasMore) bytes[at++].toInt() and 255 else throw EOFException()
        fun short() = (byte() shl 8) or byte()
        fun binary(): ByteArray = take(short())
        fun text() = binary().decodeToString()
        fun rest() = take(bytes.size - at)
        private fun take(count: Int): ByteArray {
            if (at + count > bytes.size) throw EOFException()
            return bytes.copyOfRange(at, at + count).also { at += count }
        }
    }
}

private fun message(topic: String, payload: ByteArray, qos: Int, packetId: Int, retain: Boolean): ByteArray {
    val name = topic.toByteArray()
    val head = 0x30 or (qos shl 1) or (if (retain) 1 else 0)
    return packet(head, short(name.size) + name + (if (qos > 0) short(packetId) else ByteArray(0)) + payload)
}

/**
 * Vem som lyssnar på vad, ordnat som ett träd med en gren per nivå i ämnet. Att hitta mottagarna tar därför
 * lika lång tid oavsett hur många som lyssnar på annat.
 */
internal class TopicTree<T : Any> {
    private class Node<T> {
        val children = HashMap<String, Node<T>>()
        val listeners = HashMap<T, Int>()
    }

    private val root = Node<T>()

    @Synchronized
    fun add(filter: String, listener: T, qos: Int) {
        var node = root
        for (part in filter.split('/')) node = node.children.getOrPut(part) { Node() }
        node.listeners[listener] = qos
    }

    @Synchronized
    fun remove(filter: String, listener: T) {
        fun prune(node: Node<T>, parts: List<String>) {
            if (parts.isEmpty()) node.listeners.remove(listener) else {
                val child = node.children[parts[0]] ?: return
                prune(child, parts.subList(1, parts.size))
                if (child.children.isEmpty() && child.listeners.isEmpty()) node.children.remove(parts[0])
            }
        }
        prune(root, filter.split('/'))
    }

    /** Alla som lyssnar på ämnet, med den högsta nivå de har bett om. */
    @Synchronized
    fun find(topic: String): Map<T, Int> {
        val levels = topic.split('/')
        val found = HashMap<T, Int>()
        fun take(node: Node<T>) = node.listeners.forEach { (who, qos) -> found[who] = maxOf(qos, found[who] ?: 0) }
        fun walk(node: Node<T>, at: Int) {
            // Ämnen som börjar med $ är interna och ska inte fångas av breda filter.
            val wide = at > 0 || !topic.startsWith("$")
            // "hem/#" gäller även "hem".
            if (wide) node.children["#"]?.let(::take)
            if (at == levels.size) return take(node)
            node.children[levels[at]]?.let { walk(it, at + 1) }
            if (wide && levels[at] != "+") node.children["+"]?.let { walk(it, at + 1) }
        }
        walk(root, 0)
        return found
    }
}

private fun short(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())
private fun ack(head: Int, packetId: Int) = packet(head, short(packetId))

private fun packet(head: Int, body: ByteArray): ByteArray = ByteArrayOutputStream(body.size + 5).apply {
    write(head)
    var left = body.size
    do {
        val byte = left % 128
        left /= 128
        write(if (left > 0) byte or 128 else byte)
    } while (left > 0)
    write(body)
}.toByteArray()

/** Jämför ett ämne med ett filter där + står för en nivå och # för resten. */
internal fun matches(filter: String, topic: String): Boolean {
    // Ämnen som börjar med $ är interna och ska inte fångas av breda filter.
    if (topic.startsWith("$") && !filter.startsWith("$")) return false
    val wanted = filter.split('/')
    val levels = topic.split('/')
    for ((i, part) in wanted.withIndex()) {
        if (part == "#") return true
        if (i >= levels.size || part != "+" && part != levels[i]) return false
    }
    return wanted.size == levels.size
}
