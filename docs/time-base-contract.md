# Tidsbaser i Klipps videokedja – kontrakt och mätning (525, mätningen utökad i 526)

Den här omgången innehåller bara kontrakt och mätning. Inget beteende har ändrats: ingen metadataändring, ingen toleransregel, inga flyttade klippslut och ingen prototyp.

Märkning i dokumentet:
- **[mätt]**: avläst på OnePlus med 525:s spårning i minifallet från 522 (2× och 1×).
- **[kod]**: utläst ur koden. Fil och rad står bredvid. Stickprov är kontrollerade mot källan.
- **[härlett]**: räknat fram ur [mätt] och [kod], inte avläst direkt.

Sökvägar utan prefix ligger under `app/src/main/java/se/gendut/klipp/`. Raderna gäller dev-0.23 på `bed55d5a`. Den vendrade `SequenceRenderersFactory.java` har från rad 456 och framåt fått 22–34 rader till genom spårningen i 525.

## 1. Sex tider som hålls isär

| # | Tid | Definition | Var den finns | Status |
|---|---|---|---|---|
| 1 | **Källbildrutans tid** `s` | Rutans tid i filen i µs, som Media3 räknar om den: `floor(pts · 1e6 / tidsbas)`. Filerna i minifallet har tidsbasen 1/15360. | Filen. | [mätt] Varje spårad ruta matchades mot exakt en ruta i filens egen rutlista (ffprobe). Ingen ruta blev omatchad. |
| 2 | **Renderarens buffert-PTS** `B` | Bufferttiden i förhandsvisningens videorenderare. Den innehåller renderarens förskjutning `R` (≥ 10¹² µs). | `SequenceVideoRenderer.processOutputBuffer` | [mätt] Objekt 0: `B − R = c + ℓ`. Objekt n ≥ 1: `B − R = ℓ`. Objekt 0 behåller alltså filens klippstart `c`, de senare inte. |
| 3 | **Objektets lokala tid** `ℓ` | Tiden inne i objektet: `ℓ = round((s − c) / float(v))`, eller `s − c` vid 1×. Här är `c = srcIn − lead` och `lead = min(1 ms, srcIn)`, med Javas avrundning och hastigheten som float. | Förhandsvisning: `B − startPosition`. Export: `decoderPts − streamStart` (`ExoAssetLoaderVideoRenderer.feedConsumerFromDecoder`). | [mätt] **Samma värde i båda vägarna för varje gemensam källruta**: 2× 32+32+60 rutor, 1× 16+16+60 rutor. Formeln stämde på alla. |
| 4 | **Media3:s kompositionstid** `τ` | `τ = Sₙ + ℓ`. Sₙ är objektets start så som Media3 räknar den (avsnitt 2). τ är tiden **före** Klipps tidsstämpeländrande steg. Efter fyllningen i exporten (`KlippFrameFill`) får de följande stegen σ (slot minus origin), och efter `FrameRateEffect` i förhandsvisningen sloten; vad varje steg får står i avsnitt 3. | Förhandsvisning: `B + offsetToCompositionTimeUs`. Export: `offsetToAddUs + ℓ` (`VideoEncoderGraphInput.onMediaItemChanged`). | [mätt] Lika i båda vägarna för varje källruta. Samma τ syns också i Klipps egna spår: förhandsvisningens `rate play in=` och exportens `fill in=`, till exempel 1551001 i båda vid 2×. |
| 5 | **Projektets absoluta tid och slot** | Tidslinjetiden är `t = τ + origin`, där origin är 0 utom vid delrendering. Slot k ligger på `T_k = round(k · 1e6 / fps)`, räknat från tidslinjens 0. Klipps objektstart är `Kₙ = round(seg.start · 1e6)`. | `FrameGrid.kt` 3–26; `Playback.kt` 952 (`TimeBase(plan.length, plan.origin)`) | [kod] Sedan 525 tar frysbilden sin slot på samma absoluta rutnät (`HoldPick.Shown.slot`). |
| 6 | **Utgående presentationstid** | Tiden rutan lämnar kedjan med. Förhandsvisning: `FrameRateEffect`s utdata, alltså sloten minus origin, eller rutans egen τ för ett objekts sista rutor. Export: fyllnadens σ = `T_k − origin` genom hela kedjan. Muxern flyttar bara **första** videoprovet till 0, och bara när det finns ljud. | `Export.kt` 350–354; `MuxerWrapper.java` 576–585; `DefaultVideoCompositor.java` 335 (utdata = primärens tid) | [kod] |

