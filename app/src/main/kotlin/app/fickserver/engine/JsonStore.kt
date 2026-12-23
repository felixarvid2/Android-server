package app.fickserver.engine

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Räknas på varje post, för även en tom tar plats i minnet. */
private const val OVERHEAD = 200

internal class StoreFullException : IOException("Databasen är full. Ta bort något först.")

/**
 * Små samlingar av JSON-objekt som hålls i minnet. Varje ändring läggs sist i en loggfil, så att det går lika
 * fort hur mycket som än är sparat. När loggen har vuxit skrivs allt samlat och loggen börjar om.
 */
internal class JsonStore(private val file: File?, private val limit: Long = 40_000_000) {
    private class Items {
        val map = LinkedHashMap<String, JsonObject>()
        private val sizes = HashMap<String, Int>()
        var lastId = 0L

        /** Hela samlingen som text, sparad tills något ändras. */
        var text: String? = null

        fun sizeOf(id: String) = sizes[id] ?: 0
        fun remove(id: String) = sizes.remove(id).also { map.remove(id) } ?: 0

        fun put(id: String, value: JsonObject, size: Int) {
            map[id] = value
            sizes[id] = size
            // Ett påhittat jättetal får inte göra slut på numren.
            id.toLongOrNull()?.let { if (it > lastId && it < 1_000_000_000_000_000) lastId = it }
            text = null
        }
    }

    private val data = LinkedHashMap<String, Items>()
    private val journal = file?.let { File(it.path + ".logg") }
    private var journalSize = 0L

    /** Ungefär hur mycket allt tar i minnet, där det också måste få plats. */
    private var used = 0L
    private var compactAt = MIN_JOURNAL

    init {
        if (file != null) {
            if (file.exists()) loadAll(file)
            if (journal!!.exists()) {
                replay(journal)
                compact()
            } else compactAt = maxOf(MIN_JOURNAL, file.length())
        }
    }

    private fun loadAll(file: File) = try {
        (json.parseToJsonElement(file.readText()) as JsonObject).forEach { (name, items) ->
            val target = Items()
            (items as JsonObject).forEach { (id, value) -> add(target, id, value as JsonObject, value.toString().length) }
            data[name] = target
        }
    } catch (e: Exception) {
        if (e !is SerializationException && e !is ClassCastException) throw e
        // En trasig fil får inte hindra servern från att starta. Den sparas undan i stället för att skrivas över.
        data.clear()
        used = 0
        file.renameTo(File(file.path + ".trasig"))
    }

    private fun replay(journal: File) {
        journal.useLines(block = ::replayLines)
        if (journal.length() > journalSize) FileOutputStream(journal, true).channel.use { it.truncate(journalSize) }
    }

    private fun replayLines(lines: Sequence<String>) {
        for (line in lines) {
            // Tog strömmen slut mitt i en rad är den sista trasig. Allt före den gäller.
            val change = try {
                json.parseToJsonElement(line) as JsonObject
            } catch (e: Exception) {
                if (e !is SerializationException && e !is ClassCastException) throw e
                break
            }
            val name = (change["n"] as? JsonPrimitive)?.content ?: break
            val id = (change["i"] as? JsonPrimitive)?.content ?: break
            when (val value = change["v"]) {
                is JsonObject -> add(data.getOrPut(name) { Items() }, id, value, line.length)
                else -> forget(name, id)
            }
            journalSize += line.toByteArray().size + 1
        }
    }

    private fun add(items: Items, id: String, value: JsonObject, size: Int) {
        used += size + OVERHEAD - items.sizeOf(id)
        items.put(id, value, size + OVERHEAD)
    }

    private fun forget(name: String, id: String): Boolean {
        val items = data[name] ?: return false
        if (id !in items.map) return false
        used -= items.remove(id)
        items.text = null
        if (items.map.isEmpty()) data.remove(name)
        return true
    }

    @Synchronized
    fun names(): JsonObject = JsonObject(data.mapValues { JsonPrimitive(it.value.map.size) })

    @Synchronized
    fun all(name: String): List<JsonObject> = data[name]?.map?.values?.toList().orEmpty()

    @Synchronized
    fun count(name: String) = data[name]?.map?.size ?: 0

    /** Samma som [all], men redan omgjord till text. */
    @Synchronized
    fun text(name: String): String {
        val items = data[name] ?: return "[]"
        return items.text ?: items.map.values.joinToString(",", "[", "]").also { items.text = it }
    }

    @Synchronized
    fun get(name: String, id: String): JsonObject? = data[name]?.map?.get(id)

    @Synchronized
    fun put(name: String, id: String?, value: JsonObject): JsonObject {
        val key = id ?: ((data[name]?.lastId ?: 0) + 1).toString()
        val stored = JsonObject(mapOf("id" to JsonPrimitive(key)) + value.filterKeys { it != "id" })
        // Först på disk och sedan i minnet, så att de aldrig säger olika saker om disken är full.
        val line = line(name, key, stored)
        val more = line.size + OVERHEAD - (data[name]?.sizeOf(key) ?: 0)
        if (more > 0 && used + more > limit) throw StoreFullException()
        write(line)
        add(data.getOrPut(name) { Items() }, key, stored, line.size)
        compactIfNeeded()
        return stored
    }

    @Synchronized
    fun remove(name: String, id: String): Boolean {
        if (data[name]?.map?.containsKey(id) != true) return false
        write(line(name, id, null))
        forget(name, id)
        compactIfNeeded()
        return true
    }

    private fun line(name: String, id: String, value: JsonObject?) =
        (JsonObject(mapOf("n" to JsonPrimitive(name), "i" to JsonPrimitive(id), "v" to (value ?: JsonNull))).toString() + "\n").toByteArray()

    private fun write(bytes: ByteArray) {
        if (journal == null) return
        try {
            FileOutputStream(journal, true).use { it.write(bytes) }
        } catch (e: IOException) {
            // En halv rad skulle dölja allt som skrivs efter den.
            runCatching { FileOutputStream(journal, true).channel.use { it.truncate(journalSize) } }
            throw IOException("Datan kunde inte sparas", e)
        }
        journalSize += bytes.size
    }

    private fun compactIfNeeded() {
        if (journalSize > compactAt) compact()
    }

    /** Skriver till en ny fil och byter plats, så att ett strömavbrott inte förstör det som fanns. */
    private fun compact() {
        if (file == null || journal == null) return
        val temp = File(file.path + ".ny")
        try {
            FileOutputStream(temp).use { out ->
                val writer = out.bufferedWriter()
                writer.write("{")
                data.entries.forEachIndexed { i, (name, items) ->
                    if (i > 0) writer.write(",")
                    writer.write(JsonPrimitive(name).toString())
                    writer.write(":{")
                    items.map.entries.forEachIndexed { k, (id, value) ->
                        if (k > 0) writer.write(",")
                        writer.write(JsonPrimitive(id).toString())
                        writer.write(":")
                        writer.write(value.toString())
                    }
                    writer.write("}")
                }
                writer.write("}")
                writer.flush()
                out.fd.sync()
            }
            if (!temp.renameTo(file)) throw IOException("Kunde inte byta fil")
        } catch (_: IOException) {
            // Allt finns kvar i den gamla filen och loggen. Nytt försök när loggen har vuxit mer.
            temp.delete()
            compactAt = journalSize * 2
            return
        }
        // Dör appen här spelas loggen upp igen, och det ger samma resultat.
        journal.delete()
        journalSize = 0
        compactAt = maxOf(MIN_JOURNAL, file.length())
    }

    private companion object {
        const val MIN_JOURNAL = 256 * 1024L
    }
}
