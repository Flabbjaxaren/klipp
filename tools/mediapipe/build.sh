#!/usr/bin/env bash
# Klipp's MediaPipe: the Face Landmarker and Object Detector tasks (classes and JNI library), built from MediaPipe's
# public source – see tools/mediapipe/README.md. Output: third_party/mediapipe/out/mediapipe-tasks-klipp.aar (+ BUILD-INFO.txt).
#
# Needs: the Android SDK (ANDROID_HOME, with platforms;android-36 and build-tools;37.0.0), the NDK r28c
# (ANDROID_NDK_HOME = …/ndk/28.2.13676358), python3, a C/C++ compiler and CMake for the host, and – unless
# KLIPP_MP_OFFLINE=1 – the network for MediaPipe's tag, Bazel and the dependencies Bazel fetches.
#
#   KLIPP_MP_WORK     where the unpacked source, Bazel's output and the downloads go (default third_party/mediapipe/work)
#   KLIPP_MP_CACHE    Bazel's repository cache: every archive Bazel fetches, by SHA-256 (default $KLIPP_MP_WORK/repocache).
#                     The source package carries the one the release was built with.
#   KLIPP_MP_DL       folder holding mediapipe-1.2.3.tar.gz and the Bazel binary (default $KLIPP_MP_WORK/dl)
#   KLIPP_MP_OFFLINE  1: download nothing – the tag, Bazel and every archive must be in KLIPP_MP_DL and KLIPP_MP_CACHE
#   KLIPP_MP_JOBS     Bazel's --jobs (default 8)
#   KLIPP_MP_LOCKFILE Bazel's --lockfile_mode: error (default – resolution exactly as MODULE.bazel.lock), update (CI on
#                     another platform, where module extensions may resolve differently)
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
WORK=${KLIPP_MP_WORK:-$ROOT/third_party/mediapipe/work}
OUT=$ROOT/third_party/mediapipe/out
DL=${KLIPP_MP_DL:-$WORK/dl}
CACHE=${KLIPP_MP_CACHE:-$WORK/repocache}
OFFLINE=${KLIPP_MP_OFFLINE:-0}
JOBS=${KLIPP_MP_JOBS:-8}
LOCK=${KLIPP_MP_LOCKFILE:-error}

# --- pinned inputs -----------------------------------------------------------------------------------------------
MP_VERSION=1.2.3
MP_COMMIT=1b9800ed7baddd397b888eaaaf0c841fe0358241   # the tag v1.2.3
MP_URL=https://github.com/google-ai-edge/mediapipe/archive/refs/tags/v$MP_VERSION.tar.gz
MP_SHA=f61f5e5f1cd291489d20410e83f635e02066e2adf7e2a68e062d0e3c2d5316b5
BAZEL_VERSION=7.7.0                                  # the tag's .bazelversion
case "$(uname -s)-$(uname -m)" in
  Darwin-arm64) BAZEL_BIN=bazel-$BAZEL_VERSION-darwin-arm64; BAZEL_SHA=2533ddc8628a96d1da3c5e99f45442d30fec93ee724316fd9687c78e56a84049 ;;
  Linux-x86_64) BAZEL_BIN=bazel-$BAZEL_VERSION-linux-x86_64; BAZEL_SHA=fe7e799cbc9140f986b063e06800a3d4c790525075c877d00a7112669824acbf ;;
  *) echo "no pinned Bazel $BAZEL_VERSION for $(uname -s)-$(uname -m)" >&2; exit 1 ;;
esac
BAZEL_URL=https://github.com/bazelbuild/bazel/releases/download/$BAZEL_VERSION/$BAZEL_BIN
NDK_REVISION=28.2.13676358                           # r28c – the tag's setup script's NDK line (r28)

sha() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
fetch() {  # fetch <url> <file> <sha256>
  if [ ! -f "$2" ]; then
    [ "$OFFLINE" = 1 ] && { echo "offline, and $2 is missing" >&2; exit 1; }
    curl -fL --retry 3 -o "$2.part" "$1" && mv "$2.part" "$2"
  fi
  local got; got=$(sha "$2")
  [ "$got" = "$3" ] || { echo "$2: SHA-256 $got, expected $3" >&2; exit 1; }
}

# --- tools ----------------------------------------------------------------------------------------------------------
: "${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}"
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to the NDK $NDK_REVISION}"
NDK_GOT=$(sed -n 's/^Pkg.Revision *= *//p' "$ANDROID_NDK_HOME/source.properties" | tr -d '\r')
[ "$NDK_GOT" = "$NDK_REVISION" ] || { echo "ANDROID_NDK_HOME is NDK $NDK_GOT; this build uses $NDK_REVISION" >&2; exit 1; }
[ -d "$ANDROID_HOME/platforms/android-36" ] && [ -d "$ANDROID_HOME/build-tools/37.0.0" ] ||
  { echo "the SDK needs platforms;android-36 and build-tools;37.0.0 (sdkmanager --install …)" >&2; exit 1; }

mkdir -p "$WORK" "$DL" "$CACHE" "$OUT"
fetch "$MP_URL" "$DL/mediapipe-$MP_VERSION.tar.gz" "$MP_SHA"
fetch "$BAZEL_URL" "$DL/$BAZEL_BIN" "$BAZEL_SHA"
chmod +x "$DL/$BAZEL_BIN"

