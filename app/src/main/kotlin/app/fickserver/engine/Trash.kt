package app.fickserver.engine

import kotlinx.serialization.Serializable
import java.io.FileNotFoundException
import java.io.IOException

/** Punkten gör att den varken syns i listor, sökningar eller på tv:n. */
private const val TRASH = ".papperskorg"
private const val KEPT = 14 * 24 * 3600_000L

/** Sant för allt som ligger i papperskorgen. Dit når man bara genom [Trash]. */
internal fun inTrash(path: String) = path.substringBefore('/').equals(TRASH, ignoreCase = true)

@Serializable
internal class Thrown(val id: String, val path: String, val dir: Boolean, val size: Long, val deleted: Long)

/**
 * Tar hand om det som tas bort på filsidan i två veckor. Varje sak får en egen mapp med samma undermappar som den låg i,
 * så att den går att lägga tillbaka, och att hitta från en dator. Mappen heter tiden och hur djupt saken låg.
 */
internal class Trash(private val storage: Storage, private val now: () -> Long = System::currentTimeMillis) {
    private var cleanedAt = 0L

    /** Lägger undan något och svarar med ett id. Kastar [IOException] om lagringen inte kan flytta filer. */
    @Synchronized
    fun put(path: String): String {
        if (path.isEmpty() || inTrash(path)) throw BadPathException()
        if (storage.stat(path) == null) throw FileNotFoundException(path)
        clean()
        val parents = path.split('/').dropLast(1)
        if (storage.stat(TRASH) == null) storage.mkdir(TRASH)
        var time = now()
        while (storage.stat(childPath(TRASH, "$time-${parents.size}")) != null) time++
        val id = "$time-${parents.size}"
        val folder = childPath(TRASH, id)
        try {
            storage.mkdir(folder)
            storage.ensure(folder, parents)
            storage.rename(path, childPath(folder, path))
        } catch (e: IOException) {
            // Mappen är tom, om inte flytten hann bli av. Då är den det enda som finns kvar.
            if (runCatching { storage.stat(path) }.getOrNull() != null) runCatching { storage.delete(folder) }
            throw e
        }
        return id
    }

    /** Det senaste först. */
    fun items(): List<Thrown> = ids().sortedByDescending(::timeOf).take(200).mapNotNull(::find)

    /** Lägger tillbaka saken där den låg och svarar med var den hamnade. */
    @Synchronized
    fun restore(id: String): String {
        val item = find(id) ?: throw FileNotFoundException(id)
        val folder = parentPath(item.path)
        storage.ensure("", folder.split('/').filter { it.isNotEmpty() })
        val target = synchronized(naming) {
            childPath(folder, storage.freeName(folder, fileName(item.path))).also { storage.rename("$TRASH/$id/${item.path}", it) }
        }
        drop(id)
        return target
    }

    @Synchronized
    fun empty() {
        if (storage.stat(TRASH) != null) storage.delete(TRASH)
    }

    /** Tar bort det som har legat för länge, högst en gång i timmen. */
    @Synchronized
    fun clean() {
        if (now() - cleanedAt < 3600_000) return
        cleanedAt = now()
        ids().filter { now() - timeOf(it) > KEPT }.forEach { runCatching { drop(it) } }
    }

    private fun drop(id: String) {
        storage.delete("$TRASH/$id")
        // Finns mappen kvar visar sidan att det går att ångra något.
        if (storage.list(TRASH).isEmpty()) storage.delete(TRASH)
    }

    private fun ids() = if (storage.stat(TRASH) == null) emptyList() else storage.list(TRASH).filter { it.isDir && ID.matches(it.name) }.map { it.name }

    private fun timeOf(id: String) = id.substringBefore('-').toLong()

    private fun find(id: String): Thrown? {
        if (!ID.matches(id)) return null
        var path = ""
        var entry: Entry? = null
        for (step in 0..id.substringAfter('-').toInt()) {
            entry = runCatching { storage.list(childPath("$TRASH/$id", path).trimEnd('/')) }.getOrNull()?.firstOrNull() ?: return null
            path = childPath(path, entry.name)
        }
        return entry?.let { Thrown(id, path, it.isDir, it.size, timeOf(id)) }
    }

    private companion object {
        val ID = Regex("\\d{10,16}-\\d{1,3}")
    }
}

/** Finns det något att lägga tillbaka? Frågas varje gång en mapp visas. */
internal fun Storage.hasTrash() = peek(TRASH) != null

private fun Storage.ensure(start: String, folders: List<String>) {
    folders.fold(start) { parent, name ->
        childPath(parent, name).also { path ->
            when (stat(path)?.isDir) {
                null -> mkdir(path)
                false -> throw IOException("En fil är i vägen")
                true -> Unit
            }
        }
    }
}
