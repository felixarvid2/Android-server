package app.fickserver.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toSvg
import app.fickserver.engine.ServerType
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Webbsidorna visar samma bilder som appen, sparade som SVG. Testet ser till att de stämmer överens.
 * Rita om dem efter en ändring med: SKRIV_BILDER=1 ./gradlew testDebugUnitTest --tests '*WebArtTest*'
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class WebArtTest {
    @Test fun webbsidornaHarSammaBilderSomAppen() {
        val all = ServerType.entries.filter { it.isWeb }.associate { it.id to it.info } +
            ("docker" to ServerInfo("", "", Arts.containers, programLit, programDeep, "", emptyList()))
        for ((id, info) in all) {
            val file = File("src/main/resources/web/bild-$id.svg")
            val svg = SvgPen(ArtColors.lit(info.lit, info.deep)).also { info.art.draw(it) }.toString()
            if (System.getenv("SKRIV_BILDER") != null) file.writeText(svg)
            assertEquals("bild-$id.svg är inte omritad", svg, file.readText())
        }
    }
}

private class SvgPen(colors: ArtColors) : ArtPen(colors, 0f) {
    private val out = StringBuilder()
    override fun toString() = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64">$out</svg>""" + "\n"

    private fun n(value: Float) = String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.').let { if (it == "-0") "0" else it }
    private fun hex(color: Color) = "#%06x".format(color.toArgb() and 0xFFFFFF)
    private fun pen(color: Color, width: Float, cap: String = "round") =
        """fill="none" stroke="${hex(color)}" stroke-width="${n(width)}" stroke-linecap="$cap" stroke-linejoin="round""""

    private fun data(build: Path.() -> Unit) =
        Path().apply(build).toSvg().replace(Regex("""-?\d+\.\d+""")) { n(it.value.toFloat()) }

    override fun box(x: Float, y: Float, w: Float, h: Float, r: Float, color: Color) {
        out.append("""<rect x="${n(x)}" y="${n(y)}" width="${n(w)}" height="${n(h)}" rx="${n(r)}" fill="${hex(color)}"/>""")
    }

    override fun oval(x: Float, y: Float, w: Float, h: Float, color: Color) {
        out.append("""<ellipse cx="${n(x + w / 2)}" cy="${n(y + h / 2)}" rx="${n(w / 2)}" ry="${n(h / 2)}" fill="${hex(color)}"/>""")
    }

    override fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Color) {
        out.append("""<path d="M${n(x1)} ${n(y1)}L${n(x2)} ${n(y2)}" ${pen(color, width)}/>""")
    }

    override fun arc(x: Float, y: Float, r: Float, from: Float, sweep: Float, width: Float, color: Color, cap: StrokeCap) {
        fun at(degrees: Float) = (degrees * PI / 180).let { "${n(x + r * cos(it).toFloat())} ${n(y + r * sin(it).toFloat())}" }
        val ends = if (cap == StrokeCap.Round) "round" else "butt"
        out.append("""<path d="M${at(from)}A${n(r)} ${n(r)} 0 ${if (sweep > 180) 1 else 0} 1 ${at(from + sweep)}" ${pen(color, width, ends)}/>""")
    }

    override fun fill(color: Color, build: Path.() -> Unit) {
        out.append("""<path d="${data(build)}" fill="${hex(color)}"/>""")
    }

    override fun stroke(color: Color, width: Float, build: Path.() -> Unit) {
        out.append("""<path d="${data(build)}" ${pen(color, width)}/>""")
    }

    override fun turned(degrees: Float, x: Float, y: Float, content: () -> Unit) = group("rotate(${n(degrees)} ${n(x)} ${n(y)})", content)
    override fun moved(x: Float, y: Float, content: () -> Unit) = group("translate(${n(x)} ${n(y)})", content)

    private fun group(transform: String, content: () -> Unit) {
        out.append("""<g transform="$transform">""")
        content()
        out.append("</g>")
    }
}
