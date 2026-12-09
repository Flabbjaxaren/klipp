# Klipp's own MediaPipe build (CPU) – buildability check and plan

Decision (2026-12-09): Klipp replaces Google's prebuilt MediaPipe Tasks AARs with its own build from public source,
limited to what Klipp uses, so that the source package carries exactly the source and build material of what is
shipped (background: `docs/mediapipe-provenance.md`). Face following and "follow person" stay as they are; no other
feature changes in this work. Publishing stays blocked until the new candidate is verified.

## 1. What Klipp uses

Only two tasks, on the CPU, from `FaceLandmarks.kt` and `PersonDetector.kt`:

| Task | Calls | Model |
|---|---|---|
| Face Landmarker | `FaceLandmarker.createFromOptions`, `FaceLandmarkerOptions.builder()` with `setBaseOptions(BaseOptions.builder().setModelAssetBuffer(…).setDelegate(Delegate.CPU))`, `setRunningMode(VIDEO / IMAGE)`, `setNumFaces`, `setMinFaceDetectionConfidence`, `setMinFacePresenceConfidence`, `setMinTrackingConfidence`, `setOutputFaceBlendshapes(false)`, `setOutputFacialTransformationMatrixes(false)`; `detectForVideo(MPImage, ts)`, `detect(MPImage)`, `FaceLandmarkerResult.faceLandmarks()`, `close()` | `assets/face_landmarker.task` (float16/1, SHA-256 pinned) |
| Object Detector | `ObjectDetector.createFromOptions`, `ObjectDetectorOptions.builder()` with `setModelAssetPath(…)`, `Delegate.CPU`, `RunningMode.IMAGE`, `setMaxResults`, `setScoreThreshold`, `setCategoryAllowlist(["person"])`; `detect(MPImage).detections()`, `Detection.boundingBox()`, `categories()`, `Category.score()`, `close()` | `assets/efficientdet_lite0.tflite` (int8/1, SHA-256 pinned) |
| Images | `com.google.mediapipe.framework.image.BitmapImageBuilder` | – |

## 2. Buildability check against the public tag v1.2.3 (commit 1b9800ed7baddd397b888eaaaf0c841fe0358241)

Checked by reading the tag's source and build files (no build yet):

- **API**: every call above exists in the tag's Java source (`FaceLandmarker.java`, `ObjectDetector.java`,
  `BaseOptions.java`, `FaceLandmarkerResult.java`, `Detection.java`, `Category.java`, `BitmapImageBuilder.java`).
  Behaviour is not assumed from the version number: the build is checked by compiling Klipp against it and by the
  regression tests (6).
- **JNI library**: the tasks load `System.loadLibrary("mediapipe_tasks_jni")` – the same name as in Google's AAR.
- **Inference path**: both tasks call `BaseOptionsUtils.convertBaseOptionsToProto(options)`, i.e. `useLiteRt = false`;
  `Delegate.CPU` becomes TfLite acceleration, and `InferenceCalculator` picks `Cpu`/`Xnnpack` – the TFLite interpreter
  (`@litert//tflite`) with the XNNPACK delegate. **Not needed:** the LiteRT runtime path (`inference_calculator_litert`),
  GPU (`--define MEDIAPIPE_DISABLE_GPU=1`), ML Drift and LiteRT's prebuilt accelerators (`litert/prebuilt/*.so`).
- **Usage statistics**: the public build generates `TasksStatsLoggerFactory` returning `TasksStatsDummyLogger`; the
  real logger only comes with `--define ENABLE_TASKS_USAGE_LOGGING=1` ("internal use only"), which Klipp won't set.
  The native Clearcut client of Google's binary (`tasks/cc/core/logging/google_internal/…`) is not in the tag.
  Ordinary local logging (`absl` log, Android `liblog`) stays.
- **Prebuilt shortcut in the tag's macro**: `mediapipe_jni_binary` uses a file `arm64-v8a/lib<name>.so` if one exists
  in the package instead of building. The tag contains no `.so`/`.a`/`.aar` (one `gradle-wrapper.jar` in an
  example); the build will use the `_src` target directly and the check will fail on any prebuilt file.
- **OpenCV is required** on the CPU path: `image_to_tensor_calculator` converts images with OpenCV unless Halide is
  enabled. The tag's Android default is OpenCV's *prebuilt* Android SDK 4.12.0. Klipp builds it from source instead:
  `--define OPENCV=source` selects `//third_party:opencv_cmake` (rules_foreign_cc, OpenCV 4.10.0 source from the
  tag's WORKSPACE; modules core, imgproc, imgcodecs, video, videoio, features2d, calib3d, highgui – to be trimmed to
  what the two tasks link). Cross-compiling it for Android through rules_foreign_cc is the main build risk.