# --- the source: the tag, unpacked afresh, with Klipp's patches -------------------------------------------------------
SRC=$WORK/src
rm -rf "$SRC"; mkdir -p "$SRC"
tar -xzf "$DL/mediapipe-$MP_VERSION.tar.gz" -C "$SRC"
M=$SRC/mediapipe-$MP_VERSION
# nothing prebuilt may come in with the tag: mediapipe_jni_binary would take a lib<name>.so lying in its package
# instead of building it (the tag has none – only an example app's gradle-wrapper.jar, which no build here uses)
PREBUILT=$(cd "$M" && find . -type f \( -name '*.so' -o -name '*.a' -o -name '*.aar' -o -name '*.jar' -o -name '*.dylib' -o -name '*.o' \) \
  ! -path './mediapipe/examples/android/solutions/gradle/wrapper/gradle-wrapper.jar' | sort)
[ -z "$PREBUILT" ] || { echo "prebuilt binaries in the source:" >&2; echo "$PREBUILT" >&2; exit 1; }
for p in "$HERE"/patches/*.patch; do
  echo "== $(basename "$p")"; (cd "$M" && patch -p1 --no-backup-if-mismatch < "$p")
done
# Bazel's module resolution as the release was built (registry files by hash)
cp "$HERE/MODULE.bazel.lock" "$M/MODULE.bazel.lock"

# --- the build ------------------------------------------------------------------------------------------------------
export ANDROID_HOME ANDROID_NDK_HOME
[ "$(uname -s)" = Darwin ] && export BAZEL_NO_APPLE_CPP_TOOLCHAIN=1   # the NDK's toolchain only; no Xcode needed
BZ=("$DL/$BAZEL_BIN" "--output_user_root=$WORK/bazel")
FLAGS=(--config=android_arm64 -c opt --define OPENCV=android_source
  --repository_cache="$CACHE" --repo_env=HERMETIC_PYTHON_VERSION=3.11 --lockfile_mode=$LOCK --jobs="$JOBS")
[ "$(uname -s)" = Darwin ] && FLAGS+=(--repo_env=BAZEL_NO_APPLE_CPP_TOOLCHAIN=1)
[ "$OFFLINE" = 1 ] && FLAGS+=(--repository_disable_download)
PKG=//mediapipe/tasks/java/com/google/mediapipe/tasks/klipp
TARGETS=("$PKG:libmediapipe_tasks_jni_src" "$PKG:mediapipe_java_jars")
cd "$M"
"${BZ[@]}" build "${FLAGS[@]}" "${TARGETS[@]}"
SO=$("${BZ[@]}" cquery "${FLAGS[@]}" "$PKG:libmediapipe_tasks_jni_src" --output=files 2>/dev/null | grep '\.so$')
"${BZ[@]}" cquery "${FLAGS[@]}" "$PKG:mediapipe_java_jars" --output=files 2>/dev/null > "$WORK/jars.txt"
# what went into the library: every external repository its build used (for the license inventory and the source package)
"${BZ[@]}" cquery "${FLAGS[@]}" "deps($PKG:libmediapipe_tasks_jni_src) + deps($PKG:mediapipe_java_jars)" --output=label 2>/dev/null |
  sed -n 's/^@@\{0,1\}\([^/]*\)\/\/.*/\1/p' | sort -u > "$WORK/external-repositories.txt"

# what was linked into the JNI library, by repository (the linker's own list of objects and archives)
PARAMS=$(find -L "$M/bazel-bin/mediapipe/tasks/java/com/google/mediapipe/tasks/klipp" -maxdepth 1 -name '*.so-2.params' | head -1)
grep -o 'external/[^/]*' "$PARAMS" | cut -d/ -f2 | sed 's/^+*//' | sort | uniq -c | sort -rn > "$WORK/linked-repositories.txt"
echo "main repository objects: $(grep -c '^bazel-out/.*/bin/mediapipe/' "$PARAMS")" >> "$WORK/linked-repositories.txt"

# --- the AAR ----------------------------------------------------------------------------------------------------------
python3 "$HERE/package_aar.py" "$M" "$WORK/jars.txt" "$M/$SO" "$OUT/mediapipe-tasks-klipp.aar"
{
  echo "Klipp's MediaPipe (tools/mediapipe/build.sh)"
  echo "MediaPipe       $MP_VERSION, tag commit $MP_COMMIT, $MP_URL sha256 $MP_SHA"
  echo "Bazel           $BAZEL_VERSION ($BAZEL_BIN, sha256 $BAZEL_SHA)"
  echo "NDK             $NDK_GOT"
  echo "Host            $(uname -s) $(uname -m)"
  echo "Flags           ${FLAGS[*]//$CACHE/<repository cache>}"
  echo "Targets         ${TARGETS[*]}"
  for p in "$HERE"/patches/*.patch; do echo "Patch           $(basename "$p") sha256 $(sha "$p")"; done
  echo "MODULE.bazel.lock sha256 $(sha "$HERE/MODULE.bazel.lock")"
  echo "JNI library     sha256 $(sha "$M/$SO") ($(wc -c < "$M/$SO" | tr -d ' ') bytes)"
  echo "AAR             sha256 $(sha "$OUT/mediapipe-tasks-klipp.aar")"
  echo "External repositories used: $(tr '\n' ' ' < "$WORK/external-repositories.txt")"
} > "$OUT/BUILD-INFO.txt"
cp "$WORK/external-repositories.txt" "$WORK/linked-repositories.txt" "$OUT/"
# the archives in the repository cache, by SHA-256: what the source package must carry for an offline build
(cd "$CACHE" && find content_addressable -type f -name file | sort | while read -r f; do echo "$(dirname "$f" | xargs basename) $(wc -c < "$f" | tr -d ' ')"; done) > "$OUT/repository-cache.txt"
echo "Repository cache: $(wc -l < "$OUT/repository-cache.txt" | tr -d ' ') archives (repository-cache.txt)" >> "$OUT/BUILD-INFO.txt"
cat "$OUT/BUILD-INFO.txt"