## 2. Sₙ: objektets start i Media3, uppmätt

Mätmetod: för varje spårad ruta räknas `Sₙ = τ − round((s − c)/float(v))` fram ur τ i spåret och s ur filens rutlista. Skriptet är `ana525.py`, resultatet ligger i `starts525_{200,100}.json` (i 525:s mätpaket, inte i repot). Spåret slås på med bryggans `film_test` `tau_start` i testbyggen; Media3:s egna rader är `stream play`, `buf play`, `itemin export` och `dec export` (`KlippTimeTrace`).

| | Klipp Kₙ | Sₙ förhandsvisning | Sₙ export | Sₙ − Kₙ |
|---|---|---|---|---|
| 2×, objekt 0 | 0 | 0 | 0 | 0 |
| 2×, objekt 1 | 533 333 | 533 334 | 533 334 | **+1** |
| 2×, objekt 2 | 1 066 667 | 1 066 668 | 1 066 668 | **+1** |
| 1×, objekt 0 | 0 | 0 | 0 | 0 |
| 1×, objekt 1 | 533 333 | 533 333 | 533 333 | 0 |
| 1×, objekt 2 | 1 066 667 | 1 066 666 | 1 066 666 | **−1** |

- Sₙ är **konstant inom varje objekt** i båda vägarna, alltså ett enda värde per objekt och väg. **Förhandsvisning och export har samma Sₙ.** [mätt]
- Sₙ är summan av Media3:s egna avrundade objektlängder. Spåret visar `duration=533334` per objekt vid 2× (1 066 667 µs fil / 2 = 533 333,5 → 533 334) och 533 333 vid 1×. Kₙ är Klipps exakt avrundade start. [mätt]

Startformelns kandidater, prövade mot de mätta värdena:

| Kandidat | Objekt 0 | Objekt n ≥ 1 | Dom |
|---|---|---|---|
| `offsetToCompositionTimeUs` | −1 000 000 499 000 | samma, konstant över alla strömmar | **Fel.** Den flyttar från periodtid till fönstertid och är ingen objektstart. |
| `positionInWindowUs` | −499 000 (= −c) | = Sₙ | Fel för objekt 0. |
| `positionInWindowUs + clipStart` | = 0 = S₀ | Sₙ + c | Fel för n ≥ 1. **Det här var formeln i mitt svar om 524, och den håller alltså inte.** |
| `positionInWindowUs + (startPosition − rendererOffset)` | 0 | = Sₙ | **Stämmer för alla sex**, eftersom `startPosition − rendererOffset` är c för objekt 0 och 0 för de senare. |
| Export `offsetToAddUs` | 0 | = Sₙ | **Stämmer för alla sex.** |

Startformeln är alltså **verifierad i två fall (2× och 1×, tre objekt vardera)**, inte allmänt. Fall som inte är mätta: omvända klipp, filslut med kortad längd, borttagna luckor ≤ 1 ms, objekt efter en bild eller frysbild, och flera lager.

### 2.0 Sₙ ur tidslinjen, mätt om i 526 (uppspelning, sökning, paus, export)

526 lade till id:n i spåret: varje `stream play`- och `buf play`-rad bär renderare, strömserie, antal återställningar (`resets`), period, objekt, Klipps objektnyckel (`key`, objektets `PrerollDrop`) och periodens plats i fönstret (`positionInWindow`). `onPositionReset` skriver en `reset`-rad. En ruta kan därför knytas till sitt objekt även när strömmens egen rad loggades innan spåret slogs på. Skript: `mini526m.py`, `mini526cd.py`, `ana526.py` (526:s mätpaket). Flaggan för prototypen var **av**.

