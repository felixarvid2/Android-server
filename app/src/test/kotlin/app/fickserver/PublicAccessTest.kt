package app.fickserver

import app.fickserver.net.*
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Provar internetlänkarna mot en riktig SSH-server och en låtsasrouter, båda på den egna datorn. */
class PublicAccessTest {
    private val cleanup = ArrayList<() -> Unit>()
    private val key by lazy { SshKey.generate() }

    @After fun stop() = cleanup.forEach { it() }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun webServer(answer: String): Int {
        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { val bytes = answer.toByteArray(); it.sendResponseHeaders(200, bytes.size.toLong()); it.responseBody.use { out -> out.write(bytes) } }
        server.start()
        cleanup += { server.stop(0) }
        return server.address.port
    }

    private class Greeting(private val text: String) : Command {
        private lateinit var out: OutputStream
        override fun setInputStream(input: InputStream?) = Unit
        override fun setOutputStream(output: OutputStream) { out = output }
        override fun setErrorStream(error: OutputStream?) = Unit
        override fun setExitCallback(callback: ExitCallback?) = Unit
        override fun start(channel: ChannelSession?, env: Environment?) { out.write(text.toByteArray()); out.flush() }
        override fun destroy(channel: ChannelSession?) = Unit
    }

    private fun sshServer(greeting: String, algorithm: String = "ssh-rsa", password: String? = null): Pair<SshServer, String> {
        val pair = KeyUtils.generateKeyPair(algorithm, if (algorithm == "ssh-rsa") 2048 else 256)
        val server = SshServer.setUpDefaultServer()
        server.host = "127.0.0.1"
        server.keyPairProvider = KeyPairProvider.wrap(pair)
        server.forwardingFilter = AcceptAllForwardingFilter.INSTANCE
        if (password == null) server.setPublickeyAuthenticator { _, _, _ -> true }
        else server.setPasswordAuthenticator { _, given, _ -> given == password }
        server.setShellFactory { Greeting(greeting) }
        server.start()
        cleanup += { server.stop(true) }
        return server to KeyUtils.getFingerPrint(pair.public)
    }

    private fun target(server: SshServer, trusted: Set<String>, remote: Int, password: String? = null, url: String? = null) =
        SshTarget("127.0.0.1", server.port, "nokey", password, remote, trusted, url)

    @Test fun tunnelReachesThePhoneAndReportsItsAddress() {
        val local = webServer("hej från telefonen")
        val greeting = "Welcome! See https://localhost.run/docs/\r\nabc123.lhr.life tunneled with tls termination, https://abc123.lhr.life\r\n"
        for (algorithm in listOf("ssh-rsa", "ssh-ed25519")) {
            val (server, print) = sshServer(greeting, algorithm)
            val remote = freePort()
            val tunnel = SshTunnel(target(server, setOf(print), remote), local, key)
            val urls = LinkedBlockingQueue<String>()
            val runner = thread { runCatching { tunnel.run(urls::add) }.onFailure { it.printStackTrace() } }
            assertEquals("$algorithm", "https://abc123.lhr.life", urls.poll(15, TimeUnit.SECONDS))
            assertEquals("hej från telefonen", URI("http://127.0.0.1:$remote/").toURL().readText())
            tunnel.close()
            runner.join(5_000)
            assertFalse("tunneln ska avslutas", runner.isAlive)
        }
    }

    @Test fun droppedTunnelIsNoticed() {
        val (server, print) = sshServer("Forwarding HTTP traffic from https://x.serveo.net\r\n")
        val urls = LinkedBlockingQueue<String>()
        val runner = thread { runCatching { SshTunnel(target(server, setOf(print), freePort()), 1, key).run(urls::add) }.onFailure { it.printStackTrace() } }
        assertEquals("https://x.serveo.net", urls.poll(15, TimeUnit.SECONDS))
        server.stop(true)
        runner.join(10_000)
        assertFalse(runner.isAlive)
    }

    @Test fun serverKeyIsChecked() {
        val (server, print) = sshServer("")
        val unknown = assertThrows(UnknownServerException::class.java) { SshTunnel(target(server, emptySet(), 1), 1, key).run {} }
        assertEquals(print, unknown.fingerprint)
        assertThrows(ChangedServerException::class.java) { SshTunnel(target(server, setOf("SHA256:annan"), 1), 1, key).run {} }
    }

    @Test fun ownServerWithPassword() {
        val local = webServer("ok")
        val (server, print) = sshServer("", password = "hemligt")
        assertThrows(WrongLoginException::class.java) { SshTunnel(target(server, setOf(print), 1, "fel"), 1, key).run {} }
        val remote = freePort()
        val urls = LinkedBlockingQueue<String>()
        val tunnel = SshTunnel(target(server, setOf(print), remote, "hemligt", "http://min.server:$remote"), local, key)
        thread { runCatching { tunnel.run(urls::add) }.onFailure { it.printStackTrace() } }
        assertEquals("http://min.server:$remote", urls.poll(15, TimeUnit.SECONDS))
        assertEquals("ok", URI("http://127.0.0.1:$remote/").toURL().readText())
        tunnel.close()
    }

