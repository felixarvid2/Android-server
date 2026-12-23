# Fickserver

En Android-app som gör telefonen till en server. Välj vad den ska göra, tryck på knappen och skanna QR-koden med den andra enheten.

<p>
  <img src="docs/hem.png" width="24%" alt="Startsidan med tre servrar igång och telefonen i fickan">
  <img src="docs/server.png" width="24%" alt="Fildelning igång med adress, kod och QR-kod">
  <img src="docs/internet.png" width="24%" alt="Vägen från telefonen till besökaren och vilka sträckor som är krypterade">
  <img src="docs/docker.png" width="24%" alt="Listan med Docker-program">
</p>

## Servrar

| | |
|---|---|
| **Filer och bilder** | Fildelning, Bilder och film, Nätverksenhet (WebDAV), FTP |
| **Kamera, ljud och skärm** | Kamera, Ljudvakt, Skärmdelning |
| **Tillsammans** | Webbplats, Chatt, Anslagstavla, Omröstning |
| **Smarta hem och egna program** | Telefonstatus, MQTT, JSON-databas, Webhook |
| **Avancerat** | Docker-program och en guide till riktig Docker |

Flera kan vara igång samtidigt. Det som kan visa något privat har en kod från början.

### Några saker som går att göra

- **Skicka stora filer utan att börja om.** Bryts nätet fortsätter uppladdningen i webbläsaren där den slutade. Hela mappar går att dra till fönstret.
- **Skicka en enda fil.** *Dela med en länk* på filsidan ger en adress som fungerar utan kod i en timme, en dag eller en vecka. Byts koden slutar länken att gälla.
- **Rätta en text på plats.** Med *Tillåt ändringar* går textfiler att ändra direkt i webbläsaren.
- **Ångra.** Det som tas bort på filsidan ligger i en papperskorg i två veckor. Nätverksenheten och FTP tar bort på riktigt, som vanligt.
- **Samla in filer.** Med *Bara inlämning* kan andra lämna filer men inte se vad som finns.
- **Visa bilder på tv:n.** Slå på *Visa på tv*, så hittar tv-apparater med DLNA telefonen själva.
- **Vakta ett rum.** Kamerans rörelsevakt sparar en bild när något rör sig.
- **Få veta när något händer.** *Säg till när något händer* ger en notis när någon ansluter, lämnar en fil eller rör sig framför kameran.
- **Hitta och styr telefonen.** Med *Fjärrkontroll* i Telefonstatus går det att ringa telefonen även när den är tyst, tända ficklampan och få en text uppläst. Samma sak går att anropa från Home Assistant.
- **Dela från andra appar.** Välj Fickserver i Androids delningsruta, så startar servern med filen. En text eller länk kan också hamna på Anslagstavlan.
- **Lägg upp en hel webbplats.** Ladda upp den som en zip-fil.
- **Starta igen.** Stänger telefonen appen för att spara batteri säger startsidan vad som stängdes av, och ett tryck startar det igen.
- **Stäng av i tid.** Varje server kan stänga av sig själv efter en stund, och en snabbknapp i telefonens panel startar och stoppar utan att appen öppnas.

## Nå telefonen från internet

Varje server har fem sätt att välja mellan, och en knapp som kopplar bort den igen.

| Sätt | Passar när | Tänk på |
|---|---|---|
| Snabb länk (localhost.run) | Du vill ha en adress direkt, även på mobilnätet | Tjänsten kan se trafiken, och adressen byts ibland |
| Reservlänk (Serveo) | Den snabba länken krånglar | Kopplas ner var tionde minut och visar en varningssida först |
| Öppna i routern (UPnP) | Du är på eget wifi med egen publik adress | Trafiken är inte krypterad |
| Egen server (SSH) | Du har en server på internet | Kräver `GatewayPorts yes` i `sshd_config` |
| Privat med Tailscale | Bara dina egna enheter ska nå telefonen | Tailscale-appen måste finnas på båda sidor |

