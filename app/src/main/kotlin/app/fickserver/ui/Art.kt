package app.fickserver.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Färgerna som en bild ritas med. Alla bilder i appen har samma fyra roller, så att de hör ihop
 * och kan byta färg när rutan de står på tänds.
 */
class ArtColors(val main: Color, val pale: Color, val deep: Color, val ink: Color = Ink) {
    companion object {
        /** På appens neutrala ytor. */
        fun neutral(lit: Color, deep: Color, dark: Boolean) =
            ArtColors(lit, lerp(lit, Color.White, 0.62f), if (dark) lerp(deep, lit, 0.18f) else deep)

        /** På en yta som lyser i [lit]. */
        fun lit(lit: Color, deep: Color) = ArtColors(Color.White, lerp(lit, Color.White, 0.6f), deep)
    }
}

/** En bild i ett rutnät på 64 gånger 64. */
class Art(val draw: ArtPen.() -> Unit)

@Composable
fun ArtView(art: Art, colors: ArtColors, size: Dp, modifier: Modifier = Modifier, time: () -> Float = { 0f }) =
    Canvas(modifier.size(size)) {
        scale(this.size.width / 64f, Offset.Zero) { art.draw(CanvasPen(this, colors, time() % 1f)) }
    }

@Composable
fun artColors(info: ServerInfo, lit: Boolean) =
    if (lit) ArtColors.lit(info.lit, info.deep) else ArtColors.neutral(info.lit, info.deep, isSystemInDarkTheme())

/**
 * Låter en bild röra sig en stund när något händer: servern startar eller någon ansluter ([event] ändras).
 * Däremellan står den still, så att en telefon som ligger framme inte ritar om i onödan.
 */
@Composable
fun rememberMotion(playing: Boolean, event: Any? = null, rounds: Int = 3): () -> Float {
    val time = remember { Animatable(0f) }
    LaunchedEffect(playing, event) {
        if (!playing) return@LaunchedEffect time.snapTo(0f)
        time.snapTo(time.value % 1f)
        time.animateTo(rounds.toFloat(), tween(((rounds - time.value) * 1800).toInt(), easing = LinearEasing))
        time.snapTo(0f)
    }
    return { time.value }
}

/** Ritverktygen. [t] går från 0 till 1 och börjar om. Vid 0 är bilden i vila. */
abstract class ArtPen(private val colors: ArtColors, val t: Float) {
    val main get() = colors.main
    val pale get() = colors.pale
    val deep get() = colors.deep
    val ink get() = colors.ink

    /** Gungar mellan -1 och 1. */
    fun swing(times: Int = 1, shift: Float = 0f) = sin((t * times + shift) * 2 * PI).toFloat() - sin(shift * 2 * PI).toFloat()

    /** Går från 0 upp till 1 och ner igen. */
    fun rise(times: Int = 1) = (1 - cos(t * times * 2 * PI).toFloat()) / 2

    abstract fun box(x: Float, y: Float, w: Float, h: Float, r: Float, color: Color)
    abstract fun oval(x: Float, y: Float, w: Float, h: Float, color: Color)
    abstract fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Color)
    abstract fun arc(x: Float, y: Float, r: Float, from: Float, sweep: Float, width: Float, color: Color, cap: StrokeCap = StrokeCap.Round)
    abstract fun fill(color: Color, build: Path.() -> Unit)
    abstract fun stroke(color: Color, width: Float, build: Path.() -> Unit)
    abstract fun turned(degrees: Float, x: Float, y: Float, content: () -> Unit)
    abstract fun moved(x: Float, y: Float, content: () -> Unit)

    fun dot(x: Float, y: Float, r: Float, color: Color) = oval(x - r, y - r, 2 * r, 2 * r, color)

    /** Fylld form med mjuka hörn. */
    fun soft(color: Color, round: Float, build: Path.() -> Unit) {
        fill(color, build)
        stroke(color, round, build)
    }
}

private class CanvasPen(private val scope: DrawScope, colors: ArtColors, t: Float) : ArtPen(colors, t) {
    override fun box(x: Float, y: Float, w: Float, h: Float, r: Float, color: Color) =
        scope.drawRoundRect(color, Offset(x, y), Size(w, h), CornerRadius(r))

