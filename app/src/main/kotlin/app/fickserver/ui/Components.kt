package app.fickserver.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.fickserver.R
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

@Composable
fun AppIcon(icon: Int, modifier: Modifier = Modifier, tint: Color = MaterialTheme.colorScheme.onSurface, description: String? = null) =
    Icon(painterResource(icon), description, modifier.size(24.dp), tint)

@Composable
fun RoundButton(
    icon: Int,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    background: Color = Color.Transparent,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    busy: Boolean = false,
) = Box(
    modifier.size(48.dp).clip(CircleShape).background(background)
        .clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = description },
    contentAlignment = Alignment.Center,
) {
    if (busy) CircularProgressIndicator(Modifier.size(22.dp), color = tint, strokeWidth = 2.5.dp) else AppIcon(icon, tint = tint)
}

@Composable
fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Text(title, Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
    Surface(Modifier.fillMaxWidth(), RoundedCornerShape(24.dp), MaterialTheme.colorScheme.surfaceContainer) {
        Column(content = content)
    }
}

@Composable
fun RowDivider() = HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun RowScope.Labels(title: String, detail: String?) = Column(Modifier.weight(1f)) {
    Text(title, style = MaterialTheme.typography.titleSmall)
    if (detail != null) {
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private val rowPadding = Modifier.heightIn(min = 64.dp).padding(horizontal = 20.dp, vertical = 12.dp)

@Composable
fun ActionRow(title: String, detail: String? = null, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).then(rowPadding),
    Arrangement.spacedBy(16.dp),
    Alignment.CenterVertically,
) {
    Labels(title, detail)
    AppIcon(R.drawable.ic_chevron, tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
fun SwitchRow(title: String, detail: String? = null, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(checked, enabled, role = Role.Switch, onValueChange = onChange).then(rowPadding),
    Arrangement.spacedBy(16.dp),
    Alignment.CenterVertically,
) {
    Labels(title, detail)
    Switch(checked, onCheckedChange = null, enabled = enabled)
}

@Composable
fun QrCode(content: String, modifier: Modifier = Modifier) {
    val matrix = remember(content) {
        QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
    }
    // Alltid mörkt på vitt, även i mörkt läge. Många kameror läser inte inverterade koder.
    Canvas(
        modifier.clip(RoundedCornerShape(24.dp)).background(Color.White).padding(24.dp).aspectRatio(1f)
            .semantics { contentDescription = "QR-kod med adressen" },
    ) {
        val cell = size.width / matrix.width
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) if (matrix[x, y]) {
            // Lite överlapp så att det inte syns springor mellan rutorna.
            drawRect(Ink, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}
