/*
 * Copyright 2026 The Klipp contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * Klipp: floating point (RGBA16F) through the whole video chain.
 *
 * Media3 picks 16-bit floating-point textures only when the output is HDR; all SDR material (even 10-bit) otherwise goes
 * through 8-bit textures between every stage. With [highPrecision] on, every texture pool in the effect chain (sampling,
 * effects, the compositor, the final stage) gets RGBA16F – if the context is OpenGL ES 3 and can render to half float; otherwise
 * as before. The color math doesn't change (HDR handling is controlled by the color info as before).
 *
 */
package androidx.media3.effect;

import android.opengl.GLES20;
import android.opengl.GLES30;
import androidx.media3.common.util.GlUtil;
import androidx.media3.common.util.UnstableApi;

/** Klipp's setting for texture precision in Media3's effect chain. */
@UnstableApi
public final class KlippPrecision {
  /** A clip loop can seek back after the next frame is already scheduled. Only the
   * registered monitor surface may hold its picture. Never applies to textures. */
  public interface MonitorHold {
    boolean hold(android.view.Surface surface, long presentationTimeUs);
  }
  @androidx.annotation.Nullable public static volatile MonitorHold monitorHold;

  /** Klipp: rendezvous of monitor surfaces for one layered drag seek. */
  public interface ScrubSwap {
    void beforeSwap(long presentNs);
  }
  @androidx.annotation.Nullable public static volatile ScrubSwap scrubSwap;

  private KlippPrecision() {}

  /** Floating point (RGBA16F) in all texture pools when the context supports it. Default: on. */
  public static volatile boolean highPrecision = true;

  /**
   * Texture unit 0 made active again after every shader pass and composite. The video graph of a composition with
   * several layers runs all its passes in one GL context: a pass that samples on unit 1 or above (a LUT, a grade's
   * curves, motion blur) left that unit active, and the next layer's frames were lost from the composite (found with a
   * timeline look over two layers: the upper layer was in the first 5 frames only). Off only for A/B tests.
   */
  public static volatile boolean restoreTextureUnit = true;

  /**
   * SDR video sampled as YUV with the file's own matrix, unclamped ({@link KlippYuv}); set by the app once the phone
   * has passed its check. A factory's GlObjectsProvider implementing {@link KlippYuv.Choice} decides for itself.
   */
  public static volatile boolean sdrYuv = false;

  /**
   * This phone's GPU returns a 10-bit video sample as code / 1020 instead of P010's code · 64 / 65535 (see {@link
   * KlippYuv#hdrSampleScale}). Measured by the app on a clip with known codes; false until then.
   */
  public static volatile boolean wideTenBitYuv = false;

  /**
   * A stream change sets up the next stream's effects while the old stream's last frames wait for their release
   * (FinalShaderProgramWrapper) – otherwise the next stream's first frame enters the chain only after the old stream's
   * last frame was shown. Set by the app (live cuts with one renderer).
   */
  public static volatile boolean earlyStreamEnd = false;

  /**
   * Klipp: the chain waits for the GPU to finish a frame's picture before it queues the frame for its surface. A queued
   * frame is not on the screen until the GPU has drawn it – a film on a clip whose programs were just built took 60–120
   * ms more (measured on the vivo) – and the app's still over a paused picture went by the frame's release time: the
   * frame before showed meanwhile. On only while the app waits for one frame's picture (a paused seek), never as playback
   * runs on.
   */
  public interface FrameOwner {
    @androidx.annotation.Nullable FrameReceipt receiptFor(android.view.Surface output);

    /**
     * Whether the frame at [ptsUs] only ends its item for Media3 and has no slot of its own (asked once per frame, on
     * the GL thread): the monitor's last stage counts it without drawing it.
     */
    default boolean takeEndOnly(long ptsUs) {
      return false;
    }
  }

  public interface FrameReceipt {
    void drawn(long ptsUs, long presentNs, long doneNs);
  }

