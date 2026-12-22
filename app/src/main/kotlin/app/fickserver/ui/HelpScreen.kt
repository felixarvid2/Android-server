package app.fickserver.ui

import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.fickserver.BuildConfig
import app.fickserver.R

private val questions = listOf(
    "Vad är en server?" to "En server svarar när andra enheter frågar efter något, till exempel en fil eller en webbsida. " +
        "När du startar en server här kan datorer, surfplattor och andra telefoner hämta saker från din telefon.",
    "Vem kan ansluta?" to "Alla som är på samma wifi och har koden. En server utan kod är öppen för hela nätverket, " +
        "så använd kod på wifi som du delar med andra, till exempel på jobbet eller ett hotell.",
    "Hur når jag telefonen när jag inte är hemma?" to "Starta en server, öppna den och välj ett sätt under Nå den från internet. " +
        "Snabb länk är enklast och fungerar även på mobilnätet. Tailscale är säkrast om bara du ska ha tillgång.",
    "Är det farligt att öppna den mot internet?" to "Alla som har adressen kan försöka ansluta. Därför byter appen till en lång kod " +
        "på allt utom webbplatser och omröstningar. Dela bara det som behövs och koppla bort när du är klar.",
    "Är trafiken krypterad?" to "På det egna nätverket och genom routern är den inte det. En snabb länk är krypterad mellan besökaren " +
        "och tunneltjänsten, men tjänsten själv kan se innehållet. Med Tailscale är det krypterat hela vägen.",
    "Går det att köra Docker?" to "Docker-avbilder går att köra på alla telefoner, under Avancerat på startsidan. " +
        "Riktig Docker kräver särskilt stöd i telefonen. Sidan Riktig Docker visar om din har det.",
    "Den andra enheten hittar inte adressen" to "Kontrollera att båda är på samma wifi och att den andra enheten inte använder mobildata. " +
        "Gästnätverk stoppar ofta enheter från att prata med varandra. Prova då telefonens egen surfzon.",
    "Adressen har ändrats" to "Routern delar ut adresser och kan byta dem ibland. I routerns inställningar går det oftast att " +
        "ge telefonen en fast adress.",
    "Var hamnar filerna?" to "I mappen som du väljer under serverns inställningar. Väljer du ingen används appens egen mapp, " +
        "och den försvinner om du avinstallerar appen.",
)

@Composable
fun HelpScreen(insets: PaddingValues, onBack: () -> Unit) {
    val context = LocalContext.current
    var unrestricted by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) {
        unrestricted = context.getSystemService<PowerManager>()!!.isIgnoringBatteryOptimizations(context.packageName)
        onPauseOrDispose { }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(insets).padding(horizontal = 16.dp, vertical = 8.dp),
        Arrangement.spacedBy(24.dp),
        Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 640.dp), Arrangement.spacedBy(24.dp)) {
            RoundButton(R.drawable.ic_back, "Tillbaka", onBack)
            Text("Hjälp", Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.displaySmall)
            Section("Om servern stannar") {
                ActionRow(
                    if (unrestricted) "Batterisparläget är avstängt för appen" else "Stäng av batterisparläget för appen",
                    if (unrestricted) "Bra, då kan servrarna vara igång länge." else
                        "En del telefoner stänger appar i bakgrunden. Välj Alla appar i listan, sedan Fickserver och Optimera inte.",
                ) { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
            Section("Vanliga frågor") {
                questions.forEachIndexed { i, (question, answer) ->
                    if (i > 0) RowDivider()
                    Column(Modifier.padding(20.dp, 16.dp), Arrangement.spacedBy(4.dp)) {
                        Text(question, style = MaterialTheme.typography.titleSmall)
                        Text(answer, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Text(
                "Docker-programmen körs med PRoot, som är fri programvara under GPL 2.0. Källkoden finns på github.com/termux/proot. " +
                    "Appen har ingen koppling till Docker, Inc.",
                Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Version ${BuildConfig.VERSION_NAME}", Modifier.padding(start = 4.dp, bottom = 24.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
