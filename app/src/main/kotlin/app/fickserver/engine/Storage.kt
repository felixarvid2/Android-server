package app.fickserver.engine

import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet
import java.util.UUID
import java.util.zip.ZipInputStream

data class Entry(val name: String, val isDir: Boolean, val size: Long, val modified: Long)

/**
 * Mappen en server delar ut. Sökvägar är alltid relativa till roten, åtskilda med "/" och
 * redan städade av [cleanPath]. Tom sträng är roten.
 */
interface Storage {
    fun stat(path: String): Entry?

    /** Som [stat], men svaret får vara [maxAge] millisekunder gammalt. För sådant som frågas väldigt ofta. */
    fun peek(path: String, maxAge: Long = 60_000): Entry? = stat(path)
    fun list(path: String): List<Entry>

    /** Strömmen ska kunna hoppa framåt snabbt med skip(), annars blir spolning i video långsam. */
    fun open(path: String): InputStream

    /** Skapar filen, eller ersätter den om den redan finns. */
    fun create(path: String): OutputStream

    /** Fortsätter sist i en fil som redan finns. */
    fun append(path: String): OutputStream
    fun mkdir(path: String)
    fun delete(path: String)
    fun rename(from: String, to: String)

    /** Låter en färdig fil ta en annans plats. Den gamla finns kvar tills den nya är på plats. */
    fun replace(from: String, to: String)

    /** Sant om två sökvägar leder till samma fil. Telefonens lagring skiljer inte på stora och små bokstäver. */
    fun isSame(a: String, b: String): Boolean = a == b

    /** Ledigt utrymme i byte, eller null om det inte går att veta. */
    fun free(): Long? = null
}

class BadPathException : IOException("Ogiltig sökväg")

/** Städar en sökväg från nätet. ".." och nolltecken avvisas så att ingen kan lämna den delade mappen. */
fun cleanPath(raw: String): String {
    val parts = raw.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
    if (parts.any { it == ".." || it.contains('\u0000') }) throw BadPathException()
    return parts.joinToString("/")
}

