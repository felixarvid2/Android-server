package app.fickserver.engine

import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

private const val MAX_CLIENTS = 40

/** Så många får en enda enhet ta upp, för annars kan den stänga ute alla andra. */
private const val MAX_PER_ADDRESS = 15
private const val MAX_LINE = 4_096

/**
 * En liten FTP-server (RFC 959 med tillägg för UTF-8, MLSD, SIZE, MDTM, REST och EPSV).
 * Bara passivt läge stöds, det är vad alla moderna program använder.
 */
internal class FtpServer(private val env: ServerEnv) : RunningServer {
    private val clients = ConcurrentHashMap<Socket, Idle>()
    private val guard = LoginGuard()
    private lateinit var listener: ServerSocket

    fun start() {
        requireFreePort(env.config.port)
        listener = ServerSocket(env.config.port)
        thread(name = "ftp", isDaemon = true) {
            while (!listener.isClosed) {
                val socket = try {
                    listener.accept()
                } catch (_: IOException) {
                    // Till exempel för många öppna filer. Det går över, så servern får inte ge upp.
                    if (!listener.isClosed) Thread.sleep(200)
                    continue
                }
                if (HomeNetwork.isOutsider(socket.inetAddress) || !hasRoomFor(socket.inetAddress)) {
                    socket.close()
                    continue
                }
                val idle = Idle()
                clients[socket] = idle
                val client = Thread {
                    try {
                        socket.use { FtpSession(env, guard, it, idle).run() }
                    } catch (_: IOException) {
                        // Klienten försvann. Det är vardag på ett trådlöst nät.
                    } catch (e: Throwable) {
                        // Ett fel som smiter ut ur tråden skulle stänga hela appen, även när minnet har tagit slut.
                        env.log.note("avbröt en anslutning (${e.javaClass.simpleName})")
                    } finally {
                        clients -= socket
                    }
                }.apply { name = "ftp-klient"; isDaemon = true }
                try {
                    client.start()
                } catch (_: Throwable) {
                    // Slut på minne eller trådar. Den här får försöka igen, men servern måste fortsätta ta emot.
                    clients -= socket
                    runCatching { socket.close() }
                }
            }
        }
    }

    /**
     * När nätet försvinner märks det inte här, så gamla anslutningar ligger kvar länge. Den som ansluter på nytt får
     * därför ta över platsen från sin egen anslutning som har varit tyst längst, men aldrig mitt i en överföring.
     */
    private fun hasRoomFor(address: InetAddress): Boolean {
        val own = clients.entries.filter { it.key.inetAddress == address }
        if (own.size < MAX_PER_ADDRESS && clients.size < MAX_CLIENTS) return true
        val oldest = own.filter { it.value.since != 0L }.minByOrNull { it.value.since } ?: return false
        clients -= oldest.key
        runCatching { oldest.key.close() }
        runCatching { oldest.value.waiting?.close() }
        return true
    }

    override fun stop() {
        listener.close()
        clients.keys.forEach { runCatching { it.close() } }
    }
}

/** När anslutningen blev tyst, eller 0 medan den arbetar. */
private class Idle {
    @Volatile var since = System.nanoTime()

    /** Porten där klienten ska hämta eller lämna data, medan vi väntar på den. */
    @Volatile var waiting: ServerSocket? = null

    fun begin() { since = System.nanoTime() }
    fun end() { since = 0 }
}

private class FtpSession(private val env: ServerEnv, private val guard: LoginGuard, private val control: Socket, private val idle: Idle) {
    private val storage = checkNotNull(env.storage) { "Servern saknar mapp" }
    private val password = env.config.password?.takeIf { it.isNotEmpty() }
    private val client = control.inetAddress.hostAddress.orEmpty()
    private val input = control.getInputStream().buffered()
    private val output = control.getOutputStream()

    private var loggedIn = false
    private var cwd = ""
    private var passive: ServerSocket? = null
    private var restart = 0L
    private var renameFrom: String? = null

    fun run() {
        control.soTimeout = 30_000
        reply(220, "Fickserver")
        try {
            while (true) {
                val line = readLine() ?: break
                idle.end()
                val command = line.substringBefore(' ').uppercase(Locale.ROOT)
                val argument = line.substringAfter(' ', "")
                if (command == "QUIT") {
                    reply(221, "Hej då")
                    break
                }
                try {
                    handle(command, argument)
                } catch (_: BadPathException) {
                    reply(553, "Ogiltig sökväg")
                } catch (_: FileNotFoundException) {
                    reply(550, "Finns inte")
                } catch (e: IOException) {
                    if (control.isClosed) throw e
                    reply(550, e.message ?: "Det gick inte")
                } catch (_: RuntimeException) {
                    // Till exempel när appen har förlorat tillåtelsen till mappen.
                    reply(550, "Det gick inte")
                } finally {
                    idle.begin()
                }
            }
        } finally {
            passive?.close()
        }
    }