Regel som prövades för varje ruta: **Sₙ = 0 för period 0, periodens `positionInWindowUs` för period n ≥ 1**, jämförd med `τ − ℓ` ur filens rutlista. [kod] `ConcatenatingMediaSource2` ger första fönstrets period förskjutningen `−positionInFirstPeriodUs` (objekt 0 behåller filens tid: `B − R = c + ℓ`) och varje senare period en tidsförskjutning så att klippstarten blir periodtid 0 (`B − R = ℓ`). Värdet läses ur tidslinjen och beror inte på var spelaren sökte.

| Scenario | 2×: rutor / enligt regeln | 1×: rutor / enligt regeln |
|---|---|---|
| A: uppspelning från 0 efter ombyggnad | 950 / 950 | 701 / 701 |
| B: pausade sökningar in i C (slot 47 och 56) | 81 / 81 | 82 / 82 |
| C: pausad sökning till 1,3 s (in i C), sedan spela till slutet; spåret på före sökningen | 162 / 162 | 178 / 178 |
| D: spela från 0, tryck på linjalen vid 1,4 s (stoppar uppspelningen), spela vidare till slutet | 567 / 567 | 400 / 400 |
| E: export (Media3:s `offsetToAdd` per objekt) | 163 / 163 | 115 / 115 |

- Uppmätta starter: 2× 0 / 533 334 / 1 066 668, 1× 0 / 533 333 / 1 066 666. Samma i alla scenarier och i exporten. [mätt]
- Alla rutor i förhandsvisningen bar objektnyckeln (`key` ≠ 0). [mätt]
- `startPosition − rendererOffset` var c för period 0 och 0 för senare perioder i varje ström, **också när sökningen landade mitt i C**: strömmen för C började då med `startPosition = rendererOffset`, inte på sökpositionen. `startPosition` är alltså periodens början i renderarens tid, inte objektets start och inte sökpositionen; den används inte. [mätt]
- En sökning syns som en `reset`-rad (renderarens `onPositionReset`) och inte som en ny ström, när objektet redan spelas. [mätt]
- Med flaggan av är exporten **byte för byte** lika med 525:s (2× och 1×), förhandsvisningens val in → ut lika för alla 124 rutor (2×), och pausrutan på slot 47 densamma (59 vid 2×, 60 vid 1×). [mätt]
- Inte mätt: lägen och fall utanför minifallet (avsnitt 2, sista stycket).

### 2.1 Minifallet från 522, kört om på 525 utan kompensation

| Hastighet | Pausad uppspelning | Export | Frysbild | 522 |
|---|---|---|---|---|
| 2× | 59 | 59 | **60** | 59 / 59 / 60 |
| 1× | 60 | 60 | 60 | 60 / 60 / 60 |

Skillnaden finns kvar oförändrad, som väntat: K0-rättningen gäller inte detta fall. [mätt]

Varför 2× skiljer [härlett ur spåret]:
- Objekt 2 startar hos Media3 på 1 066 668, ett µs efter Klipps K₂.
- Källruta 59 (s = 983 333) får därför τ = 1 551 001 i stället för 1 551 000.
- Slotregeln `slotAtOrAfter(τ − 1 000 − 16 667)` ger slot 47 för 1 551 001 men slot 46 för 1 551 000. Slot 46 ligger på 1 533 333, precis på gränsen.
- Uppspelning och export tar alltså ruta 59 som slot 47:s första ruta. Frysbilden räknar med K₂ och får ruta 60.
- Vid 1× ligger Sₙ en µs **före** Kₙ. Det flyttar ingen ruta över en gräns här.

## 3. Kontraktstabell per steg: vilken tid steget får och vilken det använder

