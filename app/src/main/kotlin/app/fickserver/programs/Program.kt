package app.fickserver.programs

import app.fickserver.engine.PublicMethod
import kotlinx.serialization.Serializable

/** Ett program ur en Docker-avbild, som användaren har lagt till. */
@Serializable
data class Program(
    val id: String,
    val name: String,
    val image: String,
    /** Id för receptet det kommer från, eller null om användaren skrev in avbilden själv. */
    val recipe: String? = null,
    /** Porten som programmet lyssnar på inuti avbilden. */
    val innerPort: Int? = null,
    /** Porten som andra enheter ansluter till. */
    val port: Int,
    /** Webbprogram får appens kodlås framför sig. */
    val web: Boolean = true,
    val password: String? = null,
    /** Tom lista betyder avbildens eget kommando. {kod} och {port} byts ut vid start. */
    val command: List<String> = emptyList(),
    /** Ersätter avbildens startprogram. */
    val entrypoint: String? = null,
    val env: Map<String, String> = emptyMap(),
    /** Mappar som ska vara kvar när avbilden uppdateras. */
    val data: List<String> = emptyList(),
    val autoStart: Boolean = false,
    val publicBy: PublicMethod? = null,
) {
    val scheme get() = if (web) "http" else recipes.firstOrNull { it.id == recipe }?.scheme ?: "tcp"

    /** Sant om det är rimligt att låta programmet stå utan appens kod på internet. */
    val mayBeOpen get() = recipes.firstOrNull { it.id == recipe }?.hasAccounts == true

    /** Program utan webbsida öppnar sin port själva. */
    val listensOn get() = if (web) innerPort else port

    fun fill(text: String) = text.replace("{kod}", password.orEmpty()).replace("{port}", port.toString())
}

/** Ett färdigt program som är provat i appen. */
class Recipe(
    val id: String,
    val name: String,
    val summary: String,
    val about: String,
    /** Exempel på vad man kan göra med det. */
    val uses: List<String>,
    val image: String,
    /** Ungefär hur mycket som hämtas, i MB. */
    val download: Int,
    val innerPort: Int,
    val port: Int,
    val web: Boolean = true,
    val scheme: String = "http",
    val login: String? = null,
    /** Har egna konton, så att appens kod går att stänga av även mot internet. */
    val hasAccounts: Boolean = false,
    val command: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val data: List<String> = emptyList(),
    /** Körs en gång efter hämtningen, till exempel för att installera paket. */
    val setup: String? = null,
)

