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
    ServerType.WEBDAV to ServerInfo(
        "Nätverksenhet", "Telefonen som en disk i datorn", R.drawable.ic_webdav, Color(0xFFFFAE70), Color(0xFFA34A00),
        "Samma filer som i Fildelning, men som en vanlig mapp i datorn. Bygger på WebDAV, som finns inbyggt i macOS, Linux och många filappar.",
        listOf(
            SAME_WIFI,
            "På Mac: välj Gå och Anslut till server i Finder. På Linux: skriv dav i stället för http i filhanteraren. " +
                "Windows kräver en extra app, till exempel WinSCP eller RaiDrive.",
            "Användarnamnet är mobil och lösenordet är koden.",
        ),
    ),
    ServerType.SOUND to ServerInfo(
        "Ljudvakt", "Lyssna på rummet där telefonen är", R.drawable.ic_sound, Color(0xFFEDA9FF), Color(0xFF9128AD),
        "Hör ljudet från telefonens mikrofon i en webbläsare, till exempel som babyvakt. Ingenting spelas in. Berätta för dem som är i rummet.",
        listOf(SAME_WIFI, OPEN_ADDRESS, "Tryck på Lyssna."),
    ),
    ServerType.SCREEN to ServerInfo(
        "Skärmdelning", "Visa telefonens skärm för andra", R.drawable.ic_screen, Color(0xFF7CCBFF), Color(0xFF0C67A3),
        "Alla som ansluter ser det du ser, även notiser och det du skriver. Android frågar varje gång du startar.",
        listOf(SAME_WIFI, OPEN_ADDRESS),
    ),
    ServerType.NOTES to ServerInfo(
        "Anslagstavla", "Lappar och länkar till alla", R.drawable.ic_notes, Color(0xFFFFD968), Color(0xFF7D6200),
        "En gemensam tavla för hushållet. Praktiskt också för att flytta en text eller länk mellan telefonen och datorn.",
        listOf(SAME_WIFI, OPEN_ADDRESS, "Skriv en lapp. Alla ser den direkt."),
    ),
    ServerType.POLL to ServerInfo(
        "Omröstning", "Låt alla rösta från sin telefon", R.drawable.ic_poll, Color(0xFFFF9FCB), Color(0xFFB02468),
        "Ställ en fråga med egna svar. Resultatet syns direkt för den som har röstat. Varje webbläsare har en röst.",
        listOf("Skriv frågan under Innehåll.", SAME_WIFI, OPEN_ADDRESS),
    ),
    ServerType.STATUS to ServerInfo(
        "Telefonstatus", "Batteri, lagring och temperatur", R.drawable.ic_status, Color(0xFFA9E07A), Color(0xFF3C7A0A),
        "Håll koll på en telefon som sitter uppsatt någonstans. Värdena finns också som JSON för till exempel Home Assistant.",
        listOf(SAME_WIFI, OPEN_ADDRESS),
    ),
    ServerType.WEBHOOK to ServerInfo(
        "Webhook-mottagare", "Se vad andra tjänster skickar", R.drawable.ic_webhook, Color(0xFFB5C2FF), Color(0xFF3B50C4),
        "Tar emot alla sorters HTTP-anrop och visar rubriker och innehåll. Vem som helst kan skicka, men bara den som har koden kan läsa.",
        listOf("Skicka anrop till adressen följt av /hook.", "Öppna adressen i en webbläsare för att se dem.", "Välj Snabb länk om tjänsten finns på internet."),
    ),
    ServerType.MQTT to ServerInfo(
        "MQTT", "Meddelanden mellan smarta prylar", R.drawable.ic_mqtt, Color(0xFF6FE0CF), Color(0xFF00756A),
        "En MQTT 3.1.1-server för Home Assistant, ESPHome, Zigbee2MQTT och liknande. Sparade meddelanden glöms när servern stoppas.",
        listOf(SAME_WIFI, "Skriv in telefonens adress och port i programmet.", "Använd valfritt användarnamn och koden som lösenord."),
    ),
    ServerType.API to ServerInfo(
        "JSON-databas", "För dig som bygger egna program", R.drawable.ic_api, Color(0xFFCFE36A), Color(0xFF5E6E00),
        "Ett enkelt REST-API där dina program kan spara och hämta data. Öppna adressen för att se hur det fungerar och prova.",
        listOf(SAME_WIFI, "Öppna adressen i en webbläsare och följ exemplen.", "Skicka koden i rubriken Authorization."),
    ),
)

class ServerGroup(val name: String, val servers: List<ServerType>)

val serverGroups = listOf(
    ServerGroup("Filer och bilder", listOf(ServerType.FILES, ServerType.MEDIA, ServerType.WEBDAV, ServerType.FTP)),
    ServerGroup("Kamera, ljud och skärm", listOf(ServerType.CAMERA, ServerType.SOUND, ServerType.SCREEN)),
    ServerGroup("Tillsammans", listOf(ServerType.WEBSITE, ServerType.CHAT, ServerType.NOTES, ServerType.POLL)),
    ServerGroup("Smarta hem och egna program", listOf(ServerType.STATUS, ServerType.MQTT, ServerType.API, ServerType.WEBHOOK)),
)

val serverOrder = serverGroups.flatMap { it.servers }