Förkortningar:
- τ: kompositionstid.
- σ: exportens slot minus origin.
- `TimeBase.seconds(x) = x/1e6 + origin`, i förhandsvisningen med en ledtråd från spelarpositionen (`Layers.kt` 441–483).
- `clock(x) = Reversals.originalTime(item, sourceAt(time.seconds(x)))`, alltså filsekunder (`Playback.kt` 466–469). Det är en **rekonstruerad** källtid: tidsstämpeln förs tillbaka genom TimeBase och `ClipSnap.sourceAt` (`Engine.kt` 344–348), ingen käll-PTS förs vidare. Framåt i ett klipp, med t − start = (Sₙ − Kₙ + ℓ)/10⁶ och ℓ ≈ (s − c)/v: `clock(τ) ≈ s + lead + (Sₙ − Kₙ)·v` (plus ℓ:s avrundning gånger v). Vid 1× och Sₙ = Kₙ: `clock(τ) = s + 1 ms`, alltså **1 ms efter** rutans egen filtid [härlett ur koden, granskarens räkning bekräftad; inte mätt].

Stegen nedan är [kod] utom där annat står.

### 3.1 Förhandsvisning, huvudspelaren (ingen fyllnad, `planner = null`)

| Steg | Får | Använder faktiskt |
|---|---|---|
| Färgnoder, LUT, avkodningsrättning, headroom, nyckel | τ | Ingen tid. |
| Spårat fönster i graderingen (`Grade.kt` 1891) | τ | `clock(τ)`: rekonstruerad filtid, cirka 1 ms **efter** rutans egen (se `clock` ovan). |
| Filmkorn (`FilmGl.kt` 1152) | τ | Rå `τ/1000` som slumpfrö, utan TimeBase. |
| Stabilisering, rörelseoskärpa (`Grade.kt` 960, 1258–1275) | τ | `clock(τ)`. FlowBlurs fart räknas ur `clock(τ ± 10 ms)`. Rutlängden tas från UI:ns `projectFps`. |
| Mask (`LayerFx.kt` 160–172, `Playback.kt` 474–483) | τ | Spårade nycklar använder `clock(τ)`. Manuella nycklar använder **slottiden** `previewSlotUs(t)`. |
| Rörelse, opacitet, toningar (`Layers.kt` 934, 1153; `Transitions.kt` 368) | τ | `time.seconds(τ)`: **rutans egen tid**, inte sloten. Rutan flyttas till sin slot först efteråt. |
| BlackFade (`Layers.kt` 920–926) | τ | `time.seconds(τ)` |
| FrameRateEffect och pausat urval (`Export.kt` 337–356) | τ | `sampler.next(τ + origin) − origin`. Väljer slot och sänder ut sloten. |
| Utsläpp till skärmen | slottiden | Spelarens position plus justering (`PlaybackVideoGraphWrapper.java` 1122). |
| Titlar, textning, matt | – | **Ritas i UI:t** efter spelhuvudet, inte efter rutans tid. |

### 3.2 Förhandsvisning, övre lager (egna spelare)

| Steg | Får | Använder faktiskt |
|---|---|---|
| Slotval `LayerGridEffect.select` | lagrets egen PTS | `LayerClock.timelineUs` = tidslinjetid + `LEAD/speed` (`UpperLayers.kt` 1460–1465) |
| Gradering (spårat fönster, stabilisering, oskärpa) | lagrets PTS | `LayerClock.source` = rutans filtid ur renderarens bas, **utan** lead (`UpperLayers.kt` 1493). Huvudspelarens och exportens rekonstruerade klocka ligger alltså cirka 1 ms senare i filen. |
| Mask | lagrets PTS | Både spårade och manuella nycklar använder rutans egen filtid. Ingen slot. |
| Rörelse, opacitet, blandning | – | Compose `graphicsLayer` efter UI:ts spelhuvud. |

### 3.3 Export och delrendering (fyllnaden först)

