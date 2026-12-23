package app.fickserver.service

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.fickserver.engine.MotionDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/** Läser kameran så länge servern är igång, även när appen ligger i bakgrunden. */
class CameraSource(private val context: Context, private val onMotion: ((picture: ByteArray) -> Unit)? = null) : PhoneSource, LifecycleOwner {
    override val lifecycle = LifecycleRegistry(this)
    override val frames = MutableSharedFlow<ByteArray>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val worker = Executors.newSingleThreadExecutor()
    private var orientation: OrientationEventListener? = null
    private var lastFrame = 0L

    private val detector = MotionDetector(COLUMNS * ROWS)
    private var lastLook = 0L
    private var lastSaved = -PAUSE

    suspend fun open(front: Boolean, highQuality: Boolean) = withContext(Dispatchers.Main) {
        val provider = ProcessCameraProvider.awaitInstance(context)
        val wanted = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val camera = when {
            provider.hasCamera(wanted) -> wanted
            else -> provider.availableCameraInfos.firstOrNull()?.cameraSelector ?: throw NoCameraException()
        }
        val size = if (highQuality) Size(1920, 1080) else Size(1280, 720)
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                ).build(),
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageRotationEnabled(true)
            .build()
        val quality = if (highQuality) 85 else 75
        analysis.setAnalyzer(worker) { image -> image.use { publish(it, quality) } }
        provider.bindToLifecycle(this@CameraSource, camera, analysis)
        lifecycle.currentState = Lifecycle.State.RESUMED

        orientation = object : OrientationEventListener(context) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                analysis.targetRotation = when (degrees) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
            }
        }.also { it.enable() }
    }

    private fun publish(image: ImageProxy, quality: Int) {
        // Att göra JPEG kostar batteri, så det sker bara när någon tittar och högst 15 gånger i sekunden.
        val now = SystemClock.elapsedRealtime()
        val moved = onMotion != null && now - lastLook >= 400 && moved(image).also { lastLook = now } && now - lastSaved >= PAUSE
        val watched = frames.subscriptionCount.value > 0 && now - lastFrame >= 60
        if (!moved && !watched) return
        if (watched) lastFrame = now
        val out = ByteArrayOutputStream(200_000)
        val bitmap = image.toBitmap()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        bitmap.recycle()
        val picture = out.toByteArray()
        if (watched) frames.tryEmit(picture)
        if (moved) {
            lastSaved = now
            onMotion?.invoke(picture)
        }
    }

    /** Läser var åttonde punkt i ljusstyrkan. Det räcker gott och går mycket fortare än att göra en hel bild. */
    private fun moved(image: ImageProxy): Boolean {
        val plane = image.planes[0]
        val light = FloatArray(COLUMNS * ROWS)
        val counts = IntArray(COLUMNS * ROWS)
        for (y in 0 until image.height step 8) {
            val row = y * plane.rowStride
            for (x in 0 until image.width step 8) {
                val cell = y * ROWS / image.height * COLUMNS + x * COLUMNS / image.width
                light[cell] += (plane.buffer.get(row + x * plane.pixelStride).toInt() and 255).toFloat()
                counts[cell]++
            }
        }
        for (i in light.indices) if (counts[i] > 0) light[i] /= counts[i].toFloat()
        return detector.feed(light)
    }

    override suspend fun close() = withContext(Dispatchers.Main) {
        orientation?.disable()
        if (lifecycle.currentState != Lifecycle.State.INITIALIZED) lifecycle.currentState = Lifecycle.State.DESTROYED
        worker.shutdown()
    }

    private companion object {
        const val COLUMNS = 24
        const val ROWS = 18

        /** Minsta tid mellan två sparade bilder. */
        const val PAUSE = 4_000L
    }
}

class NoCameraException : Exception("Telefonen har ingen kamera")
