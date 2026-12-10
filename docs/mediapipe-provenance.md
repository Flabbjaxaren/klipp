# MediaPipe in Klipp: what is distributed, and what source exists for it

Status (2026-12-09): **we have not been able to identify and provide sufficiently corresponding source material for
the distributed MediaPipe native library.** The library was built by Google with its internal toolchain; for part of
the code compiled into it we found no public source, and the revisions of the parts we did find are not published. The
nearest public source is listed below, but we could not establish that it is the source of the binary. This keeps the
GPL-3.0 source offer of every Klipp build that contains this MediaPipe (published since 0.22.0-beta.1) from being
complete as far as we can show – not only that of 0.23.0-alpha.16.

What this report does not claim: internal compiler and file names, and the NOTICE's "Google-owned code", show who
built the library and who holds copyright in parts of it; they do not by themselves show that any part is proprietary
or incompatible with the GPL (ownership and license are different questions). The AARs are published under
Apache-2.0.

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
| **All** | **1 069** | **934** | **135** | of the 135, **86 were not found in any public source we checked** (the rest: elsewhere under another path, OpenCV 5.x, or not checked) |

"At the same path" means a file of that name exists there in the public repository – not that its content is what was
compiled.

Components without logged paths, seen through symbols and strings: XNNPACK, KleidiAI, cpuinfo, Eigen, fft2d,
FlatBuffers, OpenCL and Vulkan loaders, Rust crates (Crubit interop, chrono, zlib-rs). Google's NOTICE in the AAR
names them; it also lists "camera 3A" with "Google-owned code" (a statement of ownership, not of a license).

Java side: tasks-vision's 132 classes all have source in the tag. Of tasks-core's 884, 827 have source in the tag
(116 from `.java`, 674 generated from `.proto`, 34 AutoValue, and 3 generated by the tag's own build rules:
`framework.TypeNameRegistryConcrete`, `tasks.core.logging.TasksStatsLoggerFactory` and `TasksVersion` – Klipp's build
of the tag makes all three; an earlier version of this report counted them as without source). 57 have no public
source: `MediaPipeLoggingProto` and `MediaPipeLoggingEnumsProto` with their inner classes, and
`tasks.core.logging.{LoggingClient, RemoteLoggingClient, TasksStatsProtoLogger}`. They are Google's usage logging;
"no public source found" is what we can say – not that they are proprietary or incompatible with the GPL. All of them
were in Klipp's dex up to 0.23.0-alpha.15 (R8 keeps MediaPipe's classes); Klipp's bytecode change was made in
`TasksStatsLoggerFactory`.

Up to 0.23.0-alpha.15 Klipp used only the CPU delegate (`FaceLandmarks.kt`, `PersonDetector.kt`: `Delegate.CPU`); the
GPU parts (ML Drift, OpenCL, GL kernels) were in the library but not used by Klipp. The library's own network path,
checked 2026-12-10 (`Klipp-builds/compliance/alpha15-audit-2026-12-10.md`, not in the repository): it holds Google's
logging address `https://play.googleapis.com/log`, referenced from its code, and reaches `java/net/HttpURLConnection`
and `java/net/URL` through JNI – a way to send that doesn't need the transport libraries Klipp left out. Whether it
runs when Klipp uses the two tasks was not established (the stripped binary's call paths weren't traced, and no
network test can show its absence). Klipp's own build has neither the address, the JNI use nor any google3 code.

## 4. What is unknown, and why it blocks a correct source offer

1. **The source of the distributed binary.** For 86 of the logged source files and 57 Java classes we found no
   public source. GPL-3.0 §1/§6 asks for the Corresponding Source of the object code Klipp conveys; we have not been
   able to identify and provide sufficiently corresponding source material for these parts.
2. **The revisions of the public parts.** Even where a file is public, the revision in the binary is unknown (internal
   heads of Abseil, OpenCV 5.x, ML Drift without tags). Adding "roughly the right" source would not establish
   correspondence.
3. **The build.** The internal compiler, linker and build configuration are not published; we have no way to rebuild
   the binary, let alone reproduce it byte-for-byte, from the public material we found.

What the source package therefore carries for MediaPipe: the public tag v1.2.3 (labelled as the nearest public
counterpart, not as the binary's source) and this report. The three claims are kept apart: *builds successfully* –
not attempted; *corresponds to the distributed version* – not established; *byte-identical* – not shown, and not
expected with a different toolchain.

## 5. Way forward

Decided 2026-12-09: Klipp's own, limited build of the MediaPipe parts it uses, from public source, so that the
source package carries exactly what is shipped – `docs/mediapipe-own-build.md`, `tools/mediapipe/`. Since
2026-12-10 face following runs on the GPU first (the open TensorFlow Lite GPU delegate in that build), with the CPU as
fallback. Publishing stays blocked until the new candidate is verified. The releases already published with Google's binary are a separate matter (recorded outside the repository,
for review by someone competent in GPL compliance).
