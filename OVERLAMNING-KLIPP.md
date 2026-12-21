# Klipp för Android · överlämning till Claude Code

21 december 2026 · Från test527 till 0.23.0-alpha.17-test574 · Intern testning

## Börja här

1. **Bevara arbetskopiorna.** Merparten av arbetet finns lokalt, inklusive nya filer utanför Git-index. En ny klon av dev-0.23 saknar ändringarna. Se Git-kontrollen nedan innan du synkar något.
2. **Verifiera dubbeltryck till helskärm på Vivo V2562.** Senaste byggda APK är test574. Senast bekräftade installation på Vivo är test573. Storleksfelet dokumenterades där. Ett kort svart blink vid rotation finns även på emulatorn och behöver utredas separat.
3. **Läs RAPPORT-573.md och TESTER-573.md i arbetsmappen** för den senaste breda granskningen. Den här överlämningen täcker även test574. Läs PLAN-UPPSPELNING-568.md för resonemanget bakom motorn och RAPPORT-572.md för ljud.
4. **Behåll fungerande beteenden.** Användaren vill ha SDR i visaren, möjlighet till HDR vid export, rätt ruta vid varje klippgräns, stabilt ljud och flyt även med Film och flera lager. Behåll Material 3 Expressive. Visa mockup före visuella omarbetningar. Kontrollera prestanda med optimerad release.

Det här är en sammanställning av ändringar, mätningar och kvarstående arbete. Testnummer avser lokala byggen. Rapportserien är delvis kumulativ. Bilagan visar alla ändrade och nya Git-sökvägar vid överlämningen. Historiken räcker inte för att tillskriva varje enskild rad en viss agent.

## Var allt finns

Kör i Bash på den här Macen. Variablerna används i resten av dokumentet.

```bash
W="$HOME/Documents/Codex/2026-12-19-jag-har-precis-h-llit-p"
K="$W/klipp"
AS="$HOME/AndroidStudioProjects/Klipp-0.16.1"
APK="$W/Klipp-0.23.0-alpha.17-test574.apk"
PKG=se.gendut.klipp.gputest.real532
```

| Plats | Innehåll |
|---|---|
| W | Arbetsmapp för rapporter, mätdata, skärminspelningar, byggskript, kontrollsummor och numrerade APK-filer |
| K | Källträdet som användes för test574 |
| AS | Användarens Android Studio-projekt. Mappnamnet är äldre än appversionen |
| K/app/src/main/java/se/gendut/klipp | Kotlin, Compose, projekt, tidslinje och engine |
| K/app/src/test och K/app/src/androidTest | JVM-tester respektive instrumenterade Android-tester med testsignaler |
| K/third_party/media3-* | Lokalt ändrad Media3. Här finns bland annat färgbehandling, tidsstämplar och ljudkod. Granska lokala ändringar före uppgradering av Media3 |
| K/docs och K/tools | HDR-dokumentation, kontrollskript och releaseverktyg |
| W/audit545 till audit557, W/hdr561/op* | Underlag per arbetsomgång. Patchar kan vara deländringar mot föregående bygge och ska inte appliceras på nytt på senaste koden |

Kopior av dokumentet finns i W, K och AS. Rapportnamn nedan utgår från W om inget annat anges. Underlaget ligger lokalt. En kopia av enbart Git-projektet innehåller inte alla rapporter, filmer och testdata.

### Git och de tre Rust-filerna

Båda projekten stod på dev-0.23, HEAD `fcb5c450` (TimeMap test527). Före dokumentationen hade K 150 ändrade spårade filer, 5 512 tillagda och 1 293 borttagna rader samt 30 nya ospårade filer. Även staged ändringar ingår i jämförelsen mot HEAD. De nya filerna omfattar produktionskod, tester, shaderrelaterad kod, testfilmer och resurser. En vanlig git diff tar inte med allt.

**Enda skillnaderna i de jämförda sökvägarna** var `rust/src/lib.rs`, `rust/src/offline.rs` och `rust/src/render.rs`. AS har egna ändringar där. Ursprung och avsikt är inte fastställda. Övriga 180 sökvägar matchade byte för byte. Jämförelsen omfattade ändrade och ospårade filer, inte ignorerade byggprodukter. Rust-resultaten nedan gäller K. Det är inte verifierat vilka lokala Rust-ändringar som finns i APK:ns native-bibliotek.

```bash
for tree in "$K" "$AS"; do
  git -C "$tree" status --short --branch
  git -C "$tree" rev-parse --short HEAD
  git -C "$tree" diff --stat HEAD -- rust/src
  git -C "$tree" ls-files --others --exclude-standard
done
for file in lib.rs offline.rs render.rs; do
  git diff --no-index "$K/rust/src/$file" "$AS/rust/src/$file"
done
```

