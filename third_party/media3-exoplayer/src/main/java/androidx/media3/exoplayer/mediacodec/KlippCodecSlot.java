package androidx.media3.exoplayer.mediacodec;

/** One spare across the sequence players. A cancelled start still owns the slot until its release
 * has finished. The worker and playback thread never hold this lock across a codec call. */
final class KlippCodecSlot {
  // The next decoder can still be starting when a short stream drains. Allow a
  // bounded overlap without ever sleeping on the playback thread.
  // Target 150 ms of total preparation. A slow drain leaves less to wait
  // for, but allow one more short scheduling window even after a long drain.
  static long deadline(long startMs, long eosMs) {
    return Math.max(eosMs + 40, Math.min(startMs + 150, eosMs + 100));
  }

  enum State { PREPARING, CLAIMED, EXPIRED, GONE }
  private Runnable wakeup;
  private Object owner;
  private boolean ready;
  private boolean claimed;
  private boolean cancelled;

  synchronized boolean reserve(Object job) {
    if (owner != null) {
      return false;
    }
    owner = job;
    return true;
  }

  synchronized boolean active(Object job) {
    return owner == job && !claimed && !cancelled;
  }

  boolean publish(Object job) {
    Runnable listener;
    synchronized (this) {
      if (!active(job) || ready) {
        return false;
      }
      ready = true;
      listener = wakeup;
      wakeup = null;
    }
    notifyRenderer(listener);
    return true;
  }

  // Register before releasing the monitor so publication cannot miss a waiter.
  synchronized State poll(Object job, long nowMs, long deadlineMs, Runnable listener) {
    if (!active(job)) {
      return State.GONE;
    }
    if (ready) {
      claimed = true;
      return State.CLAIMED;
    }
    if (nowMs >= deadlineMs) {
      wakeup = null;
      return State.EXPIRED;
    }
    wakeup = listener;
    return State.PREPARING;
  }

  synchronized boolean preparing(Object job, long nowMs, long deadlineMs) {
    return active(job) && !ready && nowMs < deadlineMs;
  }

  synchronized boolean holdsReady(Object job, long nowMs, long deadlineMs) {
    return active(job) && (ready || nowMs < deadlineMs);
  }

  boolean cancel(Object job) {
    Runnable listener;
    synchronized (this) {
      if (!active(job)) {
        return false;
      }
      cancelled = true;
      listener = wakeup;
      wakeup = null;
    }
    notifyRenderer(listener);
    return true;
  }

  private static void notifyRenderer(Runnable listener) {
    if (listener != null) {
      try {
        listener.run();
      } catch (RuntimeException ignored) {
        // A retiring renderer must not prevent release. The player also polls on each tick.
      }
    }
  }

  synchronized void finish(Object job) {
    if (owner == job) {
      owner = null;
      wakeup = null;
      ready = claimed = cancelled = false;
    }
  }
}
