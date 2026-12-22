package app.fickserver.ui

import androidx.annotation.DrawableRes
import androidx.compose.ui.graphics.Color
import app.fickserver.R
import app.fickserver.engine.ServerType

/** Hur en server presenteras i appen. */
class ServerInfo(
    val name: String,
    val summary: String,
    @param:DrawableRes val icon: Int,
    /** Färgen när servern är igång, alltid med mörk text ovanpå. */
    val lit: Color,
    /** Mörkare variant för ikonen när servern är av i ljust läge. */
    val deep: Color,
    val about: String,
    val steps: List<String>,
)

private const val SAME_WIFI = "Anslut den andra enheten till samma wifi som telefonen."
private const val OPEN_ADDRESS = "Skanna QR-koden, eller skriv adressen i en webbläsare."

val ServerType.info: ServerInfo get() = infos.getValue(this)

private val infos = mapOf(
    ServerType.FILES to ServerInfo(
        "Fildelning", "Flytta filer mellan telefon och dator", R.drawable.ic_files, Color(0xFFFFBD45), Color(0xFF9A6200),
        "Hämta och lämna filer från vilken webbläsare som helst. Inget behöver installeras på datorn.",
        listOf(SAME_WIFI, OPEN_ADDRESS, "Dra filer till fönstret för att skicka dem till telefonen."),
    ),
    ServerType.MEDIA to ServerInfo(
        "Bilder och film", "Visa på tv:n eller en större skärm", R.drawable.ic_media, Color(0xFFFF9A86), Color(0xFFB23A22),
        "Ett galleri med bilder, film och musik från en mapp i telefonen. Välj mappen DCIM för att visa kamerans bilder.",
        listOf(SAME_WIFI, OPEN_ADDRESS, "Tryck på en bild för att visa den i helskärm."),
    ),
    ServerType.CAMERA to ServerInfo(
        "Kamera", "Se livebild från telefonen", R.drawable.ic_camera, Color(0xFF63DBA0), Color(0xFF0D7A4B),
        "Gör en gammal telefon till övervakningskamera eller babyvakt. Bara bild, inget ljud, och ingenting spelas in.",
        listOf(SAME_WIFI, "Ställ telefonen på plats och låt den sitta i laddaren.", OPEN_ADDRESS),
    ),
    ServerType.WEBSITE to ServerInfo(
        "Webbplats", "Visa en egen sida på nätverket", R.drawable.ic_web, Color(0xFF86B6FF), Color(0xFF1F5FC4),
        "Skriv en enkel sida direkt i appen, eller lägg till egna HTML-filer. En fil som heter index.html blir startsida.",
        listOf(SAME_WIFI, OPEN_ADDRESS),
    ),
    ServerType.CHAT to ServerInfo(
        "Chatt", "Ett chattrum utan konton", R.drawable.ic_chat, Color(0xFFBEA6FF), Color(0xFF6A3FD1),
        "Alla på samma nätverk kan skriva till varandra i webbläsaren, även utan internet. Allt glöms när servern stoppas.",
        listOf(SAME_WIFI, OPEN_ADDRESS, "Skriv ett namn och börja chatta."),
    ),
    ServerType.FTP to ServerInfo(
        "FTP", "För filhanterare och program", R.drawable.ic_ftp, Color(0xFF62D6E4), Color(0xFF0B7482),
        "Samma filer som i Fildelning, men för program som FileZilla, skannrar och övervakningskameror som kan spara via FTP.",
        listOf(
            SAME_WIFI,
            "Skriv adressen i ett FTP-program, eller i adressfältet i Utforskaren i Windows.",
            "Användarnamnet är mobil och lösenordet är koden.",
        ),
    ),
    ServerType.API to ServerInfo(
        "JSON-databas", "För dig som bygger egna program", R.drawable.ic_api, Color(0xFFCFE36A), Color(0xFF5E6E00),
        "Ett enkelt REST-API där dina program kan spara och hämta data. Öppna adressen för att se hur det fungerar och prova.",
        listOf(SAME_WIFI, "Öppna adressen i en webbläsare och följ exemplen.", "Skicka koden i rubriken Authorization."),
    ),
)

/** Ordningen i appen, de enklaste först. */
val serverOrder = infos.keys.toList()
