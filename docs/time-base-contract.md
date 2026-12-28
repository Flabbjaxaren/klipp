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

## 6. Prototyp: bildrutevalet på kanonisk tid (526–527, av som standard)

Testbyggen, `engine/TimeMap.kt`. Slås på och av med bryggans `film_test` `op=timemap` (`on=true/false`) och gäller från nästa plan. Utan påslag finns ingen körning, inga rapporter från renderaren (`KlippFrameTimes.sink` är null) och inga mappningar; koden går samma väg som i 525. Avsnitt 6.1–6.3 är 527:s livscykel; tabellerna längre ned är 526:s mätning.

### 6.1 Ett beslut per plan (527)

`TimeMap.decide` fattas i `LayerPlanner.plan` och följer planen (`LayerPlan.timeMap`). Alla vägar som planerar ögonblicksbilden får samma beslut: förhandsvisningen, exporten, delrenderingen, frysbildernas val (`HoldPicks.forClip(…, plan.timeMap.prototype)` i planen, i `FrameHolds.holdsOf` och i bryggans `holds`) och de förrenderade bitarnas nycklar (`|tm1` i nyckeln och `Chunk.timeMap`). Beslutet bygger på ögonblicksbilden, inställningen för en renderare och frysbildernas filer:

| Utanför scope (baslinje i alla vägar, ingen `/f`, samma skäl) |
|---|
| Mer än en renderare i förhandsvisningen (inga objektnycklar) |
| Ingen bildfrekvens |
| Mer än ett bildlager: de synliga spårens påslagna klipp som inte är titlar |
| En övergång mellan två klipp (exporten får ett extra kompositionslager; en toning till eller från svart gör det inte) |
| Ett omvänt klipp (inte mätt) |
| Okänd, olöst eller offline källa, eller en källa som inte är video med bildfrekvens (bild i projektet, syntetiskt) |
| Tom sträcka från 0 till tidslinjens slut |
| Planen har inte exakt ett bildlager |
| Frysbild: källan måste vara känd SDR, och med en frysbild alla bildkällor (en HDR-källas frysbild spelas som bild, och förhandsvisningens bilder görs för dess tonmappning); längden måste rymmas i frysbildens video |
| Frysbild vars bild eller video inte är gjord än: **väntar** (baslinje med skälet `waiting`); förhandsvisningen beställer prototypens bild och video, och planen blir prototyp när de finns |

Frysbildernas filer söks alltid för **originalet**. Exporten läser sina egna kopior av källorna (`ExportSources`), och via en kopia var svaret "inte gjord". Det uppmättes på telefonen i det första 527-bygget: exporten beslutade `waiting` medan förhandsvisningen spelade prototypen. `ExportSources.originalOf` ger originalet, och beslutet är detsamma i alla vägar (enhetstest).

Ett brutet antagande efter att beslutet sagt ja (ett objekt utan nyckel, en tom sträcka, en svart bas, fler bildlager i bygget) gör körningen ogiltig (6.2). Det blir aldrig tyst baslinje.

### 6.2 Ogiltigt försök (527)

En prototypkörning blir **permanent ogiltig** vid första saknade mappning, konflikt eller brutet antagande. Den första orsaken sparas. Därefter gäller:

- Ingen ruta från körningen lämnas vidare. Förhandsvisningens bildregel lämnar tillbaka rutan som tappad, och exportens `FillPlanner` kastar `InvalidAttempt` för den rutan och alla senare, så Transformer avbryts.
- Nya planer blir baslinje (`baseline_after`) tills omkopplaren slås på igen. En redan pågående körning, till exempel en export medan förhandsvisningen fallerar, behåller sitt eget beslut.
- Förhandsvisningen pausas och byggs om en gång, med en ny körning i uttryckligt baslinjeläge. En baslinjekörning kan inte bli ogiltig, så det blir ingen slinga, och den gamla körningen återaktiveras aldrig.
- Export, delrendering och förrenderad bit kontrolleras igen efter kodningen och före publicering eller installation (`Run.publishable`). Ett ogiltigt försök sparas aldrig och installeras inte i rendercachen.
- Exportens försök görs inte om (`ExportAttempts.retryable`): ett nytt försök skulle göras i baslinjen och sparas som om prototypen gjort det.
- En bit vars nyckel gjordes under ett annat beslut än byggets installeras inte (`RenderCache.keyMatches`).

Testkrokar i bryggan (`op=timemap`):
- `inject` `{kind: miss|conflict|late, label: play|export|render, frame: n}` gäller nästa prototypkörning med etiketten. Med `current: true` gäller den etikettens senaste körning, från den n:te rutan räknat från nu (en förhandsvisning som redan spelar). En injicerad miss håller sin τ utan post även när samma buffert rapporteras igen.
- `render_diag` `all` renderar hela tidslinjen, som projektinställningarnas "Rendera tidslinjen".
- `invalidate: <label>` gör den senaste körningen med etiketten ogiltig.

### 6.3 Generationer i förhandsvisningen: Media3:s ordning och kontrollen (527)

Media3:s ordning, läst i den vendrade koden:

1. Renderaren rapporterar en ruta i `processOutputBuffer` på uppspelningstråden, före `super.processOutputBuffer`, som registrerar rutan i videografen i samma anrop.
2. En sökning: `MediaCodecVideoRenderer.onPositionReset` anropar `videoSink.flush(true)` på samma tråd, före kodekens flush. `PlaybackVideoGraphWrapper` anropar då `DefaultVideoFrameProcessor.flush()`. Den kastar registrerade inkommande rutor, tömmer uppgiftskön, flushar varje shaderprogram från slutet till början (bildregelns `flush` ingår) och **väntar** på detta (latch). Först därefter rapporteras renderarens återställning (`KlippFrameTimes.onReset`) och nya rutor.
3. Att tappa till en nyckelbild (`maybeDropBuffersToKeyframe`) flushar sänkan utan sökning, på samma sätt.
4. Klipp använder inte Media3:s `redraw` (ingen återspelbar cache). Omritning är en sökning (`nudge`).

Kontraktet i Klipp:
- En post lever lika länge som kedjan den hör till. Bildregelns `flush` tömmer körningens poster och startar en ny generation. Varje post som rapporterades före flushen hör till en ruta som samma flush kastade.
- En renderares återställning eller avstängning räknas men rensar inget. En avstängning utan flush lämnar rutor i kedjan, till exempel vid ett objektbyte där nästa objekts rutor rapporteras innan det gamla programmet släpps.
- Extra flushar räknas som generationer.
- Att programmet byggs om vid ett objektbyte rensar inget.

**Efter 527, två oberoende räknare.** `PlaybackVideoGraphWrapper` räknar slutförda anrop till den initierade grafens `flush`. Alla grafens ingångar delar räknaren. Renderaren skickar värdet med varje rapport via `KlippFrameTimes`. Bildregeln räknar sina egna flushar per körning.

`CompositionPlayer` kan återanvända grafen över flera kompositioner. Vid första rapporten, innan det finns några poster, sparas därför `graphBase = graphGeneration − flushes`. Därefter krävs `graphGeneration == graphBase + flushes` både när posten läggs in och när den tas. Saknad räknare (−1) eller avvikelse gör körningen ogiltig. Första felet sätts under samma lås som skyddar posterna. Status visar senast rapporterade grafvärde, bas och regelns räknare. En flush efter sista rapporten syns i grafvärdet först vid nästa rapport.

Kontrollen gäller från första rapporten. Den kan inte avgöra vad som hände före den, eller skilja två identiska rutor med samma τ åt om grafen skulle leverera en gammal ruta efter att samma τ har registrerats igen. Därför gäller även följande regler.
- En ruta som når regeln utan sin post i den aktuella generationen gör körningen ogiltig.
- Samma τ rapporterad igen med ett annat objekt eller en annan förskjutning gör också körningen ogiltig. Antagandet "samma τ, samma objekt och förskjutning" kontrolleras över hela körningen.
- Ett återanvänt τ måste alltså ha samma mappning även efter sökning.

**Kontrakt med prototypen på:**

| Användning | Tid |
|---|---|
| Bildruteval: förhandsvisningens `FrameRateEffect` (segment och slot), exportens och delrenderingens `FillPlanner` (slot), frysbildens `HoldPick` | Kanonisk tid **C = Kₙ + (τ − Sₙ)**, per objekt ur objektets egen mappning |
| Befintliga effektklockor | Oförändrat: förhandsvisningen τ, exporten σ och `FillPlanner.sourceOf(σ)` = den **valda** rutans egen τ (inte C) |
| Utgående presentation | Oförändrad: slotregeln; ett objekts sista rutor behålls på sin egen tid (`lastFrameAt`, `nearEnd`, `step` räknas på τ), så Media3 kan avsluta objektet |

**Mappningen:**
- Förhandsvisning: renderaren rapporterar varje ruta innan den lämnas vidare, med:
  - objektets nyckel (objektets egen `PrerollDrop`, skapad för just det objektet i just det bygget)
  - renderarens id
  - antal återställningar
  - period och periodens `positionInWindowUs`

  Sₙ = 0 för period 0, annars `positionInWindowUs` (avsnitt 2.0). Posten ligger i byggets egen körning (`TimeMap.Run`), nycklad på τ, och tas bort när regeln tar rutan; äldre poster rensas samtidigt. Från 527 rensas posterna vid bildregelns kedjeflush, inte vid renderarens återställning (6.3). Två olika poster för samma τ gör körningen ogiltig.
- Export och delrendering: `VideoEncoderGraphInput.onMediaItemChanged` ger varje objekts `KlippFrameFill` den förskjutning Media3 lägger på objektets rutor, innan objektets första ruta. Valet görs på `Kₙ + (pts − förskjutning) + origin`; `sources[]` behåller rutans egen τ.
- Frysbild: `HoldPick.Shown.media3Speed` (taggen får `/f`) räknar rutans tid i objektet som Media3:
  - hastigheten som float, även inom 0,1 % från 1× (`CompositionBuilder.itemSpeed`)
  - Javas avrundning

  Från 527 följer den planens beslut (6.1).
