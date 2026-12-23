package app.fickserver.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import app.fickserver.app
import app.fickserver.engine.ServerType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Går in på en server och tillbaka i den riktiga appen, och sparar övergångarna ruta för ruta. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w360dp-h780dp-xhdpi")
class NavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun save(name: String) {
        val file = File("build/skarmbilder/$name.png").apply { parentFile!!.mkdirs() }
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun film(name: String) = repeat(5) {
        compose.mainClock.advanceTimeBy(if (it == 0) 48 else 64)
        save("$name-$it")
    }

    @Test fun inPaEnServerOchTillbaka() {
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(2000)
        compose.onNodeWithText("Fildelning").performClick()
        film("in")
        compose.mainClock.advanceTimeBy(2000)
        compose.onNodeWithText("Så ansluter du").assertExists()
        compose.onNodeWithContentDescription("Tillbaka").performClick()
        film("ut")
        compose.mainClock.advanceTimeBy(2000)
        compose.onNodeWithContentDescription("Starta Fildelning").assertExists()
    }

    @Test fun startarIgenDetSomTelefonenStangde() {
        compose.mainClock.autoAdvance = false
        val app = compose.activity.app
        app.settings.askedForNotifications = true
        app.settings.active = setOf(ServerType.CHAT)
        compose.mainClock.advanceTimeBy(3000)
        compose.onNodeWithText("Telefonen stängde appen").assertExists()
        assertEquals("Sägs bara en gång", emptySet<ServerType>(), app.settings.active)
        assertEquals(emptySet<ServerType>(), app.servers.active)
        compose.onNodeWithText("Starta igen").performClick()
        compose.mainClock.advanceTimeBy(3000)
        assertEquals(setOf(ServerType.CHAT), app.servers.active)
        compose.onNodeWithText("Telefonen stängde appen").assertDoesNotExist()
        app.servers.stop(ServerType.CHAT)
        // Den som själv stänger av ska inte få frågan.
        compose.mainClock.advanceTimeBy(5000)
        compose.onNodeWithText("Telefonen stängde appen").assertDoesNotExist()
    }

    @Test fun bytKod() {
        compose.onNodeWithText("Fildelning").performClick()
        compose.onNodeWithText("Kod").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextReplacement("nykod77")
        compose.onNodeWithText("Spara").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithText("nykod77", substring = true).assertExists()
    }

    @Test fun egenAvbildITvaSteg() {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Docker-program"))
        compose.onNodeWithText("Docker-program").performClick()
        compose.onNodeWithText("Lägg till en egen avbild").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("docker run -p 8080:80 nginx")
        compose.onNodeWithText("Fortsätt").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Port inuti avbilden").assertExists()
        compose.onNode(hasSetTextAction() and hasText("80")).assertExists()
        compose.onNodeWithText("Avbryt").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Hämta och starta").assertDoesNotExist()
    }

    /** En annan app delar en text hit. Den ska hamna i mappen, och servern ska starta och visas. */
    @Test fun delaTillAppen() {
        val folder = compose.activity.app.servers.ownFolder(ServerType.FILES)
        folder.deleteRecursively()
        compose.activity.app.incoming.value = Incoming.from(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Handla mjölk\nJa"))
        compose.waitForIdle()
        compose.onNodeWithText("Dela texten").assertExists()
        compose.onNodeWithText("Blir en textfil").performClick()
        compose.waitUntil(5_000) { File(folder, "Handla mjölk.txt").exists() }
        assertEquals("Handla mjölk\nJa", File(folder, "Handla mjölk.txt").readText())
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Så ansluter du").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun valjTimer() {
        compose.onNodeWithText("Fildelning").performClick()
        compose.onNodeWithText("Stäng av automatiskt").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Efter 1 timme").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Efter 1 timme").assertExists()
        assertEquals(60, compose.activity.app.settings.config(ServerType.FILES).stopAfter)
    }

    /** Notisen öppnar servern den handlar om, även när appen redan visar något annat. */
    @Test fun notisenOppnarRattServer() {
        compose.onNodeWithText("Hjälp").assertDoesNotExist()
        compose.activityRule.scenario.onActivity { it.app.show.value = ServerType.NOTES.id }
        compose.waitForIdle()
        compose.onNodeWithText("Så ansluter du").assertExists()
        assertEquals(null, compose.activity.app.show.value)
    }
}
