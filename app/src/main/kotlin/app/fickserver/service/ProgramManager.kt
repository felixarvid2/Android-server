package app.fickserver.service

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import app.fickserver.app
import app.fickserver.data.Settings
import app.fickserver.engine.ActivityLog
import app.fickserver.engine.PortInUseException
import app.fickserver.engine.PublicMethod
import app.fickserver.engine.ServerType
import app.fickserver.engine.requireFreePort
import app.fickserver.programs.Gate
import app.fickserver.programs.Guest
import app.fickserver.programs.ImageName
import app.fickserver.programs.NoSuchImageException
import app.fickserver.programs.NotRunnableException
import app.fickserver.programs.Program
import app.fickserver.programs.Recipe
import app.fickserver.programs.Registry
import app.fickserver.programs.RunCommand
import app.fickserver.programs.TooManyDownloadsException
import app.fickserver.programs.UnsupportedImageException
import app.fickserver.programs.WrongProcessorException
import app.fickserver.programs.deleteTree
import app.fickserver.programs.recipes
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.coroutineContext

sealed interface ProgramState {
    data object Off : ProgramState

    /** [progress] är null när det inte går att säga hur långt det är kvar. */
    data class Installing(val step: String, val progress: Float? = null) : ProgramState
    data object Starting : ProgramState
    data object Running : ProgramState
    data class Failed(val message: String) : ProgramState

    val active get() = this is Installing || this is Starting || this is Running
}

