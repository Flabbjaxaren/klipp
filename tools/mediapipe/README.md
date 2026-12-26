# Klipp's MediaPipe build

Klipp's face following (Follow face, and windows, masks and titles that follow a face) uses MediaPipe's Face
Landmarker; Follow person uses its Object Detector. Both come from this build of MediaPipe's public source – not from
Google's prebuilt Maven artifacts, whose native library was built from source and with tools that aren't public
(`docs/mediapipe-provenance.md`).

`build.sh` makes `third_party/mediapipe/out/mediapipe-tasks-klipp.aar` (not in the repository, like the Rust bridge
and the FFmpeg library): the classes of MediaPipe's framework, tasks core, vision core, Face Landmarker and Object
Detector with their generated protocol buffer messages, and one JNI library, `libmediapipe_tasks_jni.so` (arm64-v8a),
with only those two tasks' graphs. The app's build stops when the AAR is missing, and a release build when it is older
than anything in `tools/mediapipe` (`checkMediaPipe`, `checkMediaPipeRelease` in `app/build.gradle.kts`).

```
export ANDROID_HOME=…/Android/sdk                    # platforms;android-36, build-tools;37.0.0
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/28.2.13676358
tools/mediapipe/build.sh                             # ~25–60 min the first time; ~8 GB in third_party/mediapipe/work
```

## Reusing a build

**Locally**, run `./gradlew -q :app:checkMediaPipeRelease` first. If it passes, reuse the existing AAR for
normal app builds. The check compares file dates and ignores Markdown. If you suspect damage, also run
`unzip -tq third_party/mediapipe/out/mediapipe-tasks-klipp.aar`. Run the build script above only for a
missing, outdated or damaged AAR. Do not change timestamps to bypass the release check.

**In GitHub Actions**, the MediaPipe job in [build.yml](../../.github/workflows/build.yml) queues runs on
the same branch, tag or pull request. Each job checks the cache once it reaches the front. The key covers
`tools/mediapipe` except Markdown. Changes to ordinary app code or this README leave the key unchanged.

On a hit the job checks the archive and skips the compiler. On a miss it builds from source, runs
`checkMediaPipeRelease`, checks the archive and immediately saves the result under the original key.
The Android job receives only the AAR from its own workflow run and runs the release check again.
If an archive check fails, investigate and remove the broken cache entry before retrying.

