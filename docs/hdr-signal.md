# Mätning av HDR-export i Klipp

OnePlus 12 (CPH2581, Android 16), 19 december 2026. Lokal kod efter 527. Testet använder en egen tidslinje, CompositionBuilder.buildFull och Exporter.transform med flyttal på. Det går genom videokedjan och HEVC-kodaren fram till den färdiga MP4-filen. Exportdialog, automatiska omförsök, ljud, publicering och skärm ingår inte. Inga ändringar av produktionskoden.

## Resultat

Åtta filer, totalt 360 avkodade rutor. Alla hade väntad storlek, antal rutor, 10-bitars HEVC, begränsat omfång, BT.2020 och väntad överföringsfunktion. Ingen av de två frysbilderna använde Androids reservväg. I de blandade filerna valde första klippet överföringsfunktion.

| Källa och export | Största fel gråfält | Största fel färgfält |
|---|---:|---:|
| PQ behållen | 1,00 | 1,00 |
| HLG behållen | 1,00 | 1,00 |
| PQ till HLG | 1,00 | 1,16 |
| HLG till HLG | 0,00 | 1,00 |
| PQ följd av HLG, ut PQ | 1,00 | 1,00 |
| HLG följd av PQ, ut HLG | 1,39 | 1,09 |
| PQ följd av frysbild, ut HLG | 1,00 | 1,16 |
| HLG följd av frysbild, ut HLG | 0,00 | 1,00 |

Maxima avser 10-bitars kodsteg i Y′, Cb eller Cr, för medelvärdet i mitten av varje fält per ruta jämfört med en RGB-begränsad referens. Frysbilderna skilde högst 0,145 steg från videon för PQ och 0,063 för HLG vid jämförelse av motsvarande rutor. Testmönstret är statiskt och kan inte avslöja val av fel tidpunkt.

### 600-nitsfältet

| Källa | Beräknad källnivå | Behåll HDR | Exportera HLG |
|---|---:|---:|---:|
| PQ | 600,29 | 594,00 | 598,76 |
| HLG | 598,76 | 598,76 | 598,76 |

Nivåerna är beräknade ur kodvärdena för en referensskärm, i cd/m². PQ föll ett kodsteg från 674 till 673 i Behåll HDR. Närmaste källkod skiljer sig från målvärdet på grund av kvantisering. För HLG antar vi 1 000 cd/m² topp, svart 0 och systemgamma 1,2 enligt [ITU-R BT.2100](https://www.itu.int/dms_pubrec/itu-r/rec/bt/R-REC-BT.2100-0-201607-S%21%21PDF-E.pdf). Skärmens verkliga ljus och färg är omätta.

### Mättade högdagrar

Vid PQ till HLG kräver de starkaste röda, gröna och blå fälten minst en RGB-kanal över 1. För blått krävs cirka 1,081. Obegränsad beräkning ger Cb 948, begränsning till RGB 0–1 ger 911,55 och filen gav 912. Skillnaden på cirka 36 steg från det obegränsade värdet syns både vid separat HLG-export och i blandade klipp. Utfallet är förenligt med hård kanalbegränsning. Mätningen säger inte i vilket steg begränsningen sker. Jämför mjuk kompression med nuvarande beteende på verkliga motiv före en eventuell ändring.

## Upprepa

Kör från projektroten. Använd en separat gpuTest-installation på en telefon som kan koda både PQ och HLG. Vid mätningen användes tillfälligt suffix .gputest.hdrsignal527, sedan togs testpaketen bort. Standardbygget använder .gputest. Exemplet nedan förutsätter en ansluten enhet, adb i PATH och att paketen inte finns där sedan tidigare. Inga projekt eller mediefiler behövs.

```sh
set -e
./gradlew assembleGpuTest assembleGpuTestAndroidTest
p=se.gendut.klipp.gputest
adb install app/build/outputs/apk/gpuTest/app-gpuTest.apk
adb install app/build/outputs/apk/androidTest/gpuTest/app-gpuTest-androidTest.apk
out=$(mktemp -d)
adb shell am instrument -w -e class se.gendut.klipp.HdrSignalTest "$p.test/androidx.test.runner.AndroidJUnitRunner" > "$out/run.log"
grep 'OK (1 test)' "$out/run.log"
for f in hlg pq hlg-keep pq-keep hlg-hlg pq-hlg hlg-mixed pq-mixed hlg-freeze pq-freeze \
  hlg-identity pq-identity hlg-sat pq-sat hlg-lut pq-lut hlg-hsl pq-hsl hlg-drt pq-drt hlg-film pq-film; do
  adb exec-out run-as "$p" cat "cache/signals/$f.mp4" > "$out/$f.mp4"
done
python3 tools/hdr_grades.py "$out"
echo "$out"
```

Python 3, ffprobe och ffmpeg krävs. Testfilerna finns i app/src/androidTest/assets/signals. För att skapa om dem med libx265 kör `python3 tools/hdr_signal.py generate` före bygget. 640 × 512, 30 fps. Varje plats på 128 × 128 mäts i centrala 32 × 32 luminanspixlar och motsvarande 16 × 16 kromapixlar. Testet verifierar även indata på dator och telefon byte för byte. Resultatet sparas i results.json. Fälten unbounded och expected visar före respektive efter RGB-begränsning. Vid mer än tre kodstegs fel mot begränsad referens eller mellan video och frysbild avslutas analysen med fel. Tre steg är ett lokalt valt regressionsmått. Ett kontrollförsök med fel videoinnehåll men rätt metadata gav väntat fel.

## Fortsättning med gradering

De åtta grundfallen kompletterades med tolv graderade exporter. Se [HDR-gradering](hdr-grades.md). Analysen i hdr_grades.py kör först grundfallen. För en äldre mätning med enbart grundfallen används python3 tools/hdr_signal.py measure följt av sökvägen till mappen.