/** Hämtar, startar och stoppar program ur Docker-avbilder. */
class ProgramManager(private val context: Context, private val settings: Settings, private val publicAccess: PublicAccess) {
    private class Instance(val process: Process, val program: Program, @Volatile var gate: Gate?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Oväntat fel i ett program", e) })
    private val base = File(context.filesDir, "p")
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val instances = ConcurrentHashMap<String, Instance>()
    private val installs = ConcurrentHashMap<String, Job>()
    private val logs = ConcurrentHashMap<String, ActivityLog>()
    private val outputs = ConcurrentHashMap<String, MutableStateFlow<List<String>>>()

    private val state = MutableStateFlow(emptyMap<String, ProgramState>())
    val states = state.asStateFlow()

    private val installedState = MutableStateFlow(settings.programs.value.filter { Guest.isInstalled(File(base, it.id)) }.map { it.id }.toSet())
    val installed = installedState.asStateFlow()

    val active get() = states.value.filterValues { it.active }.keys

    /** De som ska startas igen om Android stänger appen. */
    val started get() = states.value.filterValues { it is ProgramState.Starting || it is ProgramState.Running }.keys

    /** Program som blev kvar när appen stängdes håller i sina portar. Inget nytt får starta innan de är borta. */
    private val cleanup = scope.launch {
        val left = processes().filter { it.command.startsWith(File(context.applicationInfo.nativeLibraryDir, "libproot.so").path) }.map { it.pid }.toSet()
        if (left.isNotEmpty()) killTrees(left)
    }

    fun log(id: String) = logs.getOrPut(id) { ActivityLog() }
    fun output(id: String) = outputs.getOrPut(id) { MutableStateFlow(emptyList()) }.asStateFlow()

    private fun lock(id: String) = locks.getOrPut(id) { Mutex() }
    private fun set(id: String, new: ProgramState) = state.update { it + (id to new) }
    private fun state(id: String) = states.value[id] ?: ProgramState.Off

    private fun guest(id: String) = Guest(
        File(base, id), File(context.applicationInfo.nativeLibraryDir), context.app.servers.ownFolder(ServerType.FILES).apply { mkdirs() }, dns(),
    )

    private fun dns(): List<String> {
        val connectivity = context.getSystemService<ConnectivityManager>()
        val own = connectivity?.getLinkProperties(connectivity.activeNetwork)?.dnsServers.orEmpty().mapNotNull { it.hostAddress }.filter { '%' !in it }
        return (own + listOf("1.1.1.1", "8.8.8.8")).distinct().take(3)
    }

    fun size(id: String) = guest(id).size

    // --- Lägga till och ta bort ---

    fun add(recipe: Recipe): String = settings.program(recipe.id)?.id ?: Program(
        recipe.id, recipe.name, recipe.image, recipe.id, recipe.innerPort, recipe.port, recipe.web,
        // Program utan webbsida har inget som stoppar den som gissar snabbt, så de får en lång kod direkt.
        if (recipe.web) Settings.newCode() else Settings.newStrongCode(),
        recipe.command, null, recipe.env, recipe.data,
    ).also { program ->
        settings.updatePrograms { it + program }
        install(program.id)
    }.id

    fun add(run: RunCommand, innerPort: Int?, web: Boolean): String {
        val taken = settings.programs.value
        val name = (run.name ?: run.image.substringBefore('@').substringAfterLast('/').substringBefore(':')).take(40)
        val id = generateSequence(1) { it + 1 }.map { "egen$it" }.first { id -> taken.none { it.id == id } }
        val ports = taken.map { it.port } + recipes.map { it.port } + ServerType.entries.map { settings.config(it).port }
        val port = if (web) generateSequence(9100) { it + 1 }.first { it !in ports && it != innerPort } else innerPort?.let(Guest::realPort) ?: 0
        val program = Program(
            id, name, run.image, null, innerPort, port, web, if (web) Settings.newCode() else null,
            run.command, run.entrypoint, run.env, run.data,
        )
        settings.updatePrograms { it + program }
        install(id)
        return id
    }

    fun remove(id: String) {
        installs.remove(id)?.cancel()
        set(id, ProgramState.Off)
        settings.updatePrograms { all -> all.filterNot { it.id == id } }
        installedState.update { it - id }
        scope.launch {
            lock(id).withLock {
                close(id)
                deleteTree(File(base, id).toPath())
                state.update { it - id }
                outputs.remove(id)
                logs.remove(id)
            }
        }
    }

    /** Hämtar avbilden, eller en nyare version av den. Användarens data ligger kvar. */
    fun install(id: String) {
        if (state(id) is ProgramState.Installing || settings.program(id) == null) return
        val startAfter = state(id).active || !guest(id).isInstalled
        set(id, ProgramState.Installing("Letar upp avbilden"))
        if (!keepAlive(id)) return
        installs[id] = scope.launch {
            try {
                lock(id).withLock {
                    close(id)
                    val program = settings.program(id) ?: return@launch
                    installedState.update { it - id }
                    download(program)
                    installedState.update { it + id }
                }
                set(id, ProgramState.Off)
                if (startAfter) start(id)
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                Log.w(TAG, "$id kunde inte hämtas", e)
                set(id, ProgramState.Failed(explain(e)))
            }
        }
    }

    fun cancelInstall(id: String) {
        installs.remove(id)?.cancel()
        set(id, ProgramState.Off)
    }

    private suspend fun download(program: Program) {
        val name = ImageName.parse(program.image) ?: throw NoSuchImageException()
        val registry = Registry(name, architecture())
        val image = runInterruptible { registry.image() }
        // Uppackat tar en avbild ungefär tre gånger så mycket plats som hämtningen.
        val needed = image.size * 3 + 50_000_000
        base.mkdirs()
        if (base.usableSpace < needed) throw NoRoomException(needed)
        val guest = guest(program.id)
        val root = guest.prepareInstall()
        var done = 0L
        var shown = -1L
        val total = image.size.coerceAtLeast(1)
        for (layer in image.layers) {
            var tries = 0
            while (true) {
                try {
                    runInterruptible {
                        registry.unpack(layer, root) { read ->
                            val percent = (done + read) * 100 / total
                            if (percent != shown) {
                                shown = percent
                                if (Thread.interrupted()) throw InterruptedException()
                                state.update {
                                    if (it[program.id] !is ProgramState.Installing) it
                                    else it + (program.id to ProgramState.Installing("Hämtar ${megabytes(done + read)} av ${megabytes(total)}", (done + read).toFloat() / total))
                                }
                            }
                        }
                    }
                    break
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    // Nätet kan svaja under en lång hämtning. Lagret packas upp från början igen.
                    if (++tries == 4) throw e
                    Log.w(TAG, "Försöker hämta lagret igen", e)
                    delay(3_000L * tries)
                }
            }
            done += layer.size
        }
        set(program.id, ProgramState.Installing("Gör i ordning"))
        guest.finishInstall(image.config, program.data)
        recipes.firstOrNull { it.id == program.recipe }?.setup?.let { setup ->
            val (code, text) = run(program, setup, 600)
            if (code != 0) {
                guest.prepareInstall()
                throw SetupException(text.lines().lastOrNull { it.isNotBlank() }.orEmpty())
            }
        }
        // En egen avbild utan angiven port får den som avbilden själv uppger.
        if (program.innerPort == null) image.config.ports.firstOrNull()?.let { port ->
            settings.updatePrograms { all -> all.map { if (it.id == program.id && it.innerPort == null) it.copy(innerPort = port, port = if (it.web) it.port else Guest.realPort(port)) else it } }
        }
    }

    // --- Starta och stoppa ---

    fun start(id: String, resume: Boolean = false) {
        if (state(id).active || settings.program(id) == null) return
        if (!guest(id).isInstalled) return install(id)
        if (!resume) edit(id) { it.copy(publicBy = null) }
        set(id, ProgramState.Starting)
        if (keepAlive(id)) sync(id)
    }

    fun stop(id: String) {
        edit(id) { it.copy(publicBy = null) }
        set(id, ProgramState.Off)
        sync(id)
    }

    fun toggle(id: String) = when {
        state(id) is ProgramState.Installing -> cancelInstall(id)
        state(id).active -> stop(id)
        else -> start(id)
    }

    fun stopAll() = active.forEach { if (state(it) is ProgramState.Installing) cancelInstall(it) else stop(it) }

    fun configure(id: String, change: (Program) -> Program) {
        edit(id, change)
        if (state(id) is ProgramState.Starting || state(id) is ProgramState.Running) sync(id)
    }

    fun publish(id: String, method: PublicMethod?) = configure(id) {
        val weak = it.password != null && !Settings.isStrong(it.password) || it.password == null && it.web && !it.mayBeOpen
        it.copy(publicBy = method, password = if (method != null && weak) Settings.newStrongCode() else it.password)
    }

    fun retryPublish(id: String) = publishNow(id, retry = true)

    private fun publishNow(id: String, retry: Boolean = false) {
        val program = settings.program(id)?.takeIf { state(id) is ProgramState.Running }
        publicAccess.update("program:$id", program?.publicBy?.let { PublicAccess.Wish(it, program.port, program.scheme) }, retry)
    }

    private fun edit(id: String, change: (Program) -> Program) = settings.updatePrograms { all -> all.map { if (it.id == id) change(it) else it } }

    private fun keepAlive(id: String): Boolean = try {
        ContextCompat.startForegroundService(context, Intent(context, HostService::class.java))
        true
    } catch (e: IllegalStateException) {
        Log.w(TAG, "Tjänsten fick inte starta", e)
        set(id, ProgramState.Failed("Android tillät inte att programmet startades i bakgrunden. Öppna appen och försök igen."))
        false
    }

    /** Får verkligheten att stämma med önskat läge, precis som i [ServerManager]. */
    private fun sync(id: String) = scope.launch {
        lock(id).withLock {
            val program = settings.program(id)
            val wanted = program != null && started.contains(id)
            val old = instances[id]
            if (!wanted || old != null && !sameProcess(old.program, program)) close(id)
            if (wanted) try {
                val instance = instances[id] ?: open(program)
                if (program.web && program.innerPort != null && (instance.gate == null || old?.program?.let { it.port == program.port && it.password == program.password } != true)) {
                    instance.gate?.close()
                    instance.gate = Gate(id, program.port, Guest.realPort(program.innerPort), program.password, settings.secret, log(id), hidesOrigin = program.recipe == "gitea") { settings.program(id)?.publicBy != null }.also { it.start() }
                }
                instances[id] = Instance(instance.process, program, instance.gate)
                state.update { if (it[id] is ProgramState.Starting) it + (id to ProgramState.Running) else it }
            } catch (e: Exception) {
                Log.w(TAG, "$id kunde inte starta", e)
                close(id)
                state.update { if (it[id]?.active == true) it + (id to ProgramState.Failed(explain(e))) else it }
            }
            publishNow(id)
        }
    }

    private fun sameProcess(a: Program, b: Program) = a.innerPort == b.innerPort && a.entrypoint == b.entrypoint && a.web == b.web &&
        a.command.map(a::fill) == b.command.map(b::fill) && a.env.mapValues { a.fill(it.value) } == b.env.mapValues { b.fill(it.value) }

    private suspend fun open(program: Program): Instance {
        cleanup.join()
        val port = program.listensOn?.let(Guest::realPort)
        port?.let(::requireFreePort)
        if (program.web && program.innerPort != null) requireFreePort(program.port)
        val lines = outputs.getOrPut(program.id) { MutableStateFlow(emptyList()) }.apply { value = emptyList() }
        val process = guest(program.id).process(program).start()
        process.outputStream.close()
        val instance = Instance(process, program, null)
        instances[program.id] = instance
        thread(isDaemon = true, name = "utskrift-${program.id}") {
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    lines.update { (it + clean(line)).takeLast(300) }
                }
            } catch (_: IOException) {
                // Strömmen stängs när programmet stoppas.
            }
            val code = process.waitFor()
            if (instances[program.id]?.process === process && state(program.id) is ProgramState.Running) {
                Log.w(TAG, "${program.id} avslutades med $code")
                // Användaren kan trycka på stopp precis nu, och det ska alltid vinna.
                fun change(new: ProgramState) = state.update { if (it[program.id] is ProgramState.Running) it + (program.id to new) else it }
                if (mayRestart(program.id)) {
                    log(program.id).add(program.name, "stannade och startades om")
                    change(ProgramState.Starting)
                    scope.launch {
                        lock(program.id).withLock { close(program.id) }
                        delay(2_000)
                        sync(program.id)
                    }
                } else {
                    change(ProgramState.Failed("Programmet stannar hela tiden. Se vad det skrev längre ner."))
                    sync(program.id)
                }
            }
        }
        // Första starten kan ta lång tid när programmet skapar sina filer.
        repeat(if (port == null) 4 else 1_200) {
            if (state(program.id) !is ProgramState.Starting && state(program.id) !is ProgramState.Running) return instance
            if (hasExited(process)) throw ExitedException(lines.value.lastOrNull { it.isNotBlank() }.orEmpty())
            if (port != null && answers(port)) return instance
            delay(250)
        }
        if (port != null) throw SilentException(program.listensOn!!)
        return instance
    }

    private val restarts = ConcurrentHashMap<String, List<Long>>()

    /** Ett program som kraschar startas om, men högst tre gånger på tio minuter. Annars är något fel på riktigt. */
    private fun mayRestart(id: String): Boolean {
        val now = System.nanoTime()
        val recent = restarts[id].orEmpty().filter { now - it < 600_000_000_000 }
        restarts[id] = recent + now
        return recent.size < 3
    }

    private fun hasExited(process: Process) = try { process.exitValue(); true } catch (_: IllegalThreadStateException) { false }

    private fun answers(port: Int) = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
        true
    } catch (_: IOException) {
        false
    }

    private fun close(id: String) {
        val instance = instances.remove(id) ?: return
        instance.gate?.close()
        val pid = pidOf(instance.process)
        if (pid != null) killTrees(setOf(pid))
        instance.process.destroy()
        if (!instance.process.waitFor(2, TimeUnit.SECONDS)) instance.process.destroyForcibly()
    }

    /** Kör ett kommando i programmets miljö. Ger svarskoden och det som skrevs ut. */
    suspend fun run(program: Program, command: String, seconds: Long): Pair<Int, String> = withContext(Dispatchers.IO) {
        val process = guest(program.id).process(program, command).start()
        process.outputStream.close()
        val text = StringBuilder()
        val reader = thread(isDaemon = true) {
            try {
                process.inputStream.bufferedReader().forEachLine { synchronized(text) { if (text.length < 100_000) text.appendLine(clean(it)) } }
            } catch (_: IOException) {
                // Avbrutet.
            }
        }
        try {
            val done = runInterruptible { process.waitFor(seconds, TimeUnit.SECONDS) }
            reader.join(1_000)
            if (done) process.exitValue() to synchronized(text) { text.toString() }
            else -1 to synchronized(text) { "${text}Avbröts efter $seconds sekunder." }
        } finally {
            pidOf(process)?.let { killTrees(setOf(it)) }
            process.destroyForcibly()
        }
    }

    // --- Processer ---

    /** Android har ingen öppen väg till processens nummer, men det står i dess beskrivning. */
    private fun pidOf(process: Process): Int? = Regex("""pid=(\d+)""").find(process.toString())?.groupValues?.get(1)?.toInt()
        ?: runCatching { process.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(process) }.getOrNull()

    /** Ber processerna sluta, väntar lite så att de hinner spara, och tvingar sedan de som är kvar. */
    private fun killTrees(roots: Set<Int>) {
        val all = processes()
        val family = LinkedHashSet<Int>()
        fun collect(parents: Set<Int>) {
            val children = all.filter { it.parent in parents && it.pid !in family && it.pid !in roots }.map { it.pid }.toSet()
            if (children.isEmpty()) return
            family += children
            collect(children)
        }
        collect(roots)
        family.forEach { kill(it, OsConstants.SIGTERM) }
        val deadline = System.nanoTime() + 5_000_000_000
        while (System.nanoTime() < deadline && family.any { File("/proc/$it").exists() }) Thread.sleep(50)
        (family + roots).filter { File("/proc/$it").exists() }.forEach { kill(it, OsConstants.SIGKILL) }
    }

    private class Running(val pid: Int, val parent: Int, val command: String)

    private fun processes(): List<Running> = File("/proc").listFiles().orEmpty().mapNotNull { folder ->
        val pid = folder.name.toIntOrNull() ?: return@mapNotNull null
        try {
            // Namnet står inom parentes och kan innehålla vad som helst, så läs efter den sista.
            val parent = File(folder, "stat").readText().substringAfterLast(") ").split(' ')[1].toInt()
            Running(pid, parent, File(folder, "cmdline").readText().replace('\u0000', ' '))
        } catch (_: IOException) {
            null
        }
    }

    private fun kill(pid: Int, signal: Int) = try {
        Os.kill(pid, signal)
    } catch (_: ErrnoException) {
        // Den hann sluta själv.
    }

    private fun architecture() = when (Build.SUPPORTED_ABIS.first()) {
        "arm64-v8a" -> "arm64"
        "x86_64" -> "amd64"
        "armeabi-v7a" -> "arm"
        else -> throw WrongProcessorException()
    }

    private class NoRoomException(val needed: Long) : IOException()
    private class SetupException(message: String) : IOException(message)
    private class ExitedException(message: String) : IOException(message)
    private class SilentException(val port: Int) : IOException()

    private fun explain(e: Exception) = when (e) {
        is NoSuchImageException -> "Avbilden finns inte, eller så är den privat. Kontrollera stavningen."
        is WrongProcessorException -> "Avbilden finns inte för den här telefonens processor. Leta efter en version för ${runCatching { architecture() }.getOrDefault("ARM")}."
        is TooManyDownloadsException -> "Docker Hub tar inte emot fler hämtningar från ditt nätverk just nu. Vänta en stund, eller byt mellan wifi och mobildata."
        is UnsupportedImageException -> "${e.message}."
        is NoRoomException -> "Det behövs ungefär ${megabytes(e.needed)} ledigt utrymme. Ta bort något och försök igen."
        is SetupException -> "Installationen avbröts. ${e.message}".trim()
        is NotRunnableException -> "Avbilden har inget eget program att starta. Skriv ett kommando under Inställningar."
        is ExitedException -> "Programmet avslutades direkt. ${e.message}".trim()
        is SilentException -> "Programmet svarar inte på port ${e.port}. Kontrollera porten under Inställningar."
        is PortInUseException -> "Port ${e.port} används redan av något annat. Välj en annan port under Inställningar."
        is UnknownHostException -> "Ingen kontakt med internet."
        else -> "Hämtningen avbröts. Kontrollera nätet och försök igen."
    }

    private companion object {
        const val TAG = "Fickserver"
        val escapes = Regex("\u001B\\[[0-9;?]*[A-Za-z]")
        fun clean(line: String) = line.replace(escapes, "").take(1_000)
    }
}

fun megabytes(bytes: Long) = if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "${(bytes + 500_000) / 1_000_000} MB"