    override fun oval(x: Float, y: Float, w: Float, h: Float, color: Color) = scope.drawOval(color, Offset(x, y), Size(w, h))

    override fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Color) =
        scope.drawLine(color, Offset(x1, y1), Offset(x2, y2), width, StrokeCap.Round)

    override fun arc(x: Float, y: Float, r: Float, from: Float, sweep: Float, width: Float, color: Color, cap: StrokeCap) =
        scope.drawArc(color, from, sweep, false, Offset(x - r, y - r), Size(2 * r, 2 * r), style = Stroke(width, cap = cap))

    override fun fill(color: Color, build: Path.() -> Unit) = scope.drawPath(Path().apply(build), color)

    override fun stroke(color: Color, width: Float, build: Path.() -> Unit) =
        scope.drawPath(Path().apply(build), color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))

    override fun turned(degrees: Float, x: Float, y: Float, content: () -> Unit) = scope.rotate(degrees, Offset(x, y)) { content() }

    override fun moved(x: Float, y: Float, content: () -> Unit) = scope.translate(x, y) { content() }
}

private fun Path.shape(vararg points: Float, close: Boolean = true) {
    moveTo(points[0], points[1])
    for (i in 2 until points.size step 2) lineTo(points[i], points[i + 1])
    if (close) close()
}

object Arts {
    val files = Art {
        soft(deep, 6f) { shape(9f, 17f, 23f, 17f, 28f, 22f, 55f, 22f, 55f, 50f, 9f, 50f) }
        moved(0f, -5f * rise()) {
            turned(-5f, 26f, 30f) { box(16f, 12f, 24f, 32f, 3f, pale) }
        }
        moved(0f, -3f * rise(2)) {
            turned(7f, 42f, 30f) {
                box(31f, 11f, 20f, 32f, 3f, pale)
                line(36f, 18f, 46f, 18f, 2.5f, deep)
                line(36f, 24f, 43f, 24f, 2.5f, deep)
            }
        }
        soft(main, 7f) { shape(9.5f, 32f, 54.5f, 32f, 51f, 52f, 13f, 52f) }
    }

    val media = Art {
        turned(-10f + 6f * swing(), 30f, 58f) { box(12f, 9f, 38f, 42f, 6f, deep) }
        turned(5f, 34f, 34f) {
            box(11f, 13f, 44f, 42f, 7f, main)
            box(15.5f, 17.5f, 35f, 26f, 3.5f, pale)
            dot(41f, 25f - 3f * rise(), 4.2f, ink)
            fill(deep) {
                shape(15.5f, 40f, 25f, 28f, 33f, 38f, 38f, 33f, 50.5f, 43.5f, 15.5f, 43.5f)
            }
            line(18f, 49.5f, 34f, 49.5f, 2.5f, deep)
        }
    }

    val drive = Art {
        stroke(deep, 4f) {
            moveTo(32f, 30f)
            cubicTo(32f, 16f, 50f, 26f, 50f, 10f)
        }
        box(45f, 3.5f, 10f, 9f, 2.5f, deep)
        soft(pale, 6f) { shape(16f, 28f, 48f, 28f, 55f, 41f, 9f, 41f) }
        box(6f, 38f, 52f, 19f, 6f, main)
        line(14f, 47.5f, 32f, 47.5f, 3f, deep)
        dot(41f, 47.5f, 2.6f, if (t > 0 && rise(6) > 0.5f) pale else deep)
        dot(49f, 47.5f, 2.6f, if (t > 0 && rise(4) > 0.6f) pale else ink)
    }

    val ftp = Art {
        box(6f, 12f, 52f, 40f, 9f, main)
        val up = 4f * swing()
        moved(0f, -up) {
            stroke(deep, 5.5f) {
                shape(23f, 42f, 23f, 22f, close = false)
                shape(15.5f, 29f, 23f, 21.5f, 30.5f, 29f, close = false)
            }
        }
        moved(0f, up) {
            stroke(ink, 5.5f) {
                shape(41f, 22f, 41f, 42f, close = false)
                shape(33.5f, 35f, 41f, 42.5f, 48.5f, 35f, close = false)
            }
        }
    }