De två länktjänsterna skickar bara vidare webbtrafik. MQTT går genom routern eller en egen server, och FTP bara genom Tailscale.
När en server öppnas mot internet byts en kort kod mot en lång. Webbplatser och omröstningar kan vara helt öppna.

## Docker-program

Appen hämtar avbilder från Docker Hub och andra register och kör dem med [PRoot](https://proot-me.github.io/). Telefonen behöver inte vara rotad.

- **Färdiga program:** Linux-terminal, Node-RED, Gitea, Memos, ntfy, Redis och SSH. Varje program har en sida som förklarar vad man kan göra med det.
- **Egna avbilder:** skriv ett namn, eller klistra in ett `docker run`-kommando från en guide.
- **Uppdatera:** avbilden byts ut, och program som sparar i en volym behåller sina data.

Det här är inte Docker. Ett program är **inte instängt**, utan kommer åt allt som appen kommer åt. Kör bara avbilder du litar på.
Compose, egna nätverk och åtkomst till enheter fungerar inte. Sidan Riktig Docker i appen visar om telefonen klarar det på riktigt.

## Installera

Hämta `Fickserver` från den senaste körningen under fliken Actions, eller APK-filen från en utgåva. Öppna filen på telefonen och tillåt installation från okänd källa. Appen kräver Android 8 eller senare och finns bara på svenska.

En del telefoner stänger appar i bakgrunden. Under Hjälp i appen finns en genväg som stänger av batterisparläget.

## Bygga själv

Kräver JDK 21 och Android SDK med plattform 37.2.

```sh
./gradlew testDebugUnitTest lintRelease assembleRelease
```

APK-filen hamnar i `app/build/outputs/apk/release/`. Testet mot Docker Hub körs bara när `FICKSERVER_ONLINE=1` är satt.

Testerna ritar också alla skärmar till `app/build/skarmbilder/`, så att en ändring syns utan telefon. Bilderna i `ui/Art.kt` används både i appen och på webbsidorna. Har du ändrat en bild skriver du ut den på nytt till webbsidorna:

```sh
SKRIV_BILDER=1 ./gradlew :app:testDebugUnitTest --tests '*WebArtTest*'
```

Hastigheten mäts med riktiga servrar och skrivs till `app/build/hastighet.txt`:

```sh
MATNING=1 ./gradlew :app:testDebugUnitTest --tests '*SpeedTest*'
```

| Mapp | Innehåll |
|---|---|
| `engine` | Servrarna, i ren Kotlin utan Android så att de går att testa med riktiga anslutningar |
| `net` | SSH-tunnlar och portöppning i routern |
| `programs` | Hämtning och uppackning av avbilder, kodlåset och starten med PRoot |
| `service` | Förgrundstjänsten, kamera, mikrofon, skärm och allt annat som rör Android |
| `ui` | Gränssnittet i Compose |

### Signering

`app/sideload.keystore` är en öppen testnyckel med lösenordet `android`. Den ligger i arkivet för att en ny version ska gå att installera över en gammal. Alla kan signera med den, så byt nyckel innan appen sprids till andra.

### Google Play

Google Play begränsar appar som hämtar körbar kod. Räkna med att Docker-programmen kan behöva tas bort ur en version som ska dit.

## Säkerhet

- Trafiken på det egna nätverket är okrypterad `http`, precis som hos de flesta prylar i hemmet. Använd Tailscale eller en länk om andra kan lyssna.
- *Visa på tv* släpper in enheter på det egna nätverket utan kod, men bara till bilder, film och ljud. Det pausas när servern nås från internet.
- Fem felaktiga koder ger en minuts paus. För alla som kommer via en internetlänk finns också ett gemensamt tak på hundra.
- Utan kod svarar en server bara på telefonens egna adresser, så att en främmande webbsida inte kan låtsas vara den.
- IPv6-adresser utanför det egna nätverket nekas, för annars kan en telefon med publik IPv6-adress vara nåbar från hela internet.
- Nycklarna till länktjänsterna är inbyggda i appen, så en falsk server avvisas. Nyckeln till en egen server godkänner du första gången.

## Licenser

Se [licenses](licenses/README.md). PRoot är fri programvara under GPL 2.0.
