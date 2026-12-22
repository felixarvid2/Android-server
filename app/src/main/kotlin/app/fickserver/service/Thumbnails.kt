package app.fickserver.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import app.fickserver.engine.Storage
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Semaphore

private const val SIZE = 360

/** Gör små förhandsbilder till mediegalleriet och sparar dem i appens cache. */
class Thumbnails(private val context: Context, private val storage: Storage, private val uriOf: (String) -> Uri) {
    private val folder = File(context.cacheDir, "tummar").apply { mkdirs() }

    // Kamerabilder är stora när de packas upp. Några åt gången håller minnet i schack.
    private val slots = Semaphore(3)

    fun get(path: String): ByteArray? {
        val entry = storage.stat(path)?.takeIf { !it.isDir } ?: return null
        val uri = uriOf(path)
        val key = MessageDigest.getInstance("SHA-256").digest("$uri ${entry.modified} ${entry.size}".toByteArray())
        val cached = File(folder, key.joinToString("") { "%02x".format(it) })
        if (cached.exists()) return cached.readBytes()

        slots.acquire()
        try {
            // En trasig eller okänd bild ska bara sakna förhandsbild, inte ge ett fel.
            val bitmap = runCatching { frame(uri) ?: picture(uri, path) }.getOrNull() ?: return null
            cached.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            bitmap.recycle()
            return cached.readBytes()
        } finally {
            slots.release()
        }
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
        if (context.contentResolver.getType(uri)?.startsWith("image/") == true) return null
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

    private fun sample(width: Int, height: Int) = (minOf(width, height) / SIZE).coerceAtLeast(1)
}
