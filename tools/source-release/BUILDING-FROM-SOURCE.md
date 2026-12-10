# Building Klipp from this source package

This archive is the Corresponding Source of one Klipp release – **except the known gaps in `SOURCE-GAPS.md`, when
that file is present** – the repository at the commit in `SOURCE_COMMIT`
(including Klipp's modified copies of three FilmCraft crates in `third_party/filmcraft/`), the source of every other
Rust crate linked into `libklipp_bridge.so` (`rust/vendor/`, with `rust/.cargo/config.toml` pointing Cargo at it), the
source jars of the Maven libraries in the APK (`third_party-sources/maven/`), the upstream source of Maven libraries
whose publisher puts out no source jar (`third_party-sources/upstream/`), and FFmpeg's release tarball for the ProRes
import (`third_party-sources/ffmpeg/`, LGPL-2.1-or-later). Two more archives belong to it, and all three are required
(`SOURCE-ARCHIVES.txt`: their SHA-256 and source revisions, and what making the package checked): `…-mediapipe.tar.gz`,
the inputs of Klipp's own MediaPipe build (face following, Follow person), and `…-onnxruntime.tar.gz`, ONNX Runtime's
C/C++ source and the archives it compiles in. These instructions build from all three. `NATIVE-LIBRARIES.txt` names
the source of every native library in the APK – a mapping from each library to its source, not a record that each one
was rebuilt from it.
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
- For MediaPipe (step 3): Bazel **7.7.0** (the release binary for your platform; `tools/mediapipe/build.sh` checks its
  SHA-256), Android NDK **28.2.13676358** (r28c), SDK platform 36 and build-tools 37.0.0, python3, and a C/C++
  compiler for the host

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

3. Build MediaPipe (`third_party/mediapipe/out/mediapipe-tasks-klipp.aar`: the Face Landmarker and Object Detector,
   classes and JNI library) offline from `…-mediapipe.tar.gz` – unpack it, put the Bazel binary next to the MediaPipe
   tarball in it, and (25–60 minutes, ~8 GB):

   ```
   export ANDROID_HOME=<sdk> ANDROID_NDK_HOME=<sdk>/ndk/28.2.13676358
   KLIPP_MP_DL=<unpacked>/…-mediapipe KLIPP_MP_CACHE=<unpacked>/…-mediapipe/repocache KLIPP_MP_OFFLINE=1 tools/mediapipe/build.sh
   ```

   `tools/mediapipe/README.md` says what the build holds and which patches Klipp applies.

4. Build the APK. Gradle downloads the Maven libraries (their sources are in `third_party-sources/maven/`) and builds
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
  and provide sufficiently corresponding source (`SOURCE-GAPS.md` then has the details; the packaging stops on such a
  gap unless it is accepted explicitly).

Building the APK itself needs none of these sources: Gradle downloads the libraries' published binaries (step 4).

## Native libraries built by others

Two libraries come prebuilt from their publishers, and their native source is not in their source jars:

- **ONNX Runtime 1.32.0** (`libonnxruntime.so`, `libonnxruntime4j_jni.so`, MIT): `…-onnxruntime.tar.gz` holds its
  source at the commit the library names (`fab30a46491a`, tag v1.32.0) and every dependency archive its Android build
  compiles in, pinned by SHA-256 (`SOURCES.txt` in it). Microsoft builds the AAR with
  `tools/ci_build/github/android/build_aar_package.py` and `default_full_aar_build_settings.json` (in the source).
  Klipp removes its start-up telemetry provider in `app/src/main/AndroidManifest.xml` and turns its telemetry off
  (`engine/Ort.kt`).
- **AndroidX graphics-path 1.0.1** (`libandroidx.graphics.path.so`, Apache-2.0, part of Jetpack Compose):
  `third_party/androidx-graphics-path/` holds its C++ source (see its `README.md`).

`libc++_shared.so` is the NDK's C++ runtime (LLVM, Apache-2.0 with LLVM exception).

## Signing

Android installs an update only if it is signed with the same key as the installed app. This package contains no keys.
`-Pklipp.debugSigned=true` signs with your debug key. To use your own release key, put its path, alias and passwords in
`~/.klipp/keystore.properties` (see `README.md` → Signing) and leave the flag out.

An APK you build yourself has a different signer than the published Klipp, so it cannot update it. Either install it
after uninstalling the published app (that removes Klipp's projects – back them up first), or change `applicationId`
in `app/build.gradle.kts` to install your build next to the published one.
