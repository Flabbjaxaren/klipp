# Media3 transformer 1.11.1 – Klipp's version

The source code of `androidx.media3:media3-transformer:1.11.1` (Apache License 2.0, © The Android Open Source Project,
https://github.com/androidx/media), with a few changes. The module replaces the Maven artifact throughout the app
(`dependencySubstitution` in `app/build.gradle.kts`). On a Media3 upgrade: take the new version's sources (the
`-sources.jar` of the same version) and redo the changes below.

## Changes

- `CompositionPlayer.java`, `KlippSilenceMediaSource.java` (long live playback): pass the absolute clip end
  to the generated PCM stream while retaining the source timeline. ClippingMediaPeriod admits packets by
  start time. A 2.5 s cut at 48 kHz inside a longer file admitted 118 × 1024 frames instead of 120000.
  AudioGraphInputAudioSink queues all the bytes with unknown item duration. DefaultAudioMixer advances
  each source by frame count and limits input to 500 ms beyond output. The extra silence consumes the
  shared reading period's lead over successive cuts, until a seek flushes the graph. In both traces
  video format lead drops at cuts 43 and 72, 29 × 832 frames (503 ms) of excess apart. The precise
  lead also depends on downstream buffering. KlippSilenceMediaSourceTest compares both paths.
  Only playback silence changes. The continuous audio mix, export and pre-render paths are unchanged.

- `SequenceRenderersFactory.SequenceVideoRenderer`, `KlippWarmPlayback`: with video prewarming
  off, opt each sequence into ExoPlayer's spare decoder during drain (see its KLIPP.md). Synchronous
  decoder changes made outgoing frames late at rotation and codec cuts. Test builds can switch this
  off on the running player with `cut_trace` (`warm_codec`). The composite trace gives elapsed ms
  from start, worker timings in `parts` (check, detach, attach) and `used switchMs`, and playback
  time inside the handover helper in `blockedMs` (dispatch plus collection, excluding the gap
  between renders and ordinary codec init). On discard this includes synchronous cleanup.

- `MuxerWrapper.addTrackFormat`: a QuickTime (`mdta`) metadata entry with an empty value is not passed to the muxer
  (`isEmptyMdtaEntry`). Media3 copies a source's metadata into what it writes; Blackmagic Camera leaves its project,
  title and director fields empty, and Android's own MP4 reader (MediaExtractor, MediaMetadataRetriever, the media
  scanner) refuses a whole file with such an entry – an export or proxy of a timeline beginning with such a clip had no
  length and no picture in the gallery and other apps (issue #21's export side). `KlippMuxerMetadataTest` in the app.
- `ExoPlayerAssetLoader.getProgress`: an item shorter than a millisecond reports progress 0. Media3 computed the
  percentage over the duration in whole milliseconds and divided by zero – the export failed with "Unexpected runtime
  error". A render's pre-roll can begin in a clip's last fraction of a frame where its file ends (a transition whose
  outgoing clip runs to the end of its file: the rest of the transition is its last frame held), and that item, clipped
  to the file, was 0.5 ms long.
- `SequenceRenderersFactory.java`, `SequenceVideoRenderer`: each stream's effects and composition time offset are kept
  by the stream's renderer offset (`klippStreams`) and looked up for the stream whose frames come out of the codec. In
  Media3 they are single fields set when a stream is read and used when its frames come out – a renderer that reads more
  than one stream ahead gave a stream the next one's effects and times. With Media3's video prewarming (its default) a
  renderer never holds two streams; Klipp's live playback with one video renderer across the items (prewarming off,
  items that start "at a keyframe", see `LiveCuts` in the app) reads on into the next items, and an item shorter than
  the codec's queue (a pre-rendered piece of 0.6 s) was graded and timed as the item after it.
- `SequenceRenderersFactory.java`, `SequenceVideoRenderer.onRelease`: the buffering sink is detached before it is
  released. With prewarming off Media3 never detaches it (`deactivateBufferingVideoSink` returns early), so releasing a
  sequence player's renderer – which `CompositionPlayer` does at every new composition – released the composition
  player's one video graph through it (`PlaybackVideoGraphWrapper.InputVideoSink.release`). The next composition's
  renderers then flushed a released frame processor: `RejectedExecutionException`, "Unexpected runtime error" at every
  rebuild on a player (Klipp then made a new player each time). `CompositionPlayerInternal` releases the graph itself
  when the player is released.
