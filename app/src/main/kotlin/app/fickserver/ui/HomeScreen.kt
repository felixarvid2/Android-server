package app.fickserver.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.fickserver.R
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
) {
    val on = serverOrder.filter { states.getValue(it).active }
    val programsOn = programs.filter { programStates[it.id]?.active == true }
    val running = on.size + programsOn.size
    // En server som startas flyttar överst, så listan följer med dit.
    var shown by rememberSaveable { mutableIntStateOf(running) }
    LaunchedEffect(running) {
        if (running > shown) grid.animateScrollToItem(0)
        shown = running
    }
    LazyVerticalGrid(
        GridCells.Adaptive(160.dp),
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
            Header(running - loading, loading > 0, address, onHelp)
        }
        items(on, key = { it.id }, span = { GridItemSpan(minOf(2, maxLineSpan)) }) { type ->
            val starting = states.getValue(type) is ServerState.Starting
            LitTile(
                type.info, starting, if (starting) "Startar" else shownAddress(type, configs.getValue(type), address),
                accessText(configs.getValue(type).password), public[type.id] ?: PublicState.Off,
                tileModifier(type.id).animateItem(), { onOpen(type.id) }, { onToggle(type) },
            )
        }
        items(programsOn, key = { it.id }, span = { GridItemSpan(minOf(2, maxLineSpan)) }) { program ->
            val state = programStates[program.id]
            LitTile(
                program.info, state !is ProgramState.Running, when (state) {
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
                Text(
                    group.name, Modifier.padding(start = 4.dp, top = 16.dp).animateItem().semantics { heading() },
                    style = MaterialTheme.typography.titleLarge,
                )
            }
            items(
                off, key = { it.id },
                // Den sista får fylla raden om den annars skulle stå ensam.
                span = { GridItemSpan(if (maxLineSpan == 2 && it == off.last() && off.size % 2 == 1) 2 else 1) },
            ) { type ->
                OffTile(type, states.getValue(type), tileModifier(type.id).animateItem(), { onOpen(type.id) }, { onToggle(type) })
            }
        }
        item(key = "Avancerat", span = { GridItemSpan(maxLineSpan) }) {
            Text(
                "Avancerat", Modifier.padding(start = 4.dp, top = 16.dp).animateItem().semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
        }
        item(key = PROGRAMS, span = { GridItemSpan(minOf(2, maxLineSpan)) }) {
            LinkTile(R.drawable.ic_box, "Docker-program", "Kör Linux, Node-RED, Gitea och tusentals andra program", tileModifier(PROGRAMS).animateItem()) { onOpen(PROGRAMS) }
        }
        item(key = DOCKER, span = { GridItemSpan(minOf(2, maxLineSpan)) }) {
            LinkTile(R.drawable.ic_board, "Riktig Docker", "Se om din telefon klarar det och hur du gör", tileModifier(DOCKER).animateItem()) { onOpen(DOCKER) }
        }
    }
}

@Composable
private fun Header(running: Int, loading: Boolean, address: String?, onHelp: () -> Unit) = Column {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Text("Fickserver", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.titleMedium)
        RoundButton(R.drawable.ic_help, "Hjälp", onHelp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Text(
        when (running) {
            0 -> if (loading) "Hämtar ett program" else "Vad ska telefonen göra?"
            1 -> "En server är igång"
            else -> "$running servrar är igång"
        },
        Modifier.padding(start = 4.dp, top = 20.dp, end = 32.dp).semantics { heading() },
        style = MaterialTheme.typography.displaySmall,
    )
    Row(Modifier.padding(start = 4.dp, top = 10.dp, bottom = 16.dp), Arrangement.spacedBy(8.dp)) {
        val color = if (address == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        AppIcon(if (address == null) R.drawable.ic_wifi_off else R.drawable.ic_wifi, Modifier.size(20.dp), color)
        Text(
            when {
                address == null -> "Anslut till wifi, eller slå på telefonens surfzon, så att andra kan nå den."
                running == 0 && loading -> "Du kan stänga appen under tiden."
                running == 0 -> "Uppkopplad. Tryck på en knapp för att starta."
                else -> "Alla på samma wifi kan ansluta."
            },
            color = color, style = MaterialTheme.typography.bodyMedium,
        )
    }
}

private val tileShape = RoundedCornerShape(26.dp)

@Composable
private fun OffTile(type: ServerType, state: ServerState, modifier: Modifier, onOpen: () -> Unit, onToggle: () -> Unit) {
    val info = type.info
    val failed = state is ServerState.Failed
    Surface(onOpen, modifier.fillMaxWidth(), shape = tileShape, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.heightIn(min = 156.dp).padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Top) {
                AppIcon(info.icon, Modifier.size(32.dp), if (isSystemInDarkTheme()) info.lit else info.deep)
                RoundButton(R.drawable.ic_power, "Starta ${info.name}", onToggle, background = MaterialTheme.colorScheme.surfaceVariant)
            }
            Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
            Text(info.name, style = MaterialTheme.typography.titleLarge)
            Text(
                if (failed) "Kunde inte starta. Tryck för att se varför." else info.summary,
                minLines = 2, style = MaterialTheme.typography.bodySmall,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LitTile(
    info: ServerInfo,
    starting: Boolean,
    address: String,
    access: String,
    public: PublicState,
    modifier: Modifier,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
) {
    val color by animateColorAsState(if (starting) MaterialTheme.colorScheme.surfaceVariant else info.lit, label = "färg")
    val content by animateColorAsState(if (starting) MaterialTheme.colorScheme.onSurface else Ink, label = "text")
    Surface(onOpen, modifier.fillMaxWidth(), shape = tileShape, color = color, contentColor = content) {
        Column(Modifier.padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                AppIcon(info.icon, Modifier.size(28.dp), content)
                Text(info.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                RoundButton(R.drawable.ic_power, "Stoppa ${info.name}", onToggle, background = Ink, tint = Color.White, busy = starting)
            }
            Text(
                address,
                Modifier.padding(top = 14.dp), style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(access, style = MaterialTheme.typography.bodyMedium)
            if (public != PublicState.Off) Row(Modifier.padding(top = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                AppIcon(R.drawable.ic_public, Modifier.size(20.dp), content)
                Text(
                    when (public) {
                        is PublicState.Open -> "Nås från internet"
                        is PublicState.Failed -> "Internetlänken fungerar inte"
                        else -> "Ansluter till internet"
                    },
                    style = MaterialTheme.typography.titleSmall,
                )
            }
        }
    }
}

@Composable
private fun LinkTile(icon: Int, title: String, text: String, modifier: Modifier, onOpen: () -> Unit) =
    Surface(onOpen, modifier.fillMaxWidth(), shape = tileShape, color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.padding(16.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            AppIcon(icon, Modifier.size(32.dp), if (isSystemInDarkTheme()) programLit else programDeep)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AppIcon(R.drawable.ic_chevron, tint = MaterialTheme.colorScheme.onSurfaceVariant)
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