| Steg | Får | Använder faktiskt |
|---|---|---|
| `KlippFrameFill` / `FillPlanner` (`FrameGrid.kt` 233–303) | τ | Tidslinjetiden `τ + origin` för slotvalet. **Sänder ut σ.** |
| Spårat fönster, stabilisering, rörelseoskärpa, spårade masknycklar | σ | `clock(FillPlanner.sourceOf(σ))`: `sourceOf` ger den hållna rutans **inkommande kompositionstid** τ, som sedan förs genom TimeBase och `sourceAt` – en rekonstruerad källtid (cirka s + 1 ms, se `clock`), inte slotens och inte en vidarebefordrad käll-PTS. Det är exemplet där effekten får slottid men använder källrutans klocka. |
| FlowBlur-fart | σ | `clock(sourceOf(σ))` mot `time.seconds(σ + 10 ms)`, som normalt saknas i `sourceOf` och då blir slotbaserad [kod, härlett]. Rutlängden tas från UI:ns `projectFps`, inte från exportens fps. |
| Filmkorn | σ | Rå `σ/1000`, alltså **slot minus origin**. Delrenderingen sår därför olika från helrenderingen på samma slot. |
| Manuella masknycklar | σ | Slottiden. |
| Rörelse, opacitet, toningar, övergångar, BlackFade, matt | σ | `time.seconds(σ)` = slottiden. |
| Titlar och textning (`Playback.kt` 992) | σ | `TimeBase(plan.total)` utan origin. Ofarligt bara för att en delrendering saknar overlays. |
| Kompositör (`DefaultVideoCompositor.java` 213–217, 335) | varje lagers σ | Lagerinställningar läses med lagrets egen σ. Utdata får primärens tid, alltså översta lagrets. |
| Frysbild som bildobjekt (`Playback.kt` 560–565) | `round(fps)` bilder/s | Rutan är vald i förväg av `HoldPick` på **sin absoluta slot** (525). |

## 4. Skillnader mellan vägarna

- **Mätt:** Sₙ, ℓ och τ är lika i förhandsvisning och export för samma källruta. Sₙ skiljer från Klipps Kₙ med −1 till +1 µs.
- **Utläst ur koden, ej mätt:**
  1. Animationstid. Förhandsvisningens huvudspelare använder rutans egen τ, exporten slottiden. Undantaget är manuella masknycklar, som använder slottiden i båda.
  2. Övre lager i förhandsvisningen använder rutans filtid utan lead. Huvudspelarens och exportens rekonstruerade klocka ligger cirka 1 ms senare i filen.
  3. Filmkornets frö är rå PTS, så det skiljer mellan förhandsvisning, export, delrendering och nodcache. Förslaget i `docs/grain-time-contract.md` (per absolut projektruta) är inte byggt.
  4. FlowBlur använder `projectFps` från UI:t och en slotbaserad tid för "10 ms senare".
  5. Bilder i förhandsvisningen kommer med fast 30 fps (`SequenceRenderersFactory.java` 118). Exporten använder `round(fps)`, det vill säga 30 för 29,97.
  6. `TitleFollow` saknar Reversals-mappning.
  7. Förhandsvisningens TimeBase ersätter en τ som ligger mer än 1,5 s från spelarpositionen med positionen själv.

### 4.1 Mätmetodens bevisvärde

- Exportens Sₙ räknas som `τ − ℓ` där `τ = offsetToAddUs + ℓ`. Att Sₙ blir `offsetToAddUs` är därför till stor del **en följd av metoden**, inte ett oberoende bevis för exportkedjan.
- Det oberoende stödet är att varje sådant τ också finns bland `fill in=` i Klipps egen fyllnad, som får tidsstämpeln efter Media3:s påläggning (alla rutor i båda fallen). Det är en mängdkontroll, inte en ruta-för-ruta-jämförelse.
- Exportens avkodningsrader grupperades i 525 efter närmast föregående `itemin`-rad. Det fungerade i minifallet (ett lager, en läsare i taget) men var för skört när flera läsare eller lager loggar samtidigt. **Sedan 526** bär `dec export`- och `itemin export`-raderna objektets id (`item=`), och analysen (`ana526.py`) knyter varje avkodad ruta till sitt objekts `offsetToAdd` via id:t. Mängdkontrollen ovan är fortfarande ingen ruta-för-ruta-jämförelse; en sådan mellan vägarna görs i prototypkörningarna (avsnitt 6).
- Formeln för Sₙ är **verifierad i dessa fall**, inte allmänt (se avsnitt 2).

