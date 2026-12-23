package app.fickserver.service

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.content.edit
import androidx.core.content.getSystemService
import app.fickserver.engine.PhoneActions
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val RING_TIME = 30_000L

/** Låter Telefonstatus ringa, lysa och tala. Ljudet går som ett alarm, så att det hörs även när telefonen är tyst. */
class RemoteControl(private val context: Context) : PhoneActions {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService<AudioManager>()!!
    private val camera = context.getSystemService<CameraManager>()
    private val asAlarm = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

    private var player: MediaPlayer? = null
    private val saved = context.getSharedPreferences("fjarrkontroll", Context.MODE_PRIVATE)
    private var speech: TextToSpeech? = null
    private var speechReady: CompletableFuture<Boolean>? = null
    private var closed = false

    private val flash = runCatching {
        camera?.cameraIdList?.firstOrNull { camera.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
    }.getOrNull()

    override val hasTorch get() = flash != null

    @Volatile override var torchOn = false
        private set

    // Ficklampan kan också tändas och släckas från telefonens egen panel.
    private val torchWatcher = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(id: String, enabled: Boolean) {
            if (id == flash) torchOn = enabled
        }
    }

    init {
        restoreVolume()
        if (flash != null) camera?.registerTorchCallback(torchWatcher, main)
    }

    @Synchronized
    override fun torch(on: Boolean): Boolean = try {
        if (flash == null || closed) false else {
            camera?.setTorchMode(flash, on)
            // Beskedet från kameran kommer lite senare, men stoppas servern direkt ska lampan ändå släckas.
            torchOn = on
            true
        }
    } catch (e: CameraAccessException) {
        // Kameran används av något annat just nu.
        Log.w("Fickserver", "Ficklampan gick inte att ändra", e)
        false
    }

    private val stopRinging = Runnable { silence() }

    @Synchronized
    override fun ring(): Boolean {
        if (closed) return false
        silence()
        val sound = Settings.System.DEFAULT_ALARM_ALERT_URI
        val new = MediaPlayer()
        return try {
            new.setAudioAttributes(asAlarm)
            new.setDataSource(context, sound)
            new.isLooping = true
            new.prepare()
            // Den som letar efter telefonen har ofta sänkt ljudet. Volymen återställs efteråt.
            // Den sparas också, för annars skulle väckarklockan bli kvar på högsta volym om appen stängs nu.
            val volume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            saved.edit(commit = true) { putInt(VOLUME, volume) }
            runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) }
            new.start()
            player = new
            main.postDelayed(stopRinging, RING_TIME)
            true
        } catch (e: Exception) {
            if (e !is IOException && e !is IllegalStateException && e !is SecurityException) throw e
            Log.w("Fickserver", "Det gick inte att ringa", e)
            new.release()
            restoreVolume()
            false
        }
    }

    @Synchronized
    override fun silence() {
        main.removeCallbacks(stopRinging)
        speech?.stop()
        val old = player ?: return
        player = null
        runCatching { old.stop() }
        old.release()
        restoreVolume()
    }

    private fun restoreVolume() {
        val before = saved.getInt(VOLUME, -1)
        if (before < 0) return
        runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, before, 0) }
        saved.edit { remove(VOLUME) }
    }

    override fun say(text: String): Boolean {
        if (!prepareSpeech()) return false
        return synchronized(this) { speech?.speak(text, TextToSpeech.QUEUE_ADD, null, "fickserver") == TextToSpeech.SUCCESS }
    }

    /** Rösten är en egen app som tar en stund att starta. Den startas först när någon vill säga något. */
    private fun prepareSpeech(): Boolean {
        val ready = synchronized(this) {
            if (closed) return false
            speechReady ?: CompletableFuture<Boolean>().also { new ->
                speechReady = new
                speech = TextToSpeech(context) { status -> new.complete(status == TextToSpeech.SUCCESS) }
            }
        }
        val works = try {
            ready.get(10, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            return false
        }
        synchronized(this) {
            val voice = speech ?: return false
            if (works) {
                voice.setAudioAttributes(asAlarm)
                // Finns ingen svensk röst används den som telefonen har.
                if (voice.isLanguageAvailable(SWEDISH) >= TextToSpeech.LANG_AVAILABLE) voice.language = SWEDISH
            } else {
                // Någon kan installera en röst senare, så nästa försök får börja om.
                voice.shutdown()
                speech = null
                speechReady = null
            }
        }
        return works
    }

    @Synchronized
    override fun close() {
        silence()
        if (torchOn) torch(false)
        closed = true
        if (flash != null) camera?.unregisterTorchCallback(torchWatcher)
        speech?.shutdown()
        speech = null
        speechReady?.complete(false)
    }

    private companion object {
        const val VOLUME = "volym"
        val SWEDISH: Locale = Locale.forLanguageTag("sv-SE")
    }
}
