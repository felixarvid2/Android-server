package app.fickserver.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fickserver.Interrupted
import app.fickserver.app
import app.fickserver.engine.ServerType
import app.fickserver.programs.recipes
import app.fickserver.service.LocalNetwork
import app.fickserver.service.PhoneAddresses
import app.fickserver.service.ProgramState
import app.fickserver.service.PublicState
import app.fickserver.service.ServerState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Appen tonar själv ut innehållet bakom knapparna längst ner.
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        // Vrids telefonen har delningen redan tagits emot.
        if (savedInstanceState == null) receive(intent)
        setContent { FickserverTheme { Main() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        // Öppnas appen från listan över senaste appar kommer den gamla delningen med en gång till.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        intent.getStringExtra(SHOW)?.let { app.show.value = it }
        app.incoming.value = Incoming.from(intent) ?: return
    }

    companion object {
        const val SHOW = "visa"
    }
}

private const val HOME = "hem"
private const val HELP = "hjalp"
const val PROGRAMS = "docker-program"
const val DOCKER = "riktig-docker"

/** Låter bilden på en ruta flyga till sin plats på sidan som öppnas. */
val LocalSharedArt = compositionLocalOf<@Composable (String) -> Modifier> { { Modifier } }

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun Main() {
    val app = LocalContext.current.app
    val states by app.servers.states.collectAsStateWithLifecycle()
    val configs by app.settings.configs.collectAsStateWithLifecycle()
    val programs by app.settings.programs.collectAsStateWithLifecycle()
    val programStates by app.programs.states.collectAsStateWithLifecycle()
    val public by app.publicAccess.states.collectAsStateWithLifecycle()
    val addresses by LocalNetwork.addresses.collectAsStateWithLifecycle(PhoneAddresses())
    // HOME, HELP, PROGRAMS, DOCKER eller id:t för en server, ett program eller ett recept.
    var screen by rememberSaveable { mutableStateOf(HOME) }
    val toggle = rememberToggle()
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val home = { screen = HOME }
    // Den som öppnade ett program från listan ska tillbaka till listan.
    var fromList by rememberSaveable { mutableStateOf(false) }
    val leaveProgram = { screen = if (fromList) PROGRAMS else HOME; fromList = false }
    val isProgram = programs.any { it.id == screen } || recipes.any { it.id == screen }

    BackHandler(screen != HOME, if (isProgram) leaveProgram else home)
    val interrupted by app.interrupted.collectAsStateWithLifecycle()
    val running = states.values.any { it.active } || programStates.values.any { it.active }
    LaunchedEffect(running) {
        if (running) app.interrupted.value = Interrupted()
        // Android kan vara på väg att starta om servrarna själv.
        delay(2_000)
        app.noticeInterruption()
    }
    val asked by app.show.collectAsStateWithLifecycle()
    LaunchedEffect(asked) {
        ServerType.byId(asked)?.let { screen = it.id }
        app.show.value = null
    }
    val grid = rememberLazyGridState()
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        SharedTransitionLayout(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            AnimatedContent(screen, transitionSpec = {
                // Undersidor kommer underifrån, och startsidan ligger still bakom.
                val deeper = targetState != HOME
                (fadeIn(tween(200, 90)) + if (deeper) slideInVertically(tween(320)) { it / 14 } else EnterTransition.None) togetherWith
                    (fadeOut(tween(90)) + if (deeper) ExitTransition.None else slideOutVertically(tween(240)) { it / 14 })
            }, label = "skärm") { current ->
                val shared: @Composable (String) -> Modifier = { id ->
                    val type = ServerType.byId(id)
                    val lit = if (type != null) type.info.lit.takeIf { states[type] is ServerState.Running }
                    else programs.firstOrNull { it.id == id && programStates[id] is ProgramState.Running }?.info?.lit
                    val color = lit ?: MaterialTheme.colorScheme.surfaceContainer
                    // Rutan själv ligger kvar hela vägen. Bara innehållet byts, och det gamla hinner bort innan det nya kommer.
                    Modifier
                        .sharedBounds(rememberSharedContentState("yta $id"), this@AnimatedContent, EnterTransition.None, ExitTransition.None)
                        .drawBehind { if (isTransitionActive) drawRoundRect(color, cornerRadius = CornerRadius(28.dp.toPx())) }
                        .sharedBounds(rememberSharedContentState(id), this@AnimatedContent, fadeIn(tween(180, 90)), fadeOut(tween(90)))
                }
                val art: @Composable (String) -> Modifier = { id -> Modifier.sharedElement(rememberSharedContentState("bild $id"), this@AnimatedContent) }
                val type = ServerType.byId(current)
                CompositionLocalProvider(LocalSharedArt provides art) { when {
                    type != null -> DetailScreen(
                        type, states.getValue(type), configs.getValue(type), public[type.id] ?: PublicState.Off, addresses, insets, shared(type.id), { toggle(type) }, home,
                    )
                    current == HELP -> HelpScreen(insets, home)
                    current == PROGRAMS -> ProgramsScreen(programs, programStates, insets, { fromList = true; screen = it }, { screen = DOCKER }, home)
                    current == DOCKER -> DockerGuide(insets, { screen = PROGRAMS }, home)
                    programs.any { it.id == current } || recipes.any { it.id == current } -> ProgramScreen(
                        current, programs.firstOrNull { it.id == current }, programStates[current] ?: ProgramState.Off,
                        public["program:$current"] ?: PublicState.Off, addresses, insets, shared(current), leaveProgram,
                    )
                    else -> HomeScreen(
                        states, configs, programs, programStates, public, addresses.local, insets, grid, shared, { screen = it }, toggle,
                        { app.programs.toggle(it) }, { screen = HELP },
                        interrupted.servers.map { it.info.name } + programs.filter { it.id in interrupted.programs }.map { it.name },
                    ) {
                        interrupted.servers.forEach(toggle)
                        interrupted.programs.forEach { app.programs.start(it) }
                    }
                } }
            }
            val incoming by app.incoming.collectAsStateWithLifecycle()
            incoming?.let { files ->
                val context = LocalContext.current
                val done = { result: Incoming.Progress.Done ->
                    if (result.added < files.count) Toast.makeText(context, "${result.added} av ${files.count} kunde läggas till", Toast.LENGTH_LONG).show()
                    if (result.added > 0) {
                        screen = result.type.id
                        if (!app.servers.states.value.getValue(result.type).active) toggle(result.type)
                    }
                }
                // Stängs rutan mitt i en stor kopia fortsätter den, och servern startar när den är klar.
                var hidden by remember(files) { mutableStateOf(false) }
                if (hidden) LaunchedEffect(files) {
                    done(files.progress.filterIsInstance<Incoming.Progress.Done>().first())
                    app.incoming.compareAndSet(files, null)
                } else ShareSheet(files, {
                    if (files.progress.value is Incoming.Progress.Copying) hidden = true else app.incoming.compareAndSet(files, null)
                }, done)
            }
            val background = MaterialTheme.colorScheme.background
            Box(Modifier.fillMaxSize(), Alignment.BottomCenter) { Spacer(
                Modifier.fillMaxWidth().windowInsetsBottomHeight(WindowInsets.navigationBars)
                    .background(Brush.verticalGradient(listOf(background.copy(alpha = 0.4f), background.copy(alpha = 0.94f)))),
            ) }
            // Så att klockan går att läsa när innehållet rullar förbi.
            Spacer(
                Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars)
                    .background(Brush.verticalGradient(0f to background, 0.7f to background.copy(alpha = 0.94f), 1f to background.copy(alpha = 0f))),
            )
        }
    }
}