Differens ger returkod 1 i sista kommandot. Ta en lokal säkerhetskopia inklusive nya filer före sammanslagning. Undvik reset, clean och överskrivning av hela projektet. Kontrollera vilken native-byggväg som faktiskt paketeras före nästa Rust-release. Ingen push eller Play-publicering ingår i överlämningen.

## Senaste bygge och installation

| Uppgift | Status vid överlämningen |
|---|---|
| APK | Klipp-0.23.0-alpha.17-test574.apk, versionCode 153, optimerad R8-release, ej debuggable, signerad med testnyckel som test573 |
| Paket | se.gendut.klipp.gputest.real532. Ordinarie se.gendut.klipp har separata appdata |
| SHA-256 | `876706173852d8fc2787c3cfbe4096ad0ff9d4cdb255dcf5e298275bef40aa61` |
| Drive | Kopian i den lokala synkade Drive-mappen jämfördes byte för byte. Molnsynk saknar separat bekräftelse |
| Vivo V2562 | test573 installerad vid senaste bekräftelsen. ADB försvann före test574 |
| OnePlus CPH2581 | Senast bekräftat i real532 var test564. Senare enhetsprov använde även isolerat testpaket. Kontrollera på nytt |
| Emulator | API 32, test574 provad i tillfällig session. Sessionen avslutad |

Använd den numrerade APK:n. Äldre release.apk i arbetsmappen kan förväxlas med senaste bygget. Kontrollera modell, paket och version vid varje ny anslutning. Trådlös ADB kan byta port. Välj serienummer från aktuell lista.

```bash
(cd "$W" && shasum -c Klipp-574.sha256)
adb devices -l
# Sätt SERIAL till den valda telefonens aktuella ADB-id.
adb -s "${SERIAL:?Välj telefon}" shell getprop ro.product.model
adb -s "$SERIAL" shell dumpsys package "$PKG" | grep -E 'versionName|versionCode'
# Vid beställd installation på verifierad enhet med kompatibel version
adb -s "$SERIAL" install -r "$APK"
```

Bevara användarens projekt och båda riktiga appinstallationerna. Vid signaturproblem eller nyare installerad version, utred paket och certifikat före fortsatt installation. Använd separata testpaket för destruktiva prov. Äldre skript kan innehålla hårdkodade paket, koordinater och kommandon för rensning av testdata.

## Test574 i detalj · helskärm

På Vivo visade dubbeltryck på liggande film i stående redigerare först en för liten bild uppe till vänster. På skärmen 1260 × 2772 motsvarade bilden cirka två tredjedelar av rätt bredd och höjd under omkring 350 ms. Spara gärna referensen från 573 innan uppdatering.

- I `App.kt` skickar FullViewer nu fullscreen = true till ProgramStack i `RealMode.kt`. monitorBufferSize väljer full programBufferSize redan under första mätningen i stående läge. Tidigare kunde visaren ärva redigerarens lilla renderingsyta medan skärmen roterade.
- Ordinarie redigerare fortsätter anpassa bufferten till synlig yta för att hålla nere GPU-kostnaden. Zoom hade redan full buffert. Källvisarens FitPlayerSurface är en separat väg. Ingen ändring av HDR-kurvan i 574.
- `ProgramBufferTest.kt` täcker 1080p, 4K, orientering och vanlig redigerarstorlek. 36 riktade JVM-prov passerade inom ProgramBufferTest, MonitorZoomTest, LandscapeTest, ImportFrameTest, LayerSyncTest och LivePreviewProject. Den breda sviten nedan gäller 573.
- API 32 med syntetiska färgbalkar, 1920 × 1080, 25 fps, sju sekunder. Helskärm, cirka två sekunders uppspelning och retur gav korrekt slutläge. Hörnfelet syntes inte där. Den avgörande kontrollen är samma Vivo som visade felet.
- **Kvar** är ett kort svart blink efter rotation vid första bildrutan i både 573 och 574 på emulatorn. Även retur kan tillfälligt bli tom. Skilj på fel skala, tom yta vid rotation och svart bild under kontinuerlig uppspelning.

Under `W/hdr561/op574` ligger files, changes.patch, target.log, release-check.log, a.mp4, c.png, enter573.mp4, enter574.mp4, finalfull.png, settled.png samt analysverktygen frames.py och bars.py. Kontrollera koordinater i record, emcheck och rounds före återanvändning.