    val camera = Art {
        line(32f, 42f, 20f, 58f, 4.5f, deep)
        line(32f, 42f, 44f, 58f, 4.5f, deep)
        turned(5f * swing(), 32f, 44f) {
            box(8f, 11f, 48f, 34f, 10f, main)
            dot(30f, 28f, 13f, deep)
            dot(30f, 28f, 8.5f, ink)
            dot(27f, 25f, 2.6f, pale)
            dot(49.5f, 18f, 2.8f, if (t > 0 && rise(4) > 0.5f) pale else deep)
        }
    }

    val sound = Art {
        val out = rise(3)
        arc(32f, 24f, 20f + 2f * out, -38f, 76f, 4.5f, pale)
        arc(32f, 24f, 20f + 2f * out, 142f, 76f, 4.5f, pale)
        if (t > 0) {
            arc(32f, 24f, 27f, -30f, 60f, 4f * out + 0.01f, pale)
            arc(32f, 24f, 27f, 150f, 60f, 4f * out + 0.01f, pale)
        }
        stroke(deep, 4.5f) {
            moveTo(16f, 31f)
            cubicTo(17f, 49f, 47f, 49f, 48f, 31f)
        }
        line(32f, 45f, 32f, 57f, 4.5f, deep)
        line(22f, 57.5f, 42f, 57.5f, 4.5f, deep)
        box(22.5f, 6f, 19f, 32f, 9.5f, main)
        line(28f, 16f, 36f, 16f, 2.5f, deep)
        line(28f, 22f, 36f, 22f, 2.5f, deep)
    }

    val screen = Art {
        box(4f, 10f, 50f, 36f, 6f, deep)
        box(8f, 14f, 42f, 28f, 3f, pale)
        line(20f, 53f, 34f, 53f, 4.5f, deep)
        moved(0f, 0f) {
            dot(19f, 23f, 4f, main)
            line(27f, 21f, 36f + 4f * swing(), 21f, 3f, deep)
            line(27f, 27f, 33f + 4f * swing(2), 27f, 3f, deep)
        }
        box(36f, 24f, 22f, 36f, 6f, ink)
        box(38.5f, 26.5f, 17f, 31f, 4f, main)
        dot(44f, 33f, 2.6f, deep)
        line(43f, 41f, 50f + 1.5f * swing(), 41f, 2.5f, deep)
        line(43f, 46f, 48f + 1.5f * swing(2), 46f, 2.5f, deep)
    }

    val website = Art {
        box(5f, 9f, 54f, 46f, 8f, main)
        soft(deep, 0.01f) {
            moveTo(5f, 21f); lineTo(5f, 17f); quadraticTo(5f, 9f, 13f, 9f); lineTo(51f, 9f); quadraticTo(59f, 9f, 59f, 17f); lineTo(59f, 21f); close()
        }
        dot(12.5f, 15f, 2.1f, pale)
        dot(19f, 15f, 2.1f, pale)
        dot(25.5f, 15f, 2.1f, pale)
        line(13f, 30f, 32f, 30f, 5f, ink)
        line(13f, 39f, 26f, 39f, 3f, deep)
        line(13f, 46f, 22f, 46f, 3f, deep)
        moved(5f * swing(), 3f * swing(2)) {
            soft(ink, 2.5f) { shape(38f, 33f, 54f, 41f, 46.5f, 43.5f, 43f, 50.5f) }
        }
    }

    val chat = Art {
        moved(0f, -2f * rise(2)) {
            box(26f, 6f, 34f, 27f, 9f, deep)
            soft(deep, 3f) { shape(46f, 30f, 55f, 30f, 55f, 38f) }
        }
        box(4f, 19f, 43f, 30f, 10f, main)
        soft(main, 3f) { shape(11f, 45f, 23f, 45f, 11f, 57f) }
        for (i in 0..2) {
            val lift = if (t > 0) max(0f, sin(((t * 3 - i * 0.16f) * 2 * PI)).toFloat()) * 5f else 0f
            dot(15.5f + i * 10f, 34f - lift, 3.2f, ink)
        }
    }

