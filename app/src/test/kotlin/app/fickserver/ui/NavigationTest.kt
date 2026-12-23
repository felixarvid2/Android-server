package app.fickserver.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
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
}
