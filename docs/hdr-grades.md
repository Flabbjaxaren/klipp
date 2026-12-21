# HDR-gradering i Klipp efter 527

OnePlus 12, Android 16, 19 december 2026. Slutkörningen omfattade 20 HEVC-exporter, 1 080 bildrutor och 20 testfält per ruta. De 74 riktade enhetstesterna för HLG, HDR och exportplan gick igenom.

## Vad händer med en högdager på cirka 600 nits?

Båda testklippen innehåller samma avsedda gråskala med olika överföringsfunktioner. Tabellen visar beräknad luminans i HLG-exporten för 600-nitsfältet. Vi använder en referensskärm på 1 000 nits och gamma 1,2. Värden för färgade fält ingår i JSON. Vid färgförskjutning i en grå yta är omräkningen från Y′ en uppskattning av grånivån.

| Gradering | PQ-källa | HLG-källa |
|---|---:|---:|
| Ograderad | 598,8 | 598,8 |
| Mättnad +5 % | 594,4 | 598,8 |
| Neutral LUT | 179,3 | 122,0 |
| HSL, nyans till mättnad | 179,3 | 122,0 |
| Teal & Orange | 183,1 | 128,6 |
| Portra 400 med Endura | 122,8 | 109,8 |
| OpenDRT med Rec.709-ingång | 127,8 | 80,4 |

En neutral LUT ändrar inga värden inom dess domän. Att noden är aktiv gör ändå att Klipp tonmappar till SDR före graderingen. HLG och PQ går genom olika funktioner i Media3:s fragmentprogram. Denna skillnad syns även i HSL-fallet. Vid mättnad +5 % bevaras i stort sett gråskalan genom den utökade flyttalsvägen.

OpenDRT med Rec.709-ingång arbetar här på den tonmappade bilden. Det kan skapa nya HDR-högdagrar. Det betyder inte att den ursprungliga HDR-signalen går genom oförändrad. Exportdialog och kvitto upplyser nu om detta på svenska och engelska när en HDR-källa går via avslutande OpenDRT. Loggmaterial testades inte.

## Separat försök med gemensam kurva

I ett tillfälligt bygge omvandlades HLG till linjärt visningsljus för 1 000 nits innan samma tonmappning som för PQ. Neutral LUT gav då 179,3 nits för båda 600-nitsfälten och 75,2 nits för båda 203-nitsfälten. Det visar att tonmappningen förklarar skillnaden. Försöket avgör inte vilken återgivning som passar en viss film bäst.

Med gamla frysbilder kvar efter bytet blev största skillnaden mellan video och frysbild 130 kodsteg för HLG med OpenDRT. Med ny cache blev den högst 1,0 steg över samtliga graderingar. Vid ett framtida byte bör cacheversionerna för frysbilder, proxyer, nodcache och förrenderade bitar ses över. Projektets tidigare färgåtergivning behöver kunna bevaras. Försökets färgkurva är inte införd i appen.

## Täckning

Varje graderad export består av en sekund video följd av en sekund frysbild vid 0,5 s med samma gradering. Största uppmätta skillnaden med ordinarie kod var 0,67 kodsteg mellan fältmedel per ruta. Filmtestet stänger av korn, glare och halation. Kontrollerna fångar bland annat stora avvikelser vid frysbilden, ändrad gråskala vid mättnadsjustering och överskridet SDR-vitt i gråfälten på SDR-vägarna. Tre kodsteg är en vald lokal tolerans. Testet avser filens signal och kontrollerar inte skärmens luminans, färgprecision mot en fristående OpenDRT-implementation, förhandsvisning, kameramaterial eller andra telefoner.

[Metod och körinstruktioner](hdr-signal.md)