  /** Klipp: receives every frame the chain hands to an output surface, or drops as late (the app's cut trace). */
  public interface FrameTrace {
    /** [chain]: which chain (one per player), [ptsUs]: the frame's time, [presentNs]: when it is to be shown, -1 = dropped. */
    void onFrame(@androidx.annotation.Nullable android.view.Surface output, int chain, long ptsUs, long presentNs, boolean dropped);
    /** A frame was drawn for [output] as [width] x [height] (a resized surface can still get one of the old size). */
    default void onDrawn(android.view.Surface output, int width, int height) {}
  }

  static void drawn(android.view.Surface output, int width, int height) {
    FrameTrace t = frameTrace;
    if (t != null) t.onDrawn(output, width, height);
  }

  /** The app's frame hook (its cut trace and the playback margin); null: no cost. */
  @androidx.annotation.Nullable public static volatile FrameTrace frameTrace;

  static void trace(@androidx.annotation.Nullable android.view.Surface output, int chain, long ptsUs, long presentNs, boolean dropped) {
    FrameTrace t = frameTrace;
    if (t != null) t.onFrame(output, chain, ptsUs, presentNs, dropped);
  }

  /** Klipp: the compositor's frames per input – queued, released, composited (the app's cut trace). */
  public interface CompositeTrace {
    void log(String line);
  }

  /** Set only while a trace runs (null otherwise: no cost). */
  @androidx.annotation.Nullable public static volatile CompositeTrace compositeTrace;

  static void composite(String line) {
    CompositeTrace t = compositeTrace;
    if (t != null) t.log(line);
  }

  /** Number of pools that got floating point and 8 bits, respectively (diagnostics). */
  public static volatile int floatPools;
  public static volatile int bytePools;

  /**
   * Frames rendered to an output surface (the screen or the encoder's input) and frames dropped because they were ready too
   * late, respectively – after the whole effect chain (diagnostics: how many frames per second the chain keeps up with).
   */
  public static volatile long framesShown;
  public static volatile long framesLate;

  /** When the latest frame was dropped as late (SystemClock.uptimeMillis; 0 = never). */
  public static volatile long lastLateAt;

  /** The latest late drops' times (uptime ms, at most 64), for the playback summary. */
  public static final java.util.concurrent.ConcurrentLinkedDeque<Long> lateTimes = new java.util.concurrent.ConcurrentLinkedDeque<>();

  /** Frames shown late instead of dropped (see {@link #takeLateFrame}). */
  public static volatile long framesRescued;
  private static volatile long lastRescueAt;
  /** Whether a frame about to be dropped as late is shown anyway: one at a time, never under sustained load. */
  static boolean takeLateFrame(long now) {
    if (now - lastRescueAt < RESCUE_SPACING_MS || now - lastLateAt < RESCUE_SPACING_MS) return false;
    lastRescueAt = now;
    framesRescued++;
    return true;
  }
  private static final long RESCUE_SPACING_MS = 300;

  static void noteLate() {
    long now = android.os.SystemClock.uptimeMillis();
    lastLateAt = now;
    lateTimes.addLast(now);
    while (lateTimes.size() > 64) lateTimes.pollFirst();
  }

  private static final ThreadLocal<Boolean> CAN_RENDER_FLOAT = new ThreadLocal<>();

  /** Should a pool that asked for [requested] precision get floating point? Called on the GL thread with the context current. */
  static boolean use(boolean requested) {
    if (requested) return true;
    if (!highPrecision) return false;
    Boolean ok = CAN_RENDER_FLOAT.get();
    if (ok == null) {
      ok = probe();
      CAN_RENDER_FLOAT.set(ok);
    }
    return ok;
  }

  /** OpenGL ES 3 and an RGBA16F texture that can be rendered to. */
  private static boolean probe() {
    try {
      if (GlUtil.getContextMajorVersion() < 3) return false;
      int tex = GlUtil.createTexture(4, 4, /* useHighPrecisionColorComponents= */ true);
      int fbo = GlUtil.createFboForTexture(tex);
      int[] prev = new int[1];
      GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prev, 0);
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
      int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prev[0]);
      GlUtil.deleteFbo(fbo);
      GlUtil.deleteTexture(tex);
      return status == GLES30.GL_FRAMEBUFFER_COMPLETE;
    } catch (GlUtil.GlException | RuntimeException e) {
      return false;
    }
  }
}
