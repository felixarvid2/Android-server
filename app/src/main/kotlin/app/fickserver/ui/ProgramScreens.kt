package app.fickserver.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fickserver.R
import app.fickserver.app
import app.fickserver.data.Settings
import app.fickserver.engine.PublicMethod
import app.fickserver.programs.BadCommandException
import app.fickserver.programs.Program
import app.fickserver.programs.Recipe
import app.fickserver.programs.parseRunCommand
import app.fickserver.programs.recipes
import app.fickserver.programs.splitWords
import app.fickserver.service.PhoneAddresses
import app.fickserver.service.ProgramState
import app.fickserver.service.PublicState
import app.fickserver.service.megabytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

val programLit = Color(0xFFD3E84F)
val programDeep = Color(0xFF5C6A00)

private const val CUSTOM_ABOUT = "En egen avbild. Hur bra den fungerar beror på vad den behöver, så läs det programmet skriver om det inte startar."

private class Look(val art: Art, val lit: Color, val deep: Color)

private val looks = mapOf(
    "terminal" to Look(Arts.terminal, Color(0xFFB9EE6B), Color(0xFF3E6B0B)),
    "node-red" to Look(Arts.nodes, Color(0xFFFFA48F), Color(0xFFA83A20)),
    "gitea" to Look(Arts.branch, Color(0xFF8BE0B4), Color(0xFF14704A)),
    "memos" to Look(Arts.notebook, Color(0xFFFFD66B), Color(0xFF806000)),
    "ntfy" to Look(Arts.bell, Color(0xFF6FD9DC), Color(0xFF0D7377)),
    "redis" to Look(Arts.layers, Color(0xFFFF9DB0), Color(0xFFAE2347)),
    "ssh" to Look(Arts.key, Color(0xFFB9B4FF), Color(0xFF4C42C2)),
)
private val customLook = Look(Arts.parcel, programLit, programDeep)

private fun present(name: String, summary: String, about: String, look: Look) = ServerInfo(name, summary, look.art, look.lit, look.deep, about, emptyList())

val Recipe.info get() = present(name, summary, about, looks[id] ?: customLook)
val Program.info get() = recipes.firstOrNull { it.id == recipe }?.info?.let { present(name, it.summary, it.about, looks[recipe] ?: customLook) }
    ?: present(name, image, CUSTOM_ABOUT, customLook)

fun shownAddress(program: Program, address: String?) = when {
    program.listensOn == null -> "Ingen port"
    address == null -> "Väntar på wifi"
    program.web -> "$address:${program.port}"
    else -> "${program.scheme}://$address:${program.port}"
}

fun accessText(program: Program) = if (program.password == null && (!program.web || program.mayBeOpen)) "Programmets egen inloggning gäller" else accessText(program.password)

private fun describe(state: ProgramState?, summary: String) = when (state) {
    is ProgramState.Installing -> state.step
    ProgramState.Starting -> "Startar"
    ProgramState.Running -> "Igång"
    is ProgramState.Failed -> "Kunde inte starta. Tryck för att se varför."
    else -> summary
}

