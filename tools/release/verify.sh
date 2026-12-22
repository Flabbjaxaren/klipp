#!/bin/bash
# tools/release/verify.sh – a release candidate's build and checks, run in a clean checkout of the commit to release
# (a git worktree). Stops at the first failure.
#
#   1. the engine bridge (cargo ndk) and the ProRes import library (tools/ffmpeg/build.sh) – both built, never committed
#   2. the host tool (tools/ffmpeg/build.sh --host) and all nine ProRes test files (tools/ffmpeg/test-media.txt),
#      required: KLIPP_REQUIRE_TEST_MEDIA=1 makes a missing one fail the generator, the test task and the tests
#   3. the JVM unit tests, forced to run, counted by tools/release/test_counts.py (in all, passed, failed, errors,
#      skipped – each skipped test listed with its reason)
#   4. the engine bridge's Rust tests with their generated media (as CI makes them), counted (passed, failed, ignored)
#   5. lint (no errors), the API-cast gate's self-test, and the release APK – assembleRelease runs the gate
#      (apiCastScanRelease) on R8's output with the mapping of the same run; the APK is scanned once more afterwards
#   6. no builder paths (/Users/, the checkout's own) in the APK
#
# Klipp's MediaPipe (tools/mediapipe/build.sh, a long Bazel build of its own) must be built in the checkout first.
# Needs: the Android SDK and NDKs, Rust with cargo-ndk, a full ffmpeg (prores_ks, libx264, libx265), curl, python3.
set -euo pipefail
cd "${1:-.}"
ROOT=$(pwd)
export PATH="$HOME/.cargo/bin:$PATH" ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
[ -f third_party/mediapipe/out/mediapipe-tasks-klipp.aar ] || { echo "Klipp's MediaPipe isn't built: tools/mediapipe/build.sh" >&2; exit 1; }
TMP=$(mktemp -d -t klipp-verify); trap 'rm -rf "$TMP"' EXIT

echo "== 1. engine bridge, MP3 and ProRes libraries"
(cd rust && RUSTFLAGS="--remap-path-prefix=$HOME=~" cargo ndk -t arm64-v8a --platform 29 -o ../app/src/main/jniLibs build --release 2>&1 | tail -2)
bash tools/ffmpeg/build.sh 2>&1 | tail -2
bash tools/lame/fetch.sh
bash tools/lame/build.sh 2>&1 | tail -2
ls -la app/src/main/jniLibs/arm64-v8a/

echo "== 2. host tool and the ProRes test media (all required)"
bash tools/ffmpeg/build.sh --host 2>&1 | tail -1
export KLIPP_REQUIRE_TEST_MEDIA=1 KLIPP_PRORES_MEDIA="$TMP/promedia"
bash tools/ffmpeg/make_test_media.sh "$KLIPP_PRORES_MEDIA" > "$TMP/media.log" 2>&1 || { cat "$TMP/media.log"; exit 1; }
echo "$(ls "$KLIPP_PRORES_MEDIA" | wc -l | tr -d ' ') files in $KLIPP_PRORES_MEDIA"

echo "== 3. JVM unit tests"
rm -rf app/build/test-results/testDebugUnitTest   # no earlier run's results can be counted for this one
# (a failing test fails the task: the counts below decide, from the results of this run only)
./gradlew -q testDebugUnitTest --rerun > "$TMP/unit.log" 2>&1 || { grep -v "^w:" "$TMP/unit.log" | tail -8 || true; }
python3 tools/release/test_counts.py app/build/test-results/testDebugUnitTest

echo "== 4. Rust tests (engine bridge)"
M="$TMP/rustmedia"; mkdir -p "$M"
( cd "$M"
  for n in a b c; do
    ffmpeg -loglevel error -f lavfi -i testsrc=size=1280x720:rate=25:duration=10 -f lavfi -i sine=frequency=440:duration=10 \
      -c:v libx264 -pix_fmt yuv420p -c:a aac -shortest "klipp_$n.mp4"
  done
  ffmpeg -loglevel error -f lavfi -i "sine=frequency=300:duration=8,volume='if(lt(mod(t,4),2),1,0)':eval=frame" -c:a aac tal.m4a
  ffmpeg -loglevel error -f lavfi -i testsrc=size=1280x720:rate=25:duration=10 -f lavfi -i sine=frequency=440:duration=10 \
    -f lavfi -i sine=frequency=660:duration=10 -f lavfi -i sine=frequency=880:duration=10 \
    -map 0 -map 1 -map 2 -map 3 -c:v libx264 -pix_fmt yuv420p -c:a aac three.mov
  DF=https://raw.githubusercontent.com/Rikorose/DeepFilterNet/7b14b895fe7fc42cab72b4a4c1e49c982bd6404b/assets
  curl -sSfL "$DF/clean_freesound_33711.wav" -o df_clean.wav
  curl -sSfL "$DF/noise_freesound_2530.wav" -o df_noise_stereo.wav
  sha() { if command -v sha256sum >/dev/null; then sha256sum -c -; else shasum -a 256 -c -; fi; }
  echo "2d885e9f45c0f9381aee09a397ecd160aff1875ffb75ebe2217d21c3511b0d5d  df_clean.wav" | sha
  echo "cc774d58170fc5b8f143345ef8ff31583feef71f23f447336fdd56c8478d8a8a  df_noise_stereo.wav" | sha
  ffmpeg -loglevel error -i df_noise_stereo.wav -ac 1 -c:a pcm_s16le df_noise.wav )
(cd rust && KLIPP_TEST_MEDIA="$M" cargo test --release 2>&1) > "$TMP/rust.log" || true
grep -E '^test result' "$TMP/rust.log" | python3 -c '
import re, sys
p = f = i = 0
for l in sys.stdin:
    m = re.search(r"(\d+) passed; (\d+) failed; (\d+) ignored", l)
    if m: p += int(m[1]); f += int(m[2]); i += int(m[3])
print(f"Rust tests: {p + f + i} in all, {p} passed, {f} failed, {i} ignored")
sys.exit(1 if f or p == 0 else 0)' || { grep -E 'FAILED|panicked|error(\[|:)' "$TMP/rust.log" | head -20; exit 1; }

echo "== 5. lint, the API-cast gate's self-test and the release APK (with the gate)"
rm -f app/build/reports/lint-results-release.xml
./gradlew -q lintRelease > "$TMP/lint.log" 2>&1 || { grep -v "^w:" "$TMP/lint.log" | tail -8 || true; }
E=$(grep -c 'severity="Error"' app/build/reports/lint-results-release.xml || true)
echo "lint errors: $E"; [ "$E" = 0 ]
python3 tools/api-casts/selftest.py
APK=app/build/outputs/apk/release/app-release.apk
rm -f "$APK"
# (Gradle's own exit status decides; -q prints only warnings, which are left out here)
./gradlew -q assembleRelease > "$TMP/assemble.log" 2>&1 || { grep -v "^w:" "$TMP/assemble.log" | tail -20; exit 1; }
# (the gate ran inside the build on R8's dex; the APK itself, with the mapping R8 wrote, once more – it must pass)
python3 tools/api-casts/scan.py "$APK" app/build/intermediates/mapping/release/minifyReleaseWithR8/mapping.txt --min 29 | grep -v "(guarded)"
ls -la "$APK"; shasum -a 256 "$APK"

echo "== 6. no builder paths in the APK"
unzip -o -q "$APK" -d "$TMP/apk"
if grep -rlE "/Users/|$ROOT" "$TMP/apk" | head -5 | grep -q .; then echo "builder paths found" >&2; exit 1; fi
echo "none"
echo "== verified"