**Försök som inte ingår i test574.** dbuild hoppade över redrawOnResize och gav svart 3/3 vid början men 0/3 vid slutet. db2 använde playback.redraw i stället för onSurfaceAttached och lämnade en svart fas under övergången. db3 och try.py höll kvar LivePreview via framesShown och fördröjde omladdning. Svart återkom 3/3. Testa härnäst att logga ytskapande, faktisk buffertstorlek, första presenterade bild per yta och tidpunkt för överlämning mellan vyerna. Undvik generell väntetid eller fullstor buffert i hela redigeraren.

## Arbetet från test527

### TimeMap, HDR och Film · 527–544

- Utgångsläget var test527 med hantering av ogiltiga försök, beslut per plan och generationer vid flush. Uppföljningen gällde flush för hela kompositionen. Den experimentella TimeMap-vägen var avstängd som standard. Se RAPPORT-efter-527.md.
- HDR-arbetet separerade SDR-förhandsvisning från HDR-export. HLG och PQ behöver korrekt signalidentifiering, färgrymd och nivåer genom avkodning, proxy, effekter, visning och export. Kontrollera faktisk utfil och återimport, särskilt vid Dolby Vision där stödet beror på enhet och kodare.
- Film, HSL och LUT granskades för klippning och platta högdagrar. Arbetet omfattade utökat signalomfång, referensvitt, skuggor och mellantoner, SDR-material i HDR-projekt samt jämförelse av likadana scener i SDR och HDR. Titlar och undertexter ska behålla referensvitt. En SDR-skärmbild är otillräcklig för att bedöma exporterade nits.
- Granska `engine/HlgRoute.kt`, `HlgMatch.kt`, `HdrOutputCheck.kt`, Film-koden och Media3-effekterna inklusive KlippVideoColor.java. Håll isär exponeringsmatchning mellan klipp och Film-behandling vid HDR-export. Kontrollera villkoren för matchning, manuell gradering, sista aktiva nod och OpenDRT i aktuell kod. Äldre skärmbilder visar beta-reglage som ändrats under arbetet.
- Vivo Log i APV kan vara märkt BT.709. Användaren valde uttryckligen vivo Log som ingång i Film. Bevara det valet. Undvik tillverkarspecifika ljusfaktorer. Jämför samma scen, hudtoner, natt, mättade färger och starka ljuskällor med Film på och av. Mät både mellanregister och hur mycket teckning som finns kvar i högdagrar.
- Testunderlag finns i K/docs/hdr-curve.md, hdr-grades.md, hdr-signal.md, K/tools/hdr_* och Android-testerna HdrPreviewTest, HdrRoundTripTest, HdrFilmPairTest, FilmWhiteTest, HlgMonitorTest och SdrVideoTest. Se även W/HDR-rapport.md, HDR-kurva.md, HDR-530.md, HDR-531.md, HDR-532.html och real532/Kallor.md.

### Appgranskning och redigering · 545–550

- Återanvändning av tidslinjens grupper, gränser och spårindex. Test med 500 klipp verifierade återanvändning och uppdatering efter redigering. Säker radering med bevarade säkerhetskopior vid fel. Färggalleriet laddar mindre bilder vid behov och kopplar sparad bild till rätt inställningar. Skadat index skyddas.
- Förkontroll och ljudmix knöts till rätt exportjobb. Städning vid tidigt fel och säkrare återställningsdata. Atomiskt underlag för SRT och mindre filarbete på huvudtråden.
- Medieimportens visare anpassades så att stående material visas i rätt format utan beskärning till 16:9. Kontrollera även rotationsmetadata, liggande källor och återgång från helskärm.
- Tydliga In/Out-knappar vid insättning. Paneler anpassades efter behovet att se visare och tidslinje. Befintliga rörelser behölls. Ett draghandtag, standardstorlekar för stående och liggande och projektvis sparad manuell storlek. Kontrollera rotation, ominläsning och projektbyte.
- En gemensam tidslinje i röstinspelning, titlar, undertexter och ljudeffekter. Behåll spårval, placering och snapping. Se Placement.kt, PlacementTest, PreviewSizeTest och ImportFrameTest.
- Underlag i APPGRANSKNING-545.md till APPGRANSKNING-547.md, Klipp-granskning.md, Klipp-panellagen.md, BYGGLISTA.md och audit548–550. Mockuper och förslag i planeringsfilerna innebär inte att allt byggts.

### Klippgränser, lager och uppspelning · 551–568

**Regel som användaren uttryckligen valt** är att nästa synliga bild vinner precis på en skarv. Klippens intervall är [start, slut). Visa sista rutan från föregående klipp bara vid paus exakt på slutgränsen när det saknas efterföljande bild där. Låt aldrig den hjälpregeln fylla ut ett verkligt gap under uppspelning eller export.

