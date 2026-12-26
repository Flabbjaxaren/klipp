#!/usr/bin/env bash
# Fast local feedback for Klipp (macOS, Bash 3.2 compatible). Builds and tests only: never installs, never touches the
# release build or global Gradle settings.
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: tools/dev.sh <mode> [test filters...]

Modes:
  quick                 :app:assembleGpuTest (debug, own application id), with native-library checks
  design                :app:assembleDesignTest (R8, own application id), with native-library checks
  test <filter>...      :app:testDebugUnitTest with one --tests per filter (at least one), e.g.
                        tools/dev.sh test '*FeedbackTest' '*OverlayPlacementTest'
  full                  the ordinary :app:testDebugUnitTest, rerun JVM tests without the build cache

quick and design also run :app:checkNativeLibs and :app:checkMediaPipeRelease and require
lib/arm64-v8a/libklipp_lame.so in the APK. quick, design and test use the local Gradle build cache
(--build-cache, this invocation only); full passes --no-build-cache. Nothing is installed on a device.

Use one build per checkout at a time, including Android Studio. These are development
checks only. Keep tools/release/verify.sh for release verification.

  -h, --help            show this help
EOF
}

die() { echo "dev.sh: $*" >&2; exit 1; }

# run from the repository root, wherever the script is called from
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"
[ -x ./gradlew ] || die "./gradlew not found or not executable in $root"

# exactly one APK in the variant's output folder, and it must carry the MP3 encoder
check_apk() {
  local dir="$1" apk="" n=0 f names
  for f in "$dir"/*.apk; do
    [ -e "$f" ] || continue
    apk="$f"; n=$((n + 1))
  done
  [ "$n" -eq 1 ] || die "expected exactly one APK in $dir, found $n (remove stale ones and rerun)"
  names="$(unzip -Z1 "$apk")" || die "could not list $apk"
  grep -Fxq 'lib/arm64-v8a/libklipp_lame.so' <<< "$names" \
    || die "lib/arm64-v8a/libklipp_lame.so missing in $apk (run tools/lame/fetch.sh and tools/lame/build.sh)"
  echo "dev.sh: OK $apk (libklipp_lame.so present)"
}

[ "$#" -ge 1 ] || { usage >&2; exit 2; }
mode="$1"; shift

# Separate Gradle daemons can otherwise write the same Kotlin caches at once.
case "$mode" in
  quick|design|test|full)
    mkdir -p .gradle
    mkdir .gradle/klipp-dev.lock 2>/dev/null ||
      die "another dev build may be running. Only if none is running: rmdir .gradle/klipp-dev.lock"
    trap 'rmdir .gradle/klipp-dev.lock' EXIT ;;
esac

case "$mode" in
  -h|--help|help)
    usage ;;
  quick)
    [ "$#" -eq 0 ] || die "quick takes no arguments"
    ./gradlew --build-cache :app:checkNativeLibs :app:checkMediaPipeRelease :app:assembleGpuTest
    check_apk app/build/outputs/apk/gpuTest ;;
  design)
    [ "$#" -eq 0 ] || die "design takes no arguments"
    ./gradlew --build-cache :app:checkNativeLibs :app:checkMediaPipeRelease :app:assembleDesignTest
    check_apk app/build/outputs/apk/designTest ;;
  test)
    [ "$#" -ge 1 ] || die "test needs at least one filter, e.g. tools/dev.sh test '*FeedbackTest' (use full for all tests)"
    args=()
    for filter in "$@"; do
      case "$filter" in ''|-*) die "expected a test name or pattern" ;; esac
      args+=(--tests "$filter")
    done
    ./gradlew --build-cache :app:testDebugUnitTest "${args[@]}" ;;
  full)
    [ "$#" -eq 0 ] || die "full takes no arguments"
    ./gradlew --no-build-cache :app:testDebugUnitTest --rerun ;;
  *)
    usage >&2
    die "unknown mode: $mode" ;;
esac
