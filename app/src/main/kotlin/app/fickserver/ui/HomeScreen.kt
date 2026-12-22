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
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import app.fickserver.service.PublicState
import app.fickserver.service.ServerState

@Composable
fun HomeScreen(
    states: Map<ServerType, ServerState>,
    configs: Map<ServerType, ServerConfig>,
    public: Map<ServerType, PublicState>,
    address: String?,
    insets: PaddingValues,
    tileModifier: @Composable (ServerType) -> Modifier,
    onOpen: (ServerType) -> Unit,
    onToggle: (ServerType) -> Unit,
    onHelp: () -> Unit,
) {
    val on = serverOrder.filter { states.getValue(it).active }
    LazyVerticalGrid(
        GridCells.Adaptive(160.dp),
        contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp,
            top = insets.calculateTopPadding() + 8.dp, bottom = insets.calculateBottomPadding() + 24.dp,
        ),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "huvud", span = { GridItemSpan(maxLineSpan) }) { Header(on.size, address, onHelp) }
        items(on, key = { it.id }, span = { GridItemSpan(minOf(2, maxLineSpan)) }) { type ->
            LitTile(
                type, states.getValue(type), configs.getValue(type), public.getValue(type), address,
                tileModifier(type).animateItem(), { onOpen(type) }, { onToggle(type) },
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
                OffTile(type, states.getValue(type), tileModifier(type).animateItem(), { onOpen(type) }, { onToggle(type) })
            }
        }
    }
}

@Composable
private fun Header(running: Int, address: String?, onHelp: () -> Unit) = Column {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Text("Fickserver", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.titleMedium)
        RoundButton(R.drawable.ic_help, "Hjälp", onHelp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Text(
        when (running) {
            0 -> "Vad ska telefonen göra?"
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
    type: ServerType,
    state: ServerState,
    config: ServerConfig,
    public: PublicState,
    address: String?,
    modifier: Modifier,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
) {
    val info = type.info
    val starting = state is ServerState.Starting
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
                if (starting) "Startar" else shownAddress(type, config, address),
                Modifier.padding(top = 14.dp), style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                config.password?.let { "Kod ${spaced(it)}" } ?: "Öppen för alla på nätverket",
                style = MaterialTheme.typography.bodyMedium,
            )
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

fun shownAddress(type: ServerType, config: ServerConfig, address: String?) = when {
    address == null -> "Väntar på wifi"
    !type.isWeb -> "${type.scheme}://$address:${config.port}"
    else -> "$address:${config.port}"
}

/** 123456 blir "123 456", lättare att läsa upp för någon annan. */
fun spaced(code: String) = if (code.length == 6 && code.all(Char::isDigit)) "${code.take(3)} ${code.drop(3)}" else code
