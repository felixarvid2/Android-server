package app.fickserver.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.fickserver.R
import kotlin.math.hypot

@Composable
fun AppIcon(icon: Int, modifier: Modifier = Modifier, tint: Color = MaterialTheme.colorScheme.onSurface, description: String? = null) =
    Icon(painterResource(icon), description, modifier.size(24.dp), tint)

@Composable
fun RoundButton(
    icon: Int,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    background: Color = MaterialTheme.colorScheme.surfaceContainer,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) = Box(
    modifier.size(48.dp).clip(CircleShape).background(background)
        .clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = description },
    contentAlignment = Alignment.Center,
) { AppIcon(icon, tint = tint) }

/** Trycks ihop lite under fingret. */
@Composable
fun Modifier.pressable(source: InteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val size by animateFloatAsState(if (pressed) 0.97f else 1f, spring(0.6f, Spring.StiffnessMedium), label = "tryck")
    return graphicsLayer { scaleX = size; scaleY = size }
}

/**
 * Bakgrunden på en ruta. När [on] blir sant flödar färgen ut från [from], som är platsen man
 * tryckte på.
 */
@Composable
fun Modifier.flood(on: Boolean, lit: Color, unlit: Color, from: Density.(Size) -> Offset): Modifier {
    val spread = remember { Animatable(if (on) 1f else 0f) }
    LaunchedEffect(on) { spread.animateTo(if (on) 1f else 0f, tween(if (on) 620 else 380)) }
    return drawBehind {
        drawRect(unlit)
        val center = from(size)
        val far = hypot(maxOf(center.x, size.width - center.x), maxOf(center.y, size.height - center.y))
        when (spread.value) {
            0f -> Unit
            1f -> drawRect(lit)
            else -> drawCircle(lit, far * spread.value, center)
        }
    }
}

@Composable
fun SwitchFace(checked: Boolean, busy: Boolean = false, enabled: Boolean = true, power: Boolean = false, track: Color = MaterialTheme.colorScheme.primary, knob: Color = MaterialTheme.colorScheme.surface) {
    val dark = isSystemInDarkTheme()
    val at by animateDpAsState(if (busy) 13.dp else if (checked) 24.dp else 3.dp, spring(0.65f, Spring.StiffnessMediumLow), label = "knopp")
    val color by animateColorAsState(if (checked || busy) track else MaterialTheme.colorScheme.outlineVariant, label = "spår")
    val top by animateColorAsState(if (checked || busy) knob else if (dark) MaterialTheme.colorScheme.onSurfaceVariant else Color.White, label = "knoppfärg")
    val mark by animateColorAsState(if (checked || busy) track else if (dark) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.outline, label = "märke")
    Box(Modifier.alpha(if (enabled) 1f else 0.45f).size(54.dp, 33.dp).clip(CircleShape).background(color), Alignment.CenterStart) {
        Box(Modifier.offset { IntOffset(at.roundToPx(), 0) }.size(27.dp).clip(CircleShape).background(top), Alignment.Center) {
            if (busy) CircularProgressIndicator(Modifier.size(17.dp), mark, 2.5.dp)
            else if (power) AppIcon(R.drawable.ic_power, Modifier.size(17.dp), mark)
        }
    }
}

/** Strömbrytaren som startar och stoppar något. */
@Composable
fun PowerSwitch(
    name: String,
    on: Boolean,
    busy: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    track: Color = Ink,
    knob: Color = Color.White,
) {
    val haptics = LocalHapticFeedback.current
    Box(
        modifier.size(62.dp, 48.dp).clip(RoundedCornerShape(24.dp))
            .toggleable(on || busy, role = Role.Switch) {
                haptics.performHapticFeedback(if (it) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                onToggle()
            }
            .semantics { contentDescription = if (on || busy) "Stoppa $name" else "Starta $name" },
        Alignment.Center,
    ) { SwitchFace(on, busy, power = true, track = track, knob = knob) }
}

@Composable
fun Heading(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge)

/** Namnet på en ruta. Krymper hellre än att brytas mitt i ordet. */
@Composable
fun TileName(text: String, modifier: Modifier = Modifier) = Text(
    text, modifier, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
    autoSize = TextAutoSize.StepBased(9.sp, MaterialTheme.typography.titleLarge.fontSize, 0.5.sp),
)

val cardShape = RoundedCornerShape(26.dp)

@Composable
fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Heading(title)
    Surface(Modifier.fillMaxWidth(), cardShape, MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(vertical = 4.dp), content = content)
    }
}

/** Linjen börjar där texten börjar, så att ikonerna bildar en egen kolumn. */
@Composable
fun RowDivider(start: Int = 60) = HorizontalDivider(Modifier.padding(start = start.dp, end = 20.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun RowScope.Labels(title: String, detail: String?, color: Color) = Column(Modifier.weight(1f)) {
    Text(title, style = MaterialTheme.typography.titleSmall, color = color)
    if (detail != null) {
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private val rowPadding = Modifier.heightIn(min = 68.dp).padding(start = 20.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)

@Composable
fun ActionRow(icon: Int, title: String, detail: String? = null, danger: Boolean = false, onClick: () -> Unit) {
    val color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).then(rowPadding),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically,
    ) {
        AppIcon(icon, tint = color)
        Labels(title, detail, color)
        AppIcon(R.drawable.ic_chevron, Modifier.size(20.dp), MaterialTheme.colorScheme.outline)
    }
}

@Composable
fun SwitchRow(icon: Int?, title: String, detail: String? = null, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val haptics = LocalHapticFeedback.current
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled, role = Role.Switch) {
            haptics.performHapticFeedback(if (it) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
            onChange(it)
        }.then(if (icon == null) Modifier.padding(vertical = 8.dp) else rowPadding),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically,
    ) {
        if (icon != null) AppIcon(icon)
        Labels(title, detail, MaterialTheme.colorScheme.onSurface)
        SwitchFace(checked, enabled = enabled)
    }
}
