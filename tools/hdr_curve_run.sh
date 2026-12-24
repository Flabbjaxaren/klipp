#!/usr/bin/env bash
# Run on a fresh, dedicated gpuTest installation. Select the device via ANDROID_SERIAL.
set -euo pipefail
p=${1:?pass the installed gpuTest application ID}
root=${2:?pass a new output directory}
adb=${ADB:-adb}
case "$p" in se.gendut.klipp.gputest|se.gendut.klipp.gputest.*) ;; *) exit 2 ;; esac
mkdir "$root"
tests=(HlgMonitorTest HdrPreviewTest HdrFilmPairTest HdrSignalTest SdrVideoTest FilmWhiteTest)
if [[ ${3:-} == --dolby ]]; then tests+=(HdrRoundTripTest); fi
for test in "${tests[@]}"; do
    "$adb" shell am instrument -w -r -e class "se.gendut.klipp.$test" -e wideGrade true -e wideFilm true \
        "$p.test/androidx.test.runner.AndroidJUnitRunner" | tee "$root/$test.log"
    grep -q '^OK (1 test)' "$root/$test.log"
    # A skipped test also ends in OK: this check needs a phone that can encode HDR.
    if grep -Eq '^INSTRUMENTATION_STATUS_CODE: -[34]' "$root/$test.log"; then
        echo "$test was skipped: the phone can't make these files" >&2
        exit 1
    fi
done
"$adb" exec-out "run-as $p sh -c 'cd cache/signals && tar cf - hlg.mp4 pq.mp4 hlg-*.mp4 pq-*.mp4 sdr-hlg.mp4 white-*.mp4 *.csv curve.txt'" | tar xf - -C "$root"
python3 "$(dirname "$0")/hdr_curve_check.py" "$root"