    val notes = Art {
        turned(9f, 40f, 36f) { box(24f, 17f, 32f, 34f, 3f, deep) }
        turned(-6f + 5f * swing(), 28f, 12f) {
            soft(main, 3f) { shape(10f, 14f, 46f, 14f, 46f, 41f, 36f, 52f, 10f, 52f) }
            soft(pale, 1.5f) { shape(36f, 52f, 36f, 42f, 46f, 42f) }
            line(17f, 26f, 38f, 26f, 3f, deep)
            line(17f, 33f, 33f, 33f, 3f, deep)
        }
        dot(28f, 13f, 5.5f, ink)
        dot(26.5f, 11.5f, 1.6f, pale)
    }

    val poll = Art {
        moved(0f, 9f * rise()) {
            turned(-6f, 32f, 20f) {
                box(19f, 4f, 26f, 30f, 3f, pale)
                stroke(ink, 4f) { shape(26f, 16f, 30.5f, 20.5f, 38.5f, 11.5f, close = false) }
            }
        }
        soft(deep, 5f) { shape(14f, 28f, 50f, 28f, 56f, 36f, 8f, 36f) }
        box(6f, 34f, 52f, 24f, 6f, main)
        // Lappen försvinner ner bakom kanten, men skåran syns framför.
        line(21f, 31f, 43f, 31f, 3f, ink)
        line(24f, 46f, 40f, 46f, 3f, deep)
    }

    val status = Art {
        arc(32f, 38f, 22f, 160f, 66f, 9f, pale, StrokeCap.Butt)
        arc(32f, 38f, 22f, 230f, 80f, 9f, main, StrokeCap.Butt)
        arc(32f, 38f, 22f, 314f, 66f, 9f, deep, StrokeCap.Butt)
        turned(28f + 34f * swing(1) * (1 - t / 3) + 10f * swing(3), 32f, 40f) {
            soft(deep, 2.5f) { shape(32f, 20f, 29.5f, 40f, 34.5f, 40f) }
        }
        dot(32f, 40f, 5.5f, deep)
        dot(32f, 40f, 2.2f, pale)
        line(22f, 56f, 42f, 56f, 4f, deep)
    }

    val mqtt = Art {
        val ends = listOf(12f to 14f, 53f to 18f, 14f to 52f, 50f to 52f)
        ends.forEach { (x, y) -> line(32f, 33f, x, y, 3.5f, deep) }
        ends.forEachIndexed { i, (x, y) -> dot(x, y, if (i % 2 == 0) 7f else 6f, if (i == 0 || i == 3) main else pale) }
        if (t > 0) ends.forEachIndexed { i, (x, y) ->
            val along = (t * 2 + i * 0.27f) % 1f
            dot(32f + (x - 32f) * along, 33f + (y - 33f) * along, 2.8f, pale)
        }
        dot(32f, 33f, 13f, main)
        arc(32f, 37f, 7.5f, -135f, 90f, 3.2f, ink)
        dot(32f, 37.5f, 2.6f, ink)
        ends.forEach { (x, y) -> dot(x, y, 2.2f, deep) }
    }

    val api = Art {
        val lift = 2.5f * rise(2)
        fun disk(y: Float, side: Color, top: Color, lamp: Color) {
            box(11f, y, 42f, 10f, 0.01f, side)
            oval(11f, y + 4f, 42f, 12f, side)
            oval(11f, y - 6f, 42f, 12f, top)
            dot(45f, y + 9f, 2.2f, lamp)
        }
        disk(42f, deep, pale, main)
        moved(0f, -lift) { disk(27f, main, pale, ink) }
        moved(0f, -2 * lift) { disk(12f, main, pale, ink) }
    }

    val webhook = Art {
        turned(7f * swing(), 32f, 4f) {
            stroke(deep, 6f) {
                moveTo(36f, 4f)
                lineTo(36f, 26f)
                cubicTo(36f, 44f, 12f, 42f, 13f, 28f)
            }
            soft(deep, 2.5f) { shape(13f, 21f, 20f, 31f, 8f, 31f) }
            turned(9f * swing(1, 0.1f), 36f, 36f) {
                box(24f, 33f, 35f, 25f, 5f, main)
                stroke(ink, 3.2f) { shape(29f, 39.5f, 41.5f, 48.5f, 54f, 39.5f, close = false) }
            }
        }
    }

