# SDR-förhandsvisning och HDR-export

Klipp använder samma omvandling för alla telefonmodeller. Källans färgdata och målet avgör vilken omvandling som behövs. Ett klipp får samma behandling när det ligger ensamt och när det ligger bredvid ett klipp med annan överföringsfunktion.

## Videobild

OpenGL räknar om HLG och PQ till linjärt visningsljus i BT.2020. Vid SDR-visning, proxy och SDR-export använder KlippVideoColor en gemensam kurva baserad på [ITU-R BT.2446-1 metod A, tabell 2–4](https://www.itu.int/dms_pub/itu-r/opb/rep/R-REP-BT.2446-1-2021-PDF-E.pdf). Referensskärmarna har toppvärdena 100 och 1 000 cd/m². Versionsnumret i KlippVideoColor skiljer cachelagrade omvandlingar åt. Om Androids avkodare sköter tonmappningen via MediaCodec kan resultatet variera.

Vid HLG-export, även baslagret i Dolby Vision 8.4, expanderas vanlig SDR-video enligt metod A. Vitt i videon kan då nå nära 1 000 cd/m² även över stora ytor. Text, grafik och stillbilder behåller referensvitt på 203 cd/m². Ograderat HLG behåller sin signal. OpenDRT kan själv leverera HLG. HDR som redan tonmappats för en SDR-effekt eller av avkodaren följer den separata vägen för referensvitt.

Metoden kan varken återskapa utfrätta detaljer eller avgöra om två tagningar ska ha samma exponering. Den uppmätta signalen beskriver en referensskärm. Den fysiska skärmens toppljus, ljusbegränsning och Dolby Vision-återgivning behöver bedömas separat.

## Film på blandade källor

Vid HLG- och Dolby Vision-export med flyttal använder den första Rec.709-framkallningen ljuset före filmeffekten för att separera högdagrar över referensvitt (203 cd/m²). För SDR-video och video som redan tonmappats till SDR sker detta automatiskt med samma ljuskurva som för ograderad video. Vid delstyrka blandas effekten med den HDR-konverterade originalbilden. Förhandsvisning och SDR-export påverkas inte. I det valfria HDR-läget för film får den första framkallningen samma färger som SDR-förhandsvisningen. Därefter återställs extra ljus i högdagrarna med en gemensam faktor för RGB baserad på luminans i BT.2020. Ljusa partier kan därför skilja sig från SDR.

För kameramaterial med SDR-märkning och Log som vald filmingång använder HDR-exporten den första framkallningens egen avkodning och färgrymd. Filens BT.709-märkning räcker inte för att avgöra vilken Log-kurva kameran använt. Linjär luminans upp till diffust vitt lämnas oförändrad. Ovanför vitt styr antalet exponeringssteg en mjuk kurva som närmar sig 1 000 / 203 gånger filmens ljus. Den gemensamma RGB-faktorn appliceras före mask och effektstyrka. Det kräver flyttal och filmens fullständiga GPU-bearbetning. Vid reservläget med endast färg behålls filmens vanliga SDR-nivå.

## Matcha exponering vid klipp

Det här är ett separat steg efter färgomvandlingen. I en blandad tidslinje kan man slå av det i exportdialogen. Det är på som standard i testversionen. SDR-förhandsvisning, SDR-export och export med bibehållen HDR påverkas inte.

Vid HLG-export, inklusive Dolby Vision 8.4, jämför HlgMatch två bildrutor per tagning vid 20 och 80 procent av klippets längd. Analysen använder videokedjans HLG-signal för båda källorna. Den jämför ljusfördelningen i ett rutnät och kontrollerar att både motivet och exponeringen är stabila. För två angränsande tagningar på samma spår används HDR-tagningen som referens oavsett klippordning. Två klipp med samma heltäckande Rec.709-filmeffekt kan också matchas. Då mäts ljuset vid filmens ingång och exponeringen ändras före effekten. Klipp med manuella färgkorrigeringar, ändrad hastighet, omvänd uppspelning eller fryst bild undantas. Minsta längd är en halv sekund.

När jämförelsen godkänns räknar appen ut en exponent från medianljuset i de två tagningarna. Den använder samma exponent på hela SDR-klippet, skalar RGB gemensamt och tonar ner justeringen nära toppvitt. Exponeringar som skiljer mer än ett steg och motstridiga matchningar lämnas utan justering. Ingen analys görs vid reservvägen via MediaCodec.

Likheten är en uppskattning. En avsiktlig ljusväxling mellan två nästan identiska tagningar kan också matchas. Slå då av alternativet. Analysen tar extra tid vid export och ändrar inte källfilerna.

## Kör en kontroll

Använd en separat nyinstallerad gpuTest-app med tillhörande testpaket och en telefon som kan koda HEVC Main10 HDR. Välj telefon med ANDROID_SERIAL. Kör från projektroten med adb, Python 3, ffmpeg och ffprobe tillgängliga.

```sh
bash tools/hdr_curve_run.sh "$TEST_PACKAGE" resultat
python3 tools/hdr_curve_check.py resultat
```

På en telefon som inte kan koda HLG, PQ eller 10 bitar hoppas exporttesterna över med orsaken angiven, och skriptet avbryts. HlgMonitorTest och HdrPreviewTest kan köras för sig även där. HdrPreviewTest exporterar då i 8 bitar, som appen gör. Granska de filerna med `python3 tools/hdr_preview.py --sdr8 <mapp>`. Utan flaggan kräver skriptet fortfarande 10 bitar.

Kontrollen jämför spelaren, proxyn och SDR-exporten samt granskar HLG- och PQ-export, frysta bildrutor och effekter. SDR-testet använder tio gråsteg och en vit yta över halva bilden. Referensvärdena beräknas fristående från appens shader. Testet mäter avkodade bildvärden före skärmens egen behandling.

## Kontroll före publicering

Klipp granskar MP4-filens videobeskrivning och HEVC-strömmens SPS före publicering av HDR. Fel färgdjup, fel överföringsfunktion eller motstridiga färguppgifter stoppar publiceringen. Dolby Vision kräver även att profil och baslager är kompatibla med 8.4. Kontrollen avser exporter som Klipp själv skapar.

På en testtelefon med Dolby Vision-kodare kan du köra hela kontrollen med `bash tools/hdr_curve_run.sh "$TEST_PACKAGE" resultat-dv --dolby`. Den återimporterar kodarens filer, granskar HLG-baslagret och räknar RPU-enheter. Kontroll av faktisk återgivning på skärmen kräver separat visuell granskning.
