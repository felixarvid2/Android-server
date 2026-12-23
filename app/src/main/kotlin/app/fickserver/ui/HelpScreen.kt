package app.fickserver.ui

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.fickserver.BuildConfig
import app.fickserver.R
import app.fickserver.service.ServerTile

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
    "Hur visar jag bilder på tv:n?" to "Starta Bilder och film och slå på Visa på tv under Inställningar. Välj sedan telefonen som källa på tv:n, " +
        "där usb-minnen och nätverk brukar finnas. Saknar tv:n det kan du öppna adressen i dess webbläsare.",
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
    Page(
        insets, onBack,
        lead = {
            Intro(Arts.question, ArtColors.neutral(Color(0xFF86B6FF), Color(0xFF1F5FC4), isSystemInDarkTheme()), "Hjälp", null)
            Section("Om servern stannar") {
                ActionRow(
                    if (unrestricted) R.drawable.ic_check else R.drawable.ic_battery, if (unrestricted) "Batterisparläget är avstängt för appen" else "Stäng av batterisparläget för appen",
                    if (unrestricted) "Bra, då kan servrarna vara igång länge." else
                        "En del telefoner stänger appar i bakgrunden. Välj Alla appar i listan, sedan Fickserver och Optimera inte.",
                ) { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
        },
    ) {
        if (Build.VERSION.SDK_INT >= 33) Section("Snabbknapp") {
            val name = stringResource(R.string.app_name)
            ActionRow(R.drawable.ic_bolt, "Lägg till i telefonens panel", "Starta och stoppa utan att öppna appen. Knappen minns vad som var igång senast.") {
                context.getSystemService<StatusBarManager>()?.requestAddTileService(
                    ComponentName(context, ServerTile::class.java), name,
                    Icon.createWithResource(context, R.drawable.ic_notification), context.mainExecutor,
                ) { if (it == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) Toast.makeText(context, "Knappen finns redan i panelen", Toast.LENGTH_SHORT).show() }
            }
        }
        Section("Vanliga frågor") { Questions(questions) }
        Column(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(8.dp)) {
            Text(
                "Docker-programmen körs med PRoot, som är fri programvara under GPL 2.0. Källkoden finns på github.com/termux/proot. " +
                    "Appen har ingen koppling till Docker, Inc.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Version ${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
