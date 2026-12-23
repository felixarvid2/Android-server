package app.fickserver.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fickserver.R
import app.fickserver.app
import app.fickserver.engine.ActivityLog
import app.fickserver.engine.ServerConfig
import app.fickserver.engine.ServerType
import app.fickserver.programs.Program
import app.fickserver.service.ProgramState
import app.fickserver.service.PublicState
import app.fickserver.service.ServerState

@Composable
fun HomeScreen(
    states: Map<ServerType, ServerState>,
    configs: Map<ServerType, ServerConfig>,
    programs: List<Program>,
    programStates: Map<String, ProgramState>,
    public: Map<String, PublicState>,
    address: String?,
    insets: PaddingValues,
    grid: LazyGridState,
    tileModifier: @Composable (String) -> Modifier,
    onOpen: (String) -> Unit,
    onToggle: (ServerType) -> Unit,
    onToggleProgram: (String) -> Unit,
    onHelp: () -> Unit,
    interrupted: List<String> = emptyList(),
    onRestart: () -> Unit = {},
) {
    val app = LocalContext.current.app
    val on = serverOrder.filter { states.getValue(it).active }
    val programsOn = programs.filter { programStates[it.id]?.active == true }
    val running = on.size + programsOn.size
    // En server som startas flyttar överst, så listan följer med dit.
    var shown by rememberSaveable { mutableIntStateOf(running) }
    LaunchedEffect(running) {
        if (running > shown) grid.animateScrollToItem(0)
        shown = running
    }
    val columns = remember { derivedStateOf { grid.layoutInfo.maxSpan } }.value
    LazyVerticalGrid(
        GridCells.Adaptive(148.dp),
        state = grid,
        contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp,
            top = insets.calculateTopPadding() + 8.dp, bottom = insets.calculateBottomPadding() + 24.dp,
        ),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "huvud", span = { GridItemSpan(maxLineSpan) }) {
            val loading = programsOn.count { programStates[it.id] is ProgramState.Installing }
            Header(
                on.map { it.info.lit } + programsOn.filter { programStates[it.id] is ProgramState.Running }.map { it.info.lit },
                running - loading, loading > 0, address, columns > 2, onHelp,
            )
        }
        if (interrupted.isNotEmpty() && running == 0) item(key = "avbrott", span = { GridItemSpan(maxLineSpan) }) {
            Surface(Modifier.fillMaxWidth().animateItem(), shape = cardShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.padding(20.dp, 18.dp), Arrangement.spacedBy(6.dp)) {
                    TileName("Telefonen stängde appen")
                    val names = if (interrupted.size == 1) interrupted[0] else interrupted.dropLast(1).joinToString(", ") + " och " + interrupted.last()
                    Text(
                        "$names stängdes av. Händer det ofta kan du stänga av batterisparläget under Hjälp.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(onRestart, Modifier.padding(top = 6.dp)) { Text("Starta igen") }
                }
            }
        }
        items(on, key = { it.id }, span = { GridItemSpan(minOf(2, maxLineSpan)) }) { type ->
            val starting = states.getValue(type) is ServerState.Starting
            LitTile(
                type.id, type.info, app.servers.log(type), starting, if (starting) "Startar" else shownAddress(type, configs.getValue(type), address),
                accessText(configs.getValue(type).password), public[type.id] ?: PublicState.Off,
                tileModifier(type.id).animateItem(), { onOpen(type.id) }, { onToggle(type) },
            )
        }
        items(programsOn, key = { it.id }, span = { GridItemSpan(minOf(2, maxLineSpan)) }) { program ->
            val state = programStates[program.id]
            LitTile(
                program.id, program.info, app.programs.log(program.id), state !is ProgramState.Running, when (state) {
                    is ProgramState.Installing -> state.step
                    ProgramState.Running -> shownAddress(program, address)
                    else -> "Startar"
                },
                accessText(program), public["program:${program.id}"] ?: PublicState.Off,
                tileModifier(program.id).animateItem(), { onOpen(program.id) }, { onToggleProgram(program.id) },
            )
        }
        serverGroups.forEach { group ->
            val off = group.servers - on.toSet()
            if (off.isEmpty()) return@forEach
            item(key = group.name, span = { GridItemSpan(maxLineSpan) }) {
                Heading(group.name, Modifier.padding(top = 20.dp).animateItem())
            }
            items(
                off, key = { it.id },
                // Den sista får fylla raden om den annars skulle stå ensam.
                span = { GridItemSpan(if (maxLineSpan == 2 && it.alone(off)) 2 else 1) },
            ) { type ->
                OffTile(type, states.getValue(type), columns == 2 && type.alone(off), tileModifier(type.id).animateItem(), { onOpen(type.id) }, { onToggle(type) })
            }
        }
        item(key = "Avancerat", span = { GridItemSpan(maxLineSpan) }) {
            Heading("Avancerat", Modifier.padding(top = 20.dp).animateItem())
        }
        item(key = PROGRAMS, span = { GridItemSpan(minOf(2, maxLineSpan)) }) {
            LinkTile(Arts.containers, "Docker-program", "Kör Linux, Node-RED, Gitea och tusentals andra program", tileModifier(PROGRAMS).animateItem()) { onOpen(PROGRAMS) }
        }
        item(key = DOCKER, span = { GridItemSpan(minOf(2, maxLineSpan)) }) {
            LinkTile(Arts.containerPhone, "Riktig Docker", "Se om din telefon klarar det och hur du gör", tileModifier(DOCKER).animateItem()) { onOpen(DOCKER) }
        }
    }
}

