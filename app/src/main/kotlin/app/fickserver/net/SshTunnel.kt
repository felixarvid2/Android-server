package app.fickserver.net

import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

/** Appens egen SSH-nyckel. Den publika delen läggs in på servrar som användaren äger. */
class SshKey(val private: ByteArray, val public: String) {
    companion object {
        fun generate(): SshKey {
            val pair = KeyPair.genKeyPair(JSch(), KeyPair.ECDSA, 256)
            val private = ByteArrayOutputStream().also { pair.writePrivateKey(it) }.toByteArray()
            val public = ByteArrayOutputStream().also { pair.writePublicKey(it, "fickserver") }.toByteArray()
            return SshKey(private, public.decodeToString().trim())
        }
    }
}

/** En SSH-server som kan ge telefonen en adress på internet. */
class SshTarget(
    val host: String,
    val port: Int,
    val user: String,
    val password: String?,
    /** Porten på fjärrservern som ska leda till telefonen. */
    val remotePort: Int,
    /** Serverns kända nycklar, som "SHA256:...". Tomt betyder att användaren ännu inte godkänt någon. */
    val trusted: Set<String>,
    /** Adressen om den är känd från början. Annars skriver tjänsten ut den efter anslutningen. */
    val url: String? = null,
)

/** Första gången mot en egen server måste användaren godkänna dess nyckel. */
class UnknownServerException(val fingerprint: String) : IOException("Okänd server $fingerprint")

/** Nyckeln stämmer inte med den kända. Någon kan sitta emellan, så anslutningen avbryts. */
class ChangedServerException(val fingerprint: String) : IOException("Serverns nyckel har ändrats till $fingerprint")

class WrongLoginException : IOException("Inloggningen nekades")

/** Leder trafik från en adress på internet till en port i telefonen, som `ssh -R`. */
class SshTunnel(private val target: SshTarget, private val localPort: Int, private val key: SshKey) : Closeable {
    @Volatile private var session: Session? = null
    @Volatile private var closed = false

    /**
     * Ansluter och kör tills tunneln bryts. [onUrl] anropas när adressen är känd, och igen om tjänsten byter den.
     * Blockerar, så anropa från en egen tråd. Avsluta med [close].
     */
    fun run(onUrl: (String) -> Unit) {
        val hostKeys = HostKeys(target.trusted)
        val jsch = JSch().apply {
            addIdentity("fickserver", key.private, null, null)
            hostKeyRepository = hostKeys
        }
        val session = jsch.getSession(target.user, target.host, target.port)
        this.session = session
        options.forEach(session::setConfig)
        target.password?.let { session.setPassword(it.toByteArray()) }
        // Upptäcker inom en minut att nätet försvunnit.
        session.setServerAliveInterval(20_000)
        session.serverAliveCountMax = 2
        try {
            if (closed) return
            session.connect(20_000)
            // En anslutning går inte att avbryta halvvägs, så kontrollera om någon ångrat sig under tiden.
            if (closed) return
            session.setPortForwardingR("*", target.remotePort, "127.0.0.1", localPort)
            // JSch väcker tråden med ett avbrott när svaret kommer, ibland först efter att den gått vidare.
            // Då hade nästa läsning brutit tunneln, så ta hand om avbrottet här.
            runCatching { Thread.sleep(200) }
            Thread.interrupted()
            // Tjänsterna skriver ut adressen i terminalen.
            val shell = session.openChannel("shell") as ChannelShell
            shell.setPty(false)
            val output = shell.inputStream.bufferedReader()
            // Utan tidsgräns frågar JSch om läget var tionde ms i högst 20 s. Med en gräns kan det missa svaret.
            shell.connect()
            target.url?.let(onUrl)
            while (true) {
                val line = output.readLine() ?: break
                if (target.url == null) findPublicUrl(line)?.let(onUrl)
            }
            // En egen server kan neka terminal men ändå hålla tunneln öppen.
            while (target.url != null && session.isConnected) Thread.sleep(1_000)
        } catch (e: JSchException) {
            throw hostKeys.problem ?: if (e.message.orEmpty().startsWith("Auth")) WrongLoginException() else IOException(e.message, e)
        } finally {
            session.disconnect()
        }
    }

    override fun close() {
        closed = true
        session?.disconnect()
    }

    private class HostKeys(private val trusted: Set<String>) : HostKeyRepository {
        var problem: IOException? = null

        override fun check(host: String, key: ByteArray): Int {
            val print = fingerprint(key)
            if (print in trusted) return HostKeyRepository.OK
            problem = if (trusted.isEmpty()) UnknownServerException(print) else ChangedServerException(print)
            return if (trusted.isEmpty()) HostKeyRepository.NOT_INCLUDED else HostKeyRepository.CHANGED
        }

        override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
        override fun remove(host: String?, type: String?) = Unit
        override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
        override fun getKnownHostsRepositoryID() = "fickserver"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    companion object {
        // Android saknar Ed25519 och X25519 i de flesta versioner, så de hämtas från Bouncy Castle.
        private val options = mapOf(
            "xdh" to "com.jcraft.jsch.bc.XDH",
            "ssh-ed25519" to "com.jcraft.jsch.bc.SignatureEd25519",
            "kex" to "curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521",
            "server_host_key" to "ssh-ed25519,rsa-sha2-512,rsa-sha2-256,ecdsa-sha2-nistp256",
            "StrictHostKeyChecking" to "yes",
            "PreferredAuthentications" to "none,publickey,password,keyboard-interactive",
        )

        fun fingerprint(key: ByteArray): String =
            "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(key))
    }
}

private val url = Regex("""https://[a-z0-9.-]+\.[a-z]{2,}""")
private val lhr = Regex("""https://[a-z0-9-]+\.lhr\.[a-z]+""")

/**
 * Hittar adressen bland välkomsttexten. localhost.run skriver "x.lhr.life tunneled with tls termination, https://x.lhr.life"
 * och Serveo "Forwarding HTTP traffic from https://x.serveo.net". Övriga länkar går till tjänsternas egna sidor.
 */
internal fun findPublicUrl(line: String): String? {
    val plain = line.replace(Regex("\u001B\\[[0-9;]*m"), "")
    if (plain.contains("tunneled", true) || plain.contains("forwarding", true)) url.find(plain)?.let { return it.value }
    return lhr.find(plain)?.value
}