| Fall att upprepa | Förväntad bild |
|---|---|
| Två klipp på V1, exakt skarv | Första rutan till höger |
| V2 slutar medan V1 fortsätter | Rätt aktuell ruta på V1 |
| V2 börjar vid skarven | Rätt översta synliga lager med eventuell komposition |
| Paus exakt på slutet följt av tomrum | Klippets sista ruta |
| Spela vidare in i verklig lucka | Tom bild enligt projektet, ingen fryst föregående ruta |
| Avsiktlig övergång, transparens eller Picture med keyframes | Korrekt blandning och position genom hela övergången |

- Ursprungligt användarfall vid 30 fps och 00:00:11:09. Flytt av vänstra klippet till V2 kunde ge permanent svart. Testa både drag med magnet, hoppknappar, en ruta bakåt/framåt, inspelningsvyn och uppspelning över gränsen. Kontrollera tidsavrundning även vid 29,97 fps.
- I 551–557 bearbetades snapping, val av ruta, paus på slutbild och skillnaden mellan paus och spelande. En tidig korrigering gav stopp vid uppspelning. Se respektive audit-katalog och RAPPORT-559.md. Utgå från nuvarande samlade kod.
- 561 jämfördes mot alpha 16. APV och byte mellan V1/V2 ingick. HDR-kontrollerna visade ingen påvisad ändring. Alla numrerade rutor fanns i de kontrollerade exporterna samtidigt som Vivo tappade visade rutor när V2 slutade. Det krävs separata mätningar av export och skärm.
- 562 minskade redigerarens renderingsyta efter synligt behov. 563 behandlade blink vid Picture och animerad Scale. 564 arbetade med säker bedömning av täckta lager och schemaläggning vid 48 fps. 565–568 omfattade Film i paus, förlust av rutor vid export, uppspelning och start från återställt projekt.
- Läs JAMFORELSE-ALPHA16-561.md, RAPPORT-561-HDR.md, RAPPORT-561.md till RAPPORT-568.md samt PLAN-UPPSPELNING-568.md. Jämför varje mätning med rätt bygge. Delar av senare rapporter återger äldre prov.

### Gemensam granskning med Claude Code · 569–572

- **569** samordnade startvillkor, READY/BUFFERING och återhämtning efter verkligt förfluten tid. En gemensam omstart begränsar konkurrerande återförsök. Se BufferingWatchTest.
- **570** hanterade lagerfel efter ändringar i färgkorrigering. **571** behandlade snabb sökning till V2 med tom V1. Kontrollera att ny sökning, paus och första synliga ruta hör till samma projektläge.
- **572** rättade historiken i MixFeeder efter paus. A1 visade fem av fem testpulser efter korrigering, tidigare tre. AudioStreams omprövar tillfälliga FAILED-fall vid återförsök.
- Tidigare synkprov med 44,1 och 48 kHz AAC omfattade 240 markörpar i tio exporter, inklusive 72 sekunder vid 29,97 fps. Uppmätt avvikelse låg inom en bildruta utan påvisad växande drift. 573 följde upp med 48 par i fyra SDR-exporter på OnePlus. Fysisk läppsynk och Bluetooth kräver extern mätning. Inför ingen generell ljudförskjutning utifrån en isolerad telefon.
- Se RAPPORT-569.md till RAPPORT-572.md och motsvarande mappar under hdr561. Claude Code och Codex granskade separat och jämförde fynd före ändringar. Kontrollera vad som faktiskt levererats mot patchar och tester.

### Projekt, export och robusthet · 573

- ProjectController.recoverAfterOpenFailure öppnar ett säkert nytt projekt-id vid fel och bevarar originalet. McrawStore och McrawImport fick synkroniserad, atomisk indexhantering, bevarande av skadat index som .broken och skydd för redan sparade platshållare när behörighet saknas.
- Timeline.kt och Filmstrip uppdaterar tidigare kvarhängande klippintervall efter slip, hastighetsändring och frysbild. Kontrollera miniatyrerna mot verklig källa efter ångra/gör om.
- ExportPublish, ExportPlace, ExportService, ExportJobs, Playback och ProjectsScreen hanterar fler fel vid kopiering och verifiering. Vid mappfel kan renderingen räddas till Movies/Klipp. Om även det misslyckas kan den sparas privat och sparas om från projektvyn. Avbruten export ska inte utlösa räddning. Molnanrop har flyttats från huvudtråden.
- Användaren får information när ljudet bearbetats i realtid efter misslyckad förrendering. SRT jämför innehåll genom återläsning när leverantören tillåter det. Röstinspelning städar reserverad fil vid fel. Film återanvänder GL-buffertar. Mätningen gav ingen säker hastighetsvinst.
- Se RAPPORT-573.md, TESTER-573.md och hdr561/op573 med ändringar, återställningsprov och mätningar. Inventeringen beskriver omfattning och testnamn. Den bevisar inte att varje funktion testats manuellt.

