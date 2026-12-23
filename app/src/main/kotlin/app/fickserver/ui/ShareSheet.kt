package app.fickserver.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fickserver.R
import app.fickserver.app
import app.fickserver.engine.ServerType
import kotlinx.coroutines.flow.MutableStateFlow

/** Filer eller text som en annan app har delat hit. */
class Incoming(val files: List<Uri>, val text: String?, val pictures: Boolean) {
    sealed interface Progress {
        data object Waiting : Progress
        data class Copying(val type: ServerType) : Progress
        data class Done(val type: ServerType, val added: Int) : Progress
    }

    val progress = MutableStateFlow<Progress>(Progress.Waiting)
    val count get() = if (text != null) 1 else files.size

    companion object {
        fun from(intent: Intent): Incoming? {
            val files = when (intent.action) {
                Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
                Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                else -> return null
                // En annan app får inte lura hit våra egna privata filer.
            }.filter { it.scheme == "content" && it.authority?.startsWith("app.fickserver") != true }
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { files.isEmpty() && it.isNotBlank() }
            if (files.isEmpty() && text == null) return null
            val type = intent.type.orEmpty()
            return Incoming(files, text, files.isNotEmpty() && (type.startsWith("image/") || type.startsWith("video/")))
        }
    }
}

/** Rutan där man väljer hur det delade ska visas. [onDone] anropas när kopian är klar. */
@Composable
fun ShareSheet(incoming: Incoming, onDismiss: () -> Unit, onDone: (Incoming.Progress.Done) -> Unit) = Sheet(onDismiss) { close ->
    val servers = LocalContext.current.app.servers
    val progress by incoming.progress.collectAsStateWithLifecycle()
    LaunchedEffect(progress) {
        (progress as? Incoming.Progress.Done)?.let {
            onDone(it)
            close()
        }
    }
    ShareContent(incoming, (progress as? Incoming.Progress.Copying)?.type) { type -> servers.receive(type, incoming) }
}

@Composable
internal fun ShareContent(incoming: Incoming, copying: ServerType?, onPick: (ServerType) -> Unit) {
    val what = when {
        incoming.text != null -> "texten"
        incoming.files.size == 1 -> if (incoming.pictures) "bilden" else "filen"
        else -> "${incoming.files.size} ${if (incoming.pictures) "bilder" else "filer"}"
    }
    SheetTitle("Dela $what")
    Text(
        (if (incoming.text != null) "Servern startas med texten på plats. Sedan" else "En kopia läggs i mappen och servern startas. Sedan") +
            " är det bara att skanna QR-koden på den andra enheten.",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val targets = listOfNotNull(
            ServerType.NOTES.takeIf { incoming.text != null }, ServerType.MEDIA.takeIf { incoming.pictures }, ServerType.FILES,
        )
        targets.forEach { type ->
            Surface({ onPick(type) }, Modifier.fillMaxWidth(), enabled = copying == null || copying == type, shape = cardShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                Row(Modifier.heightIn(min = 84.dp).padding(16.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                    ArtView(type.info.art, artColors(type.info, false), 56.dp)
                    Column(Modifier.weight(1f)) {
                        Text(type.info.name, style = MaterialTheme.typography.titleLarge)
                        Text(
                            when {
                                copying == type -> "Kopierar"
                                type == ServerType.NOTES -> "Syns på tavlan, och länkar går att trycka på"
                                type == ServerType.MEDIA -> "Visas som ett galleri"
                                incoming.text != null -> "Blir en textfil"
                                else -> "Går att hämta från vilken webbläsare som helst"
                            },
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (copying == type) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    else AppIcon(R.drawable.ic_chevron, Modifier.size(20.dp), MaterialTheme.colorScheme.outline)
                }
            }
        }
    }
}