    @Test fun onlyTheTunnelAddressIsPicked() {
        assertNull(findPublicUrl("Create an account at https://admin.localhost.run/ to keep your domain"))
        assertNull(findPublicUrl("follow us https://twitter.com/localhost_run"))
        assertEquals("https://a1.lhr.life", findPublicUrl("\u001B[32mhttps://a1.lhr.life\u001B[0m"))
        assertEquals("https://ab-1.serveousercontent.com", findPublicUrl("Forwarding HTTP traffic from https://ab-1.serveousercontent.com"))
    }

    /** Svarar som en hemrouter: hittas med UDP, beskrivs i XML och styrs med SOAP. */
    private inner class FakeRouter(private val external: String, private val permanentOnly: Boolean = false) {
        val calls = CopyOnWriteArrayList<String>()
        private val udp = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val address get() = InetSocketAddress("127.0.0.1", udp.localPort)

        init {
            val web = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            web.createContext("/desc.xml") {
                val xml = "<root><device><serviceList><service><serviceType>urn:schemas-upnp-org:service:Layer3Forwarding:1</serviceType>" +
                    "<controlURL>/fel</controlURL></service><service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType>" +
                    "<controlURL>/ctl</controlURL></service></serviceList></device></root>"
                it.sendResponseHeaders(200, xml.length.toLong()); it.responseBody.use { out -> out.write(xml.toByteArray()) }
            }
            web.createContext("/ctl") {
                val body = it.requestBody.readBytes().decodeToString()
                val action = it.requestHeaders.getFirst("SOAPAction").substringAfter('#').trim('"')
                val port = Regex("<NewExternalPort>(\\d+)").find(body)?.groupValues?.get(1).orEmpty()
                val client = Regex("<NewInternalClient>([^<]+)").find(body)?.groupValues?.get(1).orEmpty()
                val lease = Regex("<NewLeaseDuration>(\\d+)").find(body)?.groupValues?.get(1).orEmpty()
                calls += listOf(action, port, client, lease).filter(String::isNotEmpty).joinToString(" ")
                val refuse = permanentOnly && lease.isNotEmpty() && lease != "0"
                val xml = if (refuse) "<UPnPError><errorCode>725</errorCode><errorDescription>OnlyPermanentLeasesSupported</errorDescription></UPnPError>"
                else "<r><NewExternalIPAddress>$external</NewExternalIPAddress></r>"
                it.sendResponseHeaders(if (refuse) 500 else 200, xml.length.toLong()); it.responseBody.use { out -> out.write(xml.toByteArray()) }
            }
            web.start()
            thread(isDaemon = true) {
                val packet = DatagramPacket(ByteArray(2_000), 2_000)
                runCatching {
                    while (true) {
                        udp.receive(packet)
                        val from = InetSocketAddress(packet.address, packet.port)
                        // Först ett svar som pekar någon annanstans, det ska ignoreras.
                        for (location in listOf("http://192.0.2.1/desc.xml", "http://127.0.0.1:${web.address.port}/desc.xml")) {
                            val answer = "HTTP/1.1 200 OK\r\nLOCATION: $location\r\n\r\n".toByteArray()
                            udp.send(DatagramPacket(answer, answer.size, from))
                        }
                    }
                }
            }
            cleanup += { udp.close(); web.stop(0) }
        }
    }

    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test fun routerOpensAndClosesPort() {
        val fake = FakeRouter("203.0.113.7")
        val router = Router.find(loopback, fake.address)
        assertEquals("203.0.113.7", router.publicAddress())
        router.open(8080)
        router.close(8080)
        assertEquals(listOf("GetExternalIPAddress", "AddPortMapping 8080 127.0.0.1 3600", "DeletePortMapping 8080"), fake.calls.toList())
    }

    @Test fun routerWithOnlyPermanentLeasesWorks() {
        val fake = FakeRouter("203.0.113.7", permanentOnly = true)
        Router.find(loopback, fake.address).open(8080)
        assertEquals("AddPortMapping 8080 127.0.0.1 0", fake.calls.last())
    }

    @Test fun sharedAddressAndMissingRouterAreExplained() {
        val fake = FakeRouter("100.72.3.4")
        assertThrows(SharedAddressException::class.java) { Router.find(loopback, fake.address).publicAddress() }
        assertThrows(NoRouterException::class.java) { Router.find(loopback, InetSocketAddress("127.0.0.1", freePort()), wait = 300) }
        assertTrue(isShared("192.168.1.1") && isShared("172.20.0.1") && isShared("10.1.1.1"))
        assertFalse(isShared("100.63.0.1") || isShared("172.32.0.1") || isShared("83.1.2.3"))
    }
}
