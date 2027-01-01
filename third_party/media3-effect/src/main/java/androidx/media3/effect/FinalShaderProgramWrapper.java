/*
 * Copyright 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * Modified for Klipp (2026) – this file differs from Media3 1.11.1; the changes are marked "Klipp" and
 * listed in third_party/media3-effect/KLIPP.md.
 */
package androidx.media3.effect;

import static androidx.media3.common.VideoFrameProcessor.RENDER_OUTPUT_FRAME_WITH_PRESENTATION_TIME;
import static androidx.media3.effect.DebugTraceUtil.COMPONENT_VFP;
import static androidx.media3.effect.DebugTraceUtil.EVENT_RENDERED_TO_OUTPUT_SURFACE;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;

import android.content.Context;
import android.opengl.EGL14;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.view.Surface;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.GlObjectsProvider;
import androidx.media3.common.GlTextureInfo;
import androidx.media3.common.SurfaceInfo;
import androidx.media3.common.VideoFrameProcessingException;
import androidx.media3.common.VideoFrameProcessor;
import androidx.media3.common.util.GlUtil;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.LongArrayQueue;
import androidx.media3.common.util.Size;
import androidx.media3.common.util.SystemClock;
import androidx.media3.effect.DefaultVideoFrameProcessor.WorkingColorSpace;
import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import org.checkerframework.checker.nullness.qual.MonotonicNonNull;

/**
 * Wrapper around a {@link DefaultShaderProgram} that renders to either the provided output surface
 * or texture.
 *
 * <p>Also renders to a debug surface, if provided.
 *
 * <p>The wrapped {@link DefaultShaderProgram} applies the {@link GlMatrixTransformation} and {@link
 * RgbMatrix} instances passed to the constructor, followed by any transformations needed to convert
 * the frames to the dimensions specified by the provided {@link SurfaceInfo}.
 *
 * <p>This wrapper is used for the final {@link DefaultShaderProgram} instance in the chain of
 * {@link DefaultShaderProgram} instances used by {@link VideoFrameProcessor}.
 */
