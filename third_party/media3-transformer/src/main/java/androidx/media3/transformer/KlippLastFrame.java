package androidx.media3.transformer;

import androidx.media3.common.C;

/**
 * Klipp: an encoder that swallows the very last picture. The Exynos encoders of the Galaxy S21 Ultra and S22 Ultra now and
 * then end without it ("Encoder returned 126 of 127 video frames") – twice in a row, and a whole export failed for the
 * last thirtieth of a second. That one loss is let through (the film ends a frame earlier) and counted; a picture lost
 * anywhere else, or more than one, still stops the export.
 */
public final class KlippLastFrame {
  private static final java.util.concurrent.atomic.AtomicInteger lost =
      new java.util.concurrent.atomic.AtomicInteger();

  private KlippLastFrame() {}

  /** Whether all that is missing is the last frame: the latest time written lies before it. */
  public static boolean isOnlyLoss(
      long submitted, long released, long latestWrittenUs, long finalFrameUs) {
    return submitted - released == 1
        && latestWrittenUs != C.TIME_UNSET
        && latestWrittenUs < finalFrameUs;
  }

  static void noteLost() {
    lost.incrementAndGet();
  }

  /** How many times it happened since last asked (for the app's log). */
  public static int takeLost() {
    return lost.getAndSet(0);
  }
}
