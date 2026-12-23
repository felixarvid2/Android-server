package app.fickserver.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.fickserver.R
import app.fickserver.engine.PublicMethod

/** Vägen från telefonen till den som ansluter. */
class Route(val stops: List<Stop>, /** Om sträckan efter varje stopp är krypterad. */ val encrypted: List<Boolean>) {
    class Stop(val icon: Int, val label: String)
}

private val phone = Route.Stop(R.drawable.ic_phone, "Telefonen")
private val everyone = Route.Stop(R.drawable.ic_public, "Den som har adressen")

val PublicMethod.route get() = when (this) {
    PublicMethod.LOCALHOST_RUN -> Route(listOf(phone, Route.Stop(R.drawable.ic_bolt, "localhost.run"), everyone), listOf(true, true))
    PublicMethod.SERVEO -> Route(listOf(phone, Route.Stop(R.drawable.ic_spare, "Serveo"), everyone), listOf(true, true))
    PublicMethod.ROUTER -> Route(listOf(phone, Route.Stop(R.drawable.ic_router, "Din router"), everyone), listOf(false, false))
    PublicMethod.OWN_SERVER -> Route(listOf(phone, Route.Stop(R.drawable.ic_server, "Din server"), everyone), listOf(true, false))
}
val tailscaleRoute = Route(listOf(phone, Route.Stop(R.drawable.ic_shield, "Dina egna enheter")), listOf(true))

/** Ritar vägen med hänglås på sträckorna. När [lit] är satt är vägen öppen, och prickar rör sig längs den. */
@Composable
fun RouteView(route: Route, lit: Color?, modifier: Modifier = Modifier, time: () -> Float = { 0f }) {
    val disc = lit ?: MaterialTheme.colorScheme.surfaceVariant
    val mark = if (lit == null) MaterialTheme.colorScheme.onSurface else Ink
    val track = MaterialTheme.colorScheme.outline
    val moving = MaterialTheme.colorScheme.onSurface
    val about = route.stops.joinToString(", ") { it.label }
    Row(
        modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = "Vägen går via $about" },
        Arrangement.Center, Alignment.Top,
    ) {
        route.stops.forEachIndexed { i, stop ->
            if (i > 0) {
                val safe = route.encrypted[i - 1]
                Box(Modifier.weight(1f, fill = false).width(120.dp).height(56.dp), Alignment.Center) {
                    // Linjen fortsätter in under spalterna, som är bredare än rutorna.
                    Canvas(Modifier.fillMaxWidth().height(8.dp)) {
                        val start = Offset(-9.dp.toPx(), center.y)
                        val end = Offset(size.width + 9.dp.toPx(), center.y)
                        val dash = if (safe) null else PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 6.dp.toPx()))
                        drawLine(track, start, end, 2.5.dp.toPx(), StrokeCap.Round, dash)
                        val t = time()
                        if (t > 0f) for (n in 0..1) {
                            val at = (t * 2 + n * 0.5f) % 1f
                            // Prickarna växer fram och krymper bort i ändarna.
                            drawCircle(moving, 4.5.dp.toPx() * minOf(1f, 5 * at, 5 * (1 - at)), Offset(start.x + (end.x - start.x) * at, center.y))
                        }
                    }
                    AppIcon(
                        if (safe) R.drawable.ic_lock else R.drawable.ic_lock_open, Modifier.offset(y = (-16).dp).size(18.dp),
                        if (safe) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                    )
                }
            }
            Column(Modifier.width(84.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
                Box(Modifier.size(56.dp).clip(RoundedCornerShape(18.dp)).background(disc), Alignment.Center) {
                    AppIcon(stop.icon, Modifier.size(28.dp), mark)
                }
                Text(stop.label, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Säger i ord vad hänglåsen betyder. */
val Route.safety get() = when {
    encrypted.all { it } && stops.size == 2 -> "Krypterat hela vägen."
    encrypted.all { it } -> "Krypterat på båda sträckorna, men ${stops[1].label} kan se innehållet."
    encrypted.none { it } -> "Inte krypterat. Undvik det här för sådant som är privat."
    else -> "Krypterat fram till ${stops[1].label.replaceFirstChar(Char::lowercase)}, men inte därifrån till besökaren."
}
