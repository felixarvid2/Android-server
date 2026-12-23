package app.fickserver.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import app.fickserver.R
import app.fickserver.engine.Activity
import app.fickserver.engine.LogLine
import app.fickserver.engine.PublicMethod
import app.fickserver.engine.ServerConfig
import app.fickserver.engine.ServerType
import app.fickserver.programs.Program
import app.fickserver.programs.recipes
import app.fickserver.service.PhoneAddresses
import app.fickserver.service.ProgramState
import app.fickserver.service.PublicState
import app.fickserver.service.ServerState
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Ritar skärmarna i ljust och mörkt läge till app/build/skarmbilder, så att utseendet går att granska utan telefon. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w360dp-h780dp-xhdpi")
class ScreensTest {
    @get:Rule val compose = createComposeRule()

    private val insets = PaddingValues(top = 28.dp, bottom = 24.dp)
    private val addresses = PhoneAddresses("192.168.1.24")
    private val off = ServerType.entries.associateWith<ServerType, ServerState> { ServerState.Off }
    private val configs = ServerType.entries.associateWith { ServerConfig(it.defaultPort, password = "482913") }

    private fun shoot(name: String, qualifiers: String = "", content: @Composable () -> Unit) {
        if (qualifiers.isNotEmpty()) RuntimeEnvironment.setQualifiers("+$qualifiers")
        compose.mainClock.autoAdvance = false
        compose.setContent {
            FickserverTheme {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
                }
            }
        }
        compose.mainClock.advanceTimeBy(3000)
        save(name)
    }

    private fun save(name: String) {
        val file = File("build/skarmbilder/$name.png").apply { parentFile!!.mkdirs() }
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Composable
    private fun Home(
        states: Map<ServerType, ServerState> = off,
        programs: List<Program> = emptyList(),
        programStates: Map<String, ProgramState> = emptyMap(),
        public: Map<String, PublicState> = emptyMap(),
        address: String? = addresses.local,
        interrupted: List<String> = emptyList(),
    ) = HomeScreen(states, configs, programs, programStates, public, address, insets, rememberLazyGridState(), { Modifier }, {}, {}, {}, {}, interrupted)

    @Composable
    private fun Server(type: ServerType, state: ServerState, public: PublicState = PublicState.Off, config: ServerConfig = configs.getValue(type)) =
        DetailScreen(type, state, config, public, addresses, insets, Modifier, {}, {})

    private val some = off + mapOf(ServerType.FILES to ServerState.Running, ServerType.CAMERA to ServerState.Running, ServerType.CHAT to ServerState.Starting)

    @Test fun hem() = shoot("hem") { Home() }
    @Test fun hemAvbrott() = shoot("hem-avbrott") { Home(interrupted = listOf("Fildelning", "Kamera")) }
    @Test fun hemMork() = shoot("hem-mork", "night") { Home() }
    @Test fun hemLang() = shoot("hem-lang", "h2300dp") { Home() }
    @Test fun hemIgang() = shoot("hem-igang", "h1100dp") { Home(some, public = mapOf("filer" to PublicState.Open("https://ab12cd.lhr.life"))) }
    @Test fun hemIgangMork() = shoot("hem-igang-mork", "h1100dp-night") { Home(some, public = mapOf("filer" to PublicState.Open("https://ab12cd.lhr.life"))) }
    @Test fun filer() = shoot("filer", "h1900dp") { Server(ServerType.FILES, ServerState.Off) }
    @Test fun filerIgang() = shoot("filer-igang", "h2300dp") { Server(ServerType.FILES, ServerState.Running) }
    @Test fun filerIgangMork() = shoot("filer-igang-mork", "h2300dp-night") { Server(ServerType.FILES, ServerState.Running) }
    @Test fun docker() = shoot("docker", "h1700dp") { ProgramsScreen(emptyList(), emptyMap(), insets, {}, {}, {}) }
    @Test fun recept() = shoot("recept", "h1100dp") {
        ProgramScreen(recipes[1].id, null, ProgramState.Off, PublicState.Off, addresses, insets, Modifier, {})
    }
    @Test fun hjalp() = shoot("hjalp", "h1900dp") { HelpScreen(insets) {} }

    /** Alla bilder bredvid varandra, i vila och mitt i rörelsen, på neutral och på tänd botten. */
    @Composable
    private fun ArtSheet() = Column(Modifier.fillMaxSize().padding(16.dp), Arrangement.spacedBy(8.dp)) {
        val all = ServerType.entries.map { it.info } + recipes.map { it.info } + listOf(
            Arts.parcel, Arts.containers, Arts.containerPhone, Arts.question, Arts.battery,
        ).map { ServerInfo("", "", it, programLit, programDeep, "", emptyList()) }
        all.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { info ->
                    listOf(0f, 0.3f, 0.6f).forEach { t ->
                        Box(Modifier.background(MaterialTheme.colorScheme.surfaceContainer).padding(8.dp)) { ArtView(info.art, artColors(info, false), 100.dp) { t } }
                    }
                    Box(Modifier.background(info.lit).padding(8.dp)) { ArtView(info.art, artColors(info, true), 100.dp) }
                }
            }
        }
    }

    @Test fun bilder() = shoot("bilder", "w1080dp-h1840dp-mdpi") { ArtSheet() }
    @Test fun bilderMork() = shoot("bilder-mork", "w1080dp-h1840dp-night-mdpi") { ArtSheet() }

    @Test fun lank() = shoot("lank", "h1300dp") {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(24.dp)) {
            listOf(PublicMethod.LOCALHOST_RUN to PublicState.Open("https://ab12cd34ef.lhr.life"), PublicMethod.ROUTER to PublicState.Connecting(),
                PublicMethod.OWN_SERVER to PublicState.Failed("Servern visar en ny nyckel.", "SHA256:abcdefghijklmnopqrstuvwxyz")).forEach { (method, state) ->
                PublicSection(PublicTarget(ServerType.FILES.info, true, method, state, "482913", null, PublicMethod.entries, { "http://$it:8080" }, ""), {}, {})
            }
        }
    }
    @Test fun rutor() = shoot("rutor", "h1500dp") {
        Column(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(24.dp), Arrangement.spacedBy(16.dp)) {
            ConfirmContent(accessNote(false, "482913"), PublicMethod.LOCALHOST_RUN, {}, {})
            ConfirmContent(accessNote(false, "482913"), PublicMethod.OWN_SERVER, {}, {})
        }
    }
    @Test fun platta() = shoot("platta", "w1000dp-h700dp-land-mdpi") { Home(some) }
    @Test fun plattaServer() = shoot("platta-server", "w1000dp-h900dp-land-mdpi") { Server(ServerType.FILES, ServerState.Running) }
    @Test fun liggande() = shoot("liggande", "w740dp-h360dp-land") { Home() }
    @Test fun guide() = shoot("guide", "h2300dp") { DockerGuide(insets, {}, {}) }
    @Test fun storText() {
        RuntimeEnvironment.setFontScale(1.5f)
        shoot("stor-text", "h1500dp") { Home(some) }
    }
    @Test fun storTextServer() {
        RuntimeEnvironment.setFontScale(1.5f)
        shoot("stor-text-server", "h1500dp") { Server(ServerType.WEBDAV, ServerState.Running) }
    }

    /** De mjuka formerna får inte göra koden oläslig. */
    @Test fun qrKodenGarAttLasa() {
        val address = "http://192.168.100.124:8080/#kod=K7mPq2XvR9sT"
        shoot("qr") { Box(Modifier.background(Color.White).padding(40.dp)) { QrCode(address, Modifier.width(220.dp)) } }
        val image = BitmapFactory.decodeFile("build/skarmbilder/qr.png")
        val pixels = IntArray(image.width * image.height).also { image.getPixels(it, 0, image.width, 0, 0, image.width, image.height) }
        val found = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(image.width, image.height, pixels))))
        assertEquals(address, found.text)
    }

    /** Färgen som flödar ut när en server startar, ruta för ruta. */
    @Test fun start() {
        val states = mutableStateOf(some)
        shoot("start-0", "h700dp") { Home(states.value) }
        states.value = some + (ServerType.CHAT to ServerState.Running)
        for (i in 1..4) {
            compose.mainClock.advanceTimeBy(130)
            save("start-$i")
        }
    }

    private fun installed(index: Int) = recipes[index].run { Program(id, name, image, id, innerPort, port, web, "482913") }
    private val nodeRed = installed(1)

    @Test fun dockerIgang() = shoot("docker-igang", "h1100dp") {
        ProgramsScreen(
            listOf(installed(0), nodeRed, installed(5), Program("egen", "Uptime Kuma", "louislam/uptime-kuma:1", port = 9010)),
            mapOf("terminal" to ProgramState.Running, "node-red" to ProgramState.Installing("Hämtar 61 av 125 MB", 0.49f), "redis" to ProgramState.Failed("Porten används redan.")),
            insets, {}, {}, {},
        )
    }
    @Test fun programHamtas() = shoot("program-hamtas", "h1000dp") {
        ProgramScreen("node-red", nodeRed, ProgramState.Installing("Hämtar 61 av 125 MB", 0.49f), PublicState.Off, addresses, insets, Modifier, {})
    }
    @Test fun programIgang() = shoot("program-igang", "h1900dp-night") {
        ProgramScreen("node-red", nodeRed, ProgramState.Running, PublicState.Off, addresses, insets, Modifier, {})
    }
    @Test fun fel() = shoot("fel", "h800dp") { Server(ServerType.CHAT, ServerState.Failed("Port 8084 används redan av en annan app. Välj en annan under Inställningar.")) }

    @Test fun andra() = shoot("andra", "h1300dp") {
        Column(Modifier.padding(24.dp), Arrangement.spacedBy(16.dp)) {
            EditContent("Välj kod", listOf(Field("Kod", "482913")), "Minst fyra tecken. En längre kod är säkrare.", { true }, "Spara", {}, {}, {})
            EditContent(
                "Egen server", listOf(Field("Adress", "exempel.se"), Field("SSH-port", "22", number = true), Field("Lösenord, eller tomt för nyckel", "hemligt", secret = true)),
                "För dig som har en server på internet.", { false }, "Anslut", {}, {}, {},
            )
        }
    }

    @Test fun delaTill() = shoot("dela-till", "h1500dp") {
        Column(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(24.dp), Arrangement.spacedBy(16.dp)) {
            ShareContent(Incoming(List(3) { android.net.Uri.parse("content://bilder/$it") }, null, true), null) {}
            ShareContent(Incoming(emptyList(), "https://exempel.se", false), ServerType.FILES) {}
            TimerContent(60) {}
        }
    }
    @Test fun kameraIgang() = shoot("kamera-igang", "h2300dp") { Server(ServerType.CAMERA, ServerState.Running, config = configs.getValue(ServerType.CAMERA).copy(motion = true, stopAfter = 60)) }
    @Test fun mediaIgang() = shoot("media-igang", "h2400dp-night") { Server(ServerType.MEDIA, ServerState.Running, config = configs.getValue(ServerType.MEDIA).copy(tv = true)) }

    @Test fun handelser() = shoot("handelser", "h500dp") {
        val now = 1_798_000_000_000
        Column(Modifier.padding(16.dp)) {
            Events(
                Activity(listOf(
                    LogLine(now, "192.168.1.31", "hämtade Semester/IMG_2041.jpg"), LogLine(now - 60_000, "192.168.1.31", "loggade in"),
                    LogLine(now - 400_000, "127.0.0.1", "öppnade sidan"), LogLine(now - 900_000, "192.168.1.7", "skrev fel kod"),
                )), ServerType.FILES.info.lit,
            )
        }
    }

    @Test fun ikoner() = shoot("ikoner", "h300dp") {
        Row(Modifier.background(Color(0xFF335577)).padding(16.dp), Arrangement.spacedBy(16.dp)) {
            listOf(96.dp, 48.dp, 24.dp).forEach { Icon(painterResource(R.drawable.ic_notification), null, Modifier.size(it), Color.White) }
            Icon(painterResource(R.drawable.ic_launcher_mono), null, Modifier.size(108.dp).background(Color(0xFF224466)), Color.White)
        }
    }
}