## Testresultat och risker inför Google Play

| Område | Senaste breda belägg från test573 |
|---|---|
| JVM | 2 564 godkända i 397 klasser, fyra överhoppade för externa referenser till BeatNet, Film CPU, taljustering och DJI |
| Rust i K | 82 godkända, sex ignorerade |
| Resurser | 2 719 svenska och engelska text- och pluralposter per språk |
| OnePlus | 52 prov i första omgången efter omkörning med AAC-testfil, därefter riktade uppföljningar. Tio hopp över skarv utan registrerat stopp |
| Vivo | 34 godkända före avbrott i trådlös ADB. Typsnittstestet för Abril Fatface ändrades från bredd till renderade pixlar och passerade på OnePlus. Kör om på Vivo |
| Grafik | Isolerat Film-prov på OnePlus vid 1080p tog 17,83 respektive 17,75 ms. 720p tog 9,86 respektive 9,77 ms. Vid 60 fps finns 16,67 ms per ruta för hela kedjan |
| Lint | Första fulla körningen gav 0 fel, 296 varningar, 58 tips. En senare full körning fick internt fel under pågående ändringar. Kör om på stabilt träd. Releasekontrollen lintVital har smalare täckning |

**Prioriterad fortsättning**

1. Filma test573 och test574 på Vivo med samma projekt och position. Upprepa dubbeltryck vid första rutan, mitt i och vid slutet, både pausat och spelande, åt båda håll. Kontrollera skala från första synliga ruta, antal tomma rutor, ljud, återgång till samma position och fungerande nästa Play. Prova även stående video, 4K, zoom och rotation.
2. Slutför avbrutna Vivo-prov och kör riktig bakgrundsexport med förgrundstjänsten, skärmlås och återgång. Ett isolerat motorprov utan normal appvy stannade på Vivo. Kontrollera om det går att återskapa i användarflödet.
3. Mät långa varma körningar på flera GPU-klasser. Kombinera V1/V2 i båda riktningar, Picture-keyframes, Film, manuell färg, SDR/HLG/PQ/Log, proxy/original, 24–60 fps och ljud. Jämför numrerade källrutor, presenterade rutor och avkodad export. Rapportera luckor, upprepningar, längsta stopp och ljuddrift separat. Sänk inte kvaliteten automatiskt utifrån en enskild mätning.
4. Prova full lagring, indragen åtkomst, trasig mapp, molnleverantör som vägrar radera, processdöd under räddning och omstart. Halvfärdiga dokument och förlorade besked är kvarstående risker. Kontrollera att original och återställningsfil finns kvar.
5. Före Play-beslut behövs full stabil Lint, tillgänglighet inklusive TalkBack, verifiering av integritet, behörigheter, licenser, mål-API, produktionssignering, AAB och levererade native-bibliotek. Se även APPGRANSKNING-546.md. Test574 är en intern kandidat. Full täckning och felfri uppspelning på alla telefoner är inte belagda.

## Bygg och verifiera från rätt träd

Kommandona förutsätter den lokala Mac-miljön och testmedierna i W. env byter katalog till K. Kontrollera lokala sökvägar om arbetsmappen har flyttats.

```bash
(
  set -e
  cd "$W/hdr561"
  source ./env
  bash "$D/gradle" :app:testDebugUnitTest
  python3 tools/release/test_counts.py app/build/test-results/testDebugUnitTest
  (cd rust && KLIPP_TEST_MEDIA="$ROOT/audit545/rustmedia" "$HOME/.cargo/bin/cargo" test --release)
)
```

- Granska hdr561/gradle för offline-läge, antal arbetare och testmedia, inklusive audit546/prores. Kör hela sviten igen efter att de tre Rust-filerna har bedömts.
- Byggreceptet finns i hdr561/op574/make.sh, compatible.gradle, release och units. Läs dem först. Skapa en separat byggmapp och uppdatera versionsnummer, tidigare referens, sökvägar och artefaktnamn. Befintligt release-skript kan skriva över test574. Om inget nyare tagits fram är test575 och versionCode 154 nästa förslag.
- Intern release använde `-Pklipp.debugSigned=true`, `-I …/compatible.gradle` och `:app:assembleRelease`. Init-skriptet lägger på .gputest.real532 och -test574. Kontrollera slutproduktens paket, version, certifikat mot föregående APK, R8-mappning, basprofil, 16 KiB-justering och API-kontroll. Spara SHA-256 och testloggar tillsammans med numrerad APK.
- Granska alltid filurval i sync före överföring till AS. Vid beställd Drive-leverans används den lokala synkade mappen. Jämför kopian med cmp och skilj på lokal kopia och bekräftad molnsynk.

