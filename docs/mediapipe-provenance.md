# MediaPipe in Klipp: what is distributed, and what source exists for it

Status (2026-12-09): **the complete Corresponding Source of the distributed MediaPipe native library cannot be
assembled from public sources.** The library is Google's own build from Google's internal source tree; parts of that
tree are not public, and the revisions of the public parts are not published. The nearest public source is listed
below, but it is *not* the verified source of the binary. This is an open blocker for the GPL-3.0 source offer of every
Klipp build that contains MediaPipe (since 0.22.0-alpha.1), not only of 0.23.0-alpha.16.

How this was found: the binaries were compared with Google Maven, with the APK, and with public repositories (file
paths compiled into the library, toolchain identification, symbol names, the bundled NOTICE). Nothing was rebuilt.

## 1. What the APK contains

| Part | Binary | SHA-256 | Notes |
|---|---|---|---|
| `com.google.mediapipe:tasks-core:1.2.3` | AAR from Google Maven (`dl.google.com/dl/android/maven2`; not on Maven Central) | `39dafa4a851b520839cea7cf1a80e873082bd2eb3a136990dfd89061569638d7` (SHA-1 `49fa7bf5…5119` = the repository's published `.sha1` = Gradle's cache) | `classes.jar` (884 classes), `jni/<4 ABIs>/libmediapipe_tasks_jni.so`, `META-INF/NOTICE`. Klipp ships arm64-v8a only |
| `com.google.mediapipe:tasks-vision:1.2.3` | AAR from Google Maven | `96b81edc82867ee3c09d0e662324cabc8b99dc0c0fccabf0c73b5562c63dfe01` (SHA-1 `145cd1db…42ec2d1`) | `classes.jar` (132 classes), no native library |
| POMs | tasks-core / tasks-vision 1.2.3 | `6b8dcfe1…e04143` / `feedc303…e8e156` | Apache-2.0; no `<scm>`, no source revision |
| `libmediapipe_tasks_jni.so` (arm64-v8a) in the AAR | ELF, 15 971 160 bytes | `85f5d87056a62230db461f66327a71d0bc1c671d3003ebd639486176d8f0ba65` | Build ID `9fbeaa47b397d61e20dc98c8a9b33e7b` |
| the same library in the APK (`lib/arm64-v8a/`) | 15 971 160 bytes | `b077579b4aaf50627a5ff1a95644cbd66cdd951ab2c272a9df0d1b879e80a367` | Android Gradle's strip step rewrote the section-name table (`.shstrtab`, 5 bytes shorter) and the section headers; every byte before `.shstrtab` (offset 0xF3A86A – all code and data) is identical to the AAR's |

The Java classes go through R8 into `classes.dex`; Klipp's build rewrites one call in
`TasksStatsLoggerFactory` (usage statistics off, `app/build.gradle.kts` NoTaskStats). R8 keeps the MediaPipe classes,
including the logging classes listed under 3.

## 2. How the native library was built

- `.comment`: `google3 clang version 9999.0.0 (7024b9e1…, 4fa92e8e…)`, `Linker: LLD google3-trunk`, plus the NDK's
  `Android (13989888 …) clang version 21.0.0` for the NDK's own objects. `NT_ANDROID_TYPE_IDENT`: API 28, NDK r29
  (build 14206865).
- That is Google's internal monorepo ("google3") with its internal compiler and linker – not the public Bazel build
  from GitHub. The public tag's `.bazelversion` (7.7.0), `WORKSPACE` and `MODULE.bazel` describe the *public* build;
  they do not describe this binary.
- Evidence that the binary's dependency revisions differ from the public tag's pins:
  - **Abseil**: the public build pins LTS 20260526.0, whose symbols carry the inline namespace `absl::lts_20260526`;
    the binary's symbols have none (`absl::string_view`, `absl::flat_hash_map` …) – Google's internal head of Abseil.
  - **OpenCV**: the public Android build uses OpenCV's prebuilt Android SDK 4.12.0; the binary contains OpenCV files
    that exist only on OpenCV's 5.x branch (`color_oklab.cpp`, `broadcast.cpp`, `arithm_expr.cpp`).
  - **ML Drift** (GPU inference): public since 2026-05-14 at github.com/google-ai-edge/ml-drift with no tags or
    releases; the binary's revision of it is unknown, and part of what the binary contains is not in it (3).
- No published record maps MediaPipe 1.2.3 on Maven to an internal or public source revision. The GitHub tag v1.2.3
  (commit `1b9800ed7baddd397b888eaaaf0c841fe0358241`) is the release's public export, not proof of what was compiled.

## 3. What the native library contains, and what public source exists

The library carries 1 069 distinct source paths (from logging and assertion messages; a lower bound – files that
never log leave no path). Each was looked up at the revision the public MediaPipe build pins (or the repository's
head where it pins none):

