#!/bin/bash
# The Corresponding Source of a Klipp release as one archive: the repository at the release's commit, the source of
# every Rust crate linked into libklipp_bridge.so (vendored, so it builds offline), the source jars of the Maven
# libraries in the APK, FFmpeg's release tarball (libklipp_prores.so), the build scripts, and instructions. See
# docs/source-release.md.
#
#   tools/source-release/make_source_package.sh <git ref, e.g. v0.20.0-beta.1> <output dir> <the release's APK>
#
# Three archives: <name>.tar.gz (the repository and the sources above), <name>-mediapipe.tar.gz (the inputs of Klipp's
# MediaPipe build – tools/mediapipe – for an offline build) and <name>-onnxruntime.tar.gz (ONNX Runtime's C/C++
# source and the dependency archives it compiles in). Every native library in the APK must have its source named in
# tools/source-release/native-sources.json (NATIVE-LIBRARIES.txt in the package), or the packaging stops.
#
# Needs: git, cargo, python3, network access (crates and Maven source jars are fetched). Writes
# <output dir>/klipp-<version>-source.tar.gz and its .sha256. Never includes keys or local settings: the archive is
# built from `git archive` of a committed ref, plus downloaded third-party source.
#
# Two commits are recorded: SOURCE_COMMIT – <git ref>, the app's source (what the APK was built from) – and
# PACKAGER_COMMIT – the commit of this script and its lists (upstream-sources.json, BUILDING-FROM-SOURCE.md), which may
# be newer: a package can be made again for the same release with a corrected packager. The packager must be committed.
# Known gaps (code in the APK for which sufficiently corresponding source wasn't found, upstream-sources.json "gap_doc") are written to
# SOURCE-GAPS.md, and the packaging stops on them unless KLIPP_ACCEPT_SOURCE_GAPS=1 says they are known and accepted.
set -euo pipefail
REF=${1:?git ref}
OUTDIR=${2:?output dir}
APK=$(cd "$(dirname "${3:?the release APK}")" && pwd)/$(basename "$3")
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
COMMIT=$(git -C "$ROOT" rev-parse "$REF^{commit}")
PACKAGER=$(git -C "$ROOT" rev-parse HEAD)
[ -z "$(git -C "$ROOT" status --porcelain --untracked-files=no -- tools/source-release docs)" ] || { echo "the packager (tools/source-release, docs) has uncommitted changes – commit it first, its commit is recorded" >&2; exit 1; }
VERSION=$(git -C "$ROOT" show "$COMMIT:app/build.gradle.kts" | sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' | head -1)
NAME="klipp-$VERSION-source"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$OUTDIR"
OUTDIR=$(cd "$OUTDIR" && pwd)
PKG="$WORK/$NAME"

echo "== repository at $COMMIT ($VERSION)"
git -C "$ROOT" archive --format=tar --prefix="$NAME/" "$COMMIT" | tar -x -C "$WORK"
echo "$COMMIT" > "$PKG/SOURCE_COMMIT"
echo "$PACKAGER" > "$PKG/PACKAGER_COMMIT"

echo "== Rust crates (cargo vendor)"
mkdir -p "$PKG/rust/.cargo"
# where cargo finds each crate before vendoring (git dependencies: their checkouts)
(cd "$PKG/rust" && cargo metadata --locked --format-version 1 --filter-platform aarch64-linux-android) > "$WORK/meta.json"
(cd "$PKG/rust" && cargo vendor --locked --versioned-dirs vendor > .cargo/config.toml)
# `cargo vendor` copies a git dependency's crate folder only. A crate may include files from elsewhere in its repository
# (filmcraft-text embeds FilmCraft's assets/fonts with include_bytes!("../../../assets/fonts/…")): copy every such file
# to the place the vendored crate looks for it, and keep each git dependency's whole repository at its pinned commit.
python3 - "$WORK/meta.json" "$PKG/rust/vendor" "$PKG/third_party-sources/git" <<'EOF'
import json, os, re, shutil, subprocess, sys
meta, vendor, gitdir = json.load(open(sys.argv[1])), sys.argv[2], sys.argv[3]
inc = re.compile(r'include_(?:bytes|str)!\(\s*"([^"]+)"\s*\)')
repos = {}
for p in meta["packages"]:
    src = p.get("source") or ""
    if not src.startswith("git+"):
        continue
    crate = os.path.dirname(p["manifest_path"])
    root = crate
    while root != "/" and not os.path.exists(os.path.join(root, ".git")) and not os.path.exists(os.path.join(root, "Cargo.lock")):
        root = os.path.dirname(root)
    repos[src.split("#")[0]] = (root, src)
    vdir = os.path.join(vendor, f"{p['name']}-{p['version']}")
    for dp, _, fs in os.walk(os.path.join(crate, "src")):
        for f in fs:
            if not f.endswith(".rs"):
                continue
            rel_dir = os.path.relpath(dp, crate)
            for path in inc.findall(open(os.path.join(dp, f), encoding="utf-8", errors="replace").read()):
                orig = os.path.normpath(os.path.join(dp, path))
                dest = os.path.normpath(os.path.join(vdir, rel_dir, path))
                if os.path.commonpath([dest, vdir]) != vdir and os.path.isfile(orig):
                    os.makedirs(os.path.dirname(dest), exist_ok=True)
                    shutil.copyfile(orig, dest)
                    print("outside its crate:", os.path.relpath(dest, os.path.dirname(vendor)))
os.makedirs(gitdir, exist_ok=True)
for url, (root, src) in sorted(repos.items()):
    rev = src.split("#")[-1]
    name = url.rstrip("/").split("/")[-1].split("?")[0]
    out = os.path.join(gitdir, f"{name}-{rev[:12]}.tar.gz")
    # the checkout cargo used, as a whole repository snapshot (license files, NOTICE, ATTRIBUTION, assets)
    subprocess.run(["tar", "-czf", out, "--exclude=.git", "-C", os.path.dirname(root), os.path.basename(root)], check=True)
    print("repository snapshot:", os.path.basename(out), "from", url, rev)
EOF

echo "== Maven libraries' source jars (releaseRuntimeClasspath)"
# the dependency list is resolved from the archived build files, so it matches the release
(cd "$PKG" && ./gradlew -q --no-daemon :app:dependencies --configuration releaseRuntimeClasspath) > "$WORK/deps.txt"
python3 - "$WORK/deps.txt" "$PKG/third_party-sources/maven" "$ROOT" "$PKG" <<'EOF'
import hashlib, json, os, re, subprocess, sys
deps, out, root, pkg = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
os.makedirs(out, exist_ok=True)
coords = set()
for line in open(deps):
    line = line.rstrip()
    if line.endswith("(c)") or "project" in line:  # version constraints are not dependencies
        continue
    m = re.search(r"([A-Za-z0-9_.-]+):([A-Za-z0-9_.-]+)(?::([0-9][^ ]*?))?(?: -> ([0-9][^ ]*))?(?: \(\*\))?\s*$", line)
    if m and (m.group(3) or m.group(4)):
        g, a, v, v2 = m.groups(); coords.add((g, a, v2 or v))
missing = []
for g, a, v in sorted(coords):
    name = f"{a}-{v}-sources.jar"
    for base in ("https://dl.google.com/dl/android/maven2", "https://repo1.maven.org/maven2"):
        dst = os.path.join(out, f"{g}__{name}")
        if subprocess.run(["curl", "-sfL", "-m", "120", "-o", dst, f"{base}/{g.replace('.', '/')}/{a}/{v}/{name}"]).returncode == 0:
            break
        if os.path.exists(dst):
            os.remove(dst)
    else:
        missing.append(f"{g}:{a}:{v}")
def artifact(base, g, a, v, ext, dst):
    """Downloads one artifact file; True only when it was found (a 404 is no file, never 'no classes')."""
    return subprocess.run(["curl", "-sfL", "-m", "180", "-o", dst, f"{base}/{g.replace('.', '/')}/{a}/{v}/{a}-{v}.{ext}"]).returncode == 0

def code_in(path, aar):
    """(classes, native libraries) in a jar, or in an AAR's classes.jar and jni/."""
    names = subprocess.run(["unzip", "-Z1", path], capture_output=True, text=True).stdout.split()
    if not aar:
        return sum(n.endswith(".class") for n in names), 0
    natives = sum(n.startswith("jni/") and n.endswith(".so") for n in names)
    inner = path + ".classes.jar"
    with open(inner, "wb") as f:
        subprocess.run(["unzip", "-p", path, "classes.jar"], stdout=f)
    classes = subprocess.run(["unzip", "-Z1", inner], capture_output=True, text=True).stdout.count(".class")
    os.remove(inner)
    return classes, natives

upstream = json.load(open(os.path.join(root, "tools/source-release/upstream-sources.json")))
updir = os.path.join(os.path.dirname(out), "upstream")
fetched = {}
unexplained = []
gaps = []

def why(coord):
    """What an artifact without a source jar is – told apart: no code at all (a BOM, an empty jar), or code that is
    in the APK, whose source must then come from upstream-sources.json (fetched and checked here)."""
    g, a, v = coord.split(":")
    base = pom = None
    for b in ("https://dl.google.com/dl/android/maven2", "https://repo1.maven.org/maven2"):
        p = subprocess.run(["curl", "-sfL", "-m", "60", f"{b}/{g.replace('.', '/')}/{a}/{v}/{a}-{v}.pom"], capture_output=True, text=True)
        if p.returncode == 0:
            base, pom = b, p.stdout; break
    if base is None:
        unexplained.append(coord); return "NOT EXPLAINED: no POM found"
    pk = re.search(r"<packaging>([^<]+)</packaging>", pom)
    packaging = pk.group(1).strip() if pk else "jar"
    if packaging == "pom":
        return "NO CODE – bill of materials (packaging pom): version numbers only; nothing of it is in the APK"
    probe = os.path.join(out, ".probe." + ("aar" if packaging == "aar" else "jar"))
    if not artifact(base, g, a, v, "aar" if packaging == "aar" else "jar", probe):
        unexplained.append(coord); return f"NOT EXPLAINED: its {packaging} could not be downloaded to look inside"
    classes, natives = code_in(probe, packaging == "aar")
    os.remove(probe)
    if classes == 0 and natives == 0:
        return f"NO CODE – {packaging} without classes or native libraries (only META-INF); nothing of it is in the APK"
    u = upstream.get(coord)
    if not u:
        unexplained.append(coord)
        return f"NOT EXPLAINED: {classes} classes, {natives} native libraries in the APK and no source jar – add its source to tools/source-release/upstream-sources.json"
    dst = os.path.join(updir, u["file"])
    if u["file"] not in fetched:
        os.makedirs(updir, exist_ok=True)
        subprocess.run(["curl", "-sfL", "-m", "900", "-o", dst, u["url"]], check=True)
        got = hashlib.sha256(open(dst, "rb").read()).hexdigest()
        if got != u["sha256"]:
            unexplained.append(coord)
            return f"NOT EXPLAINED: {u['file']} has SHA-256 {got}, expected {u['sha256']}"
        fetched[u["file"]] = got
    if u.get("gap_doc"):
        gaps.append((coord, u))
        return (f"CODE IN THE APK – SOURCE INCOMPLETE ({classes} classes, {natives} native libraries; no source jar, and the complete "
                f"corresponding source of this binary has not been identified – see SOURCE-GAPS.md). Nearest public counterpart, NOT the verified source: "
                f"third_party-sources/upstream/{u['file']} (SHA-256 {u['sha256']}) = {u['source']}. {u['note']}")
    return (f"CODE IN THE APK ({classes} classes, {natives} native libraries; the publisher puts out no source jar) – its source: "
            f"third_party-sources/upstream/{u['file']} (SHA-256 {u['sha256']}) = {u['source']}. {u['note']}")

with open(os.path.join(out, "MISSING.txt"), "w") as f:
    f.write("Maven artifacts on the release runtime classpath without a published source jar, told apart:\n"
            "  NO CODE – nothing of the artifact is in the APK, so there is no source to give;\n"
            "  CODE IN THE APK – the artifact's code ships in the APK; its source is included from upstream (third_party-sources/upstream/);\n"
            "  CODE IN THE APK – SOURCE INCOMPLETE – its code ships in the APK but sufficiently corresponding source has not been identified (SOURCE-GAPS.md).\n"
            "Every line must say one of the three (the packaging stops otherwise).\n\n")
    f.write("".join(f"{m}: {why(m)}\n" for m in missing))
if unexplained:
    print("Maven artifacts without an explained source:", ", ".join(unexplained)); sys.exit(1)
if gaps:
    with open(os.path.join(pkg, "SOURCE-GAPS.md"), "w") as f:
        f.write("# Known gaps in this Corresponding Source\n\nThis package is NOT complete. The parts below ship in the APK, but "
                "we have not been able to identify and provide sufficiently corresponding source for them; what is known, and the nearest public source "
                "included, follows.\n\n")
        f.write("".join(f"- `{c}`: {u['gap']}\n" for c, u in gaps) + "\n")
        for doc in sorted({u["gap_doc"] for _, u in gaps}):
            f.write("---\n\n" + open(os.path.join(root, doc)).read() + "\n")
    print("SOURCE INCOMPLETE:", ", ".join(c for c, _ in gaps), "– see SOURCE-GAPS.md")
    if os.environ.get("KLIPP_ACCEPT_SOURCE_GAPS") != "1":
        print("stopped: known source gaps; set KLIPP_ACCEPT_SOURCE_GAPS=1 only to make a package that says it is incomplete"); sys.exit(2)
print(f"{len(coords) - len(missing)} source jars, {len(missing)} without (see MISSING.txt)")
EOF

# the dependency listing above leaves Gradle's own folders behind: not source
rm -rf "$PKG/.gradle" "$PKG/build" "$PKG/app/build" "$PKG/third_party/"*/build "$PKG/local.properties"

echo "== FFmpeg release tarball (libklipp_prores.so, LGPL-2.1-or-later: its source + the build script = relinkable)"
# the version, hash and address the archived build script pins (a release without tools/ffmpeg has none)
if [ -f "$PKG/tools/ffmpeg/build.sh" ]; then
  FF_VERSION=$(sed -n 's/^FFMPEG_VERSION=//p' "$PKG/tools/ffmpeg/build.sh")
  FF_SHA=$(sed -n 's/^FFMPEG_SHA256=//p' "$PKG/tools/ffmpeg/build.sh")
  FF_TAR="ffmpeg-$FF_VERSION.tar.xz"
  mkdir -p "$PKG/third_party-sources/ffmpeg"
  # (the copy a local build already downloaded and checked, else the release site)
  if [ -f "$ROOT/tools/ffmpeg/build/$FF_TAR" ]; then cp "$ROOT/tools/ffmpeg/build/$FF_TAR" "$PKG/third_party-sources/ffmpeg/"
  else curl -sSfL -o "$PKG/third_party-sources/ffmpeg/$FF_TAR" "https://ffmpeg.org/releases/$FF_TAR"; fi
  GOT=$( (command -v sha256sum >/dev/null && sha256sum "$PKG/third_party-sources/ffmpeg/$FF_TAR" || shasum -a 256 "$PKG/third_party-sources/ffmpeg/$FF_TAR") | cut -d' ' -f1)
  [ "$GOT" = "$FF_SHA" ] || { echo "FFmpeg tarball hash $GOT, expected $FF_SHA" >&2; exit 1; }
  echo "$FF_TAR  (sha256 $FF_SHA)"
fi

if [ -f "$PKG/tools/lame/fetch.sh" ]; then
  mkdir -p "$PKG/third_party"
  if [ -f "$ROOT/third_party/lame-3.100.tar.gz" ]; then cp "$ROOT/third_party/lame-3.100.tar.gz" "$PKG/third_party/"; fi
  bash "$PKG/tools/lame/fetch.sh"
fi

echo "== native libraries in the APK, each with its source"
python3 - "$APK" "$ROOT" "$PKG" "$NAME" <<'EOF'
import hashlib, json, os, struct, sys, zipfile
apk, root, pkg, name = sys.argv[1:5]
table = json.load(open(os.path.join(root, "tools/source-release/native-sources.json")))
z = zipfile.ZipFile(apk)
libs = sorted(n for n in z.namelist() if n.startswith("lib/") and n.endswith(".so"))

def load_end(b):
    """End of the ELF's loaded segments (code and data); what follows – symbols, section names – the APK build's
    stripping may rewrite."""
    phoff, = struct.unpack_from("<Q", b, 0x20); phentsize, phnum = struct.unpack_from("<HH", b, 0x36)
    end = 0
    for i in range(phnum):
        o = phoff + i * phentsize
        if struct.unpack_from("<I", b, o)[0] == 1:  # PT_LOAD
            off, = struct.unpack_from("<Q", b, o + 8); filesz, = struct.unpack_from("<Q", b, o + 32)
            end = max(end, off + filesz)
    return end

lines, unknown = [], []
for n in libs:
    base, b = os.path.basename(n), z.read(n)
    e = table.get(base)
    if not e:
        unknown.append(n); continue
    extra = ""
    if e.get("check") == "mediapipe":
        built = zipfile.ZipFile(os.path.join(root, "third_party/mediapipe/out/mediapipe-tasks-klipp.aar")).read("jni/arm64-v8a/libmediapipe_tasks_jni.so")
        k = load_end(built)
        if k == 0 or b[:k] != built[:k]:
            sys.exit(f"{n} is not the library tools/mediapipe built (third_party/mediapipe/out): build the APK from it")
        extra = (f"\n  = tools/mediapipe's build (sha256 {hashlib.sha256(built).hexdigest()}): identical in its loaded segments "
                 f"(the first {k} bytes); the APK build's stripping rewrote only what follows them")
    lines.append(f"{n}  sha256 {hashlib.sha256(b).hexdigest()}\n  {e['kind']}: {e['source'].replace('<package>', name)}{extra}\n")
if unknown:
    sys.exit("native libraries without a known source – add them to tools/source-release/native-sources.json: " + ", ".join(unknown))
open(os.path.join(pkg, "NATIVE-LIBRARIES.txt"), "w").write(
    "The native libraries in the APK, and where each one's source is in this Corresponding Source:\n\n" + "\n".join(lines))
print(f"{len(libs)} native libraries, each with its source")
EOF

sha() { (command -v sha256sum >/dev/null && sha256sum "$1" || shasum -a 256 "$1") | cut -d' ' -f1; }

echo "== Klipp's MediaPipe build: its inputs ($NAME-mediapipe.tar.gz)"
MP_OUT=$ROOT/third_party/mediapipe/out
MP_CACHE=${KLIPP_MP_CACHE:-$ROOT/third_party/mediapipe/work/repocache}
MP_DL=${KLIPP_MP_DL:-$ROOT/third_party/mediapipe/work/dl}
MPKG=$WORK/$NAME-mediapipe
mkdir -p "$MPKG"
for f in BUILD-INFO.txt linked-repositories.txt external-repositories.txt repository-cache.txt; do cp "$MP_OUT/$f" "$MPKG/"; done
MP_VERSION=$(sed -n 's/^MP_VERSION=//p' "$PKG/tools/mediapipe/build.sh")
MP_SHA=$(sed -n 's/^MP_SHA=//p' "$PKG/tools/mediapipe/build.sh")
cp "$MP_DL/mediapipe-$MP_VERSION.tar.gz" "$MPKG/"
[ "$(sha "$MPKG/mediapipe-$MP_VERSION.tar.gz")" = "$MP_SHA" ] || { echo "MediaPipe tarball: wrong SHA-256" >&2; exit 1; }
python3 - "$MP_CACHE" "$MPKG/repocache" "$MPKG/repository-cache.txt" <<'EOF'
import hashlib, os, shutil, sys
src, dst, listing = sys.argv[1:4]
n = size = 0
for line in open(listing):
    h, _ = line.split()
    f = os.path.join(src, "content_addressable", "sha256", h, "file")
    if hashlib.sha256(open(f, "rb").read()).hexdigest() != h:
        sys.exit(f"repository cache: {h} doesn't match its content")
    # the whole entry: the archive and Bazel's canonical-id markers (id-…), without which an http_archive that has
    # no canonical_id of its own (its URLs then are its id) misses the cache
    shutil.copytree(os.path.dirname(f), os.path.join(dst, "content_addressable", "sha256", h), dirs_exist_ok=True)
    n += 1; size += os.path.getsize(f)
print(f"repository cache: {n} archives, {size / 1e6:.0f} MB, each checked against its SHA-256")
EOF
cat > "$MPKG/README.txt" <<TXT
The inputs of Klipp's MediaPipe build (libmediapipe_tasks_jni.so and MediaPipe's classes in the APK), for
$NAME.tar.gz. The build script, Klipp's patches and Bazel's module lock are in that package's tools/mediapipe/.

  mediapipe-$MP_VERSION.tar.gz   MediaPipe's tag v$MP_VERSION as GitHub serves it (SHA-256 $MP_SHA)
  repocache/                 Bazel's repository cache: every archive the release's build fetched, each named by its
                             SHA-256 (repository-cache.txt) – TensorFlow Lite, XNNPACK, Abseil, protobuf, OpenCV,
                             FlatBuffers, Eigen and the rest, and Bazel's own rules, JDK and Python
  BUILD-INFO.txt             the release build's record: versions, flags, patches, the JNI library's and AAR's SHA-256
  linked-repositories.txt    what was linked into the JNI library, by repository (from the linker's own input list)
  external-repositories.txt  every repository the build used (also build tools)

Offline build (Bazel 7.7.0 from github.com/bazelbuild/bazel/releases, by the SHA-256 in build.sh; Android SDK and NDK as
tools/mediapipe/README.md says):
  KLIPP_MP_DL=<a folder with mediapipe-$MP_VERSION.tar.gz and the Bazel binary> KLIPP_MP_CACHE=<this folder>/repocache \\
  KLIPP_MP_OFFLINE=1 tools/mediapipe/build.sh
TXT
tar -C "$WORK" -czf "$OUTDIR/$NAME-mediapipe.tar.gz" "$NAME-mediapipe"
rm -rf "$MPKG"
MP_PKG_SHA=$(sha "$OUTDIR/$NAME-mediapipe.tar.gz")

echo "== ONNX Runtime's source ($NAME-onnxruntime.tar.gz)"
OPKG=$WORK/$NAME-onnxruntime
ORT_DL=${KLIPP_ORT_DL:-$ROOT/tools/source-release/cache/onnxruntime}
mkdir -p "$OPKG" "$ORT_DL"
python3 - "$ROOT/tools/source-release/onnxruntime-sources.json" "$ORT_DL" "$OPKG" <<'EOF'
import hashlib, json, os, shutil, subprocess, sys
lst, dl, out = sys.argv[1:4]
spec = json.load(open(lst))
with open(os.path.join(out, "SOURCES.txt"), "w") as idx:
    idx.write(spec["_about"] + "\n\n")
    for e in spec["files"]:
        f = os.path.join(dl, e["file"])
        if not os.path.exists(f):
            subprocess.run(["curl", "-sfL", "--retry", "3", "-o", f, e["url"]], check=True)
        got = hashlib.sha256(open(f, "rb").read()).hexdigest()
        if got != e["sha256"]:
            sys.exit(f"{e['file']}: SHA-256 {got}, expected {e['sha256']}")
        shutil.copyfile(f, os.path.join(out, e["file"]))
        idx.write(f"{e['file']}  sha256 {e['sha256']}\n  {e['name']} – {e['url']}\n  {e['role']}\n\n")
print(f"{len(spec['files'])} archives, each checked against its SHA-256")
EOF
tar -C "$WORK" -czf "$OUTDIR/$NAME-onnxruntime.tar.gz" "$NAME-onnxruntime"
rm -rf "$OPKG"
ORT_PKG_SHA=$(sha "$OUTDIR/$NAME-onnxruntime.tar.gz")

MP_COMMIT=$(sed -n 's/^MP_COMMIT=\([0-9a-f]*\).*/\1/p' "$PKG/tools/mediapipe/build.sh")
ORT_COMMIT=$(python3 -c 'import json,sys; print(next(e["file"][len("onnxruntime-"):-len(".tar.gz")] for e in json.load(open(sys.argv[1]))["files"] if e["file"].startswith("onnxruntime-")))' "$ROOT/tools/source-release/onnxruntime-sources.json")
cat > "$PKG/SOURCE-ARCHIVES.txt" <<TXT
This Corresponding Source is three archives. All three are required: none of them is complete without the others.
  $NAME.tar.gz              this one – the repository at SOURCE_COMMIT ($(cat "$PKG/SOURCE_COMMIT")) and the
                            sources it names; its own SHA-256 is published beside it ($NAME.tar.gz.sha256 lists all three)
  $NAME-mediapipe.tar.gz    SHA-256 $MP_PKG_SHA
                            MediaPipe's tag v$MP_VERSION (commit $MP_COMMIT) and every archive its Bazel build
                            fetched, by SHA-256 – the inputs of Klipp's MediaPipe build (tools/mediapipe)
  $NAME-onnxruntime.tar.gz  SHA-256 $ORT_PKG_SHA
                            ONNX Runtime at commit $ORT_COMMIT and the archives its Android build compiles in
One set of instructions builds from them: BUILDING-FROM-SOURCE.md.

What making this package checked, and what it didn't:
- Every native library in the APK has its source named in NATIVE-LIBRARIES.txt (the packaging stops on one without).
  That is a mapping from each library to its source – not a check that each library was rebuilt from it.
- Klipp's MediaPipe library in the APK is the one tools/mediapipe built (identical in its loaded segments).
- Every archive in the two companion archives matched its pinned SHA-256.
- Not rebuilt and compared here: the libraries built by Klipp from this package (a build from it is the release's own
  check, recorded with the release), and the prebuilt ONNX Runtime and AndroidX graphics-path libraries, whose
  source is the revision the binary names (ONNX Runtime) or the last change of the source before the published
  version (graphics-path, third_party/androidx-graphics-path/README.md).
TXT

echo "== instructions"
cp "$ROOT/tools/source-release/BUILDING-FROM-SOURCE.md" "$PKG/BUILDING-FROM-SOURCE.md"

tar -C "$WORK" -czf "$OUTDIR/$NAME.tar.gz" "$NAME"
(cd "$OUTDIR" && shasum -a 256 "$NAME.tar.gz" "$NAME-mediapipe.tar.gz" "$NAME-onnxruntime.tar.gz" > "$NAME.tar.gz.sha256")
echo "== $OUTDIR/$NAME.tar.gz"
cat "$OUTDIR/$NAME.tar.gz.sha256"