## Bilaga · filförteckning vid överlämningen

Sökvägar relativt respektive Git-rot före tillägg av överlämningsfilerna. Listan omfattar även filer som Git ännu inte spårar. Den beskriver arbetskopiorna vid test574 och uppdateras inte automatiskt.

### Nya ospårade filer i båda projekten (30)

```text
app/src/androidTest/assets/signals/sdr-ramp.mp4
app/src/androidTest/assets/signals/white.mp4
app/src/androidTest/java/se/gendut/klipp/FilmPreparationTest.kt
app/src/androidTest/java/se/gendut/klipp/FilmWhiteTest.kt
app/src/androidTest/java/se/gendut/klipp/HdrFilmPairTest.kt
app/src/androidTest/java/se/gendut/klipp/HdrPreviewTest.kt
app/src/androidTest/java/se/gendut/klipp/HdrRoundTripTest.kt
app/src/androidTest/java/se/gendut/klipp/HlgMonitorTest.kt
app/src/androidTest/java/se/gendut/klipp/SdrVideoTest.kt
app/src/main/java/se/gendut/klipp/Placement.kt
app/src/main/java/se/gendut/klipp/engine/HdrOutputCheck.kt
app/src/main/java/se/gendut/klipp/engine/HlgMatch.kt
app/src/main/res/values-sv/strings_placement.xml
app/src/main/res/values/strings_placement.xml
app/src/test/java/androidx/media3/transformer/KlippAacTest.java
app/src/test/java/se/gendut/klipp/HdrCurveTest.kt
app/src/test/java/se/gendut/klipp/HdrOutputCheckTest.kt
app/src/test/java/se/gendut/klipp/HlgMatchTest.kt
app/src/test/java/se/gendut/klipp/ImportFrameTest.kt
app/src/test/java/se/gendut/klipp/PlacementTest.kt
app/src/test/java/se/gendut/klipp/PointLightTest.kt
app/src/test/java/se/gendut/klipp/PreviewSizeTest.kt
app/src/test/java/se/gendut/klipp/TimelineIndexTest.kt
app/src/test/java/se/gendut/klipp/engine/BufferingWatchTest.kt
docs/hdr-curve.md
third_party/media3-effect/src/main/java/androidx/media3/effect/KlippVideoColor.java
third_party/media3-transformer/src/main/java/androidx/media3/transformer/KlippAac.java
tools/hdr_curve_check.py
tools/hdr_curve_run.sh
tools/hdr_preview.py
```

### Ändrade spårade filer i båda projekten (150)

