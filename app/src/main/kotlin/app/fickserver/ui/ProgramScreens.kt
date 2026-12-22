package app.fickserver.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fickserver.R
import app.fickserver.app
import app.fickserver.data.Settings
import app.fickserver.engine.PublicMethod
import app.fickserver.programs.BadCommandException
import app.fickserver.programs.Program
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

val Program.info get() = recipes.firstOrNull { it.id == recipe }
    .let { ServerInfo(name, it?.summary ?: image, R.drawable.ic_box, programLit, programDeep, it?.about ?: CUSTOM_ABOUT, emptyList()) }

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

@Composable
private fun Page(title: String, insets: PaddingValues, onBack: () -> Unit, content: @Composable () -> Unit) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(insets).padding(horizontal = 16.dp, vertical = 8.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Column(Modifier.widthIn(max = 640.dp).padding(bottom = 24.dp), Arrangement.spacedBy(24.dp)) {
        RoundButton(R.drawable.ic_back, "Tillbaka", onBack)
        Text(title, Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.displaySmall)
        content()
    }
}

@Composable
private fun Paragraphs(vararg texts: Pair<String, String>) = Column {
    texts.forEachIndexed { i, (title, text) ->
        if (i > 0) RowDivider()
        Column(Modifier.padding(20.dp, 16.dp), Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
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
    Page("Docker-program", insets, onBack) {
        Text(
            "Tusentals program finns som färdiga paket som kallas Docker-avbilder. Appen hämtar dem och kör dem direkt på telefonen, utan rot.",
            Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyLarge,
        )
        if (programs.isNotEmpty()) Section("På telefonen") {
            programs.forEachIndexed { i, program ->
                if (i > 0) RowDivider()
                ActionRow(program.name, describe(states[program.id], program.info.summary)) { onOpen(program.id) }
            }
        }
        val left = recipes.filter { recipe -> programs.none { it.id == recipe.id } }
        if (left.isNotEmpty()) Section("Börja här") {
            left.forEachIndexed { i, recipe ->
                if (i > 0) RowDivider()
                ActionRow(recipe.name, "${recipe.summary}. ${recipe.download} MB.") { onOpen(recipe.id) }
            }
        }
        Section("För dig som kan mer") {
            ActionRow("Lägg till en egen avbild", "Skriv ett namn eller klistra in ett docker run-kommando") { adding = true }
            RowDivider()
            ActionRow("Riktig Docker", "Se om din telefon klarar det och hur du gör", onGuide)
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
                SwitchRow("Har en webbsida", "Appens kod skyddar den. Stäng av för till exempel databaser och spelservrar.", web) { web = it }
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
    val info = program?.info ?: ServerInfo(recipe!!.name, recipe.summary, R.drawable.ic_box, programLit, programDeep, recipe.about, emptyList())

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(insets).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 640.dp).padding(bottom = 24.dp), Arrangement.spacedBy(24.dp)) {
            RoundButton(R.drawable.ic_back, "Tillbaka", onBack)
            Hero(
                info, running, state is ProgramState.Installing || state is ProgramState.Starting, (state as? ProgramState.Failed)?.message, heroModifier,
                { start { if (program == null) manager.add(recipe!!) else manager.toggle(id) } },
                when {
                    running -> "Stoppa"
                    state is ProgramState.Installing -> "Avbryt hämtningen"
                    state is ProgramState.Starting -> "Startar"
                    id in installed -> "Starta"
                    else -> "Hämta och starta" + recipe?.let { ", ${it.download} MB" }.orEmpty()
                },
            ) {
                if (program?.listensOn != null) Connection(
                    shownAddress(program, addresses.local), { "${program.scheme}://$it:${program.port}" }, addresses.local, program.password,
                    if (program.scheme == "ssh") "root" else null, accessText(program), browser = program.web,
                ) else Text("Programmet arbetar utan att öppna någon port.", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyLarge)
            }
            if (state is ProgramState.Installing) Progress(state)
            if (recipe != null) Section("Det här kan du göra") {
                Column(Modifier.padding(20.dp), Arrangement.spacedBy(12.dp)) {
                    recipe.uses.forEach { Text(it, style = MaterialTheme.typography.bodyLarge) }
                    recipe.login?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
            if (program == null) return@Column
            if (output.isNotEmpty() && (state is ProgramState.Failed || state is ProgramState.Starting)) Output(output)
            if (program.listensOn != null) PublicSection(
                PublicTarget(
                    running, program.publicBy, public, program.password, addresses.tailscale,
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
                        "Kräv kod", if (locked) "Behövs så länge programmet nås från internet" else if (program.password == null) (if (program.mayBeOpen) "Bara programmets egna konton skyddar" else "Alla på nätverket släpps in") else "Bara den som har koden släpps in",
                        program.password != null, enabled = !locked,
                    ) { on -> manager.configure(id) { it.copy(password = if (!on) null else if (it.publicBy == null) Settings.newCode() else Settings.newStrongCode()) } }
                    RowDivider()
                }
                if (program.password != null) {
                    ActionRow("Kod", spaced(program.password)) { edit = Edit.CODE }
                    RowDivider()
                }
                SwitchRow("Starta med telefonen", "Programmet startar själv efter en omstart", program.autoStart) { on -> manager.configure(id) { it.copy(autoStart = on) } }
                if (program.web || recipe != null) {
                    RowDivider()
                    ActionRow("Port", "${program.port}. Ändra bara om numret redan används.") { edit = Edit.PORT }
                }
                if (recipe == null) {
                    RowDivider()
                    ActionRow("Port inuti avbilden", program.innerPort?.toString() ?: "Ingen") { edit = Edit.INNER_PORT }
                    RowDivider()
                    ActionRow("Kommando", program.command.joinToString(" ").ifEmpty { "Avbildens eget" }) { edit = Edit.COMMAND }
                }
                RowDivider()
                ActionRow("Miljövariabler", program.env.keys.joinToString().ifEmpty { "Inga egna" }) { edit = Edit.ENV }
            }
            if (id in installed) {
                Section("Underhåll") {
                    ActionRow("Kör ett kommando", "Till exempel ls /telefon, i samma miljö som programmet") { edit = Edit.RUN }
                    RowDivider()
                    ActionRow("Hämta senaste versionen", "Dina sparade data ligger kvar") { manager.install(id) }
                    RowDivider()
                    val size by produceState<Long?>(null, state) { value = withContext(Dispatchers.IO) { manager.size(id) } }
                    ActionRow("Ta bort", size?.let { "Frigör ${megabytes(it)}. Sparade data försvinner." } ?: "Sparade data försvinner.") { edit = Edit.REMOVE }
                }
            } else if (state !is ProgramState.Installing) Section("Underhåll") {
                ActionRow("Ta bort", "Programmet försvinner ur listan") { edit = Edit.REMOVE }
            }
            if (activity.lines.isNotEmpty()) Events(activity)
            if (output.isNotEmpty() && running) Output(output)
        }
    }
    if (program != null) edit?.let { Edits(it, program, { edit = null }, onBack) }
}

@Composable
private fun Progress(state: ProgramState.Installing) = Column(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(8.dp)) {
    Text(state.step, style = MaterialTheme.typography.titleSmall)
    if (state.progress != null) LinearProgressIndicator({ state.progress }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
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
    Page("Riktig Docker", insets, onBack) {
        Text(
            "Docker kör program i avskilda containrar. Det kräver delar av Linux som Android stänger av för vanliga appar, så det går inte på alla telefoner.",
            Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyLarge,
        )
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
            if (terminal != null) ActionRow("Öppna terminalen") { runCatching { context.startActivity(terminal) } }
            else if (virtual) ActionRow("Öppna utvecklarinställningarna", "Syns först när de är påslagna, se punkt 1") {
                runCatching { context.startActivity(Intent(ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            } else ActionRow("Visa Docker-programmen", onClick = onPrograms)
        }
        Section("Docker i Androids Linux-terminal") {
            Steps(
                listOf(
                    "Öppna Inställningar, Om telefonen, och tryck sju gånger på versionsnumret. Då syns utvecklarinställningarna.",
                    "Slå på Linux-utvecklingsmiljön där. Appen Terminal dyker upp. Den hämtar ett helt Debian på ungefär 600 MB.",
                    "Skriv: curl -fsSL https://get.docker.com | sudo sh",
                    "Prova med: sudo docker run hello-world",
                    "Tillåt porten när terminalen frågar. Då når du den från telefonen på 127.0.0.1.",
                ),
            )
            RowDivider()
            ActionRow("Kopiera kommandot i punkt 3", onClick = rememberCopy("curl -fsSL https://get.docker.com | sudo sh"))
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
            ActionRow("Visa Docker-programmen", onClick = onPrograms)
            RowDivider()
            ActionRow("Dockers egen introduktion", "docs.docker.com, på engelska") {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, "https://docs.docker.com/get-started/".toUri())) }
            }
        }
    }
}

private fun Context.terminalApp(): Intent? =
    listOf("com.google.android.virtualization.terminal", "com.android.virtualization.terminal").firstNotNullOfOrNull { packageManager.getLaunchIntentForPackage(it) }