/** Startar eller stoppar en server, och frågar först om det som behövs. */
@Composable
private fun rememberToggle(): (ServerType) -> Unit {
    val context = LocalContext.current
    val app = context.app
    var waiting by rememberSaveable { mutableStateOf<ServerType?>(null) }
    fun allowed(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    val shareScreen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { answer ->
        val consent = answer.data
        if (answer.resultCode == Activity.RESULT_OK && consent != null) app.servers.startScreen(consent)
    }
    fun start(type: ServerType) {
        if (type != ServerType.SCREEN) return app.servers.start(type)
        shareScreen.launch(context.getSystemService<MediaProjectionManager>()!!.createScreenCaptureIntent())
    }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val type = waiting
        waiting = null
        val required = type?.let(::requiredPermission)
        when {
            type == null -> Unit
            // Utan notistillåtelse fungerar servern ändå, men utan kamera eller mikrofon finns inget att visa.
            required != null && !allowed(required) -> Toast.makeText(
                context, "Tillåt ${if (type == ServerType.CAMERA) "kameran" else "mikrofonen"} under Appar i telefonens inställningar för att starta", Toast.LENGTH_LONG,
            ).show()
            else -> start(type)
        }
    }
    return { type ->
        if (app.servers.states.value.getValue(type).active) app.servers.stop(type) else {
            val missing = buildList {
                requiredPermission(type)?.takeUnless(::allowed)?.let(::add)
                if (Build.VERSION.SDK_INT >= 33 && !app.settings.askedForNotifications) {
                    app.settings.askedForNotifications = true
                    if (!allowed(Manifest.permission.POST_NOTIFICATIONS)) add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            if (missing.isEmpty()) start(type) else {
                waiting = type
                ask.launch(missing.toTypedArray())
            }
        }
    }
}

private fun requiredPermission(type: ServerType) = when (type) {
    ServerType.CAMERA -> Manifest.permission.CAMERA
    ServerType.SOUND -> Manifest.permission.RECORD_AUDIO
    else -> null
}
