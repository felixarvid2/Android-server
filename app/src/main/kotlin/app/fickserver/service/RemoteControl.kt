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
import androidx.core.content.getSystemService
import app.fickserver.engine.PhoneActions
import java.io.IOException
import java.util.Locale

private const val RING_TIME = 30_000L

/** Låter Telefonstatus ringa, lysa och tala. Ljudet går som ett alarm, så att det hörs även när telefonen är tyst. */
class RemoteControl(private val context: Context) : PhoneActions {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService<AudioManager>()!!
    private val camera = context.getSystemService<CameraManager>()
    private val asAlarm = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

    private var player: MediaPlayer? = null
    private var volumeBefore: Int? = null
    private var speech: TextToSpeech? = null
    private var speechReady: Boolean? = null
    private val unsaid = ArrayDeque<String>()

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
        if (flash != null) camera?.registerTorchCallback(torchWatcher, main)
    }

    override fun torch(on: Boolean): Boolean = try {
        if (flash != null) camera?.setTorchMode(flash, on)
        flash != null
    } catch (e: CameraAccessException) {
        // Kameran används av något annat just nu.
        Log.w("Fickserver", "Ficklampan gick inte att ändra", e)
        false
    }

    private val stopRinging = Runnable { silence() }

    @Synchronized
    override fun ring(): Boolean {
        silence()
        val sound = Settings.System.DEFAULT_ALARM_ALERT_URI
        val new = MediaPlayer()
        return try {
            new.setAudioAttributes(asAlarm)
            new.setDataSource(context, sound)
            new.isLooping = true
            new.prepare()
            // Den som letar efter telefonen har ofta sänkt ljudet. Volymen återställs efteråt.
            volumeBefore = audio.getStreamVolume(AudioManager.STREAM_ALARM)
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
        volumeBefore?.let { runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, it, 0) } }
        volumeBefore = null
    }

    @Synchronized
    override fun say(text: String): Boolean {
        when (speechReady) {
            true -> speak(text)
            false -> return false
            null -> {
                if (unsaid.size >= 20) return false
                unsaid += text
                if (speech == null) speech = TextToSpeech(context) { status -> ready(status == TextToSpeech.SUCCESS) }
            }
        }
        return true
    }

    @Synchronized
    private fun ready(works: Boolean) {
        speechReady = works
        val voice = speech ?: return
        if (works) {
            voice.setAudioAttributes(asAlarm)
            // Finns ingen svensk röst används den som telefonen har.
            if (voice.isLanguageAvailable(SWEDISH) >= TextToSpeech.LANG_AVAILABLE) voice.language = SWEDISH
            unsaid.forEach(::speak)
        }
        unsaid.clear()
    }

    private fun speak(text: String) {
        speech?.speak(text, TextToSpeech.QUEUE_ADD, null, text.hashCode().toString())
    }

    @Synchronized
    override fun close() {
        silence()
        if (torchOn) torch(false)
        if (flash != null) camera?.unregisterTorchCallback(torchWatcher)
        speech?.shutdown()
        speech = null
        speechReady = false
    }

    private companion object {
        val SWEDISH: Locale = Locale.forLanguageTag("sv-SE")
    }
}