| Component (internal path) | Paths | At the same path in public source | Not at that path | Public source and revision |
|---|---:|---:|---:|---|
| MediaPipe (`third_party/mediapipe`) | 344 | 324 | 20 | google-ai-edge/mediapipe tag v1.2.3 – the binary's revision unknown. Not in the tag: internal logging (`logging/google_internal/clearcut_logging_client.cc`), shared inference pool/service, interactive segmenter, `drishti_options.proto`, GL shader/timer calculators, `litert_service_jni.cc` |
| MediaPipe framework, internal copy (`research/drishti/framework`) | 4 | 0 | 4 | none found |
| Internal research code (`research/drishti/app/aimatter`, `…/xeno`, `research/aimatter`, `research/xeno`) | 41 | 0 | 41 | none found (segmentation/matting graphs, `tflite_model_decryption.cc`, GenAI interactive masks, GL filters) |
| TensorFlow Lite (`third_party/tensorflow`) | 265 | 252 | 13 | tensorflow/tensorflow `a481b102…` (the public pin); not found: GPU kernels under `…/google/` |
| LiteRT (`third_party/odml/litert`) | 146 | 135 | 11 | google-ai-edge/LiteRT v2.3.0 (the public pin); not found: Google Tensor options, an options encoder, ML Drift composite kernels (SDPA, GLU, quantized FC) |
| ODML GenAI calculators (`third_party/odml/infra`) | 1 | 0 | 1 | none found |
| ML Drift (`third_party/ml_drift`) | 105 | 78 | 27 | google-ai-edge/ml-drift (main, no tags); not found: `common/google/`, `kernels/google/`, `pelong/` |
| OpenCV (`third_party/OpenCV`) | 58 | 51 | 7 | opencv/opencv – 5 of the 7 exist only on the 5.x branch: a 5.x-based snapshot, revision unknown |
| Abseil | 29 | 29 | 0 | abseil/abseil-cpp – internal head (no LTS namespace), revision unknown |
| gloop | 21 | 21 | 0 | abseil/gloop (main, no release) – revision unknown |
| Protocol Buffers | 19 | 17 | 2 | protocolbuffers/protobuf; `lazy_field.cc/.h` not found |
| RE2, SentencePiece, ruy, ICU, tcmalloc, OR-Tools, darts-clone | 27 | 27 | 0 | their public repositories – revisions unknown |
| googleurl (Chromium url) | 1 | – | 1 | Chromium's `url/` (not checked file by file) |
| zlib-rs + Google's wrapper (`third_party/rust/libz_rs_sys/google`) | 2 | 0 | 2 | zlib-rs is public; the wrapper was not found |
| Google-internal `util/java`, `base/` | 6 | 0 | 6 | none found |
| **All** | **1 069** | **934** | **135** | of the 135, **86 were found nowhere public** (the rest: elsewhere under another path, OpenCV 5.x, or not checked) |

"At the same path" means a file of that name exists there in the public repository – not that its content is what was
compiled.

Components without logged paths, seen through symbols and strings: XNNPACK, KleidiAI, cpuinfo, Eigen, fft2d,
FlatBuffers, OpenCL and Vulkan loaders, Rust crates (Crubit interop, chrono, zlib-rs). Google's NOTICE in the AAR
names them; it also names "camera 3A" as "Google-owned code".

Java side: tasks-vision's 132 classes all have source in the tag. Of tasks-core's 884, 824 have source in the tag
(116 from `.java`, 674 generated from `.proto`, 34 AutoValue); 60 do not – `MediaPipeLoggingProto`,
`MediaPipeLoggingEnumsProto`, `tasks.core.logging.{LoggingClient, RemoteLoggingClient, TasksStatsLoggerFactory,
TasksStatsProtoLogger, TasksVersion}` and `framework.TypeNameRegistryConcrete` with their inner classes. All are in
Klipp's dex (R8 keeps them). Klipp's bytecode change is made in one of them (`TasksStatsLoggerFactory`).

Klipp uses only the CPU delegate (`FaceLandmarks.kt`, `PersonDetector.kt`: `Delegate.CPU`). The GPU parts (ML Drift,
OpenCL, GL kernels) are in the library but not used by Klipp. Not checked in this round: whether the native
`tasks/cc/core/logging/google_internal/clearcut_logging_client.cc` in the library can send anything without the Java
transport libraries Klipp excludes.

## 4. What is unknown, and why it blocks a correct source offer

1. **The source of the distributed binary.** 86 of the logged source files and 60 Java classes were found in no
   public source, and Google's NOTICE names Google-owned code. GPL-3.0 §1/§6 asks for the Corresponding
   Source of the object code Klipp conveys; Klipp cannot give source that isn't available to it.
2. **The revisions of the public parts.** Even where a file is public, the revision in the binary is unknown (internal
   heads of Abseil, OpenCV 5.x, ML Drift without tags). Adding "roughly the right" source would not establish
   correspondence.
3. **The build.** The internal compiler, linker and build configuration are not public; the binary cannot be rebuilt,
   let alone reproduced byte-for-byte, from public material.

What the source package therefore carries for MediaPipe: the public tag v1.2.3 (labelled as the nearest public
counterpart, not as the binary's source) and this report. The three claims are kept apart: *builds successfully* –
not attempted; *corresponds to the distributed version* – cannot be established; *byte-identical* – not possible.

## 5. Ways forward (a decision, not done)

- **Replacement build** (the recommended route if MediaPipe stays): build `libmediapipe_tasks_jni.so` and the Java
  classes from the public tag v1.2.3 with its pinned dependencies (Bazel 7.7.0, the Android NDK, TensorFlow
  `a481b102…`, LiteRT v2.3.0, XNNPACK `53a1797b…`, Abseil 20260526.0, protobuf 6.31.1, OpenCV from source instead of
  the prebuilt SDK), limited to what Klipp uses: Face Landmarker and Object Detector on the CPU (no GPU / ML Drift,
  no logging client). Klipp then conveys its own build; the source package carries exactly those archives with
  their checksums and the build script, and the build is verified from the unpacked package. Needs disk (well over the
  ~5 GB free on the build Mac) and a new candidate (new APK, new checksums, the face-following tests on a phone).
- **Ask Google** for the complete corresponding source of `tasks-core`/`tasks-vision` 1.2.3 (or a source-available
  build). Apache-2.0 doesn't oblige them to give it.
- **Leave MediaPipe out** (face following falls back to YuNet, which Klipp already builds from source;
  "follow person" and the landmark-based features would go or be replaced).
