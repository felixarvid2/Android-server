package app.fickserver.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.ceil

/**
 * Som Canvas, men formerna ritas till en egen bild först. En del grafikkretsar ger taggiga kanter
 * när de ritar banor direkt, och här blir de alltid mjuka.
 */
@Composable
fun SmoothCanvas(modifier: Modifier, draw: DrawScope.() -> Unit) = Spacer(
    modifier.drawWithCache {
        val width = ceil(size.width).toInt()
        val height = ceil(size.height).toInt()
        if (width == 0 || height == 0) return@drawWithCache onDrawBehind { }
        val image = ImageBitmap(width, height)
        val canvas = Canvas(image)
        val pen = CanvasDrawScope()
        val area = Rect(0f, 0f, width.toFloat(), height.toFloat())
        val erase = Paint().apply { blendMode = BlendMode.Clear }
        onDrawBehind {
            canvas.drawRect(area, erase)
            pen.draw(this, layoutDirection, canvas, Size(size.width, size.height), draw)
            drawImage(image)
        }
    },
)
