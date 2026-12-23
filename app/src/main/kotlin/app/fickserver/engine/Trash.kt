package app.fickserver.engine

import kotlinx.serialization.Serializable
import java.io.FileNotFoundException
import java.io.IOException

/** Punkten gör att den varken syns i listor, sökningar eller på tv:n. */
private const val TRASH = ".papperskorg"
private const val KEPT = 14 * 24 * 3600_000L

/** Så många visas på en gång. Resten syns när de här är borta. */
private const val MAX_SHOWN = 500

/**
 * Sant för allt som ligger i papperskorgen. Dit når man bara genom [Trash]. Telefonens lagring skiljer inte på stora
 * och små bokstäver och kan strunta i osynliga tecken, så det gör inte jämförelsen heller.
 */
internal fun inTrash(path: String) = path.substringBefore('/').filter { it == '.' || it.isLetterOrDigit() }.equals(TRASH, ignoreCase = true)

@Serializable
internal class Thrown(val id: String, val path: String, val dir: Boolean, val size: Long, val deleted: Long)

@Serializable
internal class TrashList(val items: List<Thrown>, val total: Int)

/**
 * Tar hand om det som tas bort på filsidan i två veckor. Varje sak får en egen mapp som heter tiden, och bredvid den
 * en textfil med var saken låg. Flera servrar kan dela på samma mapp, så allt sker under det gemensamma låset.
 */
internal class Trash(private val storage: Storage, private val now: () -> Long = System::currentTimeMillis) {
    private var cleanedAt = 0L

    /** Lägger undan något och svarar med ett id. Kastar [IOException] om lagringen inte kan flytta filer. */
    fun put(path: String): String = synchronized(naming) {
        if (path.isEmpty() || inTrash(path)) throw BadPathException()
        if (storage.stat(path) == null) throw FileNotFoundException(path)
        clean()
        val old = storage.stat(TRASH)
        if (old == null) storage.mkdir(TRASH) else if (!old.isDir) throw IOException("En fil är i vägen")
        var time = now()
        while (storage.stat(folder("$time")) != null || storage.stat(note("$time")) != null) time++
        val id = "$time"
        try {
            storage.create(note(id)).use { it.write(path.toByteArray()) }
            storage.mkdir(folder(id))
            storage.rename(path, childPath(folder(id), fileName(path)))
        } catch (e: IOException) {
            tidy(id)
            throw e
        }
        id
    }

    /** Det senaste först. */
    fun list(): TrashList = synchronized(naming) {
        val all = ids().sortedByDescending { it.toLong() }
        TrashList(all.take(MAX_SHOWN).mapNotNull(::find), all.size)
    }

    /** Lägger tillbaka saken där den låg och svarar med var den hamnade. */
    fun restore(id: String): String = synchronized(naming) {
        val item = find(id) ?: throw FileNotFoundException(id)
        val parent = parentPath(item.path)
        storage.ensure(parent)
        val target = childPath(parent, storage.freeName(parent, fileName(item.path)))
        storage.rename(childPath(folder(id), fileName(item.path)), target)
        tidy(id)
        target
    }

    /** Tar bara bort det som har lagts hit härifrån. */
    fun empty() = synchronized(naming) {
        ids().forEach(::destroy)
        removeIfEmpty(TRASH)
    }

    /** Tar bort det som har legat för länge, högst en gång i timmen. */
    fun clean() = synchronized(naming) {
        if (now() - cleanedAt < 3600_000) return
        cleanedAt = now()
        val old = ids().filter { now() - it.toLong() > KEPT }
        old.forEach { runCatching { destroy(it) } }
        if (old.isNotEmpty()) removeIfEmpty(TRASH)
    }

    private fun folder(id: String) = "$TRASH/$id"
    private fun note(id: String) = "$TRASH/$id.txt"

    private fun destroy(id: String) {
        if (storage.stat(folder(id)) != null) storage.delete(folder(id))
        if (storage.stat(note(id)) != null) storage.delete(note(id))
    }

    /** Städar efter något som har flyttats ut. Ligger det något annat kvar i mappen får det vara. */
    private fun tidy(id: String) {
        if (removeIfEmpty(folder(id))) runCatching { if (storage.stat(note(id)) != null) storage.delete(note(id)) }
        removeIfEmpty(TRASH)
    }

    /** Sant om mappen är borta. */
    private fun removeIfEmpty(path: String): Boolean = runCatching {
        if (storage.stat(path) == null) return true
        if (storage.list(path).isNotEmpty()) return false
        storage.delete(path)
    }.isSuccess

    private fun ids() = if (storage.stat(TRASH)?.isDir != true) emptyList() else storage.list(TRASH).filter { it.isDir && ID.matches(it.name) }.map { it.name }

    private fun find(id: String): Thrown? {
        if (!ID.matches(id)) return null
        return runCatching {
            val path = cleanPath(storage.open(note(id)).use { it.readBytes() }.decodeToString())
            storage.stat(childPath(folder(id), fileName(path)))?.let { Thrown(id, path, it.isDir, it.size, id.toLong()) }
        }.getOrNull()
    }

    private companion object {
        val ID = Regex("\\d{10,16}")
    }
}

/** Finns det något att lägga tillbaka? Frågas varje gång en mapp visas. */
internal fun Storage.hasTrash() = peek(TRASH) != null

private fun Storage.ensure(folder: String) {
    folder.split('/').filter { it.isNotEmpty() }.fold("") { parent, name ->
        childPath(parent, name).also { path ->
            when (stat(path)?.isDir) {
                null -> mkdir(path)
                false -> throw IOException("En fil är i vägen")
                true -> Unit
            }
        }
    }
}
