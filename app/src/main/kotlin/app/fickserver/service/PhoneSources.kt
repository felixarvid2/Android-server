package app.fickserver.service

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.StatFs
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.annotation.RequiresPermission
import androidx.core.content.getSystemService
import app.fickserver.engine.LiveSource
import app.fickserver.engine.SOUND_RATE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/** Kameran, mikrofonen eller skärmen. */
interface PhoneSource : LiveSource {
    suspend fun close()
}

class MicrophoneSource : PhoneSource {
    override val frames = MutableSharedFlow<ByteArray>(extraBufferCapacity = 10, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    @Volatile private var open = true

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun open() {
        val format = AudioFormat.ENCODING_PCM_16BIT
        val smallest = AudioRecord.getMinBufferSize(SOUND_RATE, AudioFormat.CHANNEL_IN_MONO, format)
        val recorder = AudioRecord(MediaRecorder.AudioSource.MIC, SOUND_RATE, AudioFormat.CHANNEL_IN_MONO, format, maxOf(smallest, SOUND_RATE))
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("Mikrofonen används av en annan app.")
        }
        recorder.startRecording()
        thread(name = "mikrofon") {
            // 100 ms i taget ger kort fördröjning utan onödigt många paket.
            val samples = ShortArray(SOUND_RATE / 10)
            while (open) {
                val n = recorder.read(samples, 0, samples.size)
                if (n < 0) break
                if (n == 0 || frames.subscriptionCount.value == 0) continue
                val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                bytes.asShortBuffer().put(samples, 0, n)
                frames.tryEmit(bytes.array())
            }
            recorder.release()
        }
    }

    override suspend fun close() {
        open = false
    }
}

/** Visar telefonens skärm. [consent] är svaret på Androids fråga och gäller bara en gång. */
class ScreenSource(private val context: Context, private val consent: Intent, private val onStopped: () -> Unit) : PhoneSource {
    override val frames = MutableSharedFlow<ByteArray>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val worker = HandlerThread("skarm").apply { start() }
    private val scope = CoroutineScope(Dispatchers.Default)
    private val lock = Any()
    private var latest: Bitmap? = null
    private var changed = false
    @Volatile private var closing = false
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null

    fun open() {
        val handler = Handler(worker.looper)
        val projection = context.getSystemService<MediaProjectionManager>()!!.getMediaProjection(Activity.RESULT_OK, consent)!!
        this.projection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                // Anropas även när appen själv avslutar.
                if (!closing) onStopped()
            }
        }, handler)

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        context.getSystemService<WindowManager>()!!.defaultDisplay.getRealMetrics(metrics)
        val scale = minOf(1f, 1280f / maxOf(metrics.widthPixels, metrics.heightPixels))
        // Kodare vill ha jämna mått.
        val width = (metrics.widthPixels * scale).toInt() / 2 * 2
        val height = (metrics.heightPixels * scale).toInt() / 2 * 2
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        this.reader = reader
        reader.setOnImageAvailableListener({ source -> source.acquireLatestImage()?.use(::keep) }, handler)
        display = projection.createVirtualDisplay(
            "Fickserver", width, height, metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, handler,
        )
        scope.launch { encode(width, height) }
    }

    /** Skärmen skickar bara bilder när något ändras, så den senaste måste sparas till den som ansluter senare. */
    private fun keep(image: Image) = synchronized(lock) {
        val plane = image.planes[0]
        val paddedWidth = plane.rowStride / plane.pixelStride
        val bitmap = latest?.takeIf { it.width == paddedWidth } ?: Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(plane.buffer)
        latest = bitmap
        changed = true
    }

    private suspend fun encode(width: Int, height: Int) {
        var viewers = 0
        while (scope.isActive) {
            val now = frames.subscriptionCount.value
            val newcomer = now > viewers
            viewers = now
            val picture = synchronized(lock) {
                latest?.takeIf { now > 0 && (changed || newcomer) }?.let {
                    changed = false
                    Bitmap.createBitmap(it, 0, 0, width, height).let { cut -> if (cut === it) it.copy(Bitmap.Config.ARGB_8888, false) else cut }
                }
            }
            if (picture != null) {
                val out = ByteArrayOutputStream(200_000)
                picture.compress(Bitmap.CompressFormat.JPEG, 75, out)
                picture.recycle()
                frames.tryEmit(out.toByteArray())
            }
            delay(100)
        }
    }

    override suspend fun close() {
        closing = true
        scope.cancel()
        display?.release()
        projection?.stop()
        reader?.close()
        worker.quitSafely()
    }
}

/** Mätvärden till Telefonstatus. Namnen är en del av API:t, så byt dem inte. */
fun phoneStatus(context: Context): Map<String, JsonPrimitive> = buildMap {
    context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { battery ->
        val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val full = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level >= 0 && full > 0) put("batteri", JsonPrimitive(level * 100 / full))
        put("laddar", JsonPrimitive(battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0))
        put("temperatur", JsonPrimitive(battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0))
    }
    val disk = StatFs(context.filesDir.path)
    put("ledig_lagring", JsonPrimitive(disk.availableBytes))
    put("total_lagring", JsonPrimitive(disk.totalBytes))
    val memory = ActivityManager.MemoryInfo().also { context.getSystemService<ActivityManager>()!!.getMemoryInfo(it) }
    put("ledigt_minne", JsonPrimitive(memory.availMem))
    put("drifttid", JsonPrimitive(SystemClock.elapsedRealtime() / 1000))
    put("modell", JsonPrimitive("${Build.MANUFACTURER} ${Build.MODEL}"))
    put("android", JsonPrimitive(Build.VERSION.RELEASE))
}