```text
app/build.gradle.kts
app/src/androidTest/assets/holds/hlg.mp4
app/src/androidTest/assets/holds/pq.mp4
app/src/androidTest/assets/holds/sdr.mp4
app/src/androidTest/assets/signals/hlg.mp4
app/src/androidTest/assets/signals/pq.mp4
app/src/androidTest/java/se/gendut/klipp/BundledFontsTest.kt
app/src/androidTest/java/se/gendut/klipp/FilmBenchmark.kt
app/src/androidTest/java/se/gendut/klipp/FilmDragStillTest.kt
app/src/androidTest/java/se/gendut/klipp/FilmFusedTest.kt
app/src/androidTest/java/se/gendut/klipp/HdrSignalTest.kt
app/src/androidTest/java/se/gendut/klipp/TimeMapGraphTest.kt
app/src/androidTest/java/se/gendut/klipp/engine/mix/F68DeviceTest.kt
app/src/main/java/se/gendut/klipp/AddSheets.kt
app/src/main/java/se/gendut/klipp/App.kt
app/src/main/java/se/gendut/klipp/CaptionUi.kt
app/src/main/java/se/gendut/klipp/ColorPage.kt
app/src/main/java/se/gendut/klipp/ColorTools.kt
app/src/main/java/se/gendut/klipp/DockSheet.kt
app/src/main/java/se/gendut/klipp/ExportUi.kt
app/src/main/java/se/gendut/klipp/FollowPerson.kt
app/src/main/java/se/gendut/klipp/LivePreview.kt
app/src/main/java/se/gendut/klipp/MainActivity.kt
app/src/main/java/se/gendut/klipp/MatteUi.kt
app/src/main/java/se/gendut/klipp/McpBridge.kt
app/src/main/java/se/gendut/klipp/McrawImport.kt
app/src/main/java/se/gendut/klipp/MediaLibrary.kt
app/src/main/java/se/gendut/klipp/Model.kt
app/src/main/java/se/gendut/klipp/Panels.kt
app/src/main/java/se/gendut/klipp/ProjectsScreen.kt
app/src/main/java/se/gendut/klipp/Properties.kt
app/src/main/java/se/gendut/klipp/RawPicker.kt
app/src/main/java/se/gendut/klipp/RealMode.kt
app/src/main/java/se/gendut/klipp/Settings.kt
app/src/main/java/se/gendut/klipp/Shell.kt
app/src/main/java/se/gendut/klipp/SimpleText.kt
app/src/main/java/se/gendut/klipp/SoundFxUi.kt
app/src/main/java/se/gendut/klipp/Timeline.kt
app/src/main/java/se/gendut/klipp/TitleUi.kt
app/src/main/java/se/gendut/klipp/UpperLayers.kt
app/src/main/java/se/gendut/klipp/VideoPicker.kt
app/src/main/java/se/gendut/klipp/VoiceOver.kt
app/src/main/java/se/gendut/klipp/engine/AudioRenders.kt
app/src/main/java/se/gendut/klipp/engine/AudioStreams.kt
app/src/main/java/se/gendut/klipp/engine/Export.kt
app/src/main/java/se/gendut/klipp/engine/ExportAttempts.kt
app/src/main/java/se/gendut/klipp/engine/ExportJobs.kt
app/src/main/java/se/gendut/klipp/engine/ExportPlace.kt
app/src/main/java/se/gendut/klipp/engine/ExportPlan.kt
app/src/main/java/se/gendut/klipp/engine/ExportPublish.kt
app/src/main/java/se/gendut/klipp/engine/ExportService.kt
app/src/main/java/se/gendut/klipp/engine/FilmFx.kt
app/src/main/java/se/gendut/klipp/engine/FilmGl.kt
app/src/main/java/se/gendut/klipp/engine/FrameHolds.kt
app/src/main/java/se/gendut/klipp/engine/GlStill.kt
app/src/main/java/se/gendut/klipp/engine/Grade.kt
app/src/main/java/se/gendut/klipp/engine/HlgRoute.kt
app/src/main/java/se/gendut/klipp/engine/Layers.kt
app/src/main/java/se/gendut/klipp/engine/LiveCuts.kt
app/src/main/java/se/gendut/klipp/engine/McrawStore.kt
app/src/main/java/se/gendut/klipp/engine/NodeCache.kt
app/src/main/java/se/gendut/klipp/engine/Occlusion.kt
app/src/main/java/se/gendut/klipp/engine/PausedFrame.kt
app/src/main/java/se/gendut/klipp/engine/Perf.kt
app/src/main/java/se/gendut/klipp/engine/Playback.kt
app/src/main/java/se/gendut/klipp/engine/PlaybackMargin.kt
app/src/main/java/se/gendut/klipp/engine/ProjectController.kt
app/src/main/java/se/gendut/klipp/engine/ProjectStore.kt
app/src/main/java/se/gendut/klipp/engine/Proxies.kt
app/src/main/java/se/gendut/klipp/engine/RenderCache.kt
app/src/main/java/se/gendut/klipp/engine/Reversals.kt
app/src/main/java/se/gendut/klipp/engine/ScrubHandoff.kt
app/src/main/java/se/gendut/klipp/engine/SdrHlg.kt
app/src/main/java/se/gendut/klipp/engine/SrtSave.kt
app/src/main/java/se/gendut/klipp/engine/TimeMap.kt
app/src/main/java/se/gendut/klipp/engine/VideoPipeline.kt
app/src/main/java/se/gendut/klipp/engine/VideoStill.kt
app/src/main/java/se/gendut/klipp/engine/mix/ContinuousPreview.kt
app/src/main/java/se/gendut/klipp/engine/mix/MixFeeder.kt
app/src/main/res/values-sv/strings_app.xml
app/src/main/res/values-sv/strings_controller.xml
app/src/main/res/values-sv/strings_help.xml
app/src/main/res/values-sv/strings_playback.xml
app/src/main/res/values-sv/strings_props.xml
app/src/main/res/values-sv/strings_screens.xml
app/src/main/res/values-sv/strings_simple.xml
app/src/main/res/values/strings_app.xml
app/src/main/res/values/strings_controller.xml
app/src/main/res/values/strings_help.xml
app/src/main/res/values/strings_playback.xml
app/src/main/res/values/strings_props.xml
app/src/main/res/values/strings_screens.xml
app/src/main/res/values/strings_simple.xml
app/src/test/java/se/gendut/klipp/AudioRendersTest.kt
app/src/test/java/se/gendut/klipp/AudioTimingCacheTest.kt
app/src/test/java/se/gendut/klipp/ClipThumbGradeTest.kt
app/src/test/java/se/gendut/klipp/ColorToolsTest.kt
app/src/test/java/se/gendut/klipp/ExportAttemptsTest.kt
app/src/test/java/se/gendut/klipp/ExportDialogTest.kt
app/src/test/java/se/gendut/klipp/ExportGuardTest.kt
app/src/test/java/se/gendut/klipp/ExportJobsTest.kt
app/src/test/java/se/gendut/klipp/ExportPlanTest.kt
app/src/test/java/se/gendut/klipp/ExportPublishTest.kt
app/src/test/java/se/gendut/klipp/HdrKeepTest.kt
app/src/test/java/se/gendut/klipp/HlgRouteTest.kt
app/src/test/java/se/gendut/klipp/HlgSdrNoteTest.kt
app/src/test/java/se/gendut/klipp/LayerSyncTest.kt
app/src/test/java/se/gendut/klipp/LiveLanesTest.kt
app/src/test/java/se/gendut/klipp/McrawGiveUpTest.kt
app/src/test/java/se/gendut/klipp/MixStatusUiTest.kt
app/src/test/java/se/gendut/klipp/OcclusionTest.kt
app/src/test/java/se/gendut/klipp/PausedFrameTest.kt
app/src/test/java/se/gendut/klipp/PickSortTest.kt
app/src/test/java/se/gendut/klipp/PlaybackMarginTest.kt
app/src/test/java/se/gendut/klipp/PreviewClipAtTest.kt
app/src/test/java/se/gendut/klipp/ProgramBufferTest.kt
app/src/test/java/se/gendut/klipp/ProjectStoreTest.kt
app/src/test/java/se/gendut/klipp/ScrubHandoffTest.kt
app/src/test/java/se/gendut/klipp/SrtSaveTest.kt
app/src/test/java/se/gendut/klipp/TimeMapTest.kt
app/src/test/java/se/gendut/klipp/VendoredPatchesTest.kt
app/src/test/java/se/gendut/klipp/engine/mix/ContinuousPreviewTest.kt
app/src/test/java/se/gendut/klipp/engine/mix/MixFeederTest.kt
docs/hdr-grades.md
docs/hdr-signal.md
docs/time-base-contract.md
third_party/media3-effect/KLIPP.md
third_party/media3-effect/src/main/java/androidx/media3/effect/DefaultShaderProgram.java
third_party/media3-effect/src/main/java/androidx/media3/effect/DefaultVideoFrameProcessor.java
third_party/media3-effect/src/main/java/androidx/media3/effect/ExternalTextureManager.java
third_party/media3-effect/src/main/java/androidx/media3/effect/FinalShaderProgramWrapper.java
third_party/media3-effect/src/main/java/androidx/media3/effect/KlippPrecision.java
third_party/media3-effect/src/main/res/raw/fragment_shader_transformation_external_yuv_es3.glsl
third_party/media3-effect/src/main/res/raw/fragment_shader_transformation_hdr_internal_es3.glsl
third_party/media3-exoplayer/KLIPP.md
third_party/media3-exoplayer/src/main/java/androidx/media3/exoplayer/video/PlaybackVideoGraphWrapper.java
third_party/media3-exoplayer/src/main/java/androidx/media3/exoplayer/video/VideoFrameReleaseControl.java
third_party/media3-exoplayer/src/main/java/androidx/media3/exoplayer/video/VideoFrameReleaseHelper.java
third_party/media3-exoplayer/src/main/java/androidx/media3/exoplayer/video/VideoSink.java
third_party/media3-transformer/KLIPP.md
third_party/media3-transformer/src/main/java/androidx/media3/transformer/AudioSampleExporter.java
third_party/media3-transformer/src/main/java/androidx/media3/transformer/DefaultCodec.java
third_party/media3-transformer/src/main/java/androidx/media3/transformer/ExportException.java
third_party/media3-transformer/src/main/java/androidx/media3/transformer/KlippFrameTimes.java
third_party/media3-transformer/src/main/java/androidx/media3/transformer/SampleExporter.java
third_party/media3-transformer/src/main/java/androidx/media3/transformer/SequenceRenderersFactory.java
third_party/media3-transformer/src/main/java/androidx/media3/transformer/VideoSampleExporter.java
tools/hdr_grades.py
tools/hdr_signal.py
tools/make-hold-test-clips.sh
```

### Ytterligare ändrade filer i Android Studio (3)

```text
rust/src/lib.rs
rust/src/offline.rs
rust/src/render.rs
```
