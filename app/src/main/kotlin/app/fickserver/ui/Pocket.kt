package app.fickserver.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate

private const val WIDTH = 120f
private const val HEIGHT = 190f
private const val POCKET_TOP = 104f
private const val SLOT = 20f

/**
 * Appens kännemärke: telefonen som ett litet serverskåp i en ficka. Varje server som är igång tänder ett fack
 * i sin färg, och telefonen åker upp ur fickan så att facken syns.
 */
@Composable
fun PocketPhone(lights: List<Color>, modifier: Modifier = Modifier, time: () -> Float = { 0f }) {
    val dark = isSystemInDarkTheme()
    val shown = lights.take(4)
    val up by animateFloatAsState(if (shown.isEmpty()) 0f else 0.4f + shown.size * 0.15f, spring(0.6f, 90f), label = "upp")
    Canvas(modifier) {
        scale(size.width / WIDTH, Offset.Zero) {
            // Under fickans kant syns inget av telefonen.
            clipRect(0f, -40f, WIDTH, POCKET_TOP + 20f) {
                rotate(4f, Offset(60f, 150f)) {
                    translate(0f, 44f * (1 - up)) { phone(shown, dark, time() % 1f) }
                }
            }
            pocket(dark)
        }
    }
}

private fun DrawScope.phone(lights: List<Color>, dark: Boolean, t: Float) {
    val body = if (dark) Color(0xFFDCE7E2) else Ink
    val glass = if (dark) Ink else Color(0xFF22332D)
    val empty = if (dark) Color(0xFF26352F) else Color(0xFF33463F)
    drawRoundRect(body, Offset(24f, 8f), Size(72f, 150f), CornerRadius(15f))
    drawRoundRect(glass, Offset(29f, 13f), Size(62f, 140f), CornerRadius(10.5f))
    drawRoundRect(body, Offset(51f, 17f), Size(18f, 4.5f), CornerRadius(2.25f))
    for (i in 0 until 5) {
        val y = 27f + i * (SLOT + 4f)
        val light = lights.getOrNull(i)
        drawRoundRect(light ?: empty, Offset(34f, y), Size(52f, SLOT), CornerRadius(5.5f))
        // Lampan blinkar när något händer.
        val blink = t > 0 && ((t * 6 + i * 0.37f) % 1f) > 0.5f
        drawCircle(if (light == null) glass else if (blink) Color.White else Ink, 3f, Offset(43f, y + SLOT / 2))
        if (light != null) for (n in 0..2) {
            drawLine(Ink, Offset(66f + n * 5f, y + 7f), Offset(66f + n * 5f, y + SLOT - 7f), 2.2f, StrokeCap.Round)
        }
    }
}

private fun DrawScope.pocket(dark: Boolean) {
    // Jeans med orange sömmar.
    val cloth = if (dark) Color(0xFF3D5F8F) else Color(0xFF5B82B8)
    val hem = if (dark) Color(0xFF4A6E9F) else Color(0xFF6F95C8)
    val thread = if (dark) Color(0xFFF2B04A) else Color(0xFFFFC75F)
    fun outline(inset: Float, top: Float) = Path().apply {
        moveTo(6f + inset, top)
        lineTo(114f - inset, top)
        lineTo(112f - inset, 164f - inset * 0.6f)
        lineTo(60f, 186f - inset)
        lineTo(8f + inset, 164f - inset * 0.6f)
        close()
    }
    val shape = outline(0f, POCKET_TOP)
    drawPath(shape, cloth)
    drawPath(shape, cloth, style = Stroke(6f, join = StrokeJoin.Round))
    drawRoundRect(hem, Offset(3f, POCKET_TOP - 4f), Size(114f, 17f), CornerRadius(4f))
    val stitch = Stroke(1.6f, cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4.2f)))
    drawPath(
        Path().apply {
            moveTo(12f, POCKET_TOP + 19f); lineTo(14f, 160f); lineTo(60f, 179.5f); lineTo(106f, 160f); lineTo(108f, POCKET_TOP + 19f)
        },
        thread, style = stitch,
    )
    drawLine(thread, Offset(16f, POCKET_TOP + 8.5f), Offset(104f, POCKET_TOP + 8.5f), 1.6f, StrokeCap.Round, stitch.pathEffect)
    for (x in listOf(9.5f, 110.5f)) {
        drawCircle(Color(0xFFB8672C), 3.4f, Offset(x, POCKET_TOP + 4.5f))
        drawCircle(Color(0xFFF0A867), 1.5f, Offset(x - 0.6f, POCKET_TOP + 3.9f))
    }
}