- Saknad mappning:
  - 526 räknade rutan och valde den på sin egen τ.
  - Från 527 är försöket ogiltigt (6.2). Ingen "senaste förskjutning" används.
- Byggen utanför scope får ingen mappning alls, och statusen säger varför (6.1). **Övre lager är inte täckta.**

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

**Mätt på OnePlus, bygge 527 (slutlig kod, `klipp-designtest-527.apk` sha256 d9bc38fc…):**

Minifallet kört om. Varje värde är detsamma som i 526-tabellen ovan:

| | 2× av | 2× på | 1× av | 1× på |
|---|---|---|---|---|
| Slot 47: paus / export / frysbild | 59 / 59 / 60 | **60 / 60 / 60** | 60 / 60 / 60 | 60 / 60 / 60 |
| Slot 24: paus | 31 | 31 | 23 | 23 |
| Uppspelning från 0 mot export (62 slotar) | 0 skiljer | 0 | 0 | 0 |
| Sökning till 1,3 s, sedan spela, mot export (23 slotar) | 1 (slot 39) | 0 | 0 | 0 |
| Delrendering mot helrendering (26 slotar) | 26 | 0 | 0 | 0 |
| Helrendering mot export | 0 | 0 | 0 | 0 |
| Exportens video | = 525 (MD5 och paket-PTS) | = 526 på | = 525 (MD5 och paket-PTS) | = 526 på |
| Körningar | inga | alla prototyp, giltiga, 0 tappade | inga | alla prototyp, giltiga, 0 tappade |

1× av kördes två gånger. Första gången spelade förhandsvisningen en förrenderad bit från injektionstestet: samma innehåll, baslinjens nyckel, så bitar delas mellan projekt. Analysen jämför mot källfilens rutor och gav därför fel värden. Efter tömda renderingar blev värdena de ovan.

**Epokordningen** mättes i spåren för uppspelning från 0, paus, sökning och spela samt sökningar under uppspelning, 2× och 1× med flaggan på:

| Mått | Värde |
|---|---|
| Rapporterade rutor | 2821 (samma buffert rapporteras igen medan sänkan väntar, med samma τ och mappning) |
| Beslutade rutor | 568 |
| Bildregelns flush | 65 |
| Flush följd av renderarens återställning | 65 |
| Extra flush utan återställning | 0 |
| Rutor rapporterade mellan flush och återställning | 0 |
| Återställningar | 101, varav 36 utan flush (objektbyte, avstängning) |
| Beslutade rutor utan post i den aktuella generationen | **0** |

Mätningen stämmer med Media3:s ordning (6.3). Den bevisar inte att ordningen alltid gäller. Därför är kontrollen kvar: en avvikelse blir ett ogiltigt försök och aldrig ett felval. Ordningen och de avvikande fallen (extra flush, avstängning utan flush, programombyggnad, bruten ordning) är tester i `TimeMapTest`.

**Injicerade fel** (1×-projektet med två frysbilder):

| Fall | Resultat |
|---|---|
| Förhandsvisning, miss i pågående körning | Körningen blev ogiltig vid τ 1 633 333. 5 rutor lämnades inte vidare, uppspelningen pausades och en baslinjekörning byggdes. Inga nya körningar kom efter uppspelning igen. |
| Förhandsvisning, konflikt i pågående körning | Körningen blev ogiltig vid τ 1 700 000 ("two mappings"). Ingen ruta beslutades efter det, uppspelningen pausades och en baslinjekörning byggdes. Körningarna var desamma efter 10 s och efter uppspelning igen. |
| Export, miss vid ruta 30 | Misslyckades, ingen fil sparades, en körning utan nytt försök |
| Export, konflikt vid ruta 30 | Misslyckades, ingen fil sparades, en körning utan nytt försök |
| Export, ogiltig efter kodningen | Misslyckades ("made invalid after encoding, before publishing"), ingen fil sparades |
| Delrendering, ogiltig efter kodningen | Misslyckades, ingen fil på telefonen |
| Förrenderad bit, ogiltig efter kodningen | Inte installerad: prototypnyckeln 9dc8… var fortfarande inte klar när prototypen slogs på igen. Därefter gjordes nya nycklar i baslinjen, och alla 7 bitar installerades av baslinjekörningar. |
| Förhandsvisningen ogiltig medan en export kör | Exportens körning förblev prototyp och giltig, filen sparades och var lika med referensexporten (bild och ljud, MD5). Förhandsvisningen fick en ombyggnad i baslinjen; en export ger annars alltid en ombyggnad när den är klar. Körningarna var desamma efter 10 och 20 s. |

Exportens fel visas som Media3:s allmänna "Video frame processing error". Orsaken finns i körningens status och i loggen.

**Scope** (en tom sträcka och en bild i projektet, var med en frysbild i en 2×-bit): samma baslinjeskäl i uppspelning, export, delrendering och frysbildens val, ingen `/f`, och exporten med flaggan på var lika med flaggan av (bild och ljud).

**Inte täckt:** övre lager och flera lager (baslinje), omvända klipp (baslinje), filslut med kortad längd, fler hastigheter än 2× och 1×, andra projekt-fps än 30, Vivo.

