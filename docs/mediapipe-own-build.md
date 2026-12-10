# Klipp's own MediaPipe build – face following on the GPU first

Decided 2026-12-09/10: Klipp replaces Google's prebuilt MediaPipe Tasks AARs (whose native library's corresponding
source could not be identified – `docs/mediapipe-provenance.md`) with its own build from MediaPipe's public source,
limited to what Klipp uses. Face following runs on the GPU first, with the CPU as automatic fallback; Follow person
stays on the CPU. The build itself: `tools/mediapipe/README.md`.

## What uses it

| Feature | Task | Where it runs |
|---|---|---|
| Follow face · fill frame (auto reframe), and windows, masks and titles that follow a face (window/mask tracking with "Follow: Face") | Face Landmarker (`engine/FaceLandmarks.kt`, through `WindowTracker.track`) | GPU first, CPU fallback (`engine/FaceCompute.kt`); YuNet in the engine only where MediaPipe can't run at all, as before |
| Follow person | Object Detector, EfficientDet-Lite0 int8 (`engine/PersonDetector.kt`) | CPU – on the TensorFlow Lite GPU delegate the tested model found no persons in any test clip (cause not investigated) |

Nothing else moves: decoding stays in the phone's hardware decoder, point tracking and YuNet stay in the engine (Rust),
the follower logic (`FaceFollow`) is the same – except that a face chosen from the window must now be seen three
times before it counts (a single false first detection locked the follower for the rest of the clip; on the CPU and
the GPU alike – `FaceFalseStartTest`).

## Choosing the path (`FaceCompute`)

- Setting (Settings → Video pipeline → Face analysis): **Automatic – GPU first** (default) or **CPU – compatibility**.
  Under it: what the last face analysis used and cost, and why the GPU is off when it failed.
- **GPU first.** A GPU failure – making the landmarkers fails, or a call on them fails (`FaceCompute.GpuFailure`) –
  stops both directions of the analysis, the caller drops what it gathered (`onRestart`), and the whole analysis runs
  again on the CPU from the start; GPU and CPU results never mix. The editor says so briefly once. The failure is
  remembered for this app version on this system build (no GPU retry loop); changing the setting, or "Try the GPU
  again", forgets it.
- "No face found" is a result, not a failure. A cancel ends the analysis – it doesn't start a CPU run. Any other
  error is the analysis's own and is reported as before.
- One face analysis at a time uses the GPU; one started meanwhile runs on the CPU (no waiting, no unbounded GPU memory
  next to the preview and an export). MediaPipe makes its own GL context on its own thread for each landmarker; the
  preview's and the export's contexts are never shared. Landmarkers are made and closed on the analysis's own thread,
  per analysis: their start costs about 0.2–0.4 s on the GPU against jobs of 10–60 s, so keeping them between
  analyses wouldn't be measurably useful.
- Project, source generation and time checks at publishing are the callers' own, unchanged (`applyReframe` with the
  project epoch and the clip as it was; `gs.stillSame` for window and mask tracking).
- Test builds only (TEST_HOOKS): the bridge's `analysis` tool can set the path, inject a GPU fault at start or at the
  Nth call, cancel, dump analysed frames and trace the follower. None of it is reachable in a release build.

## Telemetry – what is and isn't claimed

The usage logging identified in Google's prebuilt MediaPipe library (the remote logging client, its protos and the
library's native HTTP path – `docs/mediapipe-provenance.md`) is absent from Klipp's MediaPipe build: not in the
build's dependency graph, not among the objects the linker took, not among the classes in the APK, not in the
library's strings; the build's generated logger factory returns the no-op logger. That is a statement about the
MediaPipe replacement, not about the whole APK: ONNX Runtime's telemetry code (Microsoft's 1DS) is still in the APK,
kept off (`THIRD_PARTY.md`). Local log lines (Android's log) are not telemetry: they stay on the phone. In the tests no
network traffic from the app was seen (the phone's per-app counters, an emulator's packet capture) – an observation of
those runs, not a proof for every path.

The GPU backend TensorFlow Lite's delegate picks (OpenCL or OpenGL ES) is not shown in the app: the delegate decides it
inside the native library and the release build doesn't log it.

## Checks

Results, measurements and the test devices: `Klipp-builds/mediapipe-own/` (outside the repository), summarised in the
release's notes.
