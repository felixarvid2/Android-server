package app.fickserver.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fickserver.R
import app.fickserver.app
import app.fickserver.data.OwnServer
import app.fickserver.data.Settings
import app.fickserver.engine.PublicMethod
import app.fickserver.service.PublicState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class Way(val name: String, val summary: String, val about: String)

private val ways = mapOf(
    PublicMethod.LOCALHOST_RUN to Way(
        "Snabb länk", "Färdig adress på några sekunder, även på mobilnätet",
        "Tjänsten localhost.run ger telefonen en krypterad adress som börjar med https. Den är gratis och kräver inget konto. " +
            "Adressen byts ibland, och tjänsten kan se det som skickas.",
    ),
    PublicMethod.SERVEO to Way(
        "Reservlänk", "Om den snabba länken krånglar",
        "Tjänsten Serveo fungerar på samma sätt, men kopplar ner efter 10 minuter. Appen ansluter igen, och då kan adressen ändras. " +
            "Besökare får först se en varningssida, och tjänsten kan se det som skickas.",
    ),
    PublicMethod.ROUTER to Way(
        "Öppna i routern", "Direkt till telefonen utan någon annan emellan",
        "Appen ber routern hemma att släppa fram trafik till telefonen. Det kräver att UPnP är påslaget och att du är på ditt eget wifi. " +
            "Trafiken är inte krypterad, så undvik det här för sådant som är privat.",
    ),
    PublicMethod.OWN_SERVER to Way(
        "Egen server", "För dig som har en server med SSH",
        "Telefonen ansluter till din server, som skickar vidare trafiken. Servern måste ha GatewayPorts påslaget i sshd_config " +
            "och porten öppen i brandväggen.",
    ),
)

/** Tunneltjänsterna skickar bara vidare webbtrafik. */
val PublicMethod.webOnly get() = this == PublicMethod.LOCALHOST_RUN || this == PublicMethod.SERVEO

/** Det som internetdelen behöver veta om en server eller ett program. */
class PublicTarget(
    val info: ServerInfo,
    val running: Boolean,
    val method: PublicMethod?,
    val state: PublicState,
    val password: String?,
    val tailscale: String?,
    val methods: List<PublicMethod>,
    val url: (host: String) -> String,
    /** Vem som kommer in när det är öppet. */
    val note: String,
)

private const val TAILSCALE = "TAILSCALE"