/* package */ final class FinalShaderProgramWrapper implements GlShaderProgram, GlTextureProducer {
  @Nullable KlippPrecision.FrameOwner frameOwner;

  public interface Listener {
    /**
     * Called when one input stream is fully processed following {@link
     * #signalEndOfCurrentInputStream()}.
     */
    void onInputStreamProcessed();

    /** Called when a frame is rendered to the output surface. */
    void onFrameRendered(long presentationTimeUs);

    /**
     * Klipp: whether a stream that ends while its last frames wait for their release may count as processed at once
     * (the next stream's effects are then set up while they wait; see {@link #klippOldFramesDone}).
     */
    default boolean klippReleaseEarly() {
      return false;
    }

    /** Klipp: the frames of streams that counted as processed early have all left this stage. */
    default void klippOldFramesDone() {}
  }

  private static final String TAG = "FinalShaderWrapper";
  private static final int SURFACE_INPUT_CAPACITY = 1;

  // All fields but videoFrameProcessingTaskExecutor should be accessed only on the GL thread.

  private final Context context;
  private final List<GlMatrixTransformation> matrixTransformations;
  private final List<RgbMatrix> rgbMatrices;
  private final EGLDisplay eglDisplay;
  private final EGLContext eglContext;
  private final EGLSurface placeholderSurface;
  private final ColorInfo outputColorInfo;
  private final VideoFrameProcessingTaskExecutor videoFrameProcessingTaskExecutor;
  private final Executor videoFrameProcessorListenerExecutor;
  private final VideoFrameProcessor.Listener videoFrameProcessorListener;
  private final Queue<TimedGlTextureInfo> availableFrames;
  /**
   * Klipp: the stage each of {@link #availableFrames} came from (same order) – a frame of a stream that counted as
   * processed early goes back to the effects it came from, which are kept until then.
   */
  private final Queue<InputListener> klippFrom = new ConcurrentLinkedQueue<>();
  /** Klipp: how many of {@link #availableFrames} (the oldest) belong to streams that counted as processed early. */
  private int klippOldFrames;
  /** Klipp: matrices set for the next stream while frames of the old one wait (applied after them). */
  @Nullable private List<GlMatrixTransformation> klippPendingMatrices;
  @Nullable private List<RgbMatrix> klippPendingRgb;
  /**
   * Klipp: the frames of {@link #availableFrames} that only end their item. Their textures are already handed back; the
   * entry stays so that every announced frame is still released once, in order and at its time.
   */
  private final java.util.Set<TimedGlTextureInfo> klippEndOnly =
      java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
  /** Klipp: a frame with a picture has come since the last flush or new surface (only then may an end frame go undrawn). */
  private boolean klippHasPicture;
  private final TexturePool outputTexturePool;
  private final LongArrayQueue outputTextureTimestamps; // Synchronized with outputTexturePool.
  private final LongArrayQueue syncObjects;
  @Nullable private final GlTextureProducer.Listener textureOutputListener;
  private final @WorkingColorSpace int sdrWorkingColorSpace;
  private final boolean renderFramesAutomatically;

  private int inputWidth;
  private int inputHeight;
  @Nullable private DefaultShaderProgram defaultShaderProgram;
  // Whether the input stream has ended, but not all input has been released. This is relevant only
  // when renderFramesAutomatically is false. Ensures all frames are rendered before reporting
  // onInputStreamProcessed.
  // TODO: b/320481157 - Apply isInputStreamEnded to texture output as well.
  private boolean isInputStreamEndedWithPendingAvailableFrames;
  private InputListener inputListener;
  private @MonotonicNonNull Size outputSizeBeforeSurfaceTransformation;
  private @MonotonicNonNull Listener listener;
  private boolean matrixTransformationsChanged;
  private boolean outputSurfaceInfoChanged;
  private boolean checkResizedViewport;
  private final int[] bufferSize = new int[2];
  @Nullable private SurfaceInfo outputSurfaceInfo;

  private long redrawFramePresentationTimeUs;

  /** Wraps the {@link Surface} in {@link #outputSurfaceInfo}. */
  @Nullable private EGLSurface outputEglSurface;

  public FinalShaderProgramWrapper(
      Context context,
      EGLDisplay eglDisplay,
      EGLContext eglContext,
      EGLSurface placeholderSurface,
      ColorInfo outputColorInfo,
      VideoFrameProcessingTaskExecutor videoFrameProcessingTaskExecutor,
      Executor videoFrameProcessorListenerExecutor,
      VideoFrameProcessor.Listener videoFrameProcessorListener,
      @Nullable GlTextureProducer.Listener textureOutputListener,
      int textureOutputCapacity,
      @WorkingColorSpace int sdrWorkingColorSpace,
      boolean renderFramesAutomatically) {
    this.context = context;
    this.matrixTransformations = new ArrayList<>();
    this.rgbMatrices = new ArrayList<>();
    this.eglDisplay = eglDisplay;
    this.eglContext = eglContext;
    this.placeholderSurface = placeholderSurface;
    this.outputColorInfo = outputColorInfo;
    this.videoFrameProcessingTaskExecutor = videoFrameProcessingTaskExecutor;
    this.videoFrameProcessorListenerExecutor = videoFrameProcessorListenerExecutor;
    this.videoFrameProcessorListener = videoFrameProcessorListener;
    this.textureOutputListener = textureOutputListener;
    this.sdrWorkingColorSpace = sdrWorkingColorSpace;
    this.renderFramesAutomatically = renderFramesAutomatically;

    inputListener = new InputListener() {};
    availableFrames = new ConcurrentLinkedQueue<>();

    boolean useHighPrecisionColorComponents = ColorInfo.isTransferHdr(outputColorInfo);
    outputTexturePool = new TexturePool(useHighPrecisionColorComponents, textureOutputCapacity);
    outputTextureTimestamps = new LongArrayQueue(textureOutputCapacity);
    syncObjects = new LongArrayQueue(textureOutputCapacity);
    redrawFramePresentationTimeUs = C.TIME_UNSET;
  }

  // GlTextureProducer interface. Can be called on any thread.

  @Override
  public void releaseOutputTexture(long presentationTimeUs) {
    videoFrameProcessingTaskExecutor.submit(() -> releaseOutputTextureInternal(presentationTimeUs));
  }

  private void releaseOutputTextureInternal(long presentationTimeUs) throws GlUtil.GlException {
    checkState(textureOutputListener != null);
    if (KlippPrecision.compositeTrace != null) {
      KlippPrecision.composite("fsw" + System.identityHashCode(this) + " release upTo=" + presentationTimeUs + " free=" + outputTexturePool.freeTextureCount() + " queue=" + outputTextureTimestamps.size());
    }
    while (outputTexturePool.freeTextureCount() < outputTexturePool.capacity()
        && outputTextureTimestamps.element() <= presentationTimeUs) {
      if (KlippPrecision.compositeTrace != null) KlippPrecision.composite("fsw" + System.identityHashCode(this) + " freed ts=" + outputTextureTimestamps.element());
      outputTexturePool.freeTexture();
      outputTextureTimestamps.remove();
      GlUtil.deleteSyncObject(syncObjects.remove());
      inputListener.onReadyToAcceptInputFrame();
    }
  }

  // GlShaderProgram interface. Must be called on the GL thread.

  @Override
  public void setInputListener(InputListener inputListener) {
    videoFrameProcessingTaskExecutor.verifyVideoFrameProcessingThread();
    this.inputListener = inputListener;
    for (int i = 0; i < getInputCapacity(); i++) {
      inputListener.onReadyToAcceptInputFrame();
    }
  }

  @Override
  public void setOutputListener(OutputListener outputListener) {
    // The VideoFrameProcessor.Listener passed to the constructor is used for output-related events.
    throw new UnsupportedOperationException();
  }

  @Override
  public void setErrorListener(Executor executor, ErrorListener errorListener) {
    // The VideoFrameProcessor.Listener passed to the constructor is used for errors.
    throw new UnsupportedOperationException();
  }

  public void setListener(Listener listener) {
    videoFrameProcessingTaskExecutor.verifyVideoFrameProcessingThread();
    this.listener = listener;
  }

  @Override
  public void signalEndOfCurrentInputStream() {
    videoFrameProcessingTaskExecutor.verifyVideoFrameProcessingThread();
    KlippPrecision.composite("fsw end waiting=" + availableFrames.size());
    if (availableFrames.isEmpty()) {
      checkNotNull(listener).onInputStreamProcessed();
      isInputStreamEndedWithPendingAvailableFrames = false;
    } else if (klippPendingMatrices == null && checkNotNull(listener).klippReleaseEarly()) {
      // Klipp: the frames wait for their release, the next stream's effects are set up meanwhile. Not while this
      // stream's own matrices still wait for the one before it (a very short clip): the next stream's would replace
      // them, and this stream's frames would be drawn without them.
      checkState(!renderFramesAutomatically);
      klippOldFrames = availableFrames.size();
      isInputStreamEndedWithPendingAvailableFrames = false;
      KlippPrecision.composite("fsw early end old=" + klippOldFrames);
      listener.onInputStreamProcessed();
    } else {
      checkState(!renderFramesAutomatically);
      isInputStreamEndedWithPendingAvailableFrames = true;
    }
  }

  /** Klipp: whether frames of a stream that counted as processed early still wait here. */
  /* package */ boolean klippHasOldFrames() {
    return klippOldFrames > 0;
  }

  private void klippOldFrameLeft() {
    if (klippOldFrames > 0 && --klippOldFrames == 0) {
      klippOldDone();
    }
  }

  private void klippOldDone() {
    klippOldFrames = 0;
    if (klippPendingMatrices != null) {
      List<GlMatrixTransformation> m = klippPendingMatrices;
      List<RgbMatrix> r = checkNotNull(klippPendingRgb);
      klippPendingMatrices = null;
      klippPendingRgb = null;
      setMatrixTransformations(m, r);
    }
    KlippPrecision.composite("fsw old frames done");
    checkNotNull(listener).klippOldFramesDone();
  }

  @Override
  public void queueInputFrame(
      GlObjectsProvider glObjectsProvider, GlTextureInfo inputTexture, long presentationTimeUs) {
    videoFrameProcessingTaskExecutor.verifyVideoFrameProcessingThread();

    if (!isWaitingForRedrawFrame()) {
      // Don't report output available when redrawing - the redrawn frames are released immediately.
      videoFrameProcessorListenerExecutor.execute(
          () ->
              videoFrameProcessorListener.onOutputFrameAvailableForRendering(
                  presentationTimeUs, /* isRedrawnFrame= */ false));
    }

    if (textureOutputListener == null) {
      if (renderFramesAutomatically) {
        renderFrame(
            glObjectsProvider,
            inputTexture,
            presentationTimeUs,
            /* renderTimeNs= */ presentationTimeUs * 1000,
            inputListener);
      } else {
        TimedGlTextureInfo frame = new TimedGlTextureInfo(inputTexture, presentationTimeUs);
        boolean endOnly = klippTakeEndOnly(presentationTimeUs);
        availableFrames.add(frame);
        klippFrom.add(inputListener);
        if (endOnly) {
          // Klipp: held until its release, its texture kept the item's end – and the next item's effects – waiting
          klippEndOnly.add(frame);
          KlippPrecision.composite("fsw end-only queued pts=" + presentationTimeUs);
          inputListener.onInputFrameProcessed(inputTexture);
        } else if (outputSurfaceInfo != null) {
          // (without a surface nothing is drawn: the next surface starts without a picture)
          klippHasPicture = true;
        }
        if (isWaitingForRedrawFrame()) {
          if (presentationTimeUs == redrawFramePresentationTimeUs) {
            redrawFramePresentationTimeUs = C.TIME_UNSET;
            videoFrameProcessorListenerExecutor.execute(
                () ->
                    videoFrameProcessorListener.onOutputFrameAvailableForRendering(
                        presentationTimeUs, /* isRedrawnFrame= */ true));
            renderFrame(
                glObjectsProvider,
                inputTexture,
                presentationTimeUs,
                /* renderTimeNs= */ SystemClock.DEFAULT.nanoTime(),
                inputListener);
            availableFrames.clear();
            klippFrom.clear();
            klippEndOnly.clear();
          } else {
            // Skip other frames when waiting for the replay frame to arrive, so that the producer
            // can continue processing, but keep it in the availableFrames for the player to call
            // renderFrame.
            inputListener.onInputFrameProcessed(inputTexture);
          }
        }
      }
      inputListener.onReadyToAcceptInputFrame();
    } else {
      checkState(outputTexturePool.freeTextureCount() > 0);
      renderFrame(
          glObjectsProvider,
          inputTexture,
          presentationTimeUs,
          /* renderTimeNs= */ presentationTimeUs * 1000,
          inputListener);
    }
  }

  @Override
  public void releaseOutputFrame(GlTextureInfo outputTexture) {
    // FinalShaderProgramWrapper cannot release output textures using GlTextureInfo.
    throw new UnsupportedOperationException();
  }

  @Override
  public void flush() {
    videoFrameProcessingTaskExecutor.verifyVideoFrameProcessingThread();
    // Drops all frames that aren't rendered yet.
    availableFrames.clear();
    klippFrom.clear();
    klippEndOnly.clear();
    klippHasPicture = false;
    isInputStreamEndedWithPendingAvailableFrames = false;
    if (klippOldFrames > 0) {
      klippOldDone();
    }
    redrawFramePresentationTimeUs = C.TIME_UNSET;
    if (defaultShaderProgram != null) {
      defaultShaderProgram.flush();
    }

    // Signal flush upstream.
    inputListener.onFlush();
    if (textureOutputListener == null) {
      for (int i = 0; i < getInputCapacity(); i++) {
        inputListener.onReadyToAcceptInputFrame();
      }
    }
  }

  @Override
  public void release() throws VideoFrameProcessingException {
    videoFrameProcessingTaskExecutor.verifyVideoFrameProcessingThread();
    if (defaultShaderProgram != null) {
      defaultShaderProgram.release();
      defaultShaderProgram = null;
    }
    try {
      outputTexturePool.deleteAllTextures();
      GlUtil.destroyEglSurface(eglDisplay, outputEglSurface);
      GlUtil.checkGlError();
    } catch (GlUtil.GlException e) {
      throw new VideoFrameProcessingException(e);
    } finally {
      outputEglSurface = null;
    }
  }

  /**
   * Finishes the flushing process.
   *
   * <p>In {@link DefaultVideoFrameProcessor}, a {@link #flush()} travels from the last effect to
   * the first - the opposite direction of queueing frames. It is possible that the final shader
   * program wrapper produces an output frame after the call to {@link #flush()}.
   */
  public void flushFinished() {
    // The downstream consumer must already have been flushed, so the textureOutputListener
    // implementation does not access its previously output textures, per its contract. However, the
    // downstream consumer may not have called releaseOutputTexture on all these textures. Release
    // all output textures that aren't already released.
    if (textureOutputListener != null) {
      if (KlippPrecision.compositeTrace != null) KlippPrecision.composite("fsw" + System.identityHashCode(this) + " flushFinished");
      outputTexturePool.freeAllTextures();
      outputTextureTimestamps.clear();
      syncObjects.clear();
      for (int i = 0; i < getInputCapacity(); i++) {
        inputListener.onReadyToAcceptInputFrame();
      }
      try {
        textureOutputListener.flush();
      } catch (VideoFrameProcessingException e) {
        videoFrameProcessorListenerExecutor.execute(() -> videoFrameProcessorListener.onError(e));
      }
    }
  }

  /**
   * Sets the list of {@link GlMatrixTransformation GlMatrixTransformations} and list of {@link
   * RgbMatrix RgbMatrices} to apply to the next {@linkplain #queueInputFrame queued} frame.
   *
   * <p>The new transformations will be applied to the next {@linkplain #queueInputFrame queued}
   * frame.
   *
   * <p>Must be called on the GL thread.
   */
  public void setMatrixTransformations(
      List<GlMatrixTransformation> matrixTransformations, List<RgbMatrix> rgbMatrices) {
    videoFrameProcessingTaskExecutor.verifyVideoFrameProcessingThread();
    if (klippOldFrames > 0
        && !(this.matrixTransformations.equals(matrixTransformations)
            && this.rgbMatrices.equals(rgbMatrices))) {
      // Klipp: frames of the old stream still wait – they are drawn with its matrices
      klippPendingMatrices = new ArrayList<>(matrixTransformations);
      klippPendingRgb = new ArrayList<>(rgbMatrices);
      return;
    }
    if (klippKeepsEmptyMatrices(matrixTransformations, rgbMatrices)) {
      return;
    }
    this.matrixTransformations.clear();
    this.matrixTransformations.addAll(matrixTransformations);
    this.rgbMatrices.clear();
    this.rgbMatrices.addAll(rgbMatrices);
    matrixTransformationsChanged = true;
  }

  /**
   * Klipp: playback to a screen had no final matrices and gets none: the shader stays valid. It was deleted and built
   * again in the first frame drawn after every clip change. A change already noted stays noted (the flag isn't touched),
   * and size and surface changes have flags of their own. Encoders and texture output rebuild as before.
   */
  private boolean klippKeepsEmptyMatrices(
      List<GlMatrixTransformation> newMatrices, List<RgbMatrix> newRgb) {
    return textureOutputListener == null
        && !renderFramesAutomatically
        && outputSurfaceInfo != null
        && !outputSurfaceInfo.isEncoderInputSurface
        && klippPendingMatrices == null
        && matrixTransformations.isEmpty()
        && rgbMatrices.isEmpty()
        && newMatrices.isEmpty()
        && newRgb.isEmpty();
  }

  public void renderOutputFrame(GlObjectsProvider glObjectsProvider, long renderTimeNs) {
    videoFrameProcessingTaskExecutor.verifyVideoFrameProcessingThread();
    if (textureOutputListener != null) {
      return;
    }
    checkState(!renderFramesAutomatically);
    if (availableFrames.isEmpty()) {
      // This only happens with redrawn frame. The available output frame notification on the player
      // side runs on another thread and when redrawing rapidly, the player could receive an output
      // frame from a previous redraw.
      return;
    }

    TimedGlTextureInfo oldestAvailableFrame = availableFrames.remove();
    InputListener from = klippFrom.remove();
    if (klippEndOnly.remove(oldestAvailableFrame)) {
      // Klipp: no swap – it filled the surface's queue, and the GL thread waited there with the next item's first frame
      KlippPrecision.composite("fsw end-only released pts=" + oldestAvailableFrame.presentationTimeUs);
      checkNotNull(listener).onFrameRendered(oldestAvailableFrame.presentationTimeUs);
    } else {
      renderFrame(
          glObjectsProvider,
          oldestAvailableFrame.glTextureInfo,
          oldestAvailableFrame.presentationTimeUs,
          renderTimeNs,
          from);
    }
    klippOldFrameLeft();
    if (isInputStreamEndedWithPendingAvailableFrames) {
      KlippPrecision.composite("fsw rendered left=" + availableFrames.size());
    }
    if (availableFrames.isEmpty() && isInputStreamEndedWithPendingAvailableFrames) {
      checkNotNull(listener).onInputStreamProcessed();
      isInputStreamEndedWithPendingAvailableFrames = false;
    }
  }

  /**
   * See {@link DefaultVideoFrameProcessor#setOutputSurfaceInfo}
   *
   * <p>Can be called on any thread.
   */
  public void setOutputSurfaceInfo(@Nullable SurfaceInfo outputSurfaceInfo) {
    try {
      videoFrameProcessingTaskExecutor.invoke(
          () -> setOutputSurfaceInfoInternal(outputSurfaceInfo));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      videoFrameProcessorListenerExecutor.execute(
          () -> videoFrameProcessorListener.onError(VideoFrameProcessingException.from(e)));
    }
  }

  /* package */ void prepareToRedraw(long redrawFramePresentationTimeUs) {
    this.redrawFramePresentationTimeUs = redrawFramePresentationTimeUs;
    while (!availableFrames.isEmpty()) {
      TimedGlTextureInfo availableFrame = availableFrames.remove();
      InputListener from = klippFrom.remove();
      if (!klippEndOnly.remove(availableFrame)) { // Klipp: an end frame's texture has already gone back
        from.onInputFrameProcessed(availableFrame.glTextureInfo);
      }
    }
    if (klippOldFrames > 0) {
      klippOldDone();
    }
  }

  /** Must be called on the GL thread. */
  private void setOutputSurfaceInfoInternal(@Nullable SurfaceInfo outputSurfaceInfo) {
    if (textureOutputListener != null) {
      return;
    }
    if (Objects.equals(this.outputSurfaceInfo, outputSurfaceInfo)) {
      return;
    }

    if (this.outputSurfaceInfo != null
        && (outputSurfaceInfo == null
            || !this.outputSurfaceInfo.surface.equals(outputSurfaceInfo.surface))) {
      // Destroy outputEglSurface as soon as we lose reference to the corresponding Surface.
      // outputEglSurface is a graphics buffer producer for a BufferQueue, and
      // this.outputSurfaceInfo.surface is the associated consumer. The consumer owns the
      // BufferQueue https://source.android.com/docs/core/graphics/arch-bq-gralloc#BufferQueue.
      // If the BufferQueue is released while the producer is still alive, EGL gets stuck trying
      // to dequeue a new buffer from the released BufferQueue. This probably
      // happens when the previously queued back buffer is ready for display.
      destroyOutputEglSurface();
      klippHasPicture = false;
    }
    outputSurfaceInfoChanged =
        this.outputSurfaceInfo == null
            || outputSurfaceInfo == null
            || this.outputSurfaceInfo.width != outputSurfaceInfo.width
            || this.outputSurfaceInfo.height != outputSurfaceInfo.height
            || this.outputSurfaceInfo.orientationDegrees != outputSurfaceInfo.orientationDegrees;
    checkResizedViewport =
        outputEglSurface != null
            && outputSurfaceInfo != null
            && !outputSurfaceInfo.isEncoderInputSurface
            && (checkResizedViewport || outputSurfaceInfoChanged);
    this.outputSurfaceInfo = outputSurfaceInfo;
  }

  private int getInputCapacity() {
    return textureOutputListener == null
        ? SURFACE_INPUT_CAPACITY
        : outputTexturePool.freeTextureCount();
  }

  private void destroyOutputEglSurface() {
    if (outputEglSurface == null) {
      return;
    }
    try {
      if (defaultShaderProgram != null) {
        // Work around a bug where some devices crash if we first release the output EGLSurface,
        // and then delete the GL program that was writing into it.
        defaultShaderProgram.release();
        defaultShaderProgram = null;
      }
      // outputEglSurface will be destroyed only if it's not current.
      // See EGL docs. Make the placeholder surface current before destroying.
      GlUtil.focusEglSurface(
          eglDisplay, eglContext, placeholderSurface, /* width= */ 1, /* height= */ 1);
      GlUtil.destroyEglSurface(eglDisplay, outputEglSurface);
    } catch (GlUtil.GlException e) {
      videoFrameProcessorListenerExecutor.execute(
          () -> videoFrameProcessorListener.onError(VideoFrameProcessingException.from(e)));
    } catch (VideoFrameProcessingException e) {
      videoFrameProcessorListenerExecutor.execute(() -> videoFrameProcessorListener.onError(e));
    } finally {
      // Klipp: also when its release failed – a later clip change no longer replaces a deleted program
      defaultShaderProgram = null;
      this.outputEglSurface = null;
    }
  }

  /**
   * Klipp: whether the frame just queued may go undrawn: its rule says it only ends its item, and nothing waits for a
   * picture – not a seek (its first frame, or a receipt), not a redraw, not a new surface.
   */
  private boolean klippTakeEndOnly(long presentationTimeUs) {
    return frameOwner != null
        && frameOwner.takeEndOnly(presentationTimeUs)
        && klippHasPicture
        && outputSurfaceInfo != null
        && !isWaitingForRedrawFrame()
        && frameOwner.receiptFor(outputSurfaceInfo.surface) == null;
  }

  private boolean isWaitingForRedrawFrame() {
    return redrawFramePresentationTimeUs != C.TIME_UNSET;
  }

  private void renderFrame(
      GlObjectsProvider glObjectsProvider,
      GlTextureInfo inputTexture,
      long presentationTimeUs,
      long renderTimeNs,
      InputListener from) {
    try {
      // Klipp: a single late frame (a clip change) is shown late rather than dropped; under sustained load it is dropped
      if (renderTimeNs == VideoFrameProcessor.DROP_OUTPUT_FRAME
          && KlippPrecision.takeLateFrame(android.os.SystemClock.uptimeMillis())) {
        renderTimeNs = VideoFrameProcessor.RENDER_OUTPUT_FRAME_IMMEDIATELY;
      }
      if (renderTimeNs == VideoFrameProcessor.DROP_OUTPUT_FRAME
          || !ensureConfigured(glObjectsProvider, inputTexture.width, inputTexture.height)
          || (isWaitingForRedrawFrame() && presentationTimeUs != redrawFramePresentationTimeUs)) {
        from.onInputFrameProcessed(inputTexture);
        if (renderTimeNs == VideoFrameProcessor.DROP_OUTPUT_FRAME) {
          KlippPrecision.framesLate++; // Klipp: diagnostics
          KlippPrecision.noteLate();
          KlippPrecision.trace(outputSurfaceInfo == null ? null : outputSurfaceInfo.surface, System.identityHashCode(this), presentationTimeUs, -1, true); // Klipp: cut trace
          checkNotNull(listener).onFrameRendered(presentationTimeUs);
        }
        return; // Drop frames when requested, or there is no output surface and output texture.
      }
      if (outputSurfaceInfo != null) {
        KlippPrecision.MonitorHold hold = KlippPrecision.monitorHold;
        if (hold != null && hold.hold(outputSurfaceInfo.surface, presentationTimeUs)) {
          // Consume normally without swapping the monitor buffer. A late-frame
          // drop would be rescued by takeLateFrame and flash the next shot.
          checkNotNull(listener).onFrameRendered(presentationTimeUs);
        } else {
          renderFrameToOutputSurface(inputTexture, presentationTimeUs, renderTimeNs);
        }
      } else if (textureOutputListener != null) {
        renderFrameToOutputTexture(inputTexture, presentationTimeUs);
      }
    } catch (VideoFrameProcessingException | GlUtil.GlException e) {
      videoFrameProcessorListenerExecutor.execute(
          () ->
              videoFrameProcessorListener.onError(
                  VideoFrameProcessingException.from(e, presentationTimeUs)));
    }

    from.onInputFrameProcessed(inputTexture);
  }

  private void renderFrameToOutputSurface(
      GlTextureInfo inputTexture, long presentationTimeUs, long renderTimeNs)
      throws VideoFrameProcessingException, GlUtil.GlException {
    EGLSurface outputEglSurface = checkNotNull(this.outputEglSurface);
    SurfaceInfo outputSurfaceInfo = checkNotNull(this.outputSurfaceInfo);
    DefaultShaderProgram defaultShaderProgram = checkNotNull(this.defaultShaderProgram);

    GlUtil.focusEglSurface(
        eglDisplay,
        eglContext,
        outputEglSurface,
        outputSurfaceInfo.width,
        outputSurfaceInfo.height);
    // Klipp: TextureView can still have a back buffer of the previous size until
    // the next swap. Fill that buffer, or the first frame after opening Picture
    // is cropped at the lower left. No queries during steady-state playback.
    if (checkResizedViewport
        && EGL14.eglQuerySurface(eglDisplay, outputEglSurface, EGL14.EGL_WIDTH, bufferSize, 0)
        && EGL14.eglQuerySurface(eglDisplay, outputEglSurface, EGL14.EGL_HEIGHT, bufferSize, 1)
        && bufferSize[0] > 0 && bufferSize[1] > 0) {
      checkResizedViewport =
          bufferSize[0] != outputSurfaceInfo.width || bufferSize[1] != outputSurfaceInfo.height;
      if (checkResizedViewport) {
        android.opengl.GLES20.glViewport(0, 0, bufferSize[0], bufferSize[1]);
      }
    }
    GlUtil.clearFocusedBuffers();
    defaultShaderProgram.drawFrame(inputTexture.texId, presentationTimeUs);

    long eglPresentationTimeNs;
    if (renderTimeNs == RENDER_OUTPUT_FRAME_WITH_PRESENTATION_TIME) {
      checkState(presentationTimeUs != C.TIME_UNSET);
      eglPresentationTimeNs = presentationTimeUs * 1000;
    } else {
      eglPresentationTimeNs = renderTimeNs;
    }

    // Only the composition requesting this paused frame waits for the GPU.
    // Keep the same receipt through the wait, even if a new seek arrives.
    KlippPrecision.FrameReceipt receipt =
        frameOwner == null ? null : frameOwner.receiptFor(outputSurfaceInfo.surface);
    long finishFromNs = 0;
    if (receipt != null) {
      finishFromNs = System.nanoTime();
      android.opengl.GLES20.glFinish();
    }
    // Klipp: give sibling monitor chains a bounded chance to queue together.
    KlippPrecision.ScrubSwap swap = KlippPrecision.scrubSwap;
    if (swap != null) {
      swap.beforeSwap(eglPresentationTimeNs);
    }
    // Klipp: a refused time or a failed swap is logged, nothing else changes. The time's error code
    // is read before the swap, which would replace it.
    if (!EGLExt.eglPresentationTimeANDROID(eglDisplay, outputEglSurface, eglPresentationTimeNs)) {
      klippLogEglFailure(
          "eglPresentationTimeANDROID", outputSurfaceInfo, presentationTimeUs, eglPresentationTimeNs);
    }
    boolean queued = EGL14.eglSwapBuffers(eglDisplay, outputEglSurface);
    if (!queued) {
      klippLogEglFailure(
          "eglSwapBuffers", outputSurfaceInfo, presentationTimeUs, eglPresentationTimeNs);
    }
    if (queued && receipt != null) {
      receipt.drawn(presentationTimeUs, eglPresentationTimeNs, System.nanoTime());
    }
    KlippPrecision.CompositeTrace finishTrace = KlippPrecision.compositeTrace;
    if (finishFromNs != 0 && finishTrace != null) {
      finishTrace.log("finish pts=" + presentationTimeUs + " gpu_ms=" + ((System.nanoTime() - finishFromNs) / 100_000) / 10.0);
    }
    KlippPrecision.framesShown++; // Klipp: diagnostics
    if (queued) KlippPrecision.drawn(outputSurfaceInfo.surface, outputSurfaceInfo.width, outputSurfaceInfo.height); // Klipp
    KlippPrecision.trace(outputSurfaceInfo.surface, System.identityHashCode(this), presentationTimeUs, eglPresentationTimeNs, false); // Klipp: cut trace
    checkNotNull(listener).onFrameRendered(presentationTimeUs);
    DebugTraceUtil.logEvent(COMPONENT_VFP, EVENT_RENDERED_TO_OUTPUT_SURFACE, presentationTimeUs);
  }

  /**
   * Klipp: diagnostics. Call directly after the EGL call that failed: eglGetError gives the code of
   * the thread's latest EGL call and clears it. Never called after a success.
   */
  private static void klippLogEglFailure(
      String call, SurfaceInfo surfaceInfo, long presentationTimeUs, long eglPresentationTimeNs) {
    int error = EGL14.eglGetError();
    Log.w(
        TAG,
        call
            + " failed: 0x"
            + Integer.toHexString(error)
            + " pts="
            + presentationTimeUs
            + " us egl="
            + eglPresentationTimeNs
            + " ns encoder="
            + surfaceInfo.isEncoderInputSurface
            + " "
            + surfaceInfo.width
            + "x"
            + surfaceInfo.height);
  }

  private void renderFrameToOutputTexture(GlTextureInfo inputTexture, long presentationTimeUs)
      throws GlUtil.GlException, VideoFrameProcessingException {
    GlTextureInfo outputTexture = outputTexturePool.useTexture();
    outputTextureTimestamps.add(presentationTimeUs);
    if (KlippPrecision.compositeTrace != null) {
      KlippPrecision.composite("fsw" + System.identityHashCode(this) + " render tex=" + outputTexture.texId + " pts=" + presentationTimeUs + " free=" + outputTexturePool.freeTextureCount());
    }
    GlUtil.focusFramebufferUsingCurrentContext(
        outputTexture.fboId, outputTexture.width, outputTexture.height);
    GlUtil.clearFocusedBuffers();
    checkNotNull(defaultShaderProgram).drawFrame(inputTexture.texId, presentationTimeUs);
    long syncObject = GlUtil.createGlSyncFence();
    syncObjects.add(syncObject);
    checkNotNull(textureOutputListener)
        .onTextureRendered(
            /* textureProducer= */ this, outputTexture, presentationTimeUs, syncObject);
  }

  /**
   * Ensures the instance is configured.
   *
   * <p>Returns {@code false} if {@code outputSurfaceInfo} is unset.
   */
  private boolean ensureConfigured(
      GlObjectsProvider glObjectsProvider, int inputWidth, int inputHeight)
      throws VideoFrameProcessingException, GlUtil.GlException {
    // Clear extra or outdated resources.
    boolean inputSizeChanged =
        this.inputWidth != inputWidth
            || this.inputHeight != inputHeight
            || this.outputSizeBeforeSurfaceTransformation == null;
    if (inputSizeChanged) {
      this.inputWidth = inputWidth;
      this.inputHeight = inputHeight;
      Size outputSizeBeforeSurfaceTransformation =
          MatrixUtils.configureAndGetOutputSize(inputWidth, inputHeight, matrixTransformations);
      if (!Objects.equals(
          this.outputSizeBeforeSurfaceTransformation, outputSizeBeforeSurfaceTransformation)) {
        this.outputSizeBeforeSurfaceTransformation = outputSizeBeforeSurfaceTransformation;
        videoFrameProcessorListenerExecutor.execute(
            () ->
                videoFrameProcessorListener.onOutputSizeChanged(
                    outputSizeBeforeSurfaceTransformation.getWidth(),
                    outputSizeBeforeSurfaceTransformation.getHeight()));
      }
    }
    checkNotNull(outputSizeBeforeSurfaceTransformation);

    if (outputSurfaceInfo == null && textureOutputListener == null) {
      checkState(outputEglSurface == null);
      if (defaultShaderProgram != null) {
        defaultShaderProgram.release();
        defaultShaderProgram = null;
      }
      Log.w(TAG, "Output surface and size not set, dropping frame.");
      return false;
    }

    int outputWidth =
        outputSurfaceInfo == null
            ? outputSizeBeforeSurfaceTransformation.getWidth()
            : outputSurfaceInfo.width;
    int outputHeight =
        outputSurfaceInfo == null
            ? outputSizeBeforeSurfaceTransformation.getHeight()
            : outputSurfaceInfo.height;

    // Allocate or update resources.
    if (outputSurfaceInfo != null && outputEglSurface == null) {
      outputEglSurface =
          glObjectsProvider.createEglSurface(
              eglDisplay,
              outputSurfaceInfo.surface,
              outputColorInfo.colorTransfer,
              outputSurfaceInfo.isEncoderInputSurface);
    }
    if (textureOutputListener != null) {
      if (KlippPrecision.compositeTrace != null && inputSizeChanged) KlippPrecision.composite("fsw" + System.identityHashCode(this) + " configure " + outputWidth + "x" + outputHeight);
      outputTexturePool.ensureConfigured(glObjectsProvider, outputWidth, outputHeight);
    }

    if (defaultShaderProgram != null
        && (outputSurfaceInfoChanged || inputSizeChanged || matrixTransformationsChanged)) {
      defaultShaderProgram.release();
      defaultShaderProgram = null;
    }

    if (defaultShaderProgram == null) {
      defaultShaderProgram =
          createDefaultShaderProgram(
              outputSurfaceInfo == null ? 0 : outputSurfaceInfo.orientationDegrees,
              outputWidth,
              outputHeight);
      outputSurfaceInfoChanged = false;
      matrixTransformationsChanged = false;
    }
    return true;
  }

  private DefaultShaderProgram createDefaultShaderProgram(
      int outputOrientationDegrees, int outputWidth, int outputHeight)
      throws VideoFrameProcessingException {
    ImmutableList.Builder<GlMatrixTransformation> matrixTransformationListBuilder =
        new ImmutableList.Builder<GlMatrixTransformation>().addAll(matrixTransformations);
    if (outputOrientationDegrees != 0) {
      matrixTransformationListBuilder.add(
          new ScaleAndRotateTransformation.Builder()
              .setRotationDegrees(outputOrientationDegrees)
              .build());
    }
    matrixTransformationListBuilder.add(
        Presentation.createForWidthAndHeight(
            outputWidth, outputHeight, Presentation.LAYOUT_SCALE_TO_FIT));

    DefaultShaderProgram defaultShaderProgram;
    ImmutableList<GlMatrixTransformation> expandedMatrixTransformations =
        matrixTransformationListBuilder.build();
    defaultShaderProgram =
        DefaultShaderProgram.createApplyingOetf(
            context,
            expandedMatrixTransformations,
            rgbMatrices,
            outputColorInfo,
            sdrWorkingColorSpace);

    Size outputSize = defaultShaderProgram.configure(inputWidth, inputHeight);
    if (outputSurfaceInfo != null) {
      SurfaceInfo outputSurfaceInfo = checkNotNull(this.outputSurfaceInfo);
      checkState(outputSize.getWidth() == outputSurfaceInfo.width);
      checkState(outputSize.getHeight() == outputSurfaceInfo.height);
    }
    return defaultShaderProgram;
  }
}
