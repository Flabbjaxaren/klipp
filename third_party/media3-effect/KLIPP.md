# Media3 effect 1.11.1 – Klipp's version

The source code of `androidx.media3:media3-effect:1.11.1` (Apache License 2.0, © The Android Open Source Project,
https://github.com/androidx/media), with a few changes. The module replaces the Maven artifact throughout the app
(`dependencySubstitution` in `app/build.gradle.kts`), so that Transformer and ExoPlayer use it too.

## Changes

- `KlippPrecision.java` (new): the "floating point through the whole chain" setting and a check that the context is
  OpenGL ES 3 and can render to RGBA16F.
- `TexturePool.java`: every texture pool (sampling, effects, the compositor, the final stage) gets RGBA16F when
  `KlippPrecision.highPrecision` is on – otherwise Media3 picks floating point only for HDR output. The color math (HDR,
  tone mapping) is unchanged. The textures made outside the pools follow the same rule (`KlippPrecision.use`):
  `KlippFrameFill`'s held frame, `DefaultFrameDroppingShaderProgram` and `SeparableConvolutionShaderProgram` – the
  export's fill had stored every frame in 8 bits.
- `KlippYuv.java` (new), `fragment_shader_klipp_sdr_external_yuv_es3.glsl` (new), `DefaultShaderProgram.java`,
  `InputSwitcher.java`: with `KlippPrecision.sdrYuv` (or a factory's GlObjectsProvider implementing `KlippYuv.Choice`)
  SDR video is sampled as YUV (EXT_YUV_target, as Media3 does for HDR) and converted with the file's own matrix, range
  and bit depth, unclamped – a camera's super-whites and sub-blacks reach the effects, and no driver picks another
  matrix than the file's. Not for SDR widened to BT.2020 (HDR output). The app turns it on per phone after a check.
- `MultipleInputVideoGraph.java`: the factory's `GlObjectsProvider` is kept behind the shared context (Klipp's
  10-bit encoder surfaces in multi-layer exports too).
- `DefaultVideoFrameProcessor.java`: `Factory.klippGlObjectsProvider()` for the change above.
- `FinalShaderProgramWrapper.java`: counts rendered and late-dropped frames (`KlippPrecision.framesShown`,
  `framesLate`, `lastLateAt`) for diagnostics and the preview's edit point layer.
  It also shows a single late frame (typically at a clip change) instead of dropping it – one at a time, at most every
  300 ms and never under sustained load (`KlippPrecision.takeLateFrame`, counted in `framesRescued`).
  During a paused seek, the composition's `KlippPrecision.FrameOwner` supplies a receipt only for the monitor
  surface. Only that chain waits for the GPU (`glFinish`). A successful buffer swap completes the original
  receipt even if another seek has since started. ScrubHandoff rejects obsolete receipts.
- `KlippBlend.java` (new): blend modes for the layers (multiply, screen, overlay, soft light, add, darken,
  lighten, difference). A layer's `OverlaySettings` that implements `KlippBlend.Settings` is blended with its mode.
- `DefaultCompositorGlProgram.java`: a layer with a blend mode is drawn by copying the image so far into a
  texture of its own and blending the layer with it in `KlippBlend`'s shader (`klippBlendWithMode`); other layers as before.

- `KlippPrecision.frameTrace` (diagnostics, off unless set): `FinalShaderProgramWrapper` reports each frame it hands to an
  output surface (and each it drops as late) with its presentation time and its chain.
- `KlippPriority.java` (new) and `DefaultGlObjectsProvider.java`: the video processing contexts are created with low
  GPU priority (EGL_IMG_context_priority) when the driver offers it, so the app's UI isn't queued behind heavy effects.

- `DefaultVideoCompositor.java`, `FinalShaderProgramWrapper.java`: diagnostics only – with
  `KlippPrecision.compositeTrace` set (the app's cut trace) the compositor logs each queued, released and composited
  frame per input (texture ids), the final stage each output texture rendered, released and the pool's reconfiguration;
  no change otherwise. Known Media3 issue they showed: the final stage rebuilds its output texture pool when its input
  size changes while the consumer (the compositor) still holds a texture, and its timestamp queue then frees a texture
  still in use – Klipp keeps every layer at one size (blank gaps at the layer's size) so it never happens.

- `KlippFrameFill.java` (new): a frame for every slot of the timeline's frame rate before a transition is drawn, in
  the export and pre-rendering (a whip over a 30 fps source in a 60 fps timeline moved at 30). Uses
  `FrameCacheGlShaderProgram` (package-private, hence here); its bookkeeping (`Queue`) is plain and tested in the app.
  A planner may answer `UNSEEN` for a frame: it is kept (repeated into the slots before the next one) but not shown –
  a pre-rendered part's pre-roll, so the part's first slots hold the frame the whole timeline holds there.
- `FinalShaderProgramWrapper.java`, `DefaultVideoFrameProcessor.java`: with `KlippPrecision.earlyStreamEnd` (the app's
  live cuts with one renderer), a stream change that is not the end of all input counts as processed at once, even while
  the old stream's last frames still wait for their release in the last stage. The next stream's effects are set up
  meanwhile, so its first frame no longer enters the chain only after the old stream's last frame was shown.
  - The waiting frames remember the stage they came from (`klippFrom`); their textures go back there.
  - The old effects are kept (`klippRetired`) until those frames have left, then released.
  - Final matrices set meanwhile wait until then.
  - A flush or a redraw ends the wait.
  - The diagnostics also log the stream change steps (regstream, regframe, configpending, streamprocessed, flush,
    endofinput, etm, fsw).
- `BaseGlShaderProgram.java`: a released program hands a late frame back undrawn (and logs it, tag `KlippGl`). A
  frame handed on before the chain was rebuilt – a task already in the GL thread's queue (`FrameConsumptionManager`) –
  could reach a program after its release: it drew with the deleted GL program ("glError: invalid value" in
  `glUseProgram`) and the player failed, the picture standing still (vivo, paused seeks around a pre-rendered push).

- `MultipleInputVideoGraph.java`: the fence that comes with every composited frame (`onCompositionVideoFrameProcessorInputFrameProcessed`)
  is deleted. Upstream drops it: one GL sync object leaked per frame, and after ~13 500 frames the driver had none left
  (`glError: out of memory` in `TexIdTextureManager`'s `createGlSyncFence`) – every export or pre-render longer than ~9 minutes
  with an upper layer or a title failed.

The resources (`res/raw`, shaders) and the manifest come from the AAR file of the same version.

To update: unpack `media3-effect-<version>-sources.jar` and the AAR's `res/` here and redo the changes above.

## Texture unit 0 after every pass (2026-12-09)

`KlippPrecision.restoreTextureUnit` (default on): `BaseGlShaderProgram` makes texture unit 0 active again after each
`drawFrame`, and `DefaultCompositorGlProgram.drawFrame` after its composite. A composition with several layers runs
all its passes (the inputs' effects, the compositor, the finishing effects) in one GL context; a pass that samples on
unit 1 or above (Klipp's look and grade LUTs, a grade's curves, motion blur, a blend mode's copy of the image so far)
left that unit active, and the next layer's frames went missing from the composite – with a timeline look over two
layers, the upper layer was in the first 5 frames only (Android 12 and 14 emulators; A/B with the bridge's
`film_test op=lookunit`). Guarded by `VendoredPatchesTest`.

## SDR pictures on HDR video (2026-12-16)

`KlippSdrOverlay.java` (new), `OverlayShaderProgram.java`: on HDR video every `BitmapOverlay` that isn't a `TextOverlay`
was taken for an Ultra HDR picture and needed a gain map – the app's titles and captions (plain SDR pictures) stopped an
export that keeps HDR at once (IllegalArgumentException; on Android 13 and older an IllegalStateException). An overlay
implementing `KlippSdrOverlay` is drawn as a `TextOverlay` is, with its own matrix (linear BT.709 → the chain's linear
BT.2020, SDR white at the HDR signal's reference white) in place of the text's luminance scale. Guarded by
`VendoredPatchesTest`.

## HDR input in the compositor (2026-12-16)

`DefaultVideoCompositor.java`, `TexturePool.java`, `DefaultCompositorGlProgram.java`: Media3's compositor refused HDR input
("HDR input is not supported"), so an export that keeps HDR stopped with a clip on any upper layer. The layers' chains
already hand over their pictures in the output's own signal (HLG or PQ, BT.2020), as they do SDR in its gamma, and the
stage after the compositor reads them so – the refusal is gone. With HDR input (seen on the first frame, before anything
is composited) the compositor's output textures (`TexturePool.klippRequireHighPrecision`) and a blend mode's copy of the
image so far (`klippHdr`) are floating point whatever `KlippPrecision` says. Layers are mixed in the signal, as in SDR.
Guarded by `VendoredPatchesTest`.

## PQ shadows in full precision (2026-12-16)

`fragment_shader_transformation_external_yuv_es3.glsl`, `fragment_shader_transformation_hdr_internal_es3.glsl`: the linear
light after the EOTF was held in `mediump` (the shaders' default). PQ's EOTF gives 1 = 10 000 cd/m², and before
`scaleHdrLuminance` takes it to the chain's 1 = 1000 everything under about 0.6 cd/m² is below half precision's smallest
normal number – Adreno flushed it, and an export that keeps HDR from PQ footage lost its shadows (a channel at code 100 of
1023 came out 0; HLG lost only codes under 14). The light is `highp` from the EOTF to the OETF. Left: under about
0.06 cd/m² (the half precision of the chain's own textures, 1 = 1000) – raising the later passes to `highp` changed nothing
measurable, so they stay as they are. Guarded by `VendoredPatchesTest`.

2026-12-24: both shaders are `highp` by default, also the sampled YUV, its matrix and offset. On the Galaxy S21 Ultra
100 cd/m² in PQ came out as 142 of 255 instead of 137 in the monitor. `pqEotf`'s first power lies just under 1, and one
half-precision step there is about 10 % of the light: rounded to half precision the formula gives 142.3, in full
precision 138 (`VendoredPatchesTest.pqNeedsFullPrecision`). That the driver works in half precision there is inferred
from this match, not read from the compiled shader.

## The scale of a 10-bit sample in HDR input (2026-12-24)

`KlippPrecision.wideTenBitYuv`, `KlippYuv.hdrSampleScale`, `DefaultShaderProgram.java` and
`fragment_shader_transformation_external_yuv_es3.glsl` (`uKlippYuvScale`): Media3's matrix and offsets are for P010 read as
code · 64 / 65535. The Galaxy S21 Ultra's grays (PQ 203 cd/m²: 180/175/180) fit samples of code / 1020, 256/255 larger:
neutral chroma then reads 0.50196 instead of 0.5. The scale is inferred from those grays (`SdrYuvTest`), and measured on
each phone by the app's `SdrYuvCheck` on a clip with known codes – no list of models. Unmeasured or unclear: as before.
SDR input and 8-bit HDR input are not touched. Guarded by `VendoredPatchesTest`.

## HDR clips straight into the HLG export (2026-12-16)

`KlippHlgPass.java` (new), `InputSwitcher.java`, `DefaultVideoFrameProcessor.java`: the HLG export runs an SDR chain (the
encoder alone is told BT.2020 / HLG). An HDR clip was tone mapped to SDR at sampling and Klipp widened it back with
BT.2408 – an HLG source came out about as dark and flat as its SDR version (a tile at 849/100/243 became 613/211/134).
Klipp now puts a `KlippHlgPass` marker in an ungraded clip's effects, carrying the BT.2408 conversion. When the stream is
registered, the processor resolves it by the input: HDR input (decoded as HDR – the export tone maps on the GPU) is sampled
straight to the HLG signal (`InputSwitcher.setKlippHlgPass`: the sampling program is made for an HLG BT.2020 output, no
tone mapping) and the marker is dropped; SDR input gets the conversion in the marker's place. Effects implementing
`KlippHlgPass.Aware` (Klipp's chroma key) are swapped for their HLG-signal version for HDR input. Measured on a OnePlus:
HLG source tiles within 3 codes, at 20 Mbit/s 0.4 codes from the source on average. Guarded by `VendoredPatchesTest`.

## PQ and HLG through HLG's OOTF (2026-12-16)

`fragment_shader_transformation_external_yuv_es3.glsl` (`uKlippOotf`, `klippOotf`), `DefaultShaderProgram.java`
(`klippOotf`, a `klippFinalTransfer` parameter), `InputSwitcher.java` / `DefaultVideoFrameProcessor.java` (the output's
transfer handed to the sampling, which itself writes linear light in an HDR chain): Media3 took PQ's display light as HLG's
scene light and the other way round. PQ's 203 cd/m² reference white became 70 % HLG instead of BT.2408's 75 % – PQ clips
in an HLG file (the HLG export, or an export that keeps HDR in HLG) were about 28 % darker in the mid tones than the SDR
clips and titles beside them, and HLG clips in a PQ file brighter. An HDR input of the other transfer now goes through
BT.2100's OOTF for a 1000 cd/m² display (system gamma 1.2, BT.2020 luma): PQ → HLG the inverse, HLG → PQ the OOTF. Same
transfer in and out: unchanged. Measured on a OnePlus: PQ → HLG within 9 codes of BT.2100, HLG → PQ within 1.
Guarded by `VendoredPatchesTest`.

## Full-range HDR input keeps its black (2026-12-17)

`fragment_shader_transformation_external_yuv_es3.glsl` (`uKlippFullRange`), `DefaultShaderProgram.java`: the HDR
sampling picked the full-range matrix for a full-range input but still took the limited range's black (0.0625) off it, so
a full-range HDR file (a phone's PQ recording) came out 64 codes (10-bit) too dark – in every export and in playback. The
offset is now 0 for a full-range input. Measured on a OnePlus with a full-range PQ recording. Guarded by
`VendoredPatchesTest`.

## The HLG marker's HDR-input effect (2026-12-17)

`KlippHlgPass.java` (`hlgSignal`, a nullable `sdrToHlg`), `DefaultVideoFrameProcessor.java`: the marker can put an effect
of its own in its place for HDR input too (and nothing for SDR input). The HLG export's graded HDR clip uses it: its HLG
signal goes to SDR values with BT.2408's exact inverse before the grade and back after it.


## Item offset to the fill (2026-12-19, test builds)

`KlippFrameFill.klippItemOffset` and `Planner.onItemOffset` (default: nothing): the transformer's
`VideoEncoderGraphInput` tells an item's fill the offset Media3 adds to that item's frames, before the item's first
frame. Klipp's test builds use it for a prototype (off by default) that chooses an export frame at the item's start in
Klipp's timeline instead of Media3's; the frame's timestamp, the slots it fills and the time given to later effects
(`sourceOf`) are unchanged.

## Shared video transform

DefaultShaderProgram includes KlippVideoColor in the external YUV and HDR internal samplers.
The OpenGL HLG and PQ paths convert to BT.2020 display light before the common BT.2446-1
Method A transform. Film processing and SDR video expansion share this shader source.
Update KlippVideoColor.VERSION when changing the mapping. See docs/hdr-curve.md.

FinalShaderProgramWrapper reports the size each frame was drawn at for its surface (KlippPrecision.FrameTrace.onDrawn):
the app hides a resized monitor surface behind its own picture until a frame of the new size is in it.
- `FinalShaderProgramWrapper.java`, `KlippPrecision.ScrubSwap`: the monitor's surfaces (the program player's and the upper
  layers') may wait up to 24 ms for one another before a drag's frame is queued, so the tracks change together (test 597).
- `ExternalTextureManager.java`: the latch that `releaseAllRegisteredFrames()` waits for is volatile and read once where it
  is counted down. The GL thread checked the field and read it again; the playback thread clears it as soon as it is
  released, so a flush could end in a NullPointerException that stopped the player (seen while scrubbing, test 599).
- `ExternalTextureManager.java`: a flush also ends the wait for the previous stream's last frames, and its timer's task is
  ignored after it (it removed the frames registered after a seek). `DefaultVideoFrameProcessor.java`: `flush()` reads the
  active texture manager again after the executor's flush, when a running configuration has changed it (test 600).

## A waiting stream is replaced in the layer players (2026-12-28)

`DefaultVideoFrameProcessor.java` (`Factory.Builder.setKlippReplaceWaitingStream`, default off): `registerInputStream`
blocks until the stream registered before it is configured, and that one waits for the last frames of the stream before
it. In a paused player those frames can wait for a flush, which runs on the same playback thread: two effect changes in
a row then locked the thread for ever, and the upper layer was gone once its still was taken away (thread dump of the R8
build: `setVideoEffects` → `registerInputStream` → `ConditionVariable.block`). With the option on, a stream still waiting
to be configured is replaced by the new one. It has no frames: none are accepted before it is configured. Only Klipp's
layer players turn it on (`LayerVideoRenderer`, through `MediaCodecVideoRenderer.klippVideoGraphFactory`). Exports,
pre-rendering and the main player configure every stream in order, as before. Guarded by `WaitingStreamTest` (on a
device) and `VendoredPatchesTest`.

## Frames that only end their item are not drawn (2027-01-01)

`FinalShaderProgramWrapper.java`, `KlippPrecision.FrameOwner.takeEndOnly` (default: false): playback keeps an item's last
decoded frames for Media3's end of item even when no slot is left for them (1–2 µs before the cut; the export drops them).
They were drawn and swapped like any other. Two of them for the same refresh filled the surface's queue and the GL thread
stood in `eglSwapBuffers` for up to about 30 ms, and the first one's texture, held until its release, kept the end of the
stream – and so the next clip's effects – waiting. Such a frame is still announced and released in its turn, but its
texture goes back when it arrives and nothing is swapped: the picture before it stays, as in the export. It is drawn as
before when it is the first frame after a flush or on a new surface, while a receipt is awaited, and in a redraw. Texture
output and encoders are not touched. Guarded by `KlippEndFrameTest` and `FrameGridTest`.

A stream doesn't count as processed early while its own final matrices still wait for the frames of the stream before it
(`klippPendingMatrices`; a clip so short that two stream ends overlap): the third stream's matrices replaced them. It then
ends with its last frame, as in Media3. Klipp's playback chain ends in an effect of its own and has no final matrices, so
its timing is the same. Guarded by `KlippEndFrameTest`.

A frame that comes while there is no output surface doesn't count as a picture (`klippHasPicture`), so an end frame on
the surface that follows is drawn. All of this state is used on the GL thread only. Guarded by `KlippEndFrameTest`.

## The last shader is kept when there are no final matrices (2027-01-01)

`FinalShaderProgramWrapper.java` (`klippKeepsEmptyMatrices`): every new set of effects marked the last stage's matrices as
changed, also from none to none (Klipp's playback chain). The next frame drawn – the old clip's last one if it still
waited, otherwise the new clip's first – then deleted the shader and built the same one again on the GL thread. In a
Samsung trace those frames took 6–18 ms from release to swap against about 2–5 ms for most others; how much of that is
the rebuild is not measured by itself. Now none to none changes nothing. A change already noted stays noted, waiting
matrices are still applied, and a new size, rotation or surface rebuilds as before. Only manual rendering to a screen:
encoders (also those with manual rendering, `VideoSampleExporter`), automatic rendering and texture output are as
before, and so are matrices that are not empty, even equal ones. If releasing the shader fails when the surface goes
away, the reference is dropped too: the next clip change would no longer replace it. Guarded by `KlippEndFrameTest`.

## EGL failures at the output surface are logged (2026-12-28)

`FinalShaderProgramWrapper.java` (`klippLogEglFailure`): Media3 ignores the results of `eglPresentationTimeANDROID` and
`eglSwapBuffers`, so a frame lost there looks the same as one lost in the encoder. A failure is now logged (tag
`FinalShaderWrapper`) with the call, the EGL error code, the frame's time, the time given to EGL and whether the surface
is an encoder's. Diagnostics only: the swap still follows a refused time, and frame counts, callbacks and exceptions are
unchanged. `eglGetError` is read only after a failure, right after the failed call. A successful swap doesn't prove that
the encoder took the frame: without a log line the loss may still lie between the surface's queue and the encoder.