    /** En rad, eller null när klienten är klar eller skickar något orimligt långt. */
    private fun readLine(): String? {
        val line = ByteArrayOutputStream(80)
        while (line.size() < MAX_LINE) {
            val byte = input.read()
            if (byte < 0) return null
            if (byte == '\n'.code) return line.toByteArray().decodeToString().removeSuffix("\r")
            line.write(byte)
        }
        return null
    }

    private fun reply(code: Int, text: String) = send("$code $text")

    private fun send(text: String) {
        output.write("$text\r\n".toByteArray())
        output.flush()
    }

    private fun handle(command: String, argument: String) {
        when (command) {
            "USER" -> return if (password == null) logIn() else reply(331, "Skriv koden som lösenord")
            "PASS" -> return checkPassword(argument)
            "FEAT" -> return send("211-Stöder\r\n UTF8\r\n EPSV\r\n PASV\r\n SIZE\r\n MDTM\r\n REST STREAM\r\n MLST type*;size*;modify*;\r\n211 Slut")
            "SYST" -> return reply(215, "UNIX Type: L8")
            "NOOP" -> return reply(200, "OK")
            "OPTS" -> return if (argument.uppercase(Locale.ROOT).startsWith("UTF8")) reply(200, "OK") else reply(501, "Stöds inte")
            "AUTH" -> return reply(502, "Kryptering stöds inte")
        }
        if (!loggedIn) return reply(530, "Logga in först")
        if (command != "RNTO") renameFrom = null

        when (command) {
            "PWD", "XPWD" -> reply(257, "\"/${cwd.replace("\"", "\"\"")}\"")
            "CWD", "XCWD" -> changeFolder(resolve(argument))
            "CDUP", "XCUP" -> changeFolder(parentPath(cwd))
            "TYPE", "MODE", "STRU" -> reply(200, "OK")
            "PASV" -> openPassive(extended = false)
            "EPSV" -> openPassive(extended = true)
            "PORT", "EPRT" -> reply(502, "Använd passivt läge")
            "LIST" -> sendList(argument) { listLine(it) }
            "NLST" -> sendList(argument) { it.name }
            "MLSD" -> sendList(argument) { facts(it) }
            "MLST" -> {
                val entry = find(resolve(argument))
                send("250-Info\r\n ${facts(entry)}\r\n250 Slut")
            }
            "SIZE" -> {
                val entry = find(resolve(argument))
                if (entry.isDir) reply(550, "Det är en mapp") else reply(213, entry.size.toString())
            }
            "MDTM" -> reply(213, stamp(exact, find(resolve(argument)).modified))
            "REST" -> {
                restart = argument.trim().toLongOrNull()?.takeIf { it >= 0 } ?: return reply(501, "Ogiltig position")
                reply(350, "Fortsätter från $restart")
            }
            "RETR" -> sendFile(resolve(argument))
            "STOR" -> receiveFile(resolve(argument))
            "MKD", "XMKD" -> ifAllowed(env.config.allowUpload) {
                val path = resolve(argument)
                storage.mkdir(path)
                reply(257, "\"/$path\"")
            }
            "DELE", "RMD", "XRMD" -> ifAllowed(env.config.allowDelete) {
                val path = resolve(argument)
                val entry = find(path)
                if (entry.isDir == (command == "DELE")) return@ifAllowed reply(550, "Fel sorts fil")
                if (entry.isDir && storage.list(path).any { !isPartial(it.name) }) return@ifAllowed reply(550, "Mappen är inte tom")
                storage.delete(path)
                env.log.add(client, "tog bort ${entry.name}")
                reply(250, "Borttagen")
            }
            "RNFR" -> ifAllowed(env.config.allowDelete) {
                val path = resolve(argument)
                find(path)
                renameFrom = path
                reply(350, "Skicka det nya namnet")
            }
            "RNTO" -> {
                val from = renameFrom ?: return reply(503, "Skicka RNFR först")
                renameFrom = null
                val to = resolve(argument)
                if (storage.stat(to) != null) return reply(553, "Namnet är upptaget")
                storage.rename(from, to)
                reply(250, "Klart")
            }
            else -> reply(502, "Stöds inte")
        }
    }

    private fun logIn() {
        loggedIn = true
        control.soTimeout = 10 * 60_000
        env.log.add(client, "anslöt med FTP")
        reply(230, "Välkommen")
    }

    private fun checkPassword(given: String) {
        when {
            password == null -> logIn()
            guard.blocked(guardKey(client)) -> reply(421, "För många försök, vänta en minut")
            sameSecret(given.trim(), password) -> {
                guard.succeeded(guardKey(client))
                logIn()
            }
            else -> {
                guard.failed(guardKey(client))
                env.log.add(client, "skrev fel kod")
                reply(530, "Fel kod")
            }
        }
    }

    private inline fun ifAllowed(allowed: Boolean, block: () -> Unit) {
        if (allowed) block() else reply(550, "Avstängt i appens inställningar")
    }

    /** Tolkar relativa och absoluta sökvägar. ".." stannar vid den delade mappens rot. */
    private fun resolve(argument: String): String {
        val parts = ArrayDeque<String>()
        if (!argument.startsWith("/")) parts.addAll(cwd.split('/').filter { it.isNotEmpty() })
        for (part in argument.split('/')) when (part) {
            "", "." -> Unit
            ".." -> parts.removeLastOrNull()
            else -> parts.addLast(part)
        }
        return cleanPath(parts.joinToString("/"))
    }

    private fun find(path: String): Entry = storage.stat(path) ?: throw FileNotFoundException(path)

    private fun changeFolder(path: String) {
        if (!find(path).isDir) return reply(550, "Det är ingen mapp")
        cwd = path
        reply(250, "OK")
    }

    private fun openPassive(extended: Boolean) {
        passive?.close()
        val address: InetAddress = control.localAddress
        val server = ServerSocket(0, 1, address).apply { soTimeout = 15_000 }
        passive = server
        val port = server.localPort
        when {
            extended -> reply(229, "Passivt läge (|||$port|)")
            address is Inet4Address ->
                reply(227, "Passivt läge (${address.hostAddress!!.replace('.', ',')},${port / 256},${port % 256})")
            else -> reply(425, "Använd EPSV")
        }
    }

    /** Öppnar dataanslutningen. Bara samma enhet som är inloggad släpps in. */
    private fun transfer(block: (Socket) -> Unit) {
        val server = passive ?: return reply(425, "Skicka PASV först")
        passive = null
        reply(150, "Börjar")
        val problem = try {
            idle.waiting = server
            idle.begin()
            server.use { it.accept() }.use { data ->
                idle.end()
                if (data.inetAddress != control.inetAddress) throw IOException("Fel avsändare")
                data.soTimeout = 60_000
                block(data)
            }
            null
        } catch (e: IOException) {
            e
        }
        if (problem == null) reply(226, "Klart") else reply(426, "Överföringen avbröts")
    }

    private fun sendList(argument: String, format: (Entry) -> String) {
        // Vissa program skickar växlar som "-la" före sökvägen.
        val path = resolve(argument.split(' ').dropWhile { it.startsWith("-") }.joinToString(" "))
        val entry = find(path)
        val entries = if (entry.isDir) storage.list(path).filterNot { isPartial(it.name) } else listOf(entry)
        transfer { data ->
            val text = entries.joinToString("") { format(it) + "\r\n" }
            data.getOutputStream().write(text.toByteArray())
        }
    }

    private fun sendFile(path: String) {
        val offset = restart.also { restart = 0 }
        val entry = find(path)
        if (entry.isDir) return reply(550, "Det är en mapp")
        if (offset > entry.size) return reply(554, "Förbi slutet på filen")
        transfer { data ->
            storage.open(path).use {
                it.skipFully(offset)
                it.copyTo(data.getOutputStream(), 64 * 1024)
            }
            env.log.add(client, "hämtade ${entry.name}")
        }
    }

    private fun receiveFile(path: String) {
        if (!env.config.allowUpload) return reply(550, "Avstängt i appens inställningar")
        val offset = restart.also { restart = 0 }
        if (offset > 0) return reply(504, "Uppladdningar kan inte återupptas")
        val name = fileName(path)
        if (safeFileName(name) != name) return reply(553, "Ogiltigt filnamn")
        val existing = storage.stat(path)
        if (existing?.isDir == true) return reply(550, "Det finns en mapp med det namnet")
        // Att skriva över är att ta bort det gamla, så det kräver samma tillåtelse.
        if (existing != null && !env.config.allowDelete) return reply(553, "Filen finns redan")
        transfer { data ->
            // Någon annan kan ha hunnit spara en fil med samma namn medan den här var på väg.
            storage.write(path, { env.config.allowDelete }) { data.getInputStream().copyTo(it, 64 * 1024) }
            env.log.add(client, "laddade upp $name")
        }
    }

    private fun listLine(entry: Entry): String {
        val recent = System.currentTimeMillis() - entry.modified < 180L * 24 * 3600 * 1000
        val date = stamp(if (recent) recentDate else oldDate, entry.modified)
        val mode = if (entry.isDir) "drwxr-xr-x" else "-rw-r--r--"
        return "$mode 1 telefon telefon ${entry.size.toString().padStart(12)} $date ${entry.name}"
    }

    private fun facts(entry: Entry): String {
        val type = if (entry.isDir) "type=dir;" else "type=file;size=${entry.size};"
        return "${type}modify=${stamp(exact, entry.modified)}; ${entry.name}"
    }

    private fun stamp(format: DateTimeFormatter, time: Long): String = format.format(Instant.ofEpochMilli(time))

    private companion object {
        fun format(pattern: String): DateTimeFormatter = DateTimeFormatter.ofPattern(pattern, Locale.US).withZone(ZoneOffset.UTC)
        val exact = format("yyyyMMddHHmmss")
        val recentDate = format("MMM dd HH:mm")
        val oldDate = format("MMM dd  yyyy")
    }
}