## 5. Rättelse av TIDSBAS-524

- 524 avsnitt 2.1 sade att förhandsvisningens Sₙ avläses som `offsetToCompositionTimeUs` (`SequenceRenderersFactory.java:289`, 691). **Det är fel.** Den är konstant över alla strömmar och är förskjutningen från periodtid till fönstertid. Den uppmätta förhandsvisningsstarten är `positionInWindowUs + (startPosition − rendererOffset)` (avsnitt 2).
- Mitt svar om 524 sade att Sₙ = `positionInWindowUs + clipStart`. Det stämmer bara för objekt 0.
- Påståendet om "period 3 för 29,97" var fel, vilket redan rättades i svaret om 524. 29,97 bokstavligt har perioden 2997 slotar och 30000/1001 perioden 3 (1001·10⁶/30000 = 33 366,67 µs per slot).
- Resten av förslaget i 524, alltså `C = Kₙ + (τ − Sₙ)` med Sₙ avläst per väg, var i 525 bara ett förslag. I 526 finns det som **avstängd prototyp** för bildrutevalet (avsnitt 6). Mätningen visar att Sₙ går att läsa ut per objekt och väg och att den är lika i båda vägarna i de uppmätta fallen.
- (Efter granskningen av 525) Avsnitt 3 sade att huvudspelarens klocka ligger 1 ms **före** rutans egen tid. Riktningen var fel: den ligger cirka 1 ms **efter** (se `clock` i avsnitt 3). Definitionen av τ sade att alla effekter får τ; efter fyllning och omläggning får de σ eller sloten.

## 6. Prototyp: bildrutevalet på kanonisk tid (526, av som standard)

Testbyggen, `engine/TimeMap.kt`. Slås på och av med bryggans `film_test` `op=timemap` (`on=true/false`) och gäller från nästa bygge av kompositionen. Utan påslag finns ingen körning, inga rapporter från renderaren (`KlippFrameTimes.sink` är null) och inga mappningar; koden går samma väg som i 525.

**Kontrakt med prototypen på:**

| Användning | Tid |
|---|---|
| Bildruteval: förhandsvisningens `FrameRateEffect` (segment och slot), exportens och delrenderingens `FillPlanner` (slot), frysbildens `HoldPick` | Kanonisk tid **C = Kₙ + (τ − Sₙ)**, per objekt ur objektets egen mappning |
| Befintliga effektklockor | Oförändrat: förhandsvisningen τ, exporten σ och `FillPlanner.sourceOf(σ)` = den **valda** rutans egen τ (inte C) |
| Utgående presentation | Oförändrad: slotregeln; ett objekts sista rutor behålls på sin egen tid (`lastFrameAt`, `nearEnd`, `step` räknas på τ), så Media3 kan avsluta objektet |

