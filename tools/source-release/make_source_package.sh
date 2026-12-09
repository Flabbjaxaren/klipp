#!/bin/bash
# The Corresponding Source of a Klipp release as one archive: the repository at the release's commit, the source of
# every Rust crate linked into libklipp_bridge.so (vendored, so it builds offline), the source jars of the Maven
# libraries in the APK, FFmpeg's release tarball (libklipp_prores.so), the build scripts, and instructions. See
# docs/source-release.md.
#
#   tools/source-release/make_source_package.sh <git ref, e.g. v0.20.0-beta.1> <output dir>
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

echo "== instructions"
cp "$ROOT/tools/source-release/BUILDING-FROM-SOURCE.md" "$PKG/BUILDING-FROM-SOURCE.md"

tar -C "$WORK" -czf "$OUTDIR/$NAME.tar.gz" "$NAME"
(cd "$OUTDIR" && shasum -a 256 "$NAME.tar.gz" > "$NAME.tar.gz.sha256")
echo "== $OUTDIR/$NAME.tar.gz"
cat "$OUTDIR/$NAME.tar.gz.sha256"
