package app.fickserver.programs

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Det som behöver sparas från avbilden för att kunna starta den igen. */
@Serializable
data class Installed(
    val command: List<String>,
    val entrypoint: List<String>,
    val env: Map<String, String>,
    val workDir: String,
    val user: String,
    val data: List<String>,
)

class NotRunnableException : IOException("Avbilden har inget kommando att starta")

/**
 * Mappen där ett program bor, och kommandot som startar det. proot får programmet att tro att mappen
 * är hela datorn. Till skillnad från Docker är det ingen säkerhetsgräns.
 */
class Guest(val home: File, private val nativeLibs: File, private val shared: File, private val dns: List<String>) {
    // Korta namn, eftersom adressen till en socket får vara högst 108 tecken.
    private val root = File(home, "r")
    private val data = File(home, "d")
    private val temp = File(home, "t")
    private val about = File(home, "avbild.json")
    private val libs = File(home.parentFile, "lib")

    val isInstalled get() = about.exists()

    val size: Long get() {
        var total = 0L
        home.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.forEach { if (!Files.isSymbolicLink(it.toPath()) && it.isFile) total += it.length() }
        return total
    }

    /** Tömmer programmet men behåller användarens data. */
    fun prepareInstall(): File {
        about.delete()
        deleteTree(root.toPath())
        root.mkdirs()
        return root
    }

    fun finishInstall(config: ImageConfig, extraData: List<String>) {
        val kept = (config.volumes + extraData).map { "/" + it.trim('/') }.distinct().filter { it != "/" }
        kept.forEach { path ->
            val inside = resolveInRoot(root.toPath(), path).toFile()
            val outside = File(data, path.trim('/').replace('/', '_'))
            // Det som följer med avbilden är startinnehållet, precis som för en ny volym i Docker.
            if (!outside.exists()) {
                data.mkdirs()
                if (inside.isDirectory) Files.move(inside.toPath(), outside.toPath(), StandardCopyOption.ATOMIC_MOVE) else outside.mkdirs()
            }
            inside.mkdirs()
        }
        listOf("dev", "proc", "sys", "tmp", "telefon").forEach { resolveInRoot(root.toPath(), it).toFile().mkdirs() }
        if (config.workDir != "/") resolveInRoot(root.toPath(), config.workDir).toFile().mkdirs()
        about.writeText(Json.encodeToString(Installed(config.command, config.entrypoint, config.env, config.workDir, config.user, kept)))
    }

    /** Kommandot som startar programmet, eller [shell] om något annat ska köras i samma miljö. */
    fun process(program: Program, shell: String? = null): ProcessBuilder {
        val image = Json.decodeFromString<Installed>(about.readText())
        val own = program.command.map(program::fill)
        val command = when {
            shell != null -> listOf("/bin/sh", "-c", shell)
            program.entrypoint != null -> listOf(program.entrypoint) + own
            // Ett eget kommando ersätter avbildens, men avbildens startprogram körs fortfarande före. Så gör Docker också.
            else -> image.entrypoint + own.ifEmpty { image.command }
        }.ifEmpty { throw NotRunnableException() }
        prepareFiles()
        val (ids, userHome) = user(if (shell != null) "" else image.user)
        val line = buildList {
            add(File(nativeLibs, "libproot.so").path)
            add("--kill-on-exit")
            add("--link2symlink")
            add("--sysvipc")
            add("-L")
            // Portar under 1024 kräver rot, så programmet får en högre port i smyg. Se [realPort].
            add("-p")
            add("-i"); add(ids)
            add("-r"); add(root.path)
            listOf("/dev", "/proc", "/sys").forEach { add("-b"); add(it) }
            add("-b"); add("/dev/urandom:/dev/random")
            add("-b"); add("${File(temp, "shm").path}:/dev/shm")
            add("-b"); add("/proc/self/fd:/dev/fd")
            fakes().forEach { (path, file) -> if (!File(path).canRead()) { add("-b"); add("${file.path}:$path") } }
            if (shared.isDirectory) { add("-b"); add("${shared.path}:/telefon") }
            image.data.forEach { add("-b"); add("${File(data, it.trim('/').replace('/', '_')).path}:$it") }
            add("-w"); add(image.workDir)
            addAll(command)
        }
        return ProcessBuilder(line).directory(home).redirectErrorStream(true).also { builder ->
            val env = builder.environment()
            env.clear()
            env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            env["HOME"] = userHome
            env["TERM"] = "xterm-256color"
            env["LANG"] = "C.UTF-8"
            env.putAll(gitEnv)
            env.putAll(image.env)
            program.env.forEach { (key, value) -> env[key] = program.fill(value) }
            env["PROOT_LOADER"] = File(nativeLibs, "libproot-loader.so").path
            env["PROOT_TMP_DIR"] = temp.path
            // proot själv behöver biblioteket. Mappen finns inte inuti avbilden, så programmet märker inget.
            env["LD_LIBRARY_PATH"] = listOfNotNull(libs.path, nativeLibs.path, env["LD_LIBRARY_PATH"]).joinToString(":")
        }
    }