## 3. Build targets and flags (to be confirmed by the first build)

- Native: an own `mediapipe_jni_binary(name = "mediapipe_tasks_jni")` (a small overlay BUILD, kept as a Klipp patch
  to the tag) with only: `//mediapipe/java/com/google/mediapipe/framework/jni:mediapipe_framework_jni`,
  `//mediapipe/tasks/cc/vision/face_landmarker:face_landmarker_graph`,
  `//mediapipe/tasks/cc/vision/object_detector:object_detector_graph`,
  `//mediapipe/calculators/core:flow_limiter_calculator`,
  `//mediapipe/tasks/java/com/google/mediapipe/tasks/core/jni:{base_options_utils_jni,model_resources_cache_jni}`.
  Left out compared with Google's: text, audio and the other vision graphs, `inference_calculator_litert`.
- Java: the tag's own Android libraries for `tasks/core`, `framework` (image, packets) and `tasks/vision`
  (`core`, `facelandmarker`, `objectdetector`), with their generated proto-lite classes, built from source and
  packaged as Klipp's own AARs; nothing from Google's AARs is reused.
- Flags: `--config=android_arm64 -c opt --define MEDIAPIPE_DISABLE_GPU=1 --define OPENCV=source`, plus the tag's
  `.bazelrc` Android settings; never `ENABLE_TASKS_USAGE_LOGGING`.
- Tools: Bazel 7.7.0 (the tag's `.bazelversion`), JDK 21 (Bazel's remote JDK), Android NDK r28 (the tag's setup
  script default r28b; r28c 28.2.13676358 and r29 are installed), Android SDK platform/build-tools (installed),
  Python 3, CMake (for OpenCV). Every version, revision and patch goes into a build script
  (`tools/mediapipe/build.sh`) and the source package.
- Gradle: the `com.google.mediapipe:tasks-vision` dependency is replaced by the locally built AARs (built by the
  script, not committed – like the Rust bridge); a check stops the build when they are missing or older than their
  source; MediaPipe's Java dependencies (protobuf-javalite, Guava, AutoValue annotations, Flogger) are declared
  explicitly at the tag's versions.

## 4. Disk

Estimates for the first build (no measurement yet):

| Part | Estimate |
|---|---|
| Downloads (Bazel, JDK 21, TensorFlow `a481b102…`, LiteRT v2.3.0, XNNPACK, OpenCV 4.10.0, protobuf, Abseil, KleidiAI, Eigen, … ) | 1–1.5 GB |
| Unpacked external repositories | 3–5 GB |
| Build output (arm64 `-c opt` + host tools such as `protoc`, `flatc`) | 4–8 GB |
| Source package (the archives the build used) + the packaging's temporary copy | 1–3 GB |
| Verification build from the unpacked package, in a clean output base | another 8–13 GB (can run after the first build's output is removed) |

Needed: **at least 20 GB free, 30–40 GB to work comfortably.** The build Mac has 4.9 GB free (2026-12-09). Options:
an external SSD for Bazel's output and caches (`--output_user_root`, `--repository_cache`) and the package work,
another build machine, or freeing space on the Mac (needs the user's approval; nothing is deleted without it).

## 5. Checks before a candidate (from the user's instruction)

1. Gradle's dependency tree and the final APK: no `com.google.mediapipe` artifact from Maven, no class or `.so` from
   Google's AARs; telemetry classes (`TasksStatsProtoLogger`, `RemoteLoggingClient`, `LoggingClient`,
   `MediaPipeLogging*`) and Clearcut code absent – checked in the dex and the `.so`, not only by a quiet network test.
2. Licenses and notices of everything the new library contains, from the build's own dependency list.
3. Regression: face following (one and several faces, briefly covered, lost and found again), follow person (front,
   back, covered, several people), rotation, picture formats, time mapping, interruptions, project switches, release
   of resources; results, speed and memory against the earlier test build with stated tolerances; phone tests in the
   separate test package.
4. Source delivery: a package with the exact sources and build material; the replacement built from the unpacked
   package in a clean environment; builds vs byte-identical kept apart.
5. Then a new release candidate with updated license data, commit reference and checksums.

If a public build target does not work, the concrete obstacle is reported before any version, model or feature
change.