val recipes = listOf(
    Recipe(
        "terminal", "Linux-terminal", "Ett litet Linux att öva i",
        "Alpine Linux med en terminal i webbläsaren. Bra för att lära sig kommandoraden. Du kan inte ha sönder telefonens system härifrån.",
        listOf(
            "Installera program med apk add, till exempel apk add python3 git nano",
            "Skriva och köra egna skript från en riktig dator",
            "Nå filerna i Fildelning under /telefon",
        ),
        "alpine:3.22", 4, 7681, 9001,
        setup = "apk add --no-cache ttyd bash",
        command = listOf("ttyd", "-W", "-i", "127.0.0.1", "-p", "7681", "-w", "/root", "bash", "-l"),
        data = listOf("/root"),
    ),
    Recipe(
        "node-red", "Node-RED", "Automatisera genom att dra ihop block",
        "Koppla ihop prylar, webbtjänster och MQTT utan att skriva mycket kod. Vanligt i smarta hem.",
        listOf(
            "Tända en lampa när en sensor skickar ett meddelande",
            "Hämta väder eller elpris varje timme och skicka vidare det",
            "Lyssna på appens MQTT-server på 127.0.0.1",
        ),
        "nodered/node-red:latest-minimal", 125, 1880, 9002,
        command = listOf("-D", "uiHost=127.0.0.1"),
        data = listOf("/data"),
    ),
    Recipe(
        "gitea", "Gitea", "Ditt eget GitHub",
        "Spara kod med versionshistorik på telefonen. Första gången skapar du ett konto längst ner på sidan. Låt databasen stå på SQLite3.",
        listOf("Säkerhetskopiera projekt från datorn med git push", "Läsa kod, ärenden och ändringar i webbläsaren", "Dela privata projekt med andra i hushållet"),
        "gitea/gitea:1.24-rootless", 70, 3000, 9003,
        login = "Stäng av Kräv kod under Inställningar när du har skapat ditt konto. Git kan bara skicka en inloggning, och det ska vara den till Gitea.",
        hasAccounts = true,
        env = mapOf("GITEA__server__HTTP_ADDR" to "127.0.0.1", "GITEA__server__DISABLE_SSH" to "true"),
        data = listOf("/var/lib/gitea", "/etc/gitea"),
    ),
    Recipe(
        "memos", "Memos", "Anteckningar som du äger själv",
        "En snabb anteckningsbok i webbläsaren med taggar och sökning. Den som först öppnar sidan skapar ägarkontot.",
        listOf("Skriva ner idéer från alla dina enheter", "Söka bland gamla anteckningar", "Skriva med Markdown och bilder"),
        "neosmemo/memos:stable", 30, 5230, 9004,
        login = "Stäng av Kräv kod under Inställningar när du har skapat ditt konto, om du vill använda en app för Memos.",
        hasAccounts = true,
        env = mapOf("MEMOS_ADDR" to "127.0.0.1"),
        data = listOf("/var/opt/memos"),
    ),
    Recipe(
        "ntfy", "ntfy", "Skicka notiser från egna skript",
        "Ett enda anrop skickar en notis till alla som följer ett ämne.",
        listOf("Få veta när ett långt jobb på datorn är klart", "Ta emot larm från en server eller ett smart hem", "Följa ämnen direkt i webbläsaren"),
        "binwiederhier/ntfy:latest", 36, 2586, 9005,
        command = listOf("serve", "--listen-http", "127.0.0.1:2586", "--cache-file", "/var/cache/ntfy/cache.db"),
        data = listOf("/var/cache/ntfy"),
    ),
    Recipe(
        "redis", "Redis", "Snabb databas för egna program",
        "Sparar värden i minnet och på disk. För dig som bygger egna program och behöver en databas att testa mot.",
        listOf("Ansluta från datorn med redis-cli -h och telefonens adress", "Lära sig hur en databas och en kö fungerar", "Dela data mellan flera skript"),
        "redis:8-alpine", 45, 6379, 6379, web = false, scheme = "redis",
        login = "Koden är databasens lösenord.",
        command = listOf("redis-server", "--port", "{port}", "--requirepass", "{kod}", "--appendonly", "yes", "--dir", "/data"),
        data = listOf("/data"),
    ),
    Recipe(
        "ssh", "SSH", "Logga in från datorns terminal",
        "Ett litet Linux som du når med ssh från datorn. Det fungerar också med sftp och rsync.",
        listOf("Logga in med ssh root@ följt av telefonens adress", "Kopiera filer säkert med sftp eller rsync", "Göra en tunnel till andra enheter hemma"),
        "alpine:3.22", 4, 2222, 2222, web = false, scheme = "ssh",
        login = "Användaren heter root och lösenordet är koden.",
        setup = "apk add --no-cache dropbear openssh-sftp-server rsync bash",
        command = listOf("/bin/sh", "-c", "echo 'root:{kod}' | chpasswd && exec dropbear -F -E -R -p {port}"),
        data = listOf("/root", "/etc/dropbear"),
    ),
)

class BadCommandException(message: String) : Exception(message)

/** Det som går att läsa ut ur ett `docker run`-kommando. */
data class RunCommand(
    val image: String,
    val name: String? = null,
    val innerPort: Int? = null,
    val port: Int? = null,
    val command: List<String> = emptyList(),
    val entrypoint: String? = null,
    val env: Map<String, String> = emptyMap(),
    val data: List<String> = emptyList(),
    /** Delar som telefonen inte kan göra något med. */
    val ignored: List<String> = emptyList(),
)

private val switches = setOf(
    "-d", "--detach", "-i", "--interactive", "-t", "--tty", "-it", "-ti", "-dit", "-itd", "-id", "-td", "-dt", "-di", "--rm", "--init", "--privileged", "--read-only",
    "-P", "--publish-all", "-q", "--quiet", "--no-healthcheck",
)
private val withValue = setOf(
    "-h", "--hostname", "-l", "--label", "-m", "--memory", "-u", "--user", "-w", "--workdir", "--restart", "--network", "--net", "--platform", "--pull",
    "--cpus", "--memory-swap", "--memory-reservation", "--shm-size", "--cap-add", "--cap-drop", "--device", "--dns", "--add-host", "--log-driver", "--log-opt", "--security-opt",
    "--sysctl", "--tmpfs", "--ulimit", "--gpus", "--link", "--ip", "--mac-address", "--stop-timeout", "--stop-signal", "--pid", "--ipc", "--expose", "--env-file", "--network-alias",
    "--health-cmd", "--health-interval", "--health-retries", "--health-timeout", "--group-add", "--userns", "--runtime",
)
private val worthMentioning = setOf("--privileged", "--device", "--gpus", "--cap-add", "--network", "--net", "--link", "--env-file")

