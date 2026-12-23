package androidx.media3.exoplayer.mediacodec;

/** One spare across the sequence players. A cancelled start still owns the slot until its release
 * has finished. The worker and playback thread never hold this lock across a codec call. */
final class KlippCodecSlot {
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

  synchronized boolean publish(Object job) {
    if (!active(job) || ready) {
      return false;
    }
    ready = true;
    return true;
  }

  synchronized boolean claim(Object job) {
    if (!active(job) || !ready) {
      return false;
    }
    claimed = true;
    return true;
  }

  synchronized boolean cancel(Object job) {
    if (!active(job)) {
      return false;
    }
    cancelled = true;
    return true;
  }

  synchronized void finish(Object job) {
    if (owner == job) {
      owner = null;
      ready = claimed = cancelled = false;
    }
  }
}