**Mappningen:**
- Förhandsvisning: renderaren rapporterar varje ruta innan den lämnas vidare, med objektets nyckel (objektets egen `PrerollDrop`, skapad för just det objektet i just det bygget), renderarens id, antal återställningar, period och periodens `positionInWindowUs`. Sₙ = 0 för period 0, annars `positionInWindowUs` (avsnitt 2.0). Posten ligger i byggets egen körning (`TimeMap.Run`), nycklad på τ, och tas bort när regeln tar rutan; äldre poster rensas samtidigt. En sökning eller flush (`onPositionReset`) och `onDisabled` tar bort renderarens poster. Två olika poster för samma τ räknas som konflikt.
- Export och delrendering: `VideoEncoderGraphInput.onMediaItemChanged` ger varje objekts `KlippFrameFill` den förskjutning Media3 lägger på objektets rutor, innan objektets första ruta. Valet görs på `Kₙ + (pts − förskjutning) + origin`; `sources[]` behåller rutans egen τ.
- Frysbild: `HoldPick.Shown.media3Speed` (taggen får `/f`) räknar rutans tid i objektet som Media3: hastigheten som float, ingen hastighet under 0,1 % från 1×, Javas avrundning. Alla anropare (bildlistan, lagerplanen, bryggan) frågar `HoldPicks.media3Speed(s)`.
- Saknad mappning: rutan räknas (`missing`), loggas (systemloggen och spåret) och väljs på sin egen τ, och **körningen underkänns** (`failed`). Ingen "senaste förskjutning" används.
- Ej stödda byggen får ingen mappning alls och statusen säger varför: mer än ett videolager (frysbilden får då ingen `/f`), ett objekt utan nyckel i förhandsvisningen (bild), tomma sträckor som video eller Media3-lucka, svart bas utan bild. **Övre lager är inte täckta.**

**Mätt på OnePlus (minifallet, 2× och 1×, bygge 526):**

| | 2× av | 2× på | 1× av | 1× på |
|---|---|---|---|---|
| Slot 47: paus / export / frysbild | 59 / 59 / 60 | **60 / 60 / 60** | 60 / 60 / 60 | 60 / 60 / 60 |
| Slot 24 (2×-biten): paus / export / frysbild | 31 / 31 / 31 | 31 / 31 / 31 | 23 / 23 / 23 | 23 / 23 / 23 |
| Uppspelning från 0 mot export (62 slotar) | 0 skiljer | 0 | 0 | 0 |
| Pausad sökning till 1,3 s, sedan spela, mot export (23 slotar) | 1 skiljer (slot 39) | 0 | 0 | 0 |
| Delrendering 1,2 s– mot helrendering (26 slotar) | 26 skiljer | 0 | 0 | 0 |
| Helrendering mot export | 0 | 0 | 0 | 0 |
| Exportens PTS på slotarna | ja | ja | ja | ja |
| Uppspelningen når slutet över båda skarvarna (från 0 och efter sökning) | ja | ja | ja | ja |
| Prototypens status: saknade / konflikter | – | 0 / 0 | – | 0 / 0 |

- Med flaggan på är varje rutas `c` i spåret exakt `Kₙ + ℓ` (alla rutor, uppspelning från 0 och efter sökning).
- 2×: med flaggan på byter exporten ruta på slot 33–61 (n_60-objektet) till nästa 60-fps-ruta: `30 + 2·(k − 32)`, källans egen takt. Slot 32 (objektets första ruta) är oförändrad. PTS är identiska. 1×: exporten med flaggan på är byte för byte lika med flaggan av.
- Flaggan av: exporten byte för byte lika med 525 (2× och 1×).
- Ljud och bild (egna markörklipp: vit ruta och 10 ms 1 kHz-puls var 0,5 s i källan; 2×, 2×, 1×): det avkodade ljudet är lika med flaggan av och på (MD5). Alla par blixt–puls har samma Δ = +9,35 ms i båda. Med flaggan av saknas blixten vid 1,567 s helt (källruta 60 visas aldrig); med flaggan på finns den, med samma Δ. Tolerans: Δ lika inom en ljudsampel (21 µs) mellan av och på. Den fasta förskjutningen på +9,35 ms finns också med flaggan av och är inte undersökt här.
- Två videolager: uppspelningens och exportens körningar säger "more than one video layer" och mappar inget; frysbilden får ingen `/f`.

**Inte täckt:** övre lager och flera lager, bilder och tomma sträckor i förhandsvisningen, omvända klipp, filslut med kortad längd, fler hastigheter än 2× och 1×, andra projekt-fps än 30, Vivo.