    private fun prepareFiles() {
        deleteTree(temp.toPath())
        File(temp, "shm").mkdirs()
        // proot letar efter det här namnet, men i en app får bibliotek bara sluta på .so.
        libs.mkdirs()
        val link = File(libs, "libtalloc.so.2").toPath()
        if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) Files.delete(link)
        Files.createSymbolicLink(link, File(nativeLibs, "libtalloc.so").toPath())

        val etc = resolveInRoot(root.toPath(), "etc").toFile().apply { mkdirs() }
        write(File(etc, "resolv.conf"), dns.joinToString("") { "nameserver $it\n" })
        write(File(etc, "hosts"), "127.0.0.1 localhost\n::1 localhost\n")
        // Samma inställning som i [gitEnv], för den som loggar in med SSH och får en ny miljö.
        File(etc, "gitconfig").let { if (!it.exists()) write(it, "[core]\n\tcreateObject = rename\n") }
    }

    private fun write(file: File, text: String) {
        if (Files.isSymbolicLink(file.toPath())) Files.delete(file.toPath())
        file.writeText(text)
    }

    /** Android döljer en del av /proc för appar. Många program vägrar starta utan de filerna. */
    private fun fakes(): Map<String, File> {
        val folder = File(home.parentFile, "proc").apply { mkdirs() }
        val cores = Runtime.getRuntime().availableProcessors()
        val cpu = "10 0 10 1000 0 0 0 0 0 0"
        return mapOf(
            "/proc/loadavg" to "0.10 0.10 0.10 1/100 1000\n",
            "/proc/stat" to "cpu  $cpu\n" + (0 until cores).joinToString("") { "cpu$it $cpu\n" } + "intr 0\nctxt 0\nbtime 1700000000\nprocesses 100\nprocs_running 1\nprocs_blocked 0\n",
            "/proc/uptime" to "10000.00 10000.00\n",
            "/proc/version" to "Linux version 6.1.0 (fickserver) #1 SMP\n",
            "/proc/vmstat" to "nr_free_pages 100000\n",
            "/proc/sys/kernel/cap_last_cap" to "40\n",
            "/proc/sys/net/core/somaxconn" to "4096\n",
            "/proc/sys/vm/overcommit_memory" to "1\n",
        ).mapValues { (path, text) ->
            File(folder, path.removePrefix("/proc/").replace('/', '_')).also { if (!it.exists()) it.writeText(text) }
        }
    }

    /** Slår upp användaren som avbilden vill köra som. Ger "uid:gid" och hemmappen. */
    private fun user(wanted: String): Pair<String, String> {
        val name = wanted.substringBefore(':').ifEmpty { "0" }
        val group = wanted.substringAfter(':', "")
        val line = lines("etc/passwd").firstOrNull { it[0] == name || it.getOrNull(2) == name }
        val uid = line?.getOrNull(2) ?: name.toIntOrNull()?.toString() ?: "0"
        val gid = when {
            group.isEmpty() -> line?.getOrNull(3) ?: "0"
            group.toIntOrNull() != null -> group
            else -> lines("etc/group").firstOrNull { it[0] == group }?.getOrNull(2) ?: "0"
        }
        return "$uid:$gid" to (line?.getOrNull(5)?.ifEmpty { null } ?: if (uid == "0") "/root" else "/")
    }

    private fun lines(path: String): List<List<String>> {
        val file = resolveInRoot(root.toPath(), path).toFile()
        return if (file.isFile) file.readLines().filter { ':' in it }.map { it.split(':') } else emptyList()
    }

    companion object {
        fun isInstalled(home: File) = File(home, "avbild.json").exists()

        /**
         * Android tillåter inte hårda länkar, så proot gör symboliska av dem. Git länkar nya objekt från en
         * mapp som sedan tas bort, och då försvinner innehållet. Med rename flyttas filerna i stället.
         */
        private val gitEnv = mapOf("GIT_CONFIG_COUNT" to "1", "GIT_CONFIG_KEY_0" to "core.createObject", "GIT_CONFIG_VALUE_0" to "rename")

        /** proot -p lägger på 2000 på portar som annars kräver rot. */
        fun realPort(port: Int) = if (port < 1024) port + 2000 else port
    }
}