    // Program ur Docker-avbilder.

    val terminal = Art {
        box(4f, 9f, 56f, 46f, 9f, deep)
        box(8f, 13f, 48f, 38f, 5.5f, ink)
        stroke(main, 5f) { shape(16f, 23f, 25f, 31f, 16f, 39f, close = false) }
        if (t == 0f || rise(4) < 0.5f) line(32f, 40f, 44f, 40f, 5f, pale)
    }

    val nodes = Art {
        stroke(deep, 3.5f) {
            moveTo(24f, 17f); cubicTo(38f, 17f, 28f, 32f, 42f, 32f)
            moveTo(24f, 48f); cubicTo(38f, 48f, 28f, 32f, 42f, 32f)
        }
        if (t > 0) {
            val s = (t * 2) % 1f
            val u = 1 - s
            val x = u * u * u * 24 + 3 * u * u * s * 38 + 3 * u * s * s * 28 + s * s * s * 42
            val y = u * u * u * 17 + 3 * u * u * s * 17 + 3 * u * s * s * 32 + s * s * s * 32
            dot(x, y, 3.6f, pale)
            dot(x, 65 - y, 3.6f, pale)
        }
        box(4f, 9f, 24f, 16f, 5f, main)
        box(4f, 40f, 24f, 16f, 5f, pale)
        box(37f, 23f, 23f, 18f, 5f, main)
        dot(12f, 17f, 2.8f, deep)
        dot(12f, 48f, 2.8f, deep)
        dot(51f, 32f, 2.8f, ink)
    }

    val branch = Art {
        line(18f, 14f, 18f, 50f, 5f, deep)
        stroke(deep, 5f) {
            moveTo(46f, 20f); cubicTo(46f, 36f, 18f, 30f, 18f, 44f)
        }
        dot(18f, 51f, 9f, main)
        dot(18f, 14f, 9f, main)
        dot(46f, 18f, 9f + 1.5f * rise(3), pale)
        dot(18f, 51f, 3.2f, ink)
        dot(18f, 14f, 3.2f, ink)
        dot(46f, 18f, 3.2f, ink)
        line(40f, 48f, 52f, 48f, 4.5f, main)
        line(46f, 42f, 46f, 54f, 4.5f, main)
    }

    val notebook = Art {
        box(10f, 6f, 42f, 52f, 7f, deep)
        box(16f, 6f, 38f, 52f, 6f, main)
        line(25f, 20f, 44f, 20f, 3.2f, ink)
        line(25f, 29f, 40f, 29f, 3f, deep)
        line(25f, 37f, 36f + 3 * swing(2), 37f, 3f, deep)
        for (y in listOf(15f, 27f, 39f, 51f)) line(7f, y, 15f, y, 3.2f, pale)
        moved(3f * swing(2), 0f) {
            turned(38f, 46f, 44f) {
                box(43f, 26f, 8f, 24f, 2f, pale)
                soft(ink, 1.5f) { shape(44f, 51f, 50f, 51f, 47f, 57f) }
            }
        }
    }

    val bell = Art {
        turned(12f * swing(2), 32f, 8f) {
            dot(32f, 52f, 6f, deep)
            dot(32f, 9f, 4.5f, deep)
            soft(main, 5f) {
                moveTo(12f, 46f)
                cubicTo(19f, 40f, 14f, 14f, 32f, 13f)
                cubicTo(50f, 14f, 45f, 40f, 52f, 46f)
                close()
            }
            line(14f, 46.5f, 50f, 46.5f, 3.5f, deep)
        }
        dot(47f, 17f, 9f + 1.2f * rise(4), ink)
        line(47f, 12.8f, 47f, 17.5f, 3f, pale)
        dot(47f, 21.4f, 1.7f, pale)
    }

