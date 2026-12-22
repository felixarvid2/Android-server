package app.fickserver.engine

import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

data class Entry(val name: String, val isDir: Boolean, val size: Long, val modified: Long)

/**
 * Mappen en server delar ut. Sökvägar är alltid relativa till roten, åtskilda med "/" och
 * redan städade av [cleanPath]. Tom sträng är roten.
 */
interface Storage {
    fun stat(path: String): Entry?
    fun list(path: String): List<Entry>

    /** Strömmen ska kunna hoppa framåt snabbt med skip(), annars blir spolning i video långsam. */
    fun open(path: String): InputStream

    /** Skapar filen, eller ersätter den om den redan finns. */
    fun create(path: String): OutputStream
    fun mkdir(path: String)
    fun delete(path: String)
    fun rename(from: String, to: String)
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
    return name.takeIf { it.isNotEmpty() && it != "." && it != ".." }?.takeLast(200)
}

/** "bild.jpg" blir "bild (1).jpg" om namnet är upptaget, så att uppladdningar aldrig skriver över något. */
fun Storage.freeName(folder: String, name: String): String {
    if (stat(childPath(folder, name)) == null) return name
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    return generateSequence(1) { it + 1 }
        .map { "${name.substring(0, dot)} ($it)${name.substring(dot)}" }
        .first { stat(childPath(folder, it)) == null }
}

class FileStorage(root: File) : Storage {
    private val root: File = root.apply { mkdirs() }.canonicalFile

    private fun resolve(path: String): File {
        val file = File(root, path)
        val real = file.canonicalPath
        // Skyddar även mot symboliska länkar som pekar ut ur mappen.
        if (real != root.path && !real.startsWith(root.path + File.separator)) throw BadPathException()
        return file
    }

    private fun File.entry() = Entry(name, isDirectory, if (isDirectory) 0 else length(), lastModified())

    override fun stat(path: String) = resolve(path).takeIf { it.exists() }?.entry()

    override fun list(path: String) =
        resolve(path).listFiles()?.map { it.entry() } ?: throw FileNotFoundException(path)

    override fun open(path: String): InputStream = FileInputStream(resolve(path))
    override fun create(path: String): OutputStream = resolve(path).outputStream()

    override fun mkdir(path: String) {
        if (!resolve(path).mkdir()) throw IOException("Mappen kunde inte skapas")
    }

    override fun delete(path: String) {
        if (path.isEmpty() || !resolve(path).deleteRecursively()) throw IOException("Kunde inte ta bort $path")
    }

    override fun rename(from: String, to: String) {
        if (from.isEmpty() || !resolve(from).renameTo(resolve(to))) throw IOException("Kunde inte byta namn")
    }
}
