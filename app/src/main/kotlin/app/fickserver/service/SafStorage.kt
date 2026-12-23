package app.fickserver.service

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import app.fickserver.engine.Entry
import app.fickserver.engine.Storage
import app.fickserver.engine.childPath
import app.fickserver.engine.fileName
import app.fickserver.engine.parentPath
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * En mapp som användaren har valt med Androids mappväljare.
 *
 * Varje fråga till Android går via en annan app och är långsam, och att leta upp en fil på namn kräver att
 * hela mappen läses. Därför sparas mapparnas innehåll en stund, och ändringar som görs härifrån förs in direkt.
 */
class SafStorage(context: Context, private val tree: Uri, private val clock: () -> Long = SystemClock::elapsedRealtime) : Storage {
    private class Known(val id: String, val entry: Entry)
    private class Folder(@Volatile var read: Long, val items: ConcurrentHashMap<String, Known>)

    private val resolver = context.contentResolver
    private val rootId = DocumentsContract.getTreeDocumentId(tree)
    private val folders = ConcurrentHashMap<String, Folder>()

    private val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
    )

    override fun stat(path: String): Entry? = access {
        val id = if (path.isEmpty()) rootId else folders[parentPath(path)]?.items?.get(fileName(path))?.id
        val entry = id?.let(::queryOne)
        when {
            path.isEmpty() -> (entry ?: throw FileNotFoundException("Mappen")).copy(isDir = true)
            // Ett sparat id kan peka på en fil som bytt namn sedan dess.
            entry != null && entry.name == fileName(path) -> entry.also { remember(path, Known(id, it)) }
            id != null -> {
                folders.remove(parentPath(path))
                find(path)?.entry
            }
            else -> find(path)?.entry
        }
    }

    override fun peek(path: String, maxAge: Long): Entry? =
        if (path.isEmpty()) Entry("", isDir = true, 0, 0) else access { find(path, maxAge)?.entry }

    override fun list(path: String): List<Entry> = access { read(path).items.values.map { it.entry } }

    override fun open(path: String): InputStream = try {
        access { resolver.openInputStream(uri(path)) }
    } catch (_: FileNotFoundException) {
        // Filen kan ha tagits bort och lagts dit igen med ett nytt id.
        folders.remove(parentPath(path))
        access { resolver.openInputStream(uri(path)) }
    } ?: throw FileNotFoundException(path)

    override fun create(path: String): OutputStream = access {
        // En neutral filtyp gör att Android inte lägger till en egen filändelse.
        val target = find(path)?.let { document(it.id) } ?: make(path, "application/octet-stream")
        resolver.openOutputStream(target, "wt")
    } ?: throw IOException("Filen kunde inte skapas")

    override fun append(path: String): OutputStream =
        access { resolver.openOutputStream(uri(path), "wa") } ?: throw IOException("Filen kunde inte öppnas")

    override fun mkdir(path: String) {
        if (access { find(path) } != null) throw IOException("Mappen finns redan")
        access { make(path, Document.MIME_TYPE_DIR) }
    }

    override fun delete(path: String) {
        if (path.isEmpty()) throw IOException("Den delade mappen kan inte tas bort")
        if (!access { DocumentsContract.deleteDocument(resolver, uri(path)) }) throw IOException("Kunde inte ta bort $path")
        forget(path)
    }

    override fun rename(from: String, to: String) {
        // Allt slås upp på nytt om något går fel, för då vet vi inte hur långt Android hann.
        var done = false
        try {
            access {
                val known = find(from) ?: throw FileNotFoundException(from)
                if (find(to) != null) throw IOException("Namnet är upptaget")
                var uri = document(known.id)
                if (parentPath(from) != parentPath(to)) {
                    uri = DocumentsContract.moveDocument(resolver, uri, uri(parentPath(from)), uri(parentPath(to))) ?: throw IOException("Kunde inte flytta")
                }
                // Androids id innehåller ofta namnet, så filen får ett nytt.
                if (fileName(from) != fileName(to)) uri = DocumentsContract.renameDocument(resolver, uri, fileName(to)) ?: uri
                forget(from)
                remember(to, Known(DocumentsContract.getDocumentId(uri), known.entry.copy(name = fileName(to))))
            }
            done = true
        } finally {
            if (!done) {
                forget(from)
                folders.remove(parentPath(from))
                folders.remove(parentPath(to))
            }
        }
    }

    override fun replace(from: String, to: String) {
        val old = access { find(to) } ?: return rename(from, to)
        if (old.entry.isDir) throw IOException("Det finns en mapp med det namnet")
        // Android kan inte byta två filer på en gång. Den gamla flyttas undan och tas bort först när den nya är på plats.
        val aside = childPath(parentPath(to), ".gammal-${clock()}-${fileName(to)}".take(120))
        rename(to, aside)
        try {
            rename(from, to)
        } catch (e: IOException) {
            runCatching { rename(aside, to) }
            throw e
        }
        runCatching { delete(aside) }
    }

    override fun free(): Long? = try {
        resolver.openFileDescriptor(document(rootId), "r")?.use { Os.fstatvfs(it.fileDescriptor).run { f_bavail * f_frsize } }
    } catch (_: ErrnoException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        // Mappar går inte att öppna i alla lagringsappar.
        null
    }

    /** Adressen till en fil, för Androids egna avkodare. */
    fun uri(path: String): Uri = document(if (path.isEmpty()) rootId else (find(path) ?: throw FileNotFoundException(path)).id)

    private fun document(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    /** Slår upp en fil. Mappen läses bara om svaret inte finns, eller om det är för gammalt för att lita på ett nej. */
    private fun find(path: String, maxAge: Long = KEEP_YES): Known? {
        val name = fileName(path)
        val folder = folders[parentPath(path)]
        val age = folder?.let { clock() - it.read }
        folder?.items?.get(name)?.let { if (age!! < maxAge) return it }
        if (age != null && age < minOf(maxAge, KEEP_NO)) return null
        return try {
            read(parentPath(path)).items[name]
        } catch (_: FileNotFoundException) {
            null
        }
    }

    private fun read(path: String): Folder {
        val id = if (path.isEmpty()) rootId else (find(path)?.takeIf { it.entry.isDir } ?: throw FileNotFoundException(path)).id
        val now = clock()
        val reading = Reading(path)
        synchronized(readings) { readings += reading }
        try {
            val found = query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id))
            val items = ConcurrentHashMap<String, Known>(found.size * 2)
            found.forEach { items[it.entry.name] = it }
            return synchronized(readings) {
                reading.changes.forEach { (name, known) -> if (known != null) items[name] = known else items.remove(name) }
                if (folders.size > MAX_FOLDERS) folders.clear()
                Folder(now, items).also { if (!reading.gone) folders[path] = it }
            }
        } finally {
            synchronized(readings) { readings -= reading }
        }
    }

    /**
     * En mapp som läses just nu. Det tar tid, och svaret kan vara äldre än det som andra hinner ändra under tiden.
     * Ändringarna samlas här och förs in efteråt, annars skulle en fil på väg in kunna se ut att saknas.
     */
    private class Reading(val path: String) {
        val changes = ArrayList<Pair<String, Known?>>()
        var gone = false
    }

    private val readings = HashSet<Reading>()

    private fun make(path: String, type: String): Uri {
        val name = fileName(path)
        val uri = DocumentsContract.createDocument(resolver, uri(parentPath(path)), type, name)
            ?: throw IOException("Kunde inte skapa $name")
        remember(path, Known(DocumentsContract.getDocumentId(uri), Entry(name, type == Document.MIME_TYPE_DIR, 0, System.currentTimeMillis())))
        return uri
    }

    private fun remember(path: String, known: Known) {
        synchronized(readings) {
            folders[parentPath(path)]?.items?.put(fileName(path), known)
            readings.forEach { if (it.path == parentPath(path)) it.changes += fileName(path) to known }
        }
    }

    private fun forget(path: String) {
        synchronized(readings) {
            folders[parentPath(path)]?.items?.remove(fileName(path))
            folders.keys.removeAll { it == path || it.startsWith("$path/") }
            readings.forEach {
                if (it.path == parentPath(path)) it.changes += fileName(path) to null
                if (it.path == path || it.path.startsWith("$path/")) it.gone = true
            }
        }
    }

    /** Null om filen inte finns längre. */
    private fun queryOne(id: String): Entry? = try {
        query(document(id)).firstOrNull()?.entry
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: FileNotFoundException) {
        null
    }

    private fun query(uri: Uri): List<Known> = buildList {
        resolver.query(uri, columns, null as Bundle?, null)?.use {
            while (it.moveToNext()) {
                val name = it.getString(1) ?: continue
                add(Known(it.getString(0), Entry(name, it.getString(2) == Document.MIME_TYPE_DIR, it.getLong(3), it.getLong(4))))
            }
        }
    }

    /** Lagringsappar kastar många sorters fel. Servrarna ska bara behöva känna till IOException. */
    private inline fun <T> access(block: () -> T): T = try {
        block()
    } catch (e: SecurityException) {
        throw IOException("Appen har inte längre tillgång till mappen", e)
    } catch (e: IllegalArgumentException) {
        // Så svarar Android när en fil med ett känt id har försvunnit.
        throw FileNotFoundException(e.message)
    } catch (e: RuntimeException) {
        throw IOException(e)
    }

    private companion object {
        /** Så länge räknas en känd fil som kvar, om inget annat märks. */
        const val KEEP_YES = 60_000L

        /** Så länge litar vi på att en fil som inte fanns fortfarande saknas. */
        const val KEEP_NO = 3_000L
        const val MAX_FOLDERS = 500
    }
}
