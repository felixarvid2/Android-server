package app.fickserver.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.fickserver.R
import kotlinx.coroutines.launch

/** En undersida. På breda skärmar ligger [lead] till vänster om resten. */
@Composable
fun Page(insets: PaddingValues, onBack: () -> Unit, lead: @Composable ColumnScope.() -> Unit, content: @Composable ColumnScope.() -> Unit) =
    BoxWithConstraints(Modifier.fillMaxSize(), Alignment.TopCenter) {
        val wide = maxWidth >= 720.dp
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(insets).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
            Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally,
        ) {
            Row(Modifier.widthIn(max = if (wide) 1040.dp else 640.dp).fillMaxWidth()) { RoundButton(R.drawable.ic_back, "Tillbaka", onBack) }
            if (wide) Row(Modifier.widthIn(max = 1040.dp), Arrangement.spacedBy(28.dp)) {
                Column(Modifier.weight(1f), Arrangement.spacedBy(28.dp), content = lead)
                Column(Modifier.weight(1.1f), Arrangement.spacedBy(28.dp), content = content)
            } else Column(Modifier.widthIn(max = 640.dp), Arrangement.spacedBy(28.dp)) {
                lead()
                content()
            }
        }
    }

/** Bild, rubrik och en inledning, överst på sidor som inte handlar om en enda server. */
@Composable
fun Intro(art: Art, colors: ArtColors, title: String, text: String?) = Column(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(8.dp)) {
    ArtView(art, colors, 104.dp, Modifier.padding(bottom = 4.dp), rememberMotion(true, rounds = 1))
    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.displaySmall)
    if (text != null) Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
fun Paragraphs(vararg texts: Pair<String, String>) = Column {
    texts.forEachIndexed { i, (title, text) ->
        if (i > 0) RowDivider(20)
        Column(Modifier.padding(20.dp, 14.dp), Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Som [Paragraphs], men svaren fälls ut när man trycker. */
@Composable
fun Questions(texts: List<Pair<String, String>>) = Column {
    texts.forEachIndexed { i, (question, answer) ->
        if (i > 0) RowDivider(20)
        var open by rememberSaveable(question) { mutableStateOf(false) }
        val turn by animateFloatAsState(if (open) 180f else 0f, label = "pil")
        Column(
            Modifier.fillMaxWidth().clickable(role = Role.Button) { open = !open }
                .semantics { stateDescription = if (open) "Utfälld" else "Hopfälld" }.padding(20.dp, 16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                Text(question, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                AppIcon(R.drawable.ic_down, Modifier.size(20.dp).rotate(turn), MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AnimatedVisibility(open) {
                Text(answer, Modifier.padding(top = 8.dp, end = 20.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** En ruta som glider upp underifrån. Innehållet får en funktion som låter den glida ner igen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(onDismiss: () -> Unit, content: @Composable ColumnScope.(close: () -> Unit) -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismiss by rememberUpdatedState(onDismiss)
    ModalBottomSheet(onDismiss, sheetState = state, containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = 24.dp, end = 24.dp, bottom = 20.dp),
            Arrangement.spacedBy(16.dp),
        ) { content { scope.launch { state.hide() }.invokeOnCompletion { dismiss() } } }
    }
}

@Composable
fun SheetTitle(text: String) = Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)

@Composable
fun SheetButtons(yes: String, onYes: () -> Unit, no: String, onNo: () -> Unit, enabled: Boolean = true, danger: Boolean = false) = Column {
    val colors = if (danger) ButtonDefaults.buttonColors(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError) else ButtonDefaults.buttonColors()
    Button(onYes, Modifier.fillMaxWidth().heightIn(min = 58.dp), enabled, colors = colors) { Text(yes, style = MaterialTheme.typography.titleMedium) }
    TextButton(onNo, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(no) }
}