[GitHub cache visibility](https://docs.github.com/en/actions/reference/workflows-and-actions/dependency-caching)
limits reuse across refs. Different branches can build concurrently. A changed input, cache eviction or
a failed save can also cause a full build. A cold build typically takes 25–60 minutes.

## What goes in

| Input | Pinned as |
|---|---|
| MediaPipe | tag v1.2.3, commit `1b9800ed7baddd397b888eaaaf0c841fe0358241`, `github.com/google-ai-edge/mediapipe/archive/refs/tags/v1.2.3.tar.gz`, SHA-256 `f61f5e5f1cd291489d20410e83f635e02066e2adf7e2a68e062d0e3c2d5316b5` |
| Bazel | 7.7.0 (the tag's `.bazelversion`), the release binary by SHA-256 (macOS arm64, Linux x86-64) |
| Bazel's module resolution | `MODULE.bazel.lock` (registry files by hash); `--lockfile_mode=error` |
| Everything Bazel fetches (TensorFlow Lite, XNNPACK, Abseil, protobuf, OpenCV 4.10.0, FlatBuffers, Eigen, … and Bazel's own rules, JDK and hermetic Python) | by SHA-256 in the tag's `WORKSPACE`/`MODULE.bazel`; kept in Bazel's repository cache, which the source package carries (`KLIPP_MP_CACHE`, `KLIPP_MP_OFFLINE=1`) |
| Android NDK | r28c, 28.2.13676358 (the script checks it) |
| Android SDK | platform 36, build-tools 37.0.0 (pinned in patch 0001) |

Flags: `--config=android_arm64 -c opt --define OPENCV=android_source --repo_env=HERMETIC_PYTHON_VERSION=3.11`
(on macOS also `BAZEL_NO_APPLE_CPP_TOOLCHAIN=1`: only the NDK's compilers are used). Never
`--define ENABLE_TASKS_USAGE_LOGGING=1`.

## Klipp's patches (`patches/`, applied in order to the unpacked tag)

1. `0001-android-sdk-ndk.patch` – the SDK and NDK repositories in `WORKSPACE`, as the tag's
   `setup_android_sdk_and_ndk.sh` adds them, with the SDK's platform and build tools pinned.
2. `0002-rules-java-local-jdk-label.patch` – rules_java 7.10.0 (the tag's version) names its bootstrap toolchain type
   `@rules_java//tools/jdk:…`, a package that release doesn't have; the same version with the label corrected.
3. `0003-hardware-buffer-absl-log.patch` – `hardware_buffer_android.cc` uses `ABSL_LOG` without its header and
   dependency.
4. `0004-opencv-android-source.patch` – OpenCV for Android from source (the tag's own `@opencv` archive, 4.10.0) as
   static `core` and `imgproc` libraries, instead of OpenCV's prebuilt Android SDK (the tag's Android default). Its own
   NEON HAL (`3rdparty/carotene`, in the archive) stays on; nothing is downloaded while configuring. Built with source
   paths relative to its sandbox (`-ffile-prefix-map`) and without a timestamp, so no builder's folder or time ends up
   in the library.
5. `0005-vision-core-klipp-jni.patch` – the vision tasks' Java target exports Klipp's JNI library instead of the one
   with every task (that one also needs an audio dependency whose download no longer exists).
6. `0006-klipp-targets.patch` – Klipp's targets, in `mediapipe/tasks/java/com/google/mediapipe/tasks/klipp/`: the
   JNI library with only `face_landmarker_graph`, `object_detector_graph`, the framework's JNI, the tasks core's JNI
   and `flow_limiter_calculator`; and a rule that gathers the class jars of MediaPipe's own packages that the Face
   Landmarker and Object Detector need at run time.
7. `0007-pin-unchecked-archives.patch` – three archives the tag fetches without a checksum (Abseil and protobuf
   through `archive_override`, OpenCV 4.10.0 through `http_archive`) pinned by SHA-256: unchecked, Bazel could neither
   verify them nor keep them in its repository cache, so no offline build was possible. It also applies
   `third_party/klipp_opencv_build_info.diff` to OpenCV's CMake script: OpenCV's build information (compiled into the
   library) leaves out the sandbox's absolute path.

The script stops when the unpacked tag holds any prebuilt binary (`.so`, `.a`, `.aar`, `.jar`, `.o`, `.dylib`; the
one exception, an example app's `gradle-wrapper.jar`, is not used): MediaPipe's `mediapipe_jni_binary` would take a
`lib<name>.so` lying in its package instead of building it.

## What it holds, and what it doesn't

- **Inference:** TensorFlow Lite with XNNPACK on the CPU, and the TensorFlow Lite GPU delegate (open source, in the
  TensorFlow archive) – face following runs on the GPU first (`engine/FaceCompute.kt`), with the CPU when the GPU
  fails or the setting asks for it. `--define MEDIAPIPE_DISABLE_GPU=1` doesn't build for Android at this tag (the
  hardware-buffer code needs GL sync objects, the JNI uses GL textures), so the GPU code is in either way.
- **LiteRT:** TensorFlow Lite now lives in the LiteRT repository (v2.3.0, the tag's pin), and MediaPipe's
  `InferenceCalculator` links LiteRT's runtime too (`inference_calculator_litert`, `litert/runtime`) – open source from
  the same archive; Klipp's tasks don't use it (`useLiteRt = false`: TensorFlow Lite runs them).
- **Not in it:** LiteRT's prebuilt accelerators (`litert/prebuilt/*.so` – no prebuilt library is linked), ML Drift, the
  other tasks (text, audio, other vision tasks), and any usage logging: the public build generates `TasksStatsLoggerFactory`
  returning `TasksStatsDummyLogger` (the real logger only with `ENABLE_TASKS_USAGE_LOGGING`), and Google's internal
  logging client and its protos are not in the tag. `BUILD-INFO.txt` and `linked-repositories.txt` (next to the AAR)
  list what went in.
- **Builds vs byte-identical:** the source package's build from its own repository cache, offline, is checked to
  build; whether its output is byte-identical to the release's is checked and reported separately (paths, the host
  and the toolchain can differ).

`package_aar.py` writes the AAR deterministically (sorted entries, fixed times); it refuses class files outside
`com/google/mediapipe/` and two different copies of a class.
