# Media3 ExoPlayer 1.11.1 – Klipp's version

The source code of `androidx.media3:media3-exoplayer:1.11.1` (Apache License 2.0, © The Android Open Source Project,
https://github.com/androidx/media), with a few changes. The module replaces the Maven artifact throughout the app
(`dependencySubstitution` in `app/build.gradle.kts` and `third_party/media3-transformer/build.gradle.kts`). On a Media3
upgrade: take the new version's sources (the `-sources.jar` of the same version), its AAR's `res/`, manifest and
`proguard.txt` (here `consumer-rules.pro`), and redo the changes below.

## Changes

- `ExoPlayerImplInternal.java`, `KlippPeriodTrace.java` (Klipp cut_trace): for shared reading periods,
  record when each attached renderer first reports end of stream, including while waiting for a successor.
  At advance, `comp period` reports player identity, the next start in renderer time (µs), and milliseconds
  remaining to that start at each read end and at advance. Positive values mean early. A seek resets the
  observations. This measures the reading gate before a decoder reports its next format.

- `MediaCodecRenderer`, `MediaCodecVideoRenderer`, new `KlippWarmCodec` and `KlippCodecSlot`: on a
  non-reusable format with buffers to drain, the single video renderer can start the next clear
  decoder on a placeholder while the previous frames still go out. Build the format on the playback
  thread without changing the current decoder's limits. Compare the decoder, Format and all typed
  MediaFormat values at EOS on the playback thread. A late start never holds up the drain. One slot
  across all players, held through cleanup. `AsynchronousMediaCodecAdapter` also shuts down its
  threads if configure or start fails. Both it and `SynchronousMediaCodecAdapter` release on allocation
  failure. `PlaceholderSurface` retires its thread on failed EGL setup. App tests in `KlippWarmCodecTest`.

- `KlippCodecSwitch` tracks one transfer. After EOS the worker checks the spare, parks the old
  decoder, attaches the spare to the graph input and signals the playback wakeup listener. While
  waiting, render the sink but never skip, peek or feed source samples. Reinitialization EOS does
  not end the stream. Keep decoding ready during a normal switch, subject to sink readiness and
  pending graph flushes. On completion run normal init again with the retained candidate, recheck
  the configuration and Surface identity, install through the usual listener and workaround path,
  and retire the parked decoder on the worker. A pause does not expire a completed transfer.
  Display output is distinct from graph input. Renderer output changes, scrubbing mode changes,
  seeks (before sink flush), disable, reset and release cancel the transfer. Wait for native calls
  and release both adapters before reuse on cancellation, mismatch or failure.
  The 500 ms deadline stops readiness during a stall, suppresses a remaining attach and rejects
  late results. It cannot interrupt a stuck HAL call. In that case even teardown must wait.
  Test with `cut_trace` / `warm_codec`, checking late frames, audio underruns, buffering and
  repeated seeks or composition replacement during both surface calls.

- `VideoSink.klippGraphGeneration()` exposes completed graph flushes on the playback thread.
  `PlaybackVideoGraphWrapper` counts once per initialized graph flush across its input sinks.
  Other sinks return −1. TimeMap compares this stamp with its own rule flush count.

- `source/SampleQueue.java`, `updateReadEndTimeState`: a keyframe after a clip's end ends the read only when the track
  has no reordering. Media3 ended it at the first keyframe after the end, assuming a closed GOP; in an open GOP (HEVC's
  CRA pictures, x265's default) the pictures shown just before the keyframe are decoded after it, so a clip ending
  there lost its last frames – in the export, the pre-rendering and playback alike (the regression run's R1 with HEVC
  clips: frames 58 and 59 of a 30 fps clip ending at 1.97 s, the keyframe at 2.0 s).

- `PlaybackVideoGraphWrapper.java` (`getAdjustedInputColorInfo`, `registerInput`): the same rule as the transformer's
  `TransformerUtil.klippUntaggedSdr` for playback – a file with matrix and range but no transfer keeps them (SDR), and
  SDR in BT.2020 is shown as BT.709 limited.

- `MediaCodecVideoRenderer.java` (`klippVideoGraphFactory`, null by default): a renderer can choose the factory of its
  video graph and keep the wrapper's other settings. The layer players use it to replace a waiting stream instead of
  blocking on it (see `third_party/media3-effect/KLIPP.md`, 2026-12-28).

- `PlaybackVideoGraphWrapper.java`, `MediaCodecVideoRenderer.java`, new `KlippInputReadyListener.java` (package-private):
  the player gets a turn as soon as a stream's effects are configured (2027-01-01). Until then the graph takes no frames,
  and nothing told the player when the GL thread was done: a clip's first frame waited 6–9 ms for the next scheduled
  turn. It uses Media3's own `VideoGraph.setOnInputSurfaceReadyListener` (one call per registered stream), posts to the
  playback thread and wakes the renderer. It is a signal of its own, not `onFrameAvailableForRendering`: no frame exists
  yet. Dropped after a release and during a flush. If two streams are registered so close that the call comes early, the
  player finds the graph closed and tries again at its next turn, as before. The renderers of stills are unchanged.
  Guarded by `KlippInputReadyTest` and `VendoredPatchesTest`.

The resources (`res/`) and the manifest come from the AAR file of the same version.

- Klipp progressive clip preroll in `source/ProgressiveMediaPeriod.java`, `source/SampleQueue.java`
  and `source/SampleDataQueue.java`: the 1 ms video lead can put the extractor one full GOP
  before the cut. For clear AVC with a buffered sync IDR at the first visible sample, bypass
  only earlier, invisible samples of the same format. Never wait for more data or change timestamps.
  Only the preview opts in via `source/DefaultMediaSourceFactory.java` and
  `source/ProgressiveMediaSource.java`. In-band AVC parameter sets in the skipped bytes
  or a span larger than 2 MiB disable the shortcut.
