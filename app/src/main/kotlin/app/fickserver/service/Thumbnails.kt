package app.fickserver.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.LruCache
import app.fickserver.engine.Storage
import app.fickserver.engine.contentTypeOf
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

private const val SIZE = 360
private const val MAX_CACHE = 200_000_000L

/** Står för filer som saknar förhandsbild, så att telefonen inte försöker på nytt varje gång. */
private val NONE = ByteArray(0)

/** Gör små förhandsbilder till mediegalleriet och sparar dem i appens cache. */
class Thumbnails(private val context: Context, private val storage: Storage, private val uriOf: (String) -> Uri) {
    private val folder = File(context.cacheDir, "tummar").apply { mkdirs() }

    // Kamerabilder är stora när de packas upp. Några åt gången håller minnet i schack.
    private val slots = Semaphore(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))

    /** De senaste bilderna ligger kvar i minnet, så att det går fort att bläddra fram och tillbaka. */
    private val recent = object : LruCache<String, ByteArray>(8_000_000) {
        override fun sizeOf(key: String, value: ByteArray) = value.size + 500
    }
    private val making = ConcurrentHashMap<String, Any>()
    private val made = AtomicInteger()

    fun get(path: String): ByteArray? {
        // Ändras bilden får den ett annat datum, och då har även sidan bett om den på nytt.
        val entry = storage.peek(path)?.takeIf { !it.isDir } ?: return null
        val key = "$path ${entry.modified} ${entry.size}"
        recent[key]?.let { return it.ifUsable() }
        // Ber två om samma bild samtidigt väntar den andra i stället för att göra om jobbet.
        val lock = making.getOrPut(key) { Any() }
        try {
            return synchronized(lock) { (recent[key] ?: (find(path, key) ?: NONE).also { recent.put(key, it) }).ifUsable() }
        } finally {
            making.remove(key, lock)
        }
    }

    private fun ByteArray.ifUsable() = takeIf { it.isNotEmpty() }

    private fun find(path: String, key: String): ByteArray? {
        val uri = uriOf(path)
        val hash = MessageDigest.getInstance("SHA-256").digest("$uri $key".toByteArray())
        val cached = File(folder, hash.joinToString("") { "%02x".format(it) })
        if (cached.exists()) {
            // Datumet visar vilka som används, när gamla ska rensas.
            cached.setLastModified(System.currentTimeMillis())
            return cached.readBytes()
        }
        if (made.getAndIncrement() % 200 == 0) trim()

        slots.acquire()
        val bytes = try {
            // En trasig eller okänd bild ska bara sakna förhandsbild, inte ge ett fel.
            val bitmap = try {
                make(uri, path)
            } catch (e: Exception) {
                Log.d("Fickserver", "Ingen förhandsbild", e)
                null
            } catch (_: OutOfMemoryError) {
                null
            } ?: return null
            ByteArrayOutputStream(40_000).also {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it)
                bitmap.recycle()
            }.toByteArray()
        } finally {
            slots.release()
        }
        // Ett fullt minne gör det långsammare, inte trasigt.
        runCatching {
            val temp = File.createTempFile("ny", null, folder)
            temp.writeBytes(bytes)
            if (!temp.renameTo(cached)) temp.delete()
        }
        return bytes
    }

    private fun trim() {
        val files = folder.listFiles().orEmpty().map { Triple(it, it.lastModified(), it.length()) }.sortedByDescending { it.second }
        var total = 0L
        files.forEach { (file, _, size) ->
            total += size
            if (total > MAX_CACHE) file.delete()
        }
    }

    private fun make(uri: Uri, path: String): Bitmap? {
        // Att fråga Android om filtypen eller öppna en bild som film är långsamt, så ändelsen får avgöra först.
        val kind = contentTypeOf(path).contentType
        return if (kind == "image") picture(uri, path) else if (kind == "audio") cover(uri) else frame(uri) ?: if (kind == "video") null else picture(uri, path)
    }

    private fun picture(uri: Uri, path: String): Bitmap? {
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(sample(info.size.width, info.size.height))
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        storage.open(path).use { BitmapFactory.decodeStream(it, null, bounds) }
        val options = BitmapFactory.Options().apply { inSampleSize = sample(bounds.outWidth, bounds.outHeight) }
        return storage.open(path).use { BitmapFactory.decodeStream(it, null, options) }
    }

    private fun frame(uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            if (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == null) null
            else if (Build.VERSION.SDK_INT >= 27) {
                retriever.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, SIZE, SIZE)
            } else retriever.getFrameAtTime(1_000_000)
        } catch (_: RuntimeException) {
            null
        } finally {
            retriever.release()
        }
    }

    /** Omslaget som ligger i de flesta musikfiler. */
    private fun cover(uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        val bytes = try {
            retriever.setDataSource(context, uri)
            retriever.embeddedPicture
        } catch (_: RuntimeException) {
            null
        } finally {
            retriever.release()
        } ?: return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample(options.outWidth, options.outHeight) })
    }

    /** Så mycket som bilden kan krympas direkt vid läsningen. Även en extremt smal bild får högst fyra miljoner punkter. */
    private fun sample(width: Int, height: Int): Int {
        var step = (minOf(width, height) / SIZE).coerceAtLeast(1)
        while ((width / step).toLong() * (height / step) > 4_000_000) step++
        return step
    }
}