- `SequenceRenderersFactory.java`, `SequenceVideoRenderer.klippIsLaterPreroll`: a later item's pre-roll frame that comes
  out of the decoder before the item before's last frames is released undrawn. Media3 assigns a frame to the stream
  whose time range it falls in, and a next item's pre-roll times lie below the item before's last frame: with an open
  GOP (HEVC's CRA) the next item's keyframe came out first, counted as the item before's, and was shown on its last
  slot in playback and paused. The frames are known by the times their samples were queued with, per stream – only
  when the time was queued as a later stream's pre-roll and never for the stream coming out now.
- `SequenceRenderersFactory.java`, `SequenceVideoRenderer.processOutputBuffer`, new `KlippPreroll.java`: an item whose
  effects include a `KlippPreroll` (the app's `PrerollDrop`, live cuts with one renderer) has its frames before that
  composition time released from the decoder undrawn (`skipOutputBuffer`). Through the effects each cost a surface update
  and a pass of the chain before the effect dropped it: a second of 50 fps pre-roll held a cut up by 235 ms (OnePlus).
- `SequenceRenderersFactory.java`, `SequenceVideoRenderer.canReuseCodec`: a change of colour information alone between
  two SDR streams of the same bit depth keeps the decoder (Media3 discards it: a camera file without transfer and
  primaries next to a proxy or a node cache with BT.709 gave a new decoder, 95–126 ms on the OnePlus, at every such
  cut). Not with HDR on either side, the decoder's tone mapping, or another bit depth.
- `SequenceRenderersFactory.java`, `SequenceVideoRenderer.getCodecMaxValues`: with prewarming off the decoder's input
  buffers are at least the codec's own maximum for the resolution (`getCodecMaxInputSize`). Media3 sizes them by the
  current file's largest sample (×1.5, capped there), so the next file of the same codec and size with a larger sample
  could not reuse the decoder (`DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED`): with one renderer it was drained and made again
  right before the cut, on the playback thread, and the item's first frame came too late and was dropped (a reversed
  clip on the OnePlus; two camera files on the vivo).
- `AudioGraph.java`, `PlaybackAudioGraphWrapper.java`, new `KlippAudio.java`: the composition player's mixer runs at a
  sample rate the app sets (`KlippAudio.playbackMixSampleRate`, the project's), every input converted to it before the
  mixer. Media3 took the first input's rate, and a gap's silence (`SilenceMediaSource`) is always 44.1 kHz: whenever a
  track began with one, every clip was resampled to 44.1 kHz and the output back to the phone's 48 kHz, and the fast
  audio path was refused (measured in the audio flinger: the track at 44100 Hz before, at 48000 Hz and a fast track
  after). The export doesn't use it (its own conversion after the mixer).
- `CompositionPlayer.java`, new `KlippSilenceMediaSource.java`: the silence of gaps and of video items (the merged
  silence track) is made at the mix's rate when `KlippAudio.playbackMixSampleRate` is set; Media3's
  `SilenceMediaSource` is always 44.1 kHz and was resampled to the mix at every item. A copy of `SilenceMediaSource`
  (Apache 2.0) with the sample rate as a parameter.
- `CompositionPlayer.java` (`handleSetPlayWhenReady`): a pause asked for during scrubbing mode holds when the mode is
  turned off. Media3 remembers that the player was playing when the mode came on and plays on afterwards, whatever was
  asked meanwhile: a drag begun during playback could turn the mode on a moment before the pause, and the film ran on
  under a paused app (OnePlus, test 590). `ScrubPauseTest` in the app.
- `PlaybackAudioGraphWrapper.java` (`klippSetScrubbing`), `CompositionPlayer.setScrubbingModeEnabled`,
  `SequenceRenderersFactory.java`: no audio is decoded, mixed or primed in scrubbing mode, and its seeks are put off to one
  reset when the mode ends. Every seek of a drag rebuilt the program's audio track (vivo, test 597). Also trace points for
  the decoder's reset and first picture.
- `VideoSampleExporter.isMuxerInputEnded`, new `KlippLastFrame.java`: an encoder that ends without the very last picture
  (Exynos, now and then) ends the file one frame earlier instead of failing the export; any other lost picture still does.
- `TransformerUtil.java` (`getValidColor`, new `klippUntaggedSdr`), `VideoSampleExporter.java`: a file that gives its
  matrix and range but no transfer (the Xiaomi 17 Ultra's log video, stock MiLog or a camera mod's S-Log3: BT.2020,
  full range, transfer unspecified) is SDR with its own matrix and range instead of BT.709 limited – sampled as BT.709
  limited, full-range BT.2020 YUV came out with contrast and saturation ×1.17 (measured against the source). Its
  output is BT.709 limited like other SDR.
- `SequenceAssetLoader.java` (new `closeConsumers`, `SampleConsumerWrapper`), `TransformerInternal.endInternal`: at the
  end of an export (failed, cancelled or completed) the way from the asset loaders to the sample consumers is closed,
  under a lock, before the sample exporters are released. Media3 releases the exporters before the asset loaders (so a
  video decoder's frames held by the video exporter are let go first), and in between an asset loader's own playback
  thread kept feeding its consumer: a late call reached a released `AudioGraphInput` and threw an
  `IllegalStateException` on that thread, logged there as a second "Playback error" after the export had already ended
  with its first error – at every cancel, and after every failure (a misleading trail: the first error was reported to
  the app all along). After the close every per-sample call through the wrapper answers "not now" (no input buffer,
  not queued, try again later), which the asset loaders handle until they are released right after.
  `TransformerShutdownTest` (app tests): an injected first error and a cancel, each followed by late calls.
- `DefaultEncoderFactory.java` (new `klippOperatingRate`, `klippListedMaxFps`, `videoFormatHook`): a video encoder
  asked to run as fast as possible (Media3's `Integer.MAX_VALUE`, or 1000 on some chips) gets the fastest frame rate
  it lists for the size instead (never below the film's). The OnePlus's HEVC encoder in VBR, given `MAX_VALUE` or 1000,
  never found its bitrate again after a black stretch (a gap, a fade to black): the rest of an export came out at
  0.1–1 of 7 Mbit/s, blurred. At 240 or 480 (what it lists) the bitrate comes back at once and the export is as fast;
  H.264 and AV1 were the same either way. `videoFormatHook`: the app sees (and in test builds adds to) the encoder's
  format before the encoder is made. `OperatingRateTest` (app tests).
- `DefaultEncoderFactory.java` (new `klippOutputFrameRate`, `klippWithOutputFrameRate`): the app names the finished
  file's frame rate for the video encoder. Media3 passes on the first input format's (`VideoEncoderWrapper`), or 30 when
  that has none, though Klipp's exports have a frame grid of their own (`FrameRateEffect`). An export at 25 frames a
  second whose encoder was told 30 came out at 25/30 of the bitrate (emulator, H.264 VBR: 8.332 of 10 and 9.998 of 12
  Mbit/s, every timestamp right). `KEY_FRAME_RATE` is still rounded to a whole number (23.976 → 24), the operating rate
  is still chosen by `klippOperatingRate` (its floor is now the file's rate), and Media3's device workaround (30) still
  wins. Unset for proxies, pre-renders and other files: Media3's own value. No timestamp changes.
  `ExportFrameRateTest` (app tests).
- New `KlippHdrOutput.java`, `TransformerInternal.createDecodedSampleExporter`, `MuxerWrapper.klippOutputPath`: an export
  that keeps HDR writes the transfer the app names for its output file, not the first input format's. Media3 takes the
  output colour from whichever sequence's first input reaches the sample exporter first – with several layers the upper
  layer's first clip (measured on a OnePlus, build 518: PQ under HLG gave an HLG file, HLG under PQ a PQ file), while the
  app had placed titles, the black for empty stretches and its Dolby Vision decision for the bottom track's first HDR
  clip. Only with `HDR_MODE_KEEP_HDR` and an HDR first input; each input is still converted from its own transfer.
  Since build 520 the same place also replaces the first input's static HDR metadata (mastering display, MaxCLL/MaxFALL,
  which describe one source, not the composition): PQ gets every value 0 – "unknown" in CTA-861.3/ST 2086 – and HLG none
  (`KlippHdrOutput.staticInfoFor`). Given none for PQ, a OnePlus encoder wrote values of its own (BT.2020, 1000 nits,
  MaxCLL 1000, MaxFALL 200). `TransformerUtil.getOutputMimeTypeAndHdrModeAfterFallback` reads
  `KlippHdrOutput.noHdrEncoderForTest` (test builds: no HDR encoder, so Media3's fallback from keeping HDR to tone mapping
  happens and the app can be shown to refuse it).
- New `KlippTimeTrace.java`, log points in `SequenceRenderersFactory` (`SequenceVideoRenderer.onStreamChanged`,
  `processOutputBuffer`), `ExoAssetLoaderVideoRenderer.feedConsumerFromDecoder` and `VideoEncoderGraphInput.onMediaItemChanged`
  (test builds, 525): each item's and frame's times as Media3 forms them – the preview's renderer offset, period position
  and composition offset per stream and each frame's buffer, stream and composition time; the export's decoder time per
  frame and the offset it adds per item – for measuring an item's start against the timeline's. Only read; off (no sink)
  unless the app's trace is on.
- 526 (test builds): the trace's ids – each stream and frame line names its renderer, stream serial, reset count, period,
  item, the item's key (its `KlippPreroll` effect object) and the period's place in the window (`positionInWindowUs`),
  `onPositionReset` logs a `reset` line, the export's item and decoder lines name the item – so a frame can be tied to its
  item and stream without the stream's own line. Only read; no timestamp changes.
- New `KlippFrameTimes.java` (test builds' prototype, 526, off by default): with a sink set,
  `SequenceVideoRenderer.processOutputBuffer` reports each frame it hands on – the item's key, the renderer, its reset
  count, the shared video graph’s flush count, the period, the period's place in the window and the frame's composition time – before the frame goes on, and
  `onPositionReset`/`onDisabled` report renderer resets independently of graph flushes. `VideoEncoderGraphInput.
  onMediaItemChanged` tells each `KlippFrameFill` among the item's effects the offset it adds to that item's frames
  (`klippItemOffset`), before the item's input stream is registered. Nothing changes a timestamp: with no sink and the
  default planner the code paths are Media3's.

- `SequenceAssetLoader.klippItemLengthUs` (581), used there and in `VideoEncoderGraphInput` (the picture's offsets): in an export or render a silent item moves the next one by its own length
  in the sequence, also when its file ended a little before it. Media3 added what the file gave: a clip played to its
  file's last frame could be up to a frame short, and every clip after it came that much early – measured, a sixth clip
  1.2 source frames ahead of its sound. The app fills the item's last slots with its last frame (KlippFrameFill).

### AAC-LC export

For the Android C2 AAC-LC encoder, DefaultCodec and AudioSampleExporter account for the two
1024-frame blocks before the decoded signal. KlippAac rounds up the last packet and allows
enough input to drain the delay even when EOS does not flush it. Packets beyond that boundary
are discarded on encoders that drain themselves. Recheck with impulses at both ends at 44.1
and 48 kHz on a Media3 upgrade. Other encoders and passthrough are unchanged.
- New `KlippCancel.java`, `TransformerInternal.cancel`: cancel() waits at most 4 s for the release, which then goes on on
  its own thread. Without a limit a hardware encoder that hangs held the app's main thread for good (ANR) when an export
  was cancelled. `stallForTest`: a release that takes long, for tests.
- `CompositionPlayer.java`: a player that never got a composition is released in full too; it left its playback thread
  running (test 600).
- `ExportException.MissingVideoFrames` says the last time written and the last time sent, so the log tells a lost last
  frame from one lost on the way.
- New `KlippFrameLedger.java`, used by `VideoSampleExporter`; `klippOutputNote` in `DefaultCodec` and
  `VideoEncoderWrapper`: when the encoder returns fewer pictures than it was sent, the error and the log (KlippEnc) name
  the missing times, how many pictures were waiting then, times that did not go forward, and output the codec wrapper
  skipped. Reordered output is not a loss: only what is left at the end is listed. Diagnostics only, the counts still
  decide. "Sent" is counted before the swap to the encoder's surface. `EncoderLossTest` in the app.

## Register all video layers before the first frame

TransformerInternal passes the video sequence indices to VideoSampleExporter. Klipp registers
them in order at graph initialization. An image loader can queue a transparent gap before
another loader requests its input. Waiting to register that input until then lets the compositor
emit a frame without the bottom layer. Stream formats and effects still arrive per item.

## Keep a clip's decoder until its last frames are taken

`SequenceAssetLoader.switchAssetLoader` releases the finished item's decoder only when the frame
processor has taken every video frame the decoder rendered (`KlippSwitchDrain`). A rendered frame
waits in the input surface's buffer queue, and releasing the decoder drops what is still queued
there, also frames that have already arrived. An export then lost an item's last frame or two
before a cut and showed the frame before it instead. The pending count
(`getPendingVideoFrameCount`, registered and not taken) is checked on the sequence's thread, at
once and then every 2 ms while frames are left. Nothing blocks and there is no fixed delay. With
nothing left the switch happens as before. The wait ends without a switch when the export ends or
is cancelled. If the count has not gone down for 2 s (a frame that never arrives), the switch
happens anyway, as it did before, and a warning is logged. Image and gap inputs report 0 and
switch at once, and so does an audio-only sequence. The last item never switches and is not
affected. Check this again on a Media3 upgrade if the input surface or the pending count changes.

- `SequenceRenderersFactory.SequenceVideoRenderer` gives the single renderer an 8 ms soft
  codec work budget only while playing and queuing invisible preroll. Long batches
  yield to the previous stream's presentation. Visible input, pause, reset and
  disable clear the budget. This does not apply to export.
  The app's `MixSourceFactory` opts into progressive AVC preroll trimming for preview only.