/** Läser ett `docker run`-kommando från en guide, eller bara namnet på en avbild. */
fun parseRunCommand(text: String): RunCommand {
    val words = ArrayDeque(splitWords(text))
    if (words.firstOrNull() == "sudo") words.removeFirst()
    if (words.firstOrNull() == "docker" || words.firstOrNull() == "podman") {
        words.removeFirst()
        if (words.firstOrNull() == "container") words.removeFirst()
        when (val verb = words.removeFirstOrNull()) {
            "run", "create", "pull" -> Unit
            "compose" -> throw BadCommandException("Docker Compose stöds inte. Lägg till varje avbild för sig.")
            else -> throw BadCommandException("Klistra in ett kommando som börjar med docker run, inte docker ${verb.orEmpty()}.")
        }
    }
    var name: String? = null
    var entrypoint: String? = null
    val ports = ArrayList<Pair<Int?, Int>>()
    val env = LinkedHashMap<String, String>()
    val data = ArrayList<String>()
    val ignored = LinkedHashSet<String>()
    while (words.firstOrNull()?.startsWith("-") == true) {
        val word = words.removeFirst()
        if (word in switches || word.substringBefore('=') in switches) {
            if (word in worthMentioning) ignored += word
            continue
        }
        // -p80:80 och --publish=80:80 är samma sak som -p 80:80.
        val short = word.length > 2 && !word.startsWith("--")
        val flag = if (short) word.take(2) else word.substringBefore('=')
        val value = when {
            short -> word.drop(2).removePrefix("=")
            '=' in word -> word.substringAfter('=')
            else -> words.removeFirstOrNull() ?: throw BadCommandException("Det saknas något efter $word.")
        }
        when (flag) {
            "--name" -> name = value
            "--entrypoint" -> entrypoint = value
            "-e", "--env" -> env[value.substringBefore('=')] = value.substringAfter('=', "")
            "-p", "--publish" -> {
                if (value.endsWith("/udp")) { ignored += "-p $value"; continue }
                val parts = value.substringBefore('/').split(':')
                val inner = parts.last().toIntOrNull() ?: throw BadCommandException("Porten $value går inte att läsa.")
                ports += parts.dropLast(1).lastOrNull()?.toIntOrNull() to inner
            }
            "-v", "--volume" -> data += value.split(':').let { it.getOrNull(1) ?: it[0] }
            "--mount" -> value.split(',').firstOrNull { it.substringBefore('=') in setOf("target", "dst", "destination") }?.let { data += it.substringAfter('=') }
            in withValue -> if (flag in worthMentioning) ignored += flag
            else -> throw BadCommandException("Appen känner inte igen $flag. Ta bort den delen och försök igen.")
        }
    }
    val image = words.removeFirstOrNull() ?: throw BadCommandException("Skriv namnet på en avbild, till exempel nginx.")
    if (ImageName.parse(image) == null) throw BadCommandException("$image är inte ett giltigt namn på en avbild.")
    ports.drop(1).forEach { ignored += "-p ${it.second}" }
    return RunCommand(
        image, name, ports.firstOrNull()?.second, ports.firstOrNull()?.first, words.toList(), entrypoint?.ifEmpty { null }, env,
        data.filter { it.startsWith("/") && !it.endsWith(".sock") }.distinct(), ignored.toList(),
    )
}

/** Delar upp text i ord som ett skal gör, med citattecken och omvända snedstreck. */
fun splitWords(text: String): List<String> {
    val words = ArrayList<String>()
    val word = StringBuilder()
    var inWord = false
    var quote: Char? = null
    var i = 0
    while (i < text.length) {
        val c = text[i++]
        when {
            quote != null && c == quote -> quote = null
            quote == '\'' -> word.append(c)
            c == '\\' && i < text.length -> {
                val next = text[i++]
                // Omvänt snedstreck sist på raden betyder att kommandot fortsätter på nästa.
                if (next == '\r' && i < text.length && text[i] == '\n') i++
                else if (next != '\n') { word.append(next); inWord = true }
            }
            quote != null -> word.append(c)
            c == '\'' || c == '"' -> { quote = c; inWord = true }
            c.isWhitespace() -> if (inWord) { words += word.toString(); word.clear(); inWord = false }
            else -> { word.append(c); inWord = true }
        }
    }
    if (quote != null) throw BadCommandException("Ett citattecken saknar sitt par.")
    if (inWord) words += word.toString()
    return words
}