fun childPath(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"
fun parentPath(path: String) = path.substringBeforeLast('/', "")
fun fileName(path: String) = path.substringAfterLast('/')

/** Gör ett filnamn säkert att spara, eller null om inget vettigt blir kvar. */
fun safeFileName(raw: String): String? {
    val name = raw.replace('\\', '/').substringAfterLast('/')
        .map { if (it.code < 32 || it in ":*?\"<>|") '_' else it }.joinToString("").trim()
    // Filsystemen räknar byte, och ett å är två och en emoji fyra.
    var kept = name.takeLast(200)
    while (kept.toByteArray().size > 200) kept = kept.drop(if (kept[0].isHighSurrogate()) 2 else 1)
    return kept.takeIf { it.isNotEmpty() && it != "." && it != ".." && !isPartial(it) && !inTrash(it) }
}

/** "bild.jpg" blir "bild (1).jpg" om namnet är upptaget, så att uppladdningar aldrig skriver över något. */
fun Storage.freeName(folder: String, name: String): String {
    if (peek(childPath(folder, name)) == null) return name
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    fun numbered(n: Int) = "${name.substring(0, dot)} ($n)${name.substring(dot)}"
    fun taken(n: Int) = peek(childPath(folder, numbered(n))) != null
    // Kamerans "image.jpg" kan finnas i tusental. Hoppa framåt tills något är ledigt och leta sedan bakåt.
    var high = 1
    while (taken(high)) high *= 2
    var low = high / 2
    while (high - low > 1) {
        val middle = (low + high) / 2
        if (taken(middle)) low = middle else high = middle
    }
    return numbered(high)
}

// ---------- Filer som är på väg in ----------

private const val PARTIAL_START = ".fickserver-"
private const val PARTIAL_END = ".del"

/** Namnet på en fil medan den tas emot. Den får sitt riktiga namn först när allt har kommit fram. */
fun partialName(key: String) = "$PARTIAL_START$key$PARTIAL_END"
fun isPartial(name: String) = name.startsWith(PARTIAL_START) && name.endsWith(PARTIAL_END)

/** Ger en färdig fil sitt riktiga namn. Alla lagringsappar kan inte byta namn, och då får den kopieras. */
fun Storage.finish(partial: String, target: String) = try {
    replace(partial, target)
} catch (e: BadPathException) {
    throw e
} catch (e: IOException) {
    val old = stat(target)
    val size = stat(partial)?.size ?: throw e
    if (old?.isDir == true) throw e
    // Kopian skriver över den gamla filen direkt, så kontrollera först att den får plats.
    free()?.let { if (it < size) throw IOException("Får inte plats", e) }
    open(partial).use { input ->
        try {
            create(target).use { input.copyTo(it, 64 * 1024) }
        } catch (e: IOException) {
            // En halv fil ska inte se ut som en hel. Fanns det en gammal är den nya kopian nu den enda hela.
            if (old == null) runCatching { delete(target) }
            throw if (old == null) e else UnfinishedException(partial, e)
        }
    }
    delete(partial)
}

/** Den nya filen kom inte på plats, men ligger kvar hel som [partial]. */
class UnfinishedException(val partial: String, cause: IOException) : IOException("Filen kunde inte sparas", cause)

@PublishedApi internal val naming = Any()

/** Ger en färdig fil ett ledigt namn. Låset gör att två filer som blir klara samtidigt inte får samma. */
fun Storage.finishNew(partial: String, folder: String, name: String): String = synchronized(naming) {
    freeName(folder, name).also { finish(partial, childPath(folder, it)) }
}

/** Som [write], men skriver aldrig över något. Returnerar namnet som filen fick. */
inline fun Storage.writeNew(folder: String, name: String, block: (OutputStream) -> Unit): String {
    val partial = childPath(folder, partialName(UUID.randomUUID().toString()))
    try {
        create(partial).use(block)
        return finishNew(partial, folder, name)
    } catch (e: Throwable) {
        runCatching { delete(partial) }
        throw e
    }
}

class ExistsException : IOException("Filen finns redan")

/**
 * Skriver en fil så att den gamla finns kvar, orörd, om något går fel på vägen. [mayReplace] avgör om det som
 * ligger på platsen när allt har kommit fram får ersättas. [onSaved] körs innan någon annan hinner ändra filen.
 */
inline fun Storage.write(path: String, mayReplace: (Entry) -> Boolean = { true }, onSaved: () -> Unit = {}, block: (OutputStream) -> Unit) {
    val partial = childPath(parentPath(path), partialName(UUID.randomUUID().toString()))
    try {
        create(partial).use(block)
        synchronized(naming) {
            stat(path)?.let { if (!mayReplace(it)) throw ExistsException() }
            finish(partial, path)
            onSaved()
        }
    } catch (e: UnfinishedException) {
        throw e
    } catch (e: Throwable) {
        runCatching { delete(partial) }
        throw e
    }
}

private const val MAX_UNZIPPED = 2_000_000_000L

/**
 * Packar upp en zip-fil, till exempel en färdig webbplats. Ligger allt i en enda mapp hamnar innehållet direkt i
 * roten, för annars hittas inte index.html. [open] anropas två gånger. Returnerar antalet filer.
 */
fun Storage.unzip(open: () -> InputStream): Int {
    // Mac lägger till en egen mapp med dolda uppgifter.
    fun wanted(path: String) = path.isNotEmpty() && path.split('/').none { it.startsWith(".") || it == "__MACOSX" }
    fun each(block: (path: String, input: InputStream) -> Unit) = ZipInputStream(open().buffered(64 * 1024)).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            // cleanPath avvisar sökvägar som försöker ta sig ut ur mappen.
            val path = cleanPath(entry.name)
            if (!entry.isDirectory && wanted(path)) block(path, zip)
        }
    }

    val paths = ArrayList<String>()
    each { path, _ -> paths += path }
    if (paths.isEmpty() || paths.size > 20_000) throw IOException("Zip-filen går inte att packa upp")
    val top = paths[0].substringBefore('/', "").takeIf { top -> top.isNotEmpty() && paths.all { it.startsWith("$top/") } }

    val made = HashSet<String>()
    fun folder(path: String) {
        if (path.isEmpty() || !made.add(path)) return
        folder(parentPath(path))
        if (stat(path) == null) mkdir(path)
    }
    var left = minOf(MAX_UNZIPPED, free() ?: MAX_UNZIPPED)
    each { full, input ->
        val path = if (top == null) full else full.removePrefix("$top/")
        folder(parentPath(path))
        write(path) { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                left -= n
                // En liten zip-fil kan vara gjord för att bli oändligt stor.
                if (left < 0) throw IOException("Får inte plats")
                out.write(buffer, 0, n)
            }
        }
    }
    return paths.size
}

