package app.fickserver.ui

import androidx.core.app.NotificationManagerCompat
import android.provider.Settings as AndroidSettings
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fickserver.R
import app.fickserver.app
import app.fickserver.data.Settings
import app.fickserver.engine.Activity
import app.fickserver.engine.PublicMethod
import app.fickserver.engine.ServerConfig
import app.fickserver.engine.ServerType
import app.fickserver.service.PhoneAddresses
import app.fickserver.service.PublicState
import app.fickserver.service.ServerState
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class Dialog { CODE, PORT, PAGE, TIMER }

@Composable
fun DetailScreen(
    type: ServerType,
    state: ServerState,
    config: ServerConfig,
    public: PublicState,
    addresses: PhoneAddresses,
    insets: PaddingValues,
    heroModifier: Modifier,
    onToggle: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val servers = context.app.servers
    val activity by servers.log(type).activity.collectAsStateWithLifecycle()
    val stopTimes by servers.stopTimes.collectAsStateWithLifecycle()
    var dialog by rememberSaveable { mutableStateOf<Dialog?>(null) }
    val configure = { change: (ServerConfig) -> ServerConfig -> servers.configure(type, change) }

    Page(
        insets, onBack,
        lead = {
            Hero(
                type.id, type.info, state is ServerState.Running, state is ServerState.Starting, (state as? ServerState.Failed)?.message, heroModifier, onToggle,
                event = activity.lines.firstOrNull(),
            ) {
                Connection(
                    shownAddress(type, config, addresses.local), { "${type.scheme}://$it:${config.port}" }, addresses.local, config.password,
                    if (type == ServerType.FTP || type == ServerType.WEBDAV) "mobil" else null, accessText(config.password),
                    browser = type.isWeb && type != ServerType.WEBDAV,
                )
            }
        },
    ) {
        if (type == ServerType.POLL) Section("Innehåll") {
            ActionRow(R.drawable.ic_edit, "Skriv frågan", config.title.ifBlank { "Fråga och svarsalternativ" }) { dialog = Dialog.PAGE }
        }
        if (type.usesFolder) Content(type, config, configure) { dialog = Dialog.PAGE }
        Section("Så ansluter du") { Steps(type.info.steps) }
        PublicSection(
            PublicTarget(
                type.info, state is ServerState.Running, config.publicBy, public, config.password, addresses.tailscale,
                // FTP öppnar en ny port för varje fil, och det går inte genom en router eller tunnel.
                PublicMethod.entries.filter { type.isWeb || type != ServerType.FTP && !it.webOnly },
                { "${type.scheme}://$it:${config.port}" }, accessNote(type.mayBeOpen, config.password),
            ),
            { servers.publish(type, it) }, { servers.retryPublish(type) },
        )
        Options(type, config, stopTimes[type], configure) { dialog = it }
        AnimatedVisibility(activity.lines.isNotEmpty()) { Events(activity, type.info.lit) }
    }

    when (dialog) {
        Dialog.CODE -> EditDialog(
            "Välj en kod", listOf(Field("Kod", config.password.orEmpty())),
            if (config.publicBy == null) "Minst 4 tecken. Undvik koder som är lätta att gissa." else "Minst 8 tecken, eftersom servern nås från internet.",
            valid = { it[0].trim().length >= if (config.publicBy == null) 4 else 8 }, onDismiss = { dialog = null },
        ) { values -> configure { it.copy(password = values[0].trim()) } }

        Dialog.PORT -> EditDialog(
            "Välj port", listOf(Field("Port", config.port.toString(), number = true)), "Ett tal mellan 1024 och 65535.",
            valid = { it[0].toIntOrNull() in 1024..65535 }, onDismiss = { dialog = null },
        ) { values -> configure { it.copy(port = values[0].toInt()) } }

        Dialog.PAGE -> if (type == ServerType.POLL) EditDialog(
            "Skriv frågan", listOf(Field("Fråga", config.title), Field("Svar, ett per rad", config.text, lines = 4)),
            "Om du ändrar något börjar räkningen om.", valid = { it[1].lines().count(String::isNotBlank) in 2..20 }, onDismiss = { dialog = null },
        ) { values -> configure { it.copy(title = values[0].trim(), text = values[1].trim()) } } else EditDialog(
            "Skriv din sida", listOf(Field("Rubrik", config.title), Field("Text", config.text, lines = 5)),
            "Visas så länge mappen saknar en egen index.html.", onDismiss = { dialog = null },
        ) { values -> configure { it.copy(title = values[0].trim(), text = values[1].trim()) } }

        Dialog.TIMER -> Sheet({ dialog = null }) { close ->
            TimerContent(config.stopAfter) { minutes ->
                configure { it.copy(stopAfter = minutes) }
                close()
            }
        }

        null -> Unit
    }
}