    val layers = Art {
        fun layer(y: Float, color: Color) = soft(color, 5f) { shape(32f, y - 11f, 57f, y, 32f, y + 11f, 7f, y) }
        val gap = 2.5f * rise(2)
        layer(46f + gap / 2, deep)
        layer(33f, pale)
        layer(20f - gap, main)
        moved(0f, -gap) { soft(ink, 1.5f) { shape(35f, 11f, 24f, 21.5f, 31f, 21.5f, 29f, 29f, 40f, 18.5f, 33f, 18.5f) } }
    }

    val key = Art {
        turned(-45f + 14f * swing(), 22f, 42f) {
            box(28f, 37.5f, 36f, 9f, 3f, deep)
            box(48f, 42f, 5.5f, 12f, 2f, deep)
            box(57f, 42f, 5.5f, 9f, 2f, deep)
            dot(20f, 42f, 15f, main)
            dot(16f, 42f, 5f, ink)
        }
    }

    val parcel = Art {
        val open = rise()
        soft(deep, 4f) { shape(9f, 26f, 32f, 34f, 32f, 58f, 9f, 49f) }
        soft(main, 4f) { shape(55f, 26f, 32f, 34f, 32f, 58f, 55f, 49f) }
        soft(ink, 2f) { shape(32f, 17f, 54f, 25f, 32f, 33f, 10f, 25f) }
        moved(0f, -7f * open) { soft(pale, 3f) { shape(32f, 9f, 42f, 13f, 42f, 23f, 32f, 28f, 22f, 23f, 22f, 13f) } }
        soft(main, 3f) { shape(9f, 26f, 32f, 34f, 26f, 43f, 4f, 35f - 3 * open) }
        soft(pale, 3f) { shape(55f, 26f, 32f, 34f, 38f, 43f, 60f, 35f - 3 * open) }
    }

    /** Fraktcontainrar. */
    val containers = Art {
        fun container(x: Float, y: Float, w: Float, color: Color, rib: Color) {
            box(x, y, w, 19f, 3f, color)
            var at = x + 6f
            while (at < x + w - 4f) { line(at, y + 5.5f, at, y + 13.5f, 2.4f, rib); at += 6f }
        }
        moved(4f * swing(), -5f * rise()) {
            stroke(deep, 3f) { shape(17f, 15f, 32f, 5f, 47f, 15f, close = false) }
            container(14f, 15f, 36f, pale, deep)
        }
        container(3f, 37f, 28f, main, deep)
        container(33f, 37f, 28f, deep, pale)
    }

    /** En telefon som bär en container: riktig Docker på telefonen. */
    val containerPhone = Art {
        box(15f, 4f, 34f, 56f, 9f, ink)
        box(18.5f, 7.5f, 27f, 49f, 6f, deep)
        moved(0f, -2f * rise(2)) {
            box(7f, 23f, 50f, 22f, 4f, main)
            for (i in 0..6) line(13.5f + i * 6.2f, 29f, 13.5f + i * 6.2f, 39f, 2.6f, deep)
        }
        line(27f, 13f, 37f, 13f, 2.6f, pale)
    }

    // Hjälpen.

    val question = Art {
        box(5f, 7f, 54f, 42f, 14f, main)
        soft(main, 4f) { shape(16f, 44f, 30f, 44f, 16f, 58f) }
        stroke(ink, 5f) {
            moveTo(25f, 22f)
            cubicTo(26f, 13f, 40f, 14f, 39f, 23f)
            cubicTo(38.5f, 28f, 32f, 27f, 32f, 33f)
        }
        dot(32f, 40.5f, 3.2f, ink)
    }

    val battery = Art {
        box(24f, 3f, 16f, 9f, 3f, deep)
        box(14f, 8f, 36f, 52f, 9f, deep)
        box(18.5f, 12.5f, 27f, 43f, 5.5f, pale)
        box(18.5f, 24f - 11f * rise(), 27f, 31.5f + 11f * rise(), 5.5f, main)
        soft(ink, 2f) { shape(34.5f, 24f, 24.5f, 39f, 31.5f, 39f, 29.5f, 50f, 39.5f, 35f, 32.5f, 35f) }
    }
}
