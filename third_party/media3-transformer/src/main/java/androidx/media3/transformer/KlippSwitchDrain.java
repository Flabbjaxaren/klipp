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
 * Klipp: part of Klipp's changes to Media3 transformer (see KLIPP.md).
 */
package androidx.media3.transformer;

import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Klipp: holds a sequence's switch to its next item until the finished item's decoder has no video
 * frame left on the input surface that the frame processor has not taken yet.
 *
 * <p>A decoder's rendered frame first waits in the input surface's buffer queue. Releasing the
 * decoder disconnects it from that queue, and the system drops every frame still queued there –
 * also frames that have already arrived. Only a frame the processor has taken ({@code
 * updateTexImage}) is safe: the surface keeps the taken buffer alive after the disconnect. The
 * processor's pending count ({@link SampleConsumer#getPendingVideoFrameCount()}) is exactly the
 * frames registered and not yet taken, and the decoder registers each frame before rendering it,
 * so at the switch it only goes down.
 *
 * <p>Checked on the sequence's own thread, at once and then every {@link #POLL_MS} ms while frames
 * are left; never blocks. Stops without switching when {@code stopped} says so (export ended,
 * cancelled, released). Switches anyway when the count has not gone down for {@link #STALL_MS} ms
 * (a decoder that registered a frame and never rendered it, or a graph that cannot take more): as
 * before, not later. A count that cannot be read switches at once, as Media3 did.
 */
/* package */ final class KlippSwitchDrain {

  /** Posts a check on the sequence's thread. */
  /* package */ interface Poster {
    void postDelayed(Runnable check, long delayMs);
  }

  /** The switch itself; {@code stalled}: frames were still left when it gave up waiting. */
  /* package */ interface Switch {
    void run(int framesLeft, boolean stalled);
  }

  /* package */ static final long POLL_MS = 2;
  /* package */ static final long STALL_MS = 2_000;

  private final IntSupplier pending;
  private final BooleanSupplier stopped;
  private final LongSupplier clockMs;
  private final Poster poster;
  private final Switch switchNow;

  private int lastPending = -1;
  private long lastChangeMs;

  private KlippSwitchDrain(
      IntSupplier pending,
      BooleanSupplier stopped,
      LongSupplier clockMs,
      Poster poster,
      Switch switchNow) {
    this.pending = pending;
    this.stopped = stopped;
    this.clockMs = clockMs;
    this.poster = poster;
    this.switchNow = switchNow;
  }

  /** Checks once now (call it on the sequence's thread); switches now or posts the next check. */
  /* package */ static void start(
      IntSupplier pending,
      BooleanSupplier stopped,
      LongSupplier clockMs,
      Poster poster,
      Switch switchNow) {
    new KlippSwitchDrain(pending, stopped, clockMs, poster, switchNow).check();
  }

  private void check() {
    if (stopped.getAsBoolean()) {
      return;
    }
    int left;
    try {
      left = pending.getAsInt();
    } catch (RuntimeException e) {
      left = 0;
    }
    if (left > 0) {
      long now = clockMs.getAsLong();
      if (left != lastPending) {
        lastPending = left;
        lastChangeMs = now;
      }
      if (now - lastChangeMs < STALL_MS) {
        poster.postDelayed(this::check, POLL_MS);
        return;
      }
    }
    switchNow.run(Math.max(left, 0), left > 0);
  }
}