/** Alla program: de som finns på telefonen, de färdiga recepten och vägen till egna avbilder. */
@Composable
fun ProgramsScreen(
    programs: List<Program>,
    states: Map<String, ProgramState>,
    insets: PaddingValues,
    onOpen: (String) -> Unit,
    onGuide: () -> Unit,
    onBack: () -> Unit,
) {
    var adding by rememberSaveable { mutableStateOf(false) }
    Page(
        insets, onBack,
        lead = {
            Intro(
                Arts.containers, ArtColors.neutral(programLit, programDeep, isSystemInDarkTheme()), "Docker-program",
                "Tusentals program finns som färdiga paket som kallas Docker-avbilder. Appen hämtar dem och kör dem direkt på telefonen, utan rot.",
            )
        },
    ) {
        if (programs.isNotEmpty()) Tiles("På telefonen", programs) { program, wide ->
            val state = states[program.id]
            ProgramTile(program.id, program.info, describe(state, program.info.summary), wide, state is ProgramState.Running, state is ProgramState.Failed) { onOpen(program.id) }
        }
        val left = recipes.filter { recipe -> programs.none { it.id == recipe.id } }
        if (left.isNotEmpty()) Tiles("Börja här", left) { recipe, wide -> ProgramTile(recipe.id, recipe.info, recipe.summary, wide, false, false, "${recipe.download} MB") { onOpen(recipe.id) } }
        Section("För dig som kan mer") {
            ActionRow(R.drawable.ic_add, "Lägg till en egen avbild", "Skriv ett namn eller klistra in ett docker run-kommando") { adding = true }
            RowDivider()
            ActionRow(R.drawable.ic_server, "Riktig Docker", "Se om din telefon klarar det och hur du gör", onClick = onGuide)
        }
        Section("Bra att veta") {
            Paragraphs(
                "Kör bara avbilder du litar på" to "Ett program här är inte instängt som i riktig Docker. Det kan läsa allt som appen kommer åt, även filerna i Fildelning och appens koder.",
                "Allt fungerar inte" to "Program som vill styra nätverk, enheter eller andra containrar går inte. Docker Compose stöds inte heller, men du kan lägga till flera avbilder som pratar med varandra på 127.0.0.1.",
                "Det går långsammare" to "Räkna med att program som arbetar med många filer tar längre tid än på en dator.",
                "Om stora program stängs av" to "Android begränsar hur många processer som får vara igång. I utvecklarinställningarna på nyare telefoner finns ett reglage som stänger av gränsen.",
            )
        }
    }
    if (adding) AddDialog({ adding = false }) { onOpen(it) }
}

/** Två rutor i bredd, lika höga. En ensam sista ruta fyller hela raden. */
@Composable
private fun <T> Tiles(title: String, items: List<T>, tile: @Composable (T, wide: Boolean) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Heading(title)
    items.chunked(2).forEach { pair ->
        Row(Modifier.height(IntrinsicSize.Max), Arrangement.spacedBy(12.dp)) {
            pair.forEach { Box(Modifier.weight(1f).fillMaxHeight(), propagateMinConstraints = true) { tile(it, pair.size == 1) } }
        }
    }
}

@Composable
private fun ProgramTile(id: String, info: ServerInfo, text: String, wide: Boolean, running: Boolean, failed: Boolean, size: String? = null, onOpen: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val soft = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        onOpen, Modifier.pressable(touch), shape = cardShape, color = if (running) info.lit else MaterialTheme.colorScheme.surfaceContainer,
        contentColor = if (running) Ink else MaterialTheme.colorScheme.onSurface, interactionSource = touch,
    ) {
        val words = @Composable {
            TileName(info.name)
            Text(
                text, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis,
                color = if (running) Ink else if (failed) MaterialTheme.colorScheme.error else soft,
            )
        }
        val megabytes = @Composable { if (size != null) Text(size, style = MaterialTheme.typography.labelSmall, color = soft) }
        if (wide) Row(Modifier.padding(16.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            ArtView(info.art, artColors(info, running), 60.dp, LocalSharedArt.current(id))
            Column(Modifier.weight(1f)) { words() }
            megabytes()
        } else Column(Modifier.padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                ArtView(info.art, artColors(info, running), 60.dp, LocalSharedArt.current(id))
                megabytes()
            }
            Spacer(Modifier.height(14.dp))
            words()
        }
    }
}

@Composable
private fun AddDialog(onDismiss: () -> Unit, onAdded: (String) -> Unit) {
    val manager = LocalContext.current.app.programs
    var problem by rememberSaveable { mutableStateOf<String?>(null) }
    var web by rememberSaveable { mutableStateOf(true) }
    var asked by rememberSaveable { mutableStateOf<String?>(null) }
    val askNotifications = rememberStarter()
    val text = asked
    if (text == null) EditDialog(
        "Egen avbild", listOf(Field("Avbild eller docker run-kommando", "", lines = 3)),
        problem ?: "Till exempel nginx, ghcr.io/namn/avbild eller ett helt kommando från en guide.",
        valid = { it[0].isNotBlank() }, saveLabel = "Fortsätt", closeOnSave = false, onDismiss = onDismiss,
    ) { (value) ->
        try {
            parseRunCommand(value)
            asked = value
        } catch (e: BadCommandException) {
            problem = e.message
        }
    } else {
        val run = remember(text) { parseRunCommand(text) }
        EditDialog(
            run.image, listOf(Field("Port inuti avbilden", run.innerPort?.toString().orEmpty(), number = true)),
            "Lämna tomt om du inte vet. Då används den som avbilden själv anger." +
                if (run.ignored.isEmpty()) "" else "\n\nDet här går inte på en telefon och hoppas över: ${run.ignored.joinToString(", ")}.",
            valid = { it[0].isBlank() || it[0].toIntOrNull() in 1..65535 }, saveLabel = "Hämta och starta",
            extra = {
                SwitchRow(null, "Har en webbsida", "Appens kod skyddar den. Stäng av för till exempel databaser och spelservrar.", web) { web = it }
            },
            onDismiss = onDismiss,
        ) { (port) -> askNotifications { onAdded(manager.add(run, port.toIntOrNull(), web)) } }
    }
}

