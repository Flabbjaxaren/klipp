package androidx.media3.exoplayer;

import androidx.annotation.Nullable;

/** Klipp's optional cut_trace hook for the shared reading period on the playback thread. */
public final class KlippPeriodTrace {
  public interface Listener {
    void log(String line);
  }

  @Nullable public static volatile Listener listener;

  private KlippPeriodTrace() {}
}
