package androidx.media3.exoplayer.mediacodec;

/** One surface transfer. No codec or listener calls under the monitor. */
final class KlippCodecSwitch {
  static final long TIMEOUT_MS = 500;
  private final long deadlineMs;
  private boolean cancelled;
  private boolean done;
  private String failure;

  KlippCodecSwitch(long nowMs) {
    deadlineMs = nowMs + TIMEOUT_MS;
  }

  synchronized boolean canContinue(long nowMs) {
    return !done && !cancelled && nowMs < deadlineMs;
  }

  // One snapshot: completion between two separate checks must never cause buffering.
  synchronized boolean ready(long nowMs) {
    return done || canContinue(nowMs);
  }

  synchronized boolean pending() {
    return !done;
  }

  synchronized void complete(long nowMs, String error) {
    failure = cancelled ? "cancelled" : nowMs >= deadlineMs ? "timeout" : error;
    done = true;
    notifyAll();
  }

  synchronized String failure() {
    if (!done) {
      throw new IllegalStateException();
    }
    return failure;
  }

  // An interrupt cannot revoke a native call's ownership of the sink.
  synchronized void cancelAndWait() {
    cancelled = true;
    boolean interrupted = false;
    while (!done) {
      try {
        wait();
      } catch (InterruptedException e) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
