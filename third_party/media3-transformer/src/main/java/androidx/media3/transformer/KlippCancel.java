/* Klipp: see KLIPP.md. Licensed under the Apache License, Version 2.0, as the rest of this module. */
package androidx.media3.transformer;

import android.os.SystemClock;
import androidx.media3.common.util.ConditionVariable;
import androidx.media3.common.util.UnstableApi;

/** How long {@link Transformer#cancel()} waits for the codecs and the muxer to be let go. */
@UnstableApi
public final class KlippCancel {
  /** Under the 5 s after which Android calls the app hung: cancel() is called on the main thread. */
  static final long WAIT_MS = 4000;

  /** Tests: the next cancelled export's release takes this much longer (an encoder that hangs). */
  public static volatile long stallForTest = 0;

  static void stall() {
    long ms = stallForTest;
    stallForTest = 0;
    if (ms > 0) {
      SystemClock.sleep(ms);
    }
  }

  /** Waits for {@code done} at most {@link #WAIT_MS}; whether it opened. An interrupt is kept, not acted on. */
  static boolean await(ConditionVariable done) {
    long end = SystemClock.elapsedRealtime() + WAIT_MS;
    boolean interrupted = false;
    boolean opened = false;
    while (true) {
      long left = end - SystemClock.elapsedRealtime();
      if (left <= 0) {
        break;
      }
      try {
        opened = done.block(left);
        break;
      } catch (InterruptedException e) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
    return opened;
  }

  private KlippCancel() {}
}
