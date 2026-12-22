package app.fickserver.service

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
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

/** En mapp som användaren har valt med Androids mappväljare. */
class SafStorage(context: Context, private val tree: Uri) : Storage {
    private val resolver = context.contentResolver

    // Android adresserar filer med id i stället för sökväg. Att slå upp ett id kräver en listning, så de sparas.
    private val ids = ConcurrentHashMap<String, String>().apply { put("", DocumentsContract.getTreeDocumentId(tree)) }

    private val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
    )

    override fun stat(path: String): Entry? = access {
        val known = ids[path]
        val entry = known?.let { id -> query(DocumentsContract.buildDocumentUriUsingTree(tree, id)).firstOrNull()?.second }
        when {
            path.isEmpty() -> (entry ?: throw FileNotFoundException("Mappen")).copy(isDir = true)
            // Ett sparat id kan peka på en fil som bytt namn sedan dess.
            entry != null && entry.name == fileName(path) -> entry
            else -> {
                ids.remove(path)
                val parent = parentPath(path)
                if (stat(parent)?.isDir != true) null else list(parent).firstOrNull { it.name == fileName(path) }
            }
        }
    }

    override fun list(path: String): List<Entry> = access {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id(path))
        query(uri).map { (id, entry) ->
            ids[childPath(path, entry.name)] = id
            entry
        }
    }

    override fun open(path: String): InputStream =
        access { resolver.openInputStream(uri(path)) } ?: throw FileNotFoundException(path)

    override fun create(path: String): OutputStream = access {
        val target = if (stat(path) != null) uri(path) else {
            // En neutral filtyp gör att Android inte lägger till en egen filändelse.
            make(path, "application/octet-stream")
        }
        resolver.openOutputStream(target, "wt")
    } ?: throw IOException("Filen kunde inte skapas")

    override fun mkdir(path: String) {
        if (stat(path) != null) throw IOException("Mappen finns redan")
        access { make(path, Document.MIME_TYPE_DIR) }
    }

    override fun delete(path: String) {
        if (path.isEmpty()) throw IOException("Den delade mappen kan inte tas bort")
        if (!access { DocumentsContract.deleteDocument(resolver, uri(path)) }) throw IOException("Kunde inte ta bort $path")
        forget(path)
    }

    override fun rename(from: String, to: String): Unit = access {
        val source = uri(from)
        val oldParent = parentPath(from)
        val newParent = parentPath(to)
        val moved = if (oldParent == newParent) source else {
            DocumentsContract.moveDocument(resolver, source, uri(oldParent), uri(newParent)) ?: throw IOException("Kunde inte flytta")
        }
        if (fileName(from) != fileName(to)) DocumentsContract.renameDocument(resolver, moved, fileName(to))
        forget(from)
    }

    /** Adressen till en fil, för Androids egna avkodare. */
    fun uri(path: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id(path))

    private fun id(path: String): String {
        ids[path]?.let { return it }
        list(parentPath(path))
        return ids[path] ?: throw FileNotFoundException(path)
    }

    private fun make(path: String, type: String): Uri {
        val uri = DocumentsContract.createDocument(resolver, uri(parentPath(path)), type, fileName(path))
            ?: throw IOException("Kunde inte skapa ${fileName(path)}")
        ids[path] = DocumentsContract.getDocumentId(uri)
        return uri
    }

    private fun forget(path: String) {
        ids.keys.removeAll { it == path || it.startsWith("$path/") }
    }

    private fun query(uri: Uri): List<Pair<String, Entry>> = buildList {
        resolver.query(uri, columns, null, null, null)?.use {
            while (it.moveToNext()) {
                val name = it.getString(1) ?: continue
                add(it.getString(0) to Entry(name, it.getString(2) == Document.MIME_TYPE_DIR, it.getLong(3), it.getLong(4)))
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
}
