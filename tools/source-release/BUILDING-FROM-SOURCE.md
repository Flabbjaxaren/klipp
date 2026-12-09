# Building Klipp from this source package

This archive is the Corresponding Source of one Klipp release – **except the known gaps in `SOURCE-GAPS.md`, when
that file is present** – the repository at the commit in `SOURCE_COMMIT`
(including Klipp's modified copies of three FilmCraft crates in `third_party/filmcraft/`), the source of every other
Rust crate linked into `libklipp_bridge.so` (`rust/vendor/`, with `rust/.cargo/config.toml` pointing Cargo at it), the
source jars of the Maven libraries in the APK (`third_party-sources/maven/`), the upstream source of Maven libraries
whose publisher puts out no source jar (`third_party-sources/upstream/`), and FFmpeg's release tarball for the ProRes
import (`third_party-sources/ffmpeg/`, LGPL-2.1-or-later).
`SOURCE_COMMIT` is the app's source – the commit the APK was built from. `PACKAGER_COMMIT` is the commit of the tool
that made this archive (`tools/source-release/`); it can be newer when the archive was made again with a corrected
packager, and only the files the packager adds (this file, `SOURCE-GAPS.md`, `third_party-sources/`) come from it.
Klipp is free software under the GNU GPL v3 (`LICENSE`); third-party parts keep their own licenses
(`THIRD_PARTY.md`, `LICENSES/`).

## Tools (not part of the source)

- JDK 21
- Android SDK with platform 37, Android NDK **29.0.14206865** and CMake **3.31.6**
  (`sdkmanager "ndk;29.0.14206865" "cmake;3.31.6"`)
- Rust (stable) with `rustup target add aarch64-linux-android` and `cargo install cargo-ndk`

## Steps

1. Build the Rust bridge from the vendored crates (no network needed):

   ```
   cd rust
   export ANDROID_NDK_HOME=<sdk>/ndk/29.0.14206865
   RUSTFLAGS="--remap-path-prefix=$HOME=~" cargo ndk -t arm64-v8a --platform 29 -o ../app/src/main/jniLibs build --release --offline
   cd ..
   ```

2. Build the ProRes import's library (`libklipp_prores.so`: FFmpeg + Klipp's wrapper) from the included FFmpeg
   tarball (no network needed; a few minutes). To use a modified FFmpeg, point `FFMPEG_TARBALL` at your own tarball and
   change `FFMPEG_SHA256` in the script:

   ```
   export ANDROID_NDK_HOME=<sdk>/ndk/29.0.14206865
   FFMPEG_TARBALL=third_party-sources/ffmpeg/ffmpeg-9.0.2.tar.xz tools/ffmpeg/build.sh
   ```

3. Build the APK. Gradle downloads the Maven libraries (their sources are in `third_party-sources/maven/`) and builds
   whisper.cpp from `third_party/whisper.cpp` with CMake:

   ```
   echo "sdk.dir=<sdk>" > local.properties
   ./gradlew assembleRelease -Pklipp.debugSigned=true
   ```

   The APK is `app/build/outputs/apk/release/app-release.apk`.

## Where the Rust bridge's source comes from

- **`third_party/filmcraft/project`, `edit` and `engine`** – Klipp's modified copies of the FilmCraft crates
  `filmcraft-project`, `filmcraft-edit` and `filmcraft-engine`, taken from FilmCraft's pinned commit (72831a4) and
  changed by Klipp. `rust/Cargo.toml` has a `[patch."https://github.com/storytold/filmcraft"]` section that makes Cargo
  build these three from `third_party/filmcraft/` instead of the pinned upstream ones. The changes are listed in
  `third_party/filmcraft/README.md` and marked in each changed file. To change the engine, edit them there.
- **`rust/vendor/`** – every other crate, unmodified: crates.io crates as published and the git crates (the other
  `filmcraft-*` crates, DeepFilterNet, craft-libs) at the commits pinned in `rust/Cargo.lock`. `rust/.cargo/config.toml`
  replaces crates.io and those git sources with `vendor/`, so `--offline` needs no network; the `[patch]` crates are
  plain paths in the archive and need nothing downloaded either. The git dependencies' whole repositories, at the
  same commits, are in `third_party-sources/git/` (license files, NOTICE, assets).
- To check that everything resolves without a network: `cd rust && cargo metadata --offline --locked
  --format-version 1` – it lists `filmcraft-project`, `-edit` and `-engine` with manifests under
  `third_party/filmcraft/`, and every other crate under `rust/vendor/`.

## Maven libraries without a source jar

`third_party-sources/maven/MISSING.txt` lists the libraries on the APK's runtime classpath that have no published
source jar, each marked one of three ways:

- **NO CODE** – bills of materials (version numbers only) and empty jars: nothing of them is in the APK.
- **CODE IN THE APK** – code that ships in the APK although its publisher puts out no source jar. Its source is in
  `third_party-sources/upstream/`, pinned by SHA-256 in `tools/source-release/upstream-sources.json`.
- **CODE IN THE APK – SOURCE INCOMPLETE** – code that ships in the APK for which we have not been able to identify
  and provide sufficiently corresponding source. In this release: MediaPipe Tasks (`tasks-core`, `tasks-vision`
  1.2.3). Its native library was built by Google with its internal toolchain; for part of its code we found no public
  source and the revisions of the rest are unknown. `third_party-sources/upstream/mediapipe-1.2.3.tar.gz` (MediaPipe's
  public tag v1.2.3) is only the nearest public counterpart, not the verified source, and this package gives no way to
  rebuild that MediaPipe library.
  `SOURCE-GAPS.md` has the details.

Building the APK itself needs none of these sources: Gradle downloads the libraries' published binaries (step 3).

## Signing

Android installs an update only if it is signed with the same key as the installed app. This package contains no keys.
`-Pklipp.debugSigned=true` signs with your debug key. To use your own release key, put its path, alias and passwords in
`~/.klipp/keystore.properties` (see `README.md` → Signing) and leave the flag out.

An APK you build yourself has a different signer than the published Klipp, so it cannot update it. Either install it
after uninstalling the published app (that removes Klipp's projects – back them up first), or change `applicationId`
in `app/build.gradle.kts` to install your build next to the published one.
