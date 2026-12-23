package app.fickserver.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** En QR-kod med mjuka former. Ska alltid ligga på vitt, även i mörkt läge, för många kameror läser inte inverterade koder. */
@Composable
fun QrCode(content: String, modifier: Modifier = Modifier) {
    val matrix = remember(content) {
        QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
    }
    Canvas(modifier.aspectRatio(1f).semantics { contentDescription = "QR-kod med adressen" }) {
        val n = matrix.width
        val cell = size.width / n
        fun on(x: Int, y: Int) = x in 0 until n && y in 0 until n && matrix[x, y]
        fun eye(x: Int, y: Int) = y < 7 && (x < 7 || x >= n - 7) || y >= n - 7 && x < 7

        // Rutor som sitter ihop smälter samman. Bara de fria hörnen rundas.
        val path = Path()
        for (y in 0 until n) for (x in 0 until n) if (on(x, y) && !eye(x, y)) {
            val r = CornerRadius(cell * 0.5f)
            val none = CornerRadius.Zero
            val up = on(x, y - 1)
            val down = on(x, y + 1)
            val left = on(x - 1, y)
            val right = on(x + 1, y)
            val extra = 0.4f // Så att det inte syns springor mellan rutorna.
            path.addRoundRect(
                RoundRect(
                    Rect(x * cell, y * cell, (x + 1) * cell + if (right) extra else 0f, (y + 1) * cell + if (down) extra else 0f),
                    if (up || left) none else r, if (up || right) none else r, if (down || right) none else r, if (down || left) none else r,
                ),
            )
        }
        drawPath(path, Ink)
        for ((x, y) in listOf(0 to 0, n - 7 to 0, 0 to n - 7)) {
            fun ring(inset: Int, color: Color, round: Float) = drawRoundRect(
                color, Offset((x + inset) * cell, (y + inset) * cell), Size((7 - 2 * inset) * cell, (7 - 2 * inset) * cell), CornerRadius(cell * round),
            )
            ring(0, Ink, 2.1f)
            ring(1, Color.White, 1.35f)
            ring(2, Ink, 0.95f)
        }
    }
}