private fun <T> T.alone(all: List<T>) = this == all.last() && all.size % 2 == 1

@Composable
private fun Header(lights: List<Color>, running: Int, loading: Boolean, address: String?, wide: Boolean, onHelp: () -> Unit) = Column {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Text("Fickserver", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.titleLarge)
        RoundButton(R.drawable.ic_help, "Hjälp", onHelp)
    }
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), Arrangement.spacedBy(if (wide) 40.dp else 12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f, fill = !wide).padding(start = 4.dp), Arrangement.spacedBy(10.dp)) {
            Text(
                when (running) {
                    0 -> if (loading) "Hämtar ett program" else "Vad ska telefonen göra?"
                    1 -> "En server är igång"
                    else -> "$running servrar är igång"
                },
                Modifier.semantics { heading() }, style = MaterialTheme.typography.displaySmall,
            )
            val color = if (address == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppIcon(if (address == null) R.drawable.ic_wifi_off else R.drawable.ic_wifi, Modifier.size(20.dp), color)
                Text(
                    when {
                        address == null -> "Anslut till wifi, eller slå på telefonens surfzon, så att andra kan nå den."
                        running == 0 && loading -> "Du kan stänga appen under tiden."
                        running == 0 -> "Uppkopplad. Slå på något för att börja."
                        else -> "Alla på samma wifi kan ansluta."
                    },
                    color = color, style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        PocketPhone(lights, Modifier.width(if (wide) 96.dp else 118.dp).aspectRatio(120f / 190f), rememberMotion(lights.isNotEmpty(), lights.size))
    }
}

@Composable
private fun OffTile(type: ServerType, state: ServerState, wide: Boolean, modifier: Modifier, onOpen: () -> Unit, onToggle: () -> Unit) {
    val info = type.info
    val failed = state is ServerState.Failed
    val touch = remember { MutableInteractionSource() }
    val summary = @Composable { lines: Int ->
        Text(
            if (failed) "Kunde inte starta. Tryck för att se varför." else info.summary,
            minLines = lines, style = MaterialTheme.typography.bodySmall,
            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Surface(onOpen, modifier.fillMaxWidth().pressable(touch), shape = cardShape, color = MaterialTheme.colorScheme.surfaceContainer, interactionSource = touch) {
        if (wide) Row(Modifier.padding(16.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            ArtView(info.art, artColors(info, false), 60.dp, LocalSharedArt.current(type.id))
            Column(Modifier.weight(1f)) {
                TileName(info.name)
                summary(1)
            }
            PowerSwitch(info.name, false, false, onToggle, Modifier.offset(4.dp))
        } else Column(Modifier.heightIn(min = 172.dp).padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Top) {
                ArtView(info.art, artColors(info, false), 60.dp, LocalSharedArt.current(type.id))
                PowerSwitch(info.name, false, false, onToggle, Modifier.offset(4.dp, (-6).dp))
            }
            Spacer(Modifier.weight(1f).heightIn(min = 14.dp))
            TileName(info.name)
            summary(2)
        }
    }
}

@Composable
private fun LitTile(
    id: String,
    info: ServerInfo,
    log: ActivityLog,
    starting: Boolean,
    address: String,
    access: String,
    public: PublicState,
    modifier: Modifier,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
) {
    val content by animateColorAsState(if (starting) MaterialTheme.colorScheme.onSurface else Ink, label = "text")
    val activity by log.activity.collectAsStateWithLifecycle()
    val touch = remember { MutableInteractionSource() }
    Surface(onOpen, modifier.fillMaxWidth().pressable(touch), shape = cardShape, color = Color.Transparent, contentColor = content, interactionSource = touch) {
        Column(Modifier.flood(!starting, info.lit, MaterialTheme.colorScheme.surfaceVariant) { Offset(it.width - 43.dp.toPx(), 46.dp.toPx()) }.padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                ArtView(info.art, artColors(info, !starting), 60.dp, LocalSharedArt.current(id), time = rememberMotion(!starting, activity.lines.firstOrNull()))
                TileName(info.name, Modifier.weight(1f))
                PowerSwitch(
                    info.name, !starting, starting, onToggle, Modifier.offset(4.dp),
                    if (starting) MaterialTheme.colorScheme.primary else Ink, if (starting) MaterialTheme.colorScheme.onPrimary else info.lit,
                )
            }
            Text(
                address,
                Modifier.padding(top = 12.dp), style = MaterialTheme.typography.headlineMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Row(Modifier.padding(top = 2.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                Text(access, style = MaterialTheme.typography.titleSmall)
                if (public != PublicState.Off) Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppIcon(R.drawable.ic_public, Modifier.size(18.dp), content)
                    Text(
                        when (public) {
                            is PublicState.Open -> "Nås från internet"
                            is PublicState.Failed -> "Länken fungerar inte"
                            else -> "Ansluter"
                        },
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun LinkTile(art: Art, title: String, text: String, modifier: Modifier, onOpen: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    Surface(onOpen, modifier.fillMaxWidth().pressable(touch), shape = cardShape, color = MaterialTheme.colorScheme.surfaceContainer, interactionSource = touch) {
        Row(Modifier.padding(16.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            ArtView(art, ArtColors.neutral(programLit, programDeep, isSystemInDarkTheme()), 60.dp)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AppIcon(R.drawable.ic_chevron, Modifier.size(20.dp), MaterialTheme.colorScheme.outline)
        }
    }
}

fun accessText(password: String?) = password?.let { "Kod ${spaced(it)}" } ?: "Öppen för alla på nätverket"

fun shownAddress(type: ServerType, config: ServerConfig, address: String?) = when {
    address == null -> "Väntar på wifi"
    !type.isWeb -> "${type.scheme}://$address:${config.port}"
    else -> "$address:${config.port}"
}

/** 123456 blir "123 456", lättare att läsa upp för någon annan. */
fun spaced(code: String) = if (code.length == 6 && code.all(Char::isDigit)) "${code.take(3)} ${code.drop(3)}" else code