/** Tar bort halva filer som ingen har fortsatt på. */
fun Storage.dropOldPartials(folder: String, now: Long = System.currentTimeMillis(), age: Long = 24 * 3600_000L) {
    list(folder).filter { !it.isDir && isPartial(it.name) && it.modified > 0 && now - it.modified > age }
        .forEach { runCatching { delete(childPath(folder, it.name)) } }
}

// ---------- Vanliga filer ----------

class FileStorage(root: File) : Storage {
    private val root: File = root.apply { mkdirs() }.canonicalFile

    private fun resolve(path: String): File {
        val file = File(root, path)
        val real = file.canonicalPath
        // Skyddar även mot symboliska länkar som pekar ut ur mappen.
        if (real != root.path && !real.startsWith(root.path + File.separator)) throw BadPathException()
        return file
    }

    // En enda fråga till filsystemet per fil, i stället för en för varje uppgift.
    private fun entry(path: Path, facts: BasicFileAttributes) =
        Entry(path.fileName?.toString().orEmpty(), facts.isDirectory, if (facts.isDirectory) 0 else facts.size(), facts.lastModifiedTime().toMillis())

    override fun stat(path: String): Entry? {
        val file = resolve(path).toPath()
        return try {
            entry(file, Files.readAttributes(file, BasicFileAttributes::class.java))
        } catch (_: IOException) {
            null
        }
    }

    override fun list(path: String): List<Entry> {
        val folder = resolve(path).toPath()
        val found = ArrayList<Entry>()
        try {
            Files.walkFileTree(folder, EnumSet.of(FileVisitOption.FOLLOW_LINKS), 1, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (file != folder) found += entry(file, attrs) else throw NotDirectoryException(path)
                    return FileVisitResult.CONTINUE
                }

                // En fil kan hinna försvinna medan mappen läses.
                override fun visitFileFailed(file: Path, e: IOException) = if (file == folder) throw e else FileVisitResult.CONTINUE
            })
        } catch (_: NoSuchFileException) {
            throw FileNotFoundException(path)
        } catch (_: NotDirectoryException) {
            throw FileNotFoundException(path)
        }
        return found
    }

    override fun open(path: String): InputStream = FileInputStream(resolve(path))
    override fun create(path: String): OutputStream = FileOutputStream(resolve(path))
    override fun append(path: String): OutputStream = FileOutputStream(resolve(path).also { if (!it.isFile) throw FileNotFoundException(path) }, true)

    override fun mkdir(path: String) {
        if (!resolve(path).mkdir()) throw IOException("Mappen kunde inte skapas")
    }

    override fun delete(path: String) {
        if (path.isEmpty() || !resolve(path).deleteRecursively()) throw IOException("Kunde inte ta bort $path")
    }

    // Låset gör att två som väljer samma namn samtidigt inte skriver över varandra.
    override fun rename(from: String, to: String): Unit = synchronized(naming) {
        val target = resolve(to)
        // Utan kontrollen skulle Linux tyst skriva över det som redan heter så. Att byta foto.jpg till Foto.jpg går bra.
        if (from.isEmpty() || target.exists() && !isSame(from, to) || !resolve(from).renameTo(target)) throw IOException("Kunde inte byta namn")
    }

    override fun replace(from: String, to: String) {
        Files.move(resolve(from).toPath(), resolve(to).toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    override fun isSame(a: String, b: String) = a == b || a.equals(b, ignoreCase = true) && try {
        Files.isSameFile(resolve(a).toPath(), resolve(b).toPath())
    } catch (_: IOException) {
        false
    }

    override fun free(): Long = root.usableSpace
}