/** Frågar om notiser en gång innan något startas, precis som för servrarna. */
@Composable
private fun rememberStarter(): (() -> Unit) -> Unit {
    val app = LocalContext.current.app
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    return { action ->
        if (Build.VERSION.SDK_INT >= 33 && !app.settings.askedForNotifications) {
            app.settings.askedForNotifications = true
            ask.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        action()
    }
}

private enum class Edit { CODE, PORT, INNER_PORT, COMMAND, ENV, RUN, REMOVE }

/** Sidan för ett program, eller för ett recept som inte är hämtat än. */
@Composable
fun ProgramScreen(
    id: String,
    program: Program?,
    state: ProgramState,
    public: PublicState,
    addresses: PhoneAddresses,
    insets: PaddingValues,
    heroModifier: Modifier,
    onBack: () -> Unit,
) {
    val manager = LocalContext.current.app.programs
    val recipe = recipes.firstOrNull { it.id == (program?.recipe ?: id) }
    val installed by manager.installed.collectAsStateWithLifecycle()
    val activity by manager.log(id).activity.collectAsStateWithLifecycle()
    val output by manager.output(id).collectAsStateWithLifecycle()
    var edit by rememberSaveable { mutableStateOf<Edit?>(null) }
    val start = rememberStarter()
    val running = state is ProgramState.Running
    val info = program?.info ?: recipe!!.info

    Page(
        insets, onBack,
        lead = {
            Hero(
                id, info, running, state is ProgramState.Installing || state is ProgramState.Starting, (state as? ProgramState.Failed)?.message, heroModifier,
                { start { if (program == null) manager.add(recipe!!) else manager.toggle(id) } },
                when {
                    running -> "Stoppa"
                    state is ProgramState.Installing -> "Avbryt hämtningen"
                    state is ProgramState.Starting -> "Startar"
                    id in installed -> "Starta"
                    else -> "Hämta och starta" + recipe?.let { ", ${it.download} MB" }.orEmpty()
                },
                progress = { if (state is ProgramState.Installing) Progress(state, info.lit) },
            ) {
                if (program?.listensOn != null) Connection(
                    shownAddress(program, addresses.local), { "${program.scheme}://$it:${program.port}" }, addresses.local, program.password,
                    if (program.scheme == "ssh") "root" else null, accessText(program), browser = program.web,
                ) else Text("Programmet arbetar utan att öppna någon port.", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyLarge)
            }
        },
    ) {
            if (recipe != null) Section("Det här kan du göra") {
                Column(Modifier.padding(20.dp, 14.dp), Arrangement.spacedBy(14.dp)) {
                    recipe.uses.forEach {
                        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Box(Modifier.size(26.dp).clip(CircleShape).background(info.lit), Alignment.Center) { AppIcon(R.drawable.ic_check, Modifier.size(17.dp), Ink) }
                            Text(it, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    recipe.login?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
            if (program == null) return@Page
            if (output.isNotEmpty() && (state is ProgramState.Failed || state is ProgramState.Starting)) Output(output)
            if (program.listensOn != null) PublicSection(
                PublicTarget(
                    info, running, program.publicBy, public, program.password, addresses.tailscale,
                    PublicMethod.entries.filter { program.web || !it.webOnly }, { "${program.scheme}://$it:${program.port}" },
                    when {
                        program.password != null || program.web && !program.mayBeOpen -> accessNote(false, program.password)
                        program.web -> "Ingen kod används, bara programmets egna konton. Skapa ditt innan du öppnar det, annars kan någon annan hinna före."
                        else -> "Appen kan inte lägga någon kod på det här programmet. Alla som får adressen kan försöka ansluta."
                    },
                ),
                { manager.publish(id, it) }, { manager.retryPublish(id) },
            )
            Section("Inställningar") {
                val locked = program.publicBy != null && !program.mayBeOpen
                if (program.web) {
                    SwitchRow(
                        R.drawable.ic_lock, "Kräv kod", if (locked) "Behövs så länge programmet nås från internet" else if (program.password == null) (if (program.mayBeOpen) "Bara programmets egna konton skyddar" else "Alla på nätverket släpps in") else "Bara den som har koden släpps in",
                        program.password != null, enabled = !locked,
                    ) { on -> manager.configure(id) { it.copy(password = if (!on) null else if (it.publicBy == null) Settings.newCode() else Settings.newStrongCode()) } }
                    RowDivider()
                }
                if (program.password != null) {
                    ActionRow(R.drawable.ic_code, "Kod", spaced(program.password)) { edit = Edit.CODE }
                    RowDivider()
                }
                SwitchRow(R.drawable.ic_restart, "Starta med telefonen", "Programmet startar själv efter en omstart", program.autoStart) { on -> manager.configure(id) { it.copy(autoStart = on) } }
                if (program.web || recipe != null) {
                    RowDivider()
                    ActionRow(R.drawable.ic_port, "Port", "${program.port}. Ändra bara om numret redan används.") { edit = Edit.PORT }
                }
                if (recipe == null) {
                    RowDivider()
                    ActionRow(R.drawable.ic_port, "Port inuti avbilden", program.innerPort?.toString() ?: "Ingen") { edit = Edit.INNER_PORT }
                    RowDivider()
                    ActionRow(R.drawable.ic_command, "Kommando", program.command.joinToString(" ").ifEmpty { "Avbildens eget" }) { edit = Edit.COMMAND }
                }
                RowDivider()
                ActionRow(R.drawable.ic_sliders, "Miljövariabler", program.env.keys.joinToString().ifEmpty { "Inga egna" }) { edit = Edit.ENV }
            }
            if (id in installed) {
                Section("Underhåll") {
                    ActionRow(R.drawable.ic_command, "Kör ett kommando", "Till exempel ls /telefon, i samma miljö som programmet") { edit = Edit.RUN }
                    RowDivider()
                    ActionRow(R.drawable.ic_download, "Hämta senaste versionen", "Dina sparade data ligger kvar") { manager.install(id) }
                    RowDivider()
                    val size by produceState<Long?>(null, state) { value = withContext(Dispatchers.IO) { manager.size(id) } }
                    ActionRow(R.drawable.ic_trash, "Ta bort", size?.let { "Frigör ${megabytes(it)}. Sparade data försvinner." } ?: "Sparade data försvinner.", danger = true) { edit = Edit.REMOVE }
                }
            } else if (state !is ProgramState.Installing) Section("Underhåll") {
                ActionRow(R.drawable.ic_trash, "Ta bort", "Programmet försvinner ur listan", danger = true) { edit = Edit.REMOVE }
            }
            if (activity.lines.isNotEmpty()) Events(activity)
            if (output.isNotEmpty() && running) Output(output)
    }
    if (program != null) edit?.let { Edits(it, program, { edit = null }, onBack) }
}

@Composable
private fun Progress(state: ProgramState.Installing, color: Color) = Column(Modifier.padding(top = 20.dp), Arrangement.spacedBy(10.dp)) {
    Text(state.step, style = MaterialTheme.typography.titleMedium)
    val track = MaterialTheme.colorScheme.surfaceVariant
    val bar = Modifier.fillMaxWidth().height(14.dp).clip(CircleShape)
    if (state.progress == null) LinearProgressIndicator(bar, color, track) else {
        val part by animateFloatAsState(state.progress, label = "hämtat")
        LinearProgressIndicator({ part }, bar, color, track, gapSize = 0.dp, drawStopIndicator = {})
    }
    Text("Du kan stänga appen under tiden.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Output(lines: List<String>) = Section("Det programmet skriver") {
    SelectionContainer(Modifier.horizontalScroll(rememberScrollState()).padding(20.dp)) {
        Text(lines.takeLast(40).joinToString("\n"), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, softWrap = false)
    }
}

@Composable
private fun Edits(edit: Edit, program: Program, onDismiss: () -> Unit, onRemoved: () -> Unit) {
    val manager = LocalContext.current.app.programs
    val change = { new: (Program) -> Program -> manager.configure(program.id, new) }
    when (edit) {
        Edit.CODE -> {
            // Ett program utan webbsida har inget skydd mot snabba gissningar.
            val short = program.web && program.publicBy == null
            EditDialog(
                "Välj en kod", listOf(Field("Kod", program.password.orEmpty())), if (short) "Minst 4 tecken. Undvik koder som är lätta att gissa." else "Minst 8 bokstäver, siffror, punkter eller streck.",
                valid = { if (short) it[0].trim().length >= 4 else it[0].trim().matches(Regex("[A-Za-z0-9._-]{8,}")) }, onDismiss = onDismiss,
            ) { (code) -> change { it.copy(password = code.trim()) } }
        }
        Edit.PORT -> EditDialog(
            "Välj port", listOf(Field("Port", program.port.toString(), number = true)), "Ett tal mellan 1024 och 65535.",
            valid = { it[0].toIntOrNull() in 1024..65535 && !(program.web && it[0].toIntOrNull() == program.innerPort) }, onDismiss = onDismiss,
        ) { (port) -> change { it.copy(port = port.toInt()) } }
        Edit.INNER_PORT -> EditDialog(
            "Port inuti avbilden", listOf(Field("Port", program.innerPort?.toString().orEmpty(), number = true)),
            "Porten som programmet självt lyssnar på. Den står i avbildens beskrivning. På samma wifi går den också att nå direkt, utan appens kod.",
            valid = { it[0].isBlank() || it[0].toIntOrNull() in 1..65535 && !(program.web && it[0].toIntOrNull() == program.port) }, onDismiss = onDismiss,
        ) { (port) -> change { p -> p.copy(innerPort = port.toIntOrNull(), port = if (p.web) p.port else port.toIntOrNull()?.let(app.fickserver.programs.Guest::realPort) ?: 0) } }
        Edit.COMMAND -> EditDialog(
            "Kommando", listOf(Field("Kommando", program.command.joinToString(" ", transform = ::quoted), lines = 2)), "Lämna tomt för att använda avbildens eget.",
            valid = { runCatching { splitWords(it[0]) }.isSuccess }, onDismiss = onDismiss,
        ) { (command) -> change { it.copy(command = splitWords(command)) } }
        Edit.ENV -> EditDialog(
            "Miljövariabler", listOf(Field("En per rad, NAMN=värde", program.env.entries.joinToString("\n") { "${it.key}=${it.value}" }, lines = 4)),
            "Många avbilder ställs in så här. Vilka som finns står i avbildens beskrivning.",
            valid = { it[0].lines().all { line -> line.isBlank() || line.indexOf('=') > 0 } }, onDismiss = onDismiss,
        ) { (text) -> change { it.copy(env = text.lines().filter(String::isNotBlank).associate { line -> line.substringBefore('=').trim() to line.substringAfter('=') }) } }
        Edit.RUN -> RunDialog(program, onDismiss)
        Edit.REMOVE -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Ta bort ${program.name}?", style = MaterialTheme.typography.headlineSmall) },
            text = { Text("Programmet och allt det har sparat raderas från telefonen. Det går inte att ångra.", style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { Button({ onDismiss(); onRemoved(); manager.remove(program.id) }) { Text("Ta bort") } },
            dismissButton = { TextButton(onDismiss) { Text("Avbryt") } },
        )
    }
}

private fun quoted(word: String) = if (word.isNotEmpty() && word.none { it.isWhitespace() || it in "'\"\\" }) word else "'${word.replace("'", "'\\''")}'"

@Composable
private fun RunDialog(program: Program, onDismiss: () -> Unit) {
    val manager = LocalContext.current.app.programs
    val scope = rememberCoroutineScope()
    var answer by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    EditDialog(
        "Kör ett kommando", listOf(Field("Kommando", "")), "Avbryts efter två minuter.",
        valid = { it[0].isNotBlank() && !busy }, saveLabel = "Kör", closeOnSave = false,
        extra = {
            answer?.let { text ->
                SelectionContainer(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
                    Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, softWrap = false)
                }
            }
        },
        onDismiss = onDismiss,
    ) { (command) ->
        busy = true
        answer = "Arbetar"
        scope.launch {
            val (code, text) = manager.run(program, command, 120)
            answer = text.trimEnd().takeLast(8_000).ifEmpty { if (code == 0) "Klart, utan något att visa." else "Misslyckades med kod $code." }
            busy = false
        }
    }
}

/** Förklarar vad som krävs för riktig Docker, utifrån vad just den här telefonen har. */
@Composable
fun DockerGuide(insets: PaddingValues, onPrograms: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val terminal = remember { context.terminalApp() }
    val virtual = remember { context.packageManager.hasSystemFeature("android.software.virtualization_framework") }
    Page(
        insets, onBack,
        lead = {
            Intro(
                Arts.containerPhone, ArtColors.neutral(programLit, programDeep, isSystemInDarkTheme()), "Riktig Docker",
                "Docker kör program i avskilda containrar. Det kräver delar av Linux som Android stänger av för vanliga appar, så det går inte på alla telefoner.",
            )
        },
    ) {
        Section("Din telefon") {
            Column(Modifier.padding(20.dp), Arrangement.spacedBy(8.dp)) {
                Text(
                    when {
                        terminal != null -> "Androids Linux-terminal är påslagen"
                        virtual -> "Den kan ha stöd för Androids Linux-terminal"
                        else -> "Den saknar stöd för Androids Linux-terminal"
                    },
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    when {
                        terminal != null -> "Öppna den och följ stegen nedan från punkt 3."
                        virtual -> "Prova stegen nedan. Finns inte inställningen har tillverkaren stängt av den."
                        else -> "Använd Docker-programmen i appen i stället. De fungerar utan särskilt stöd i telefonen."
                    },
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            RowDivider()
            if (terminal != null) ActionRow(R.drawable.ic_command, "Öppna terminalen") { runCatching { context.startActivity(terminal) } }
            else if (virtual) ActionRow(R.drawable.ic_sliders, "Öppna utvecklarinställningarna", "Syns först när de är påslagna, se punkt 1") {
                runCatching { context.startActivity(Intent(ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            } else ActionRow(R.drawable.ic_server, "Visa Docker-programmen", onClick = onPrograms)
        }
        Section("Docker i Androids Linux-terminal") {
            Steps(
                listOf(
                    "Öppna Inställningar, Om telefonen, och tryck sju gånger på versionsnumret. Då syns utvecklarinställningarna.",
                    "Slå på Linux-utvecklingsmiljön där. Appen Terminal dyker upp. Den hämtar ett helt Debian på ungefär 600 MB.",
                    "Installera Docker genom att skriva:\ncurl -fsSL https://get.docker.com | sudo sh",
                    "Prova att det fungerar:\nsudo docker run hello-world",
                    "Tillåt porten när terminalen frågar. Då når du den från telefonen på 127.0.0.1.",
                ),
            )
            RowDivider()
            Paragraphs(
                "Vilka telefoner?" to "Pixel med Android 16, och en del andra. De flesta telefoner med Snapdragon saknar stödet.",
                "Fungerar det säkert?" to "Inte alltid. Docker har fungerat för en del, medan andra har behövt byta kärna i det Linux som terminalen kör.",
                "Når andra enheter det?" to "Räkna med att portarna bara går att nå från telefonen själv. Tailscale eller en SSH-tunnel inifrån Linux löser det.",
            )
        }
        Section("Andra vägar") {
            Paragraphs(
                "Rotad telefon" to "Med rot och en kärna som är byggd för containrar går Docker att köra direkt. Ett vanligt rotat system räcker sällan. Det är för dig som är van, och fel kärna kan göra att telefonen inte startar.",
                "En gammal dator eller Raspberry Pi" to "Ofta det enklaste om du vill ha Docker på allvar. Telefonen kan då vara skärmen, och Fickserver kan flytta filerna.",
                "Docker-programmen i appen" to "Samma avbilder, men utan avskilda containrar, egna nätverk och Compose. Räcker långt för att prova och för små tjänster.",
            )
            RowDivider()
            ActionRow(R.drawable.ic_server, "Visa Docker-programmen", onClick = onPrograms)
            RowDivider()
            ActionRow(R.drawable.ic_open, "Dockers egen introduktion", "docs.docker.com, på engelska") {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, "https://docs.docker.com/get-started/".toUri())) }
            }
        }
    }
}

private fun Context.terminalApp(): Intent? =
    listOf("com.google.android.virtualization.terminal", "com.android.virtualization.terminal").firstNotNullOfOrNull { packageManager.getLaunchIntentForPackage(it) }