private fun duration(minutes: Int) = when {
    minutes < 60 -> "$minutes minuter"
    minutes == 60 -> "1 timme"
    else -> "${minutes / 60} timmar"
}

@Composable
internal fun TimerContent(current: Int?, onPick: (Int?) -> Unit) {
    SheetTitle("Stäng av automatiskt")
    Text(
        "Bra om du bara ska dela något en stund. Tiden räknas från att servern startas, varje gång.",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        Column {
            listOf(null, 30, 60, 4 * 60, 12 * 60).forEachIndexed { i, minutes ->
                if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.outlineVariant)
                val chosen = minutes == current
                Row(
                    Modifier.fillMaxWidth().selectable(chosen, role = Role.RadioButton) { onPick(minutes) }.heightIn(min = 60.dp).padding(horizontal = 20.dp),
                    Arrangement.SpaceBetween, Alignment.CenterVertically,
                ) {
                    Text(if (minutes == null) "Aldrig" else "Efter ${duration(minutes)}", style = MaterialTheme.typography.titleMedium)
                    if (chosen) AppIcon(R.drawable.ic_check, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

/** Rutan överst på en sida, som lyser när servern är igång. */
@Composable
fun Hero(
    id: String,
    info: ServerInfo,
    running: Boolean,
    busy: Boolean,
    problem: String?,
    modifier: Modifier,
    onToggle: () -> Unit,
    label: String = if (running) "Stoppa" else "Starta",
    event: Any? = null,
    /** Visas ovanför knappen medan något hämtas. */
    progress: @Composable () -> Unit = {},
    connection: @Composable () -> Unit,
) {
    val content by animateColorAsState(if (running) Ink else MaterialTheme.colorScheme.onSurface, label = "text")
    val haptics = LocalHapticFeedback.current
    Surface(modifier.fillMaxWidth(), RoundedCornerShape(30.dp), Color.Transparent, content) {
        // Färgen kommer från knappen, som sitter längst ner.
        Column(
            Modifier.flood(running, info.lit, MaterialTheme.colorScheme.surfaceContainer) { Offset(it.width / 2, it.height) }.animateContentSize().padding(20.dp),
        ) {
            val motion = rememberMotion(true, Triple(running, busy, event), if (running) 3 else if (busy) 60 else 1)
            if (running) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    ArtView(info.art, artColors(info, true), 72.dp, LocalSharedArt.current(id), time = motion)
                    Text(info.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
                }
                connection()
            } else {
                ArtView(info.art, artColors(info, false), 120.dp, LocalSharedArt.current(id), time = motion)
                Text(info.name, Modifier.padding(top = 14.dp).semantics { heading() }, style = MaterialTheme.typography.headlineLarge)
                Text(info.about, Modifier.padding(top = 6.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
            }
            if (problem != null) {
                val color = MaterialTheme.colorScheme.error
                Row(
                    Modifier.padding(top = 16.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(color.copy(alpha = 0.1f)).padding(16.dp, 14.dp),
                    Arrangement.spacedBy(12.dp),
                ) {
                    AppIcon(R.drawable.ic_alert, tint = color)
                    Text(problem, color = color, style = MaterialTheme.typography.titleSmall)
                }
            }
            progress()
            Button(
                {
                    haptics.performHapticFeedback(if (running) HapticFeedbackType.ToggleOff else HapticFeedbackType.ToggleOn)
                    onToggle()
                },
                Modifier.fillMaxWidth().padding(top = 20.dp).heightIn(min = 62.dp), shape = CircleShape,
                colors = if (running) ButtonDefaults.buttonColors(Ink, Color.White) else ButtonDefaults.buttonColors(),
            ) {
                val tint = if (running) Color.White else MaterialTheme.colorScheme.onPrimary
                if (busy) CircularProgressIndicator(Modifier.size(22.dp), tint, 2.5.dp) else AppIcon(R.drawable.ic_power, tint = tint)
                Text(if (busy && label == "Starta") "Startar" else label, Modifier.padding(start = 10.dp), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** Adressen, koden och QR-koden för något som är igång. [browser] är sant om det går att öppna i en webbläsare. */
@Composable
fun Connection(shown: String, url: (host: String) -> String, address: String?, password: String?, user: String?, access: String, browser: Boolean) {
    val context = LocalContext.current
    // QR-koden innehåller koden, så den som skannar slipper skriva in den.
    val login = codeLink(password)

    SelectionContainer(Modifier.padding(top = 16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                shown, style = MaterialTheme.typography.headlineLarge, maxLines = 1,
                autoSize = TextAutoSize.StepBased(18.sp, MaterialTheme.typography.headlineLarge.fontSize),
            )
            if (user != null) Text("Användarnamn $user", style = MaterialTheme.typography.titleMedium)
            Text(access, style = MaterialTheme.typography.titleMedium)
        }
    }
    if (address == null) {
        return Text("Anslut telefonen till wifi för att få en adress.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
    }
    Row(Modifier.padding(top = 16.dp), Arrangement.spacedBy(8.dp)) {
        CopyAction(url(address), Modifier.weight(1f))
        HeroAction(R.drawable.ic_share, "Dela", Modifier.weight(1f)) { context.shareAddress(url(address), password) }
        if (browser) HeroAction(R.drawable.ic_open, "Öppna", Modifier.weight(1f)) {
            val open = Intent(Intent.ACTION_VIEW, (url("127.0.0.1") + login).toUri())
            runCatching { context.startActivity(open) }
                .onFailure { Toast.makeText(context, "Ingen webbläsare hittades", Toast.LENGTH_SHORT).show() }
        }
    }
    if (browser) Column(
        Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Color.White).padding(24.dp, 26.dp, 24.dp, 18.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally,
    ) {
        QrCode(url(address) + login, Modifier.widthIn(max = 220.dp).fillMaxWidth())
        Text(
            if (password == null) "Skanna med kameran på den andra telefonen." else "Skanna med kameran på den andra telefonen. Koden följer med.",
            style = MaterialTheme.typography.bodyMedium, color = Ink, textAlign = TextAlign.Center,
        )
    }
}

/** Koden läggs efter #. Den delen stannar i webbläsaren och syns inte i någons loggar på vägen. */
fun codeLink(password: String?) = password?.let { "/#kod=${Uri.encode(it)}" }.orEmpty()

@Composable
fun rememberCopy(text: String): () -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Adress", text))) } }
}

fun Context.shareAddress(url: String, password: String?) {
    val text = url + password?.let { "\nKod: $it" }.orEmpty()
    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
}

@Composable
fun HeroAction(
    icon: Int,
    label: String,
    modifier: Modifier = Modifier,
    background: Color = Color.White.copy(alpha = 0.5f),
    content: Color = Ink,
    onClick: () -> Unit,
) = Surface(onClick, modifier, shape = RoundedCornerShape(18.dp), color = background, contentColor = content) {
    Column(Modifier.padding(vertical = 11.dp), Arrangement.spacedBy(4.dp), Alignment.CenterHorizontally) {
        AppIcon(icon, Modifier.size(22.dp), content)
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

/** Kopierar och visar en bock en stund, för äldre Android säger inte själv till. */
@Composable
fun CopyAction(text: String, modifier: Modifier = Modifier, background: Color = Color.White.copy(alpha = 0.5f), content: Color = Ink) {
    val copy = rememberCopy(text)
    var copied by remember(text) { mutableIntStateOf(0) }
    LaunchedEffect(copied) {
        if (copied > 0) {
            delay(1800)
            copied = 0
        }
    }
    HeroAction(if (copied > 0) R.drawable.ic_check else R.drawable.ic_copy, if (copied > 0) "Kopierad" else "Kopiera", modifier, background, content) {
        copy()
        copied++
    }
}

@Composable
private fun Content(type: ServerType, config: ServerConfig, configure: ((ServerConfig) -> ServerConfig) -> Unit, onEditPage: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(uri, access)
        configure { it.copy(folder = uri.toString()) }
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        if (files.isNotEmpty()) scope.launch {
            val added = context.app.servers.addFiles(type, files)
            val text = when {
                added < files.size -> "$added av ${files.size} filer kunde läggas till"
                added == 1 -> "Filen är tillagd"
                else -> "$added filer är tillagda"
            }
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        }
    }
    Section("Innehåll") {
        if (type == ServerType.WEBSITE) {
            ActionRow(R.drawable.ic_edit, "Skriv din sida", config.title.ifBlank { "Rubrik och text, ingen kod behövs" }, onClick = onEditPage)
            RowDivider()
        }
        ActionRow(R.drawable.ic_add_file, "Lägg till filer", if (type == ServerType.WEBSITE) "HTML, bilder eller hela sidan som en zip-fil" else "Kopierar filer till mappen som delas") {
            pickFiles.launch(arrayOf("*/*"))
        }
        RowDivider()
        ActionRow(R.drawable.ic_folder, "Mapp som delas", folderName(config.folder)) {
            // Föreslå kamerans mapp för bilder, annars senaste platsen.
            val dcim = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:DCIM")
            pickFolder.launch(config.folder?.toUri() ?: dcim.takeIf { type == ServerType.MEDIA })
        }
        if (config.folder != null) {
            RowDivider()
            ActionRow(R.drawable.ic_undo, "Använd appens egen mapp igen", "Mappen du valt lämnas orörd") { configure { it.copy(folder = null) } }
        }
    }
}

private fun folderName(folder: String?): String {
    if (folder == null) return "Appens egen mapp"
    val id = runCatching { DocumentsContract.getTreeDocumentId(folder.toUri()) }.getOrDefault("")
    return id.substringAfter(':').ifEmpty { "Hela lagringen" }
}

@Composable
private fun CodeBox(command: String) = Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(start = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    SelectionContainer(Modifier.weight(1f).padding(vertical = 12.dp)) {
        Text(command, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
    RoundButton(R.drawable.ic_copy, "Kopiera kommandot", rememberCopy(command), background = Color.Transparent)
}

/** Numrerade steg. Det som står efter en radbrytning är ett kommando. */
@Composable
fun Steps(steps: List<String>, modifier: Modifier = Modifier.padding(20.dp, 16.dp)) = Column(modifier) {
    val track = MaterialTheme.colorScheme.outlineVariant
    steps.forEachIndexed { i, step ->
        val last = i == steps.lastIndex
        Row(
            Modifier.drawBehind {
                // Linjen som binder ihop stegen.
                if (!last) drawLine(track, Offset(14.dp.toPx(), 14.dp.toPx()), Offset(14.dp.toPx(), size.height + 14.dp.toPx()), 2.dp.toPx())
            }.padding(bottom = if (last) 0.dp else 18.dp),
            Arrangement.spacedBy(16.dp),
        ) {
            Box(Modifier.size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), Alignment.Center) {
                Text("${i + 1}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimary)
            }
            Column(Modifier.padding(top = 2.dp), Arrangement.spacedBy(8.dp)) {
                Text(step.substringBefore('\n'), style = MaterialTheme.typography.bodyLarge)
                if ('\n' in step) CodeBox(step.substringAfter('\n'))
            }
        }
    }
}

@Composable
private fun Options(
    type: ServerType,
    config: ServerConfig,
    stopAt: Long?,
    configure: ((ServerConfig) -> ServerConfig) -> Unit,
    show: (Dialog) -> Unit,
) = Section("Inställningar") {
    val locked = config.publicBy != null && !type.mayBeOpen
    SwitchRow(
        R.drawable.ic_lock, "Kräv kod",
        when {
            locked -> "Behövs så länge servern nås från internet"
            config.password == null -> "Alla på nätverket släpps in"
            type == ServerType.WEBHOOK -> "Gäller bara den som vill läsa anropen"
            else -> "Bara den som har koden släpps in"
        },
        config.password != null, enabled = !locked,
    ) { on -> configure { it.copy(password = if (on) (if (config.publicBy == null) Settings.newCode() else Settings.newStrongCode()) else null) } }
    if (config.password != null) {
        RowDivider()
        ActionRow(R.drawable.ic_code, "Kod", spaced(config.password)) { show(Dialog.CODE) }
    }
    if (type == ServerType.FILES) {
        RowDivider()
        SwitchRow(
            R.drawable.ic_inbox, "Bara inlämning", "Andra kan lämna filer men inte se vad som finns", config.onlyReceive,
        ) { on -> configure { it.copy(onlyReceive = on, allowUpload = on || it.allowUpload) } }
    }
    if (type.canReceiveFiles && !config.onlyReceive) {
        RowDivider()
        SwitchRow(R.drawable.ic_upload, "Tillåt uppladdning", "Andra kan skicka filer till telefonen", config.allowUpload) { on -> configure { it.copy(allowUpload = on) } }
        RowDivider()
        SwitchRow(
            R.drawable.ic_trash, "Tillåt ändringar",
            if (type != ServerType.FILES) "Andra kan ta bort, byta namn på och ersätta filer" else "Andra kan ta bort, byta namn på och flytta filer",
            config.allowDelete,
        ) { on -> configure { it.copy(allowDelete = on) } }
    }
    if (type == ServerType.MEDIA) {
        RowDivider()
        SwitchRow(
            R.drawable.ic_tv, "Visa på tv",
            if (config.publicBy == null) "Tv-apparater på samma wifi hittar bilderna, utan kod" else "Pausat så länge servern nås från internet", config.tv,
        ) { on -> configure { it.copy(tv = on) } }
    }
    if (type == ServerType.STATUS) {
        RowDivider()
        SwitchRow(R.drawable.ic_sliders, "Fjärrkontroll", "Ring telefonen, tänd ficklampan och läs upp text från sidan", config.remote) { on -> configure { it.copy(remote = on) } }
    }
    if (type == ServerType.CAMERA) {
        RowDivider()
        SwitchRow(R.drawable.ic_motion, "Rörelsevakt", "Sparar en bild när något rör sig", config.motion) { on -> configure { it.copy(motion = on) } }
        RowDivider()
        SwitchRow(R.drawable.ic_flip, "Använd frontkameran", "Kameran på skärmens sida", config.frontCamera) { on -> configure { it.copy(frontCamera = on) } }
        RowDivider()
        SwitchRow(R.drawable.ic_quality, "Högre bildkvalitet", "Kräver bra wifi och drar mer batteri", config.highQuality) { on -> configure { it.copy(highQuality = on) } }
    }
    if (!type.needsScreen) {
        RowDivider()
        SwitchRow(R.drawable.ic_restart, "Starta med telefonen", "Servern startar själv efter en omstart", config.autoStart) { on -> configure { it.copy(autoStart = on) } }
    }
    RowDivider()
    val context = LocalContext.current
    SwitchRow(R.drawable.ic_bell, "Säg till när något händer", "En notis när någon ansluter eller gör något", config.notify) { on ->
        configure { it.copy(notify = on) }
        // Har användaren sagt nej till notiser går det bara att ändra i telefonens inställningar.
        if (on && !NotificationManagerCompat.from(context).areNotificationsEnabled()) runCatching {
            context.startActivity(Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName))
        }
    }
    RowDivider()
    ActionRow(
        R.drawable.ic_timer, "Stäng av automatiskt",
        when {
            stopAt != null -> "Klockan ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(stopAt))}"
            config.stopAfter != null -> "Efter ${duration(config.stopAfter)}"
            else -> "Servern är igång tills du stoppar den"
        },
    ) { show(Dialog.TIMER) }
    RowDivider()
    ActionRow(R.drawable.ic_port, "Port", "${config.port}. Ändra bara om numret redan används.") { show(Dialog.PORT) }
}

@Composable
fun Events(activity: Activity, lit: Color) = Section("Senaste händelser") {
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val rail = MaterialTheme.colorScheme.outlineVariant
    Column(Modifier.padding(20.dp, 10.dp).animateContentSize()) {
        val lines = activity.lines.take(12)
        lines.forEachIndexed { i, line ->
            Row(
                // Den senaste lyser i serverns färg, och en linje binder ihop den med det som hände innan.
                Modifier.fillMaxWidth().drawBehind {
                    val center = Offset(7.dp.toPx(), 21.dp.toPx())
                    if (i > 0) drawLine(rail, Offset(center.x, 0f), center, 2.dp.toPx())
                    if (i < lines.lastIndex) drawLine(rail, center, Offset(center.x, size.height), 2.dp.toPx())
                    drawCircle(if (i == 0) lit else rail, (if (i == 0) 7 else 4).dp.toPx(), center)
                }.padding(start = 28.dp, top = 10.dp, bottom = 10.dp),
                Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "${if (line.client == "127.0.0.1") "Den här telefonen" else line.client} ${line.text}", Modifier.weight(1f),
                    style = if (i == 0) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                )
                Text(time.format(Date(line.time)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

class Field(val label: String, val value: String, val number: Boolean = false, val lines: Int = 1, val secret: Boolean = false)

/** En ruta där man ändrar något. */
@Composable
fun EditDialog(
    title: String,
    fields: List<Field>,
    help: String,
    valid: (List<String>) -> Boolean = { true },
    saveLabel: String = "Spara",
    extra: @Composable () -> Unit = {},
    closeOnSave: Boolean = true,
    onDismiss: () -> Unit,
    onSave: (List<String>) -> Unit,
) = Sheet(onDismiss) { close ->
    EditContent(title, fields, help, valid, saveLabel, extra, close) {
        onSave(it)
        if (closeOnSave) close()
    }
}

@Composable
internal fun EditContent(
    title: String,
    fields: List<Field>,
    help: String,
    valid: (List<String>) -> Boolean,
    saveLabel: String,
    extra: @Composable () -> Unit,
    onCancel: () -> Unit,
    onSave: (List<String>) -> Unit,
) {
    // Markören står efter det som redan är skrivet.
    var values by rememberSaveable(stateSaver = listSaver({ list -> list.map { it.text } }, { list -> list.map { TextFieldValue(it, TextRange(it.length)) } })) {
        mutableStateOf(fields.map { TextFieldValue(it.value, TextRange(it.value.length)) })
    }
    val texts = values.map { it.text }
    val first = remember { FocusRequester() }
    // Är det bara en sak att ändra kan man börja skriva direkt.
    if (fields.size == 1) LaunchedEffect(Unit) {
        delay(300)
        first.requestFocus()
    }
    SheetTitle(title)
    Text(help, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    fields.forEachIndexed { i, field ->
        TextField(
            values[i], { new -> values = values.toMutableList().also { it[i] = new } },
            Modifier.fillMaxWidth().then(if (i == 0) Modifier.focusRequester(first) else Modifier),
            textStyle = if (field.lines == 1) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge,
            label = { Text(field.label) }, singleLine = field.lines == 1, minLines = field.lines, maxLines = 8,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (field.number) KeyboardType.Number else if (field.secret) KeyboardType.Password else KeyboardType.Text,
                imeAction = if (field.lines > 1) ImeAction.Default else if (i < fields.lastIndex) ImeAction.Next else ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { if (valid(texts)) onSave(texts) }),
            visualTransformation = if (field.secret) PasswordVisualTransformation() else VisualTransformation.None,
            shape = RoundedCornerShape(18.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant, unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
            ),
        )
    }
    extra()
    SheetButtons(saveLabel, { onSave(texts) }, "Avbryt", onCancel, valid(texts))
}