@Composable
fun PublicSection(target: PublicTarget, publish: (PublicMethod?) -> Unit, retry: () -> Unit) {
    // Namnet på ett PublicMethod, eller TAILSCALE.
    var asking by rememberSaveable { mutableStateOf<String?>(null) }

    Section("Nå den från internet") {
        when {
            !target.running -> Row(Modifier.padding(20.dp, 16.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                AppIcon(R.drawable.ic_public, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "Starta först, så kan du välja hur den ska nås när du inte är hemma.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            target.method != null -> Link(target, target.method, publish, retry)
            else -> {
                target.methods.forEach { method ->
                    val way = ways.getValue(method)
                    ActionRow(method.route.stops[1].icon, way.name, way.summary) { asking = method.name }
                    RowDivider()
                }
                ActionRow(
                    R.drawable.ic_shield, "Privat med Tailscale",
                    if (target.tailscale == null) "Säkrast, bara dina egna enheter kommer åt den" else "Påslaget, visa adressen",
                ) { asking = TAILSCALE }
            }
        }
    }

    val method = PublicMethod.entries.firstOrNull { it.name == asking }
    when {
        asking == TAILSCALE -> TailscaleSheet(target) { asking = null }
        method == PublicMethod.OWN_SERVER -> OwnServerDialog({ asking = null }) { publish(method) }
        method != null -> ConfirmSheet(target.note, method, { asking = null }) { publish(method) }
    }
}

@Composable
private fun Link(target: PublicTarget, method: PublicMethod, publish: (PublicMethod?) -> Unit, retry: () -> Unit) {
    val state = target.state
    val context = LocalContext.current
    val app = context.app
    Column(Modifier.padding(20.dp, 16.dp), Arrangement.spacedBy(14.dp)) {
        val open = state is PublicState.Open
        if (state !is PublicState.Failed) {
            RouteView(method.route, target.info.lit.takeIf { open }, Modifier.padding(vertical = 4.dp), rememberMotion(true, open, if (open) 3 else 40))
        }
        when (state) {
            is PublicState.Open -> {
                SelectionContainer { Text(state.url.removePrefix("https://"), style = MaterialTheme.typography.headlineSmall) }
                Text(
                    (if (target.password != null) "Alla som har adressen och koden kommer in." else "Alla i hela världen som har adressen kan öppna den.") + " " + method.route.safety,
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val background = MaterialTheme.colorScheme.surfaceVariant
                    val content = MaterialTheme.colorScheme.onSurface
                    HeroAction(R.drawable.ic_copy, "Kopiera", Modifier.weight(1f), background, content, rememberCopy(state.url))
                    HeroAction(R.drawable.ic_share, "Dela", Modifier.weight(1f), background, content) { context.shareAddress(state.url, target.password) }
                }
                if (method == PublicMethod.ROUTER) Text(
                    "Prova adressen med mobildata. Många routrar släpper inte fram den från det egna wifi-nätet.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is PublicState.Failed -> {
                Text(if (state.fingerprint != null) "Är det här din server?" else "Det gick inte att ansluta", style = MaterialTheme.typography.titleLarge)
                Text(state.message, style = MaterialTheme.typography.bodyMedium)
                state.fingerprint?.let { print ->
                    SelectionContainer { Text(print, style = MaterialTheme.typography.bodySmall) }
                    Button({
                        app.settings.saveOwnServer(app.settings.ownServer.value.copy(fingerprint = print))
                        retry()
                    }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Godkänn nyckeln") }
                } ?: Button(retry, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Försök igen") }
            }
            else -> {
                val retrying = (state as? PublicState.Connecting)?.retrying == true
                Text(
                    if (retrying) "Får ingen kontakt. Försöker igen." else "Hämtar en adress", Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
                )
            }
        }
        OutlinedButton({ publish(null) }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Koppla bort från internet", color = MaterialTheme.colorScheme.onSurface) }
    }
}

@Composable
private fun ConfirmSheet(note: String, method: PublicMethod, onDismiss: () -> Unit, onConfirm: () -> Unit) =
    Sheet(onDismiss) { ConfirmContent(note, method, onDismiss, onConfirm) }

@Composable
internal fun ConfirmContent(note: String, method: PublicMethod, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val way = ways.getValue(method)
    Text(way.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
    RouteView(method.route, null, Modifier.padding(vertical = 4.dp))
    Text(way.about, style = MaterialTheme.typography.bodyMedium)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(16.dp, 14.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(R.drawable.ic_code, Modifier.size(22.dp))
        Text(note, style = MaterialTheme.typography.titleSmall)
    }
    SheetButtons("Öppna mot internet", { onConfirm(); onDismiss() }, "Avbryt", onDismiss)
}

@Composable
private fun SheetButtons(yes: String, onYes: () -> Unit, no: String, onNo: () -> Unit) = Column {
    Button(onYes, Modifier.fillMaxWidth().heightIn(min = 58.dp)) { Text(yes, style = MaterialTheme.typography.titleMedium) }
    TextButton(onNo, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(no) }
}

fun accessNote(mayBeOpen: Boolean, password: String?) = when {
    password == null && mayBeOpen -> "Ingen kod används. Alla som får adressen kan öppna sidan."
    password != null && Settings.isStrong(password) -> "Koden du har nu krävs för att komma in."
    else -> "Servern får en ny, längre kod. De som redan är anslutna måste skriva in den."
}

@Composable
private fun OwnServerDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val settings = LocalContext.current.app.settings
    val saved by settings.ownServer.collectAsStateWithLifecycle()
    val key by produceState<String?>(null) { value = withContext(Dispatchers.IO) { settings.sshKey.public } }
    EditDialog(
        "Egen server",
        listOf(
            Field("Adress", saved.host), Field("SSH-port", saved.port.toString(), number = true), Field("Användarnamn", saved.user),
            Field("Lösenord, eller tomt för nyckel", saved.password, secret = true),
        ),
        ways.getValue(PublicMethod.OWN_SERVER).about,
        valid = { it[0].isNotBlank() && it[1].toIntOrNull() in 1..65535 && it[2].isNotBlank() },
        saveLabel = "Anslut", onDismiss = onDismiss,
        extra = {
            key?.let {
                val copy = rememberCopy(it)
                TextButton(copy) { Text("Kopiera appens nyckel till authorized_keys") }
            }
        },
    ) { (host, port, user, password) ->
        val server = OwnServer(host.trim(), port.toInt(), user.trim(), password)
        // En nyckel som godkänts gäller bara samma server.
        val same = server.host == saved.host && server.port == saved.port
        settings.saveOwnServer(server.copy(fingerprint = saved.fingerprint.takeIf { same }))
        onConfirm()
    }
}

@Composable
private fun TailscaleSheet(target: PublicTarget, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val address = target.tailscale
    val url = target.url(address.orEmpty())
    Sheet(onDismiss) {
        Text("Privat med Tailscale", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
        RouteView(tailscaleRoute, target.info.lit.takeIf { address != null }, Modifier.padding(vertical = 4.dp), rememberMotion(address != null))
        if (address != null) {
            Text("Använd den här adressen på dina andra enheter med Tailscale, var du än är.", style = MaterialTheme.typography.bodyMedium)
            SelectionContainer { Text(url, style = MaterialTheme.typography.headlineSmall) }
            val copy = rememberCopy(url)
            SheetButtons("Kopiera adressen", { copy(); onDismiss() }, "Stäng", onDismiss)
        } else {
            Text(
                "Tailscale är en gratis VPN-app som binder ihop dina egna enheter. Ingen annan kan nå servern, och trafiken är krypterad hela vägen.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Steps(
                listOf(
                    "Installera Tailscale här och på enheten du vill ansluta från.",
                    "Logga in med samma konto på båda och slå på anslutningen.",
                    "Kom tillbaka hit, så visas adressen.",
                ), Modifier,
            )
            SheetButtons("Hämta Tailscale", { context.openTailscale(); onDismiss() }, "Stäng", onDismiss)
        }
    }
}

private fun Context.openTailscale() {
    val installed = packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
    val page = Intent(Intent.ACTION_VIEW, "https://play.google.com/store/apps/details?id=com.tailscale.ipn".toUri())
    runCatching { startActivity(installed ?: page) }
}
