package androidx.media3.exoplayer.mediacodec;

import android.app.ActivityManager;
import android.content.Context;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.view.Surface;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.media3.common.C;
import androidx.media3.exoplayer.CodecParameters;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Configuration;
import androidx.media3.exoplayer.video.PlaceholderSurface;
import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Klipp: while the last buffers drain, start the next decoder without feeding it. Only the
 * playback thread sees the renderer. The adapter has its own callback and queueing threads in
 * asynchronous mode; the renderer installs its listener as usual after the handover. */
@RequiresApi(29)
final class KlippWarmCodec {
  private static final KlippCodecSlot slot = new KlippCodecSlot();
  private static final ScheduledExecutorService worker =
      Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "KlippCodec"));

  private final Context context;
  private final MediaCodecAdapter.Factory factory;
  private final BooleanSupplier enabled;
  private final Consumer<String> trace;
  @Nullable private Job pending;
  @Nullable private Job claimed;
  @Nullable private MediaCodecAdapter outgoing;
  @Nullable private KlippCodecSwitch transfer;
  @Nullable private Surface target;
  private long eosMs;
  private long deadlineMs;
  private boolean awaiting;
  private long blockedMs;
  private boolean timeoutLogged;

  KlippWarmCodec(Context context, MediaCodecAdapter.Factory factory, BooleanSupplier enabled,
      Consumer<String> trace) {
    this.context = context;
    this.factory = factory;
    this.enabled = enabled;
    this.trace = trace;
  }

  boolean enabled() {
    return enabled.getAsBoolean();
  }

  void start(Configuration configuration) {
    Job job = new Job(configuration);
    if (slot.reserve(job)) {
      pending = job;
      try {
        job.log("start");
        worker.execute(job::prepare);
      } catch (RuntimeException | OutOfMemoryError e) {
        pending = null;
        slot.finish(job);
      }
    }
  }

  void cancel() {
    finish("reset");
    if (pending != null) {
      pending.discard("reset");
      pending = null;
    }
  }

  // At EOS only. Keep the old surface connected until we have the actual init configuration.
  boolean deferRelease(MediaCodecAdapter codec) {
    Job job = pending;
    if (job == null) {
      return false;
    }
    if (!enabled() || !slot.active(job)) {
      pending = null;
      job.discard("late");
      return false;
    }
    eosMs = SystemClock.elapsedRealtime();
    deadlineMs = KlippCodecSlot.deadline(job.startMs, eosMs);
    outgoing = codec;
    return true;
  }

  boolean switching() {
    return awaiting || transfer != null;
  }

  boolean waiting() {
    if (awaiting) {
      return enabled() && slot.preparing(pending, SystemClock.elapsedRealtime(), deadlineMs);
    }
    if (transfer == null || !transfer.pending()) {
      return false;
    }
    if (!timeoutLogged && !transfer.ready(SystemClock.elapsedRealtime())) {
      timeoutLogged = true;
      claimed.log("timeout waiting for HAL");
    }
    return true;
  }

  boolean readyDuringSwitch() {
    return awaiting
        ? slot.holdsReady(pending, SystemClock.elapsedRealtime(), deadlineMs)
        : transfer != null && transfer.ready(SystemClock.elapsedRealtime());
  }

  // Called at the ordinary factory site, first at EOS and again after the worker wakes us.
  @Nullable
  MediaCodecAdapter take(Configuration actual, Runnable wakeup) {
    Job job = claimed != null ? claimed : pending;
    MediaCodecAdapter old = outgoing;
    if (job == null || old == null) {
      return null;
    }
    long before = SystemClock.elapsedRealtime();
    Surface surface = actual.surface;
    try {
      if (!enabled() || surface == null || !surface.isValid() || !job.matches(actual)) {
        finish("mismatch");
        return null;
      }
      if (claimed == null) {
        KlippCodecSlot.State state = slot.poll(job, before, deadlineMs, wakeup);
        if (state == KlippCodecSlot.State.PREPARING) {
          awaiting = true;
          return null;
        }
        if (state != KlippCodecSlot.State.CLAIMED) {
          finish(state == KlippCodecSlot.State.EXPIRED ? "grace timeout waitedMs=" + (before - eosMs) : "gone");
          return null;
        }
        if (awaiting) {
          job.log("claimed graceMs=" + (before - eosMs));
        }
        awaiting = false;
        claimed = job;
        pending = null;
      }
      if (transfer == null) {
        KlippCodecSwitch task = new KlippCodecSwitch(before);
        target = surface;
        timeoutLogged = false;
        worker.execute(() -> switchSurface(task, job, old, surface, wakeup));
        transfer = task;
        blockedMs = SystemClock.elapsedRealtime() - before;
        return null;
      }
      String failure = transfer.failure();
      if (failure != null || surface != target) {
        finish(failure != null ? failure : "surface");
        return null;
      }
    } catch (RuntimeException e) {
      finish(e.getClass().getSimpleName());
      return null;
    }
    MediaCodecAdapter next = job.next;
    job.next = null;
    outgoing = null;
    claimed = null;
    transfer = null;
    target = null;
    worker.execute(() -> job.close(old));
    job.log("used switchMs=" + job.switchMs
        + " blockedMs=" + (blockedMs + SystemClock.elapsedRealtime() - before));
    return next;
  }

  private void switchSurface(KlippCodecSwitch task, Job job, MediaCodecAdapter old,
      Surface surface, Runnable wakeup) {
    long before = SystemClock.elapsedRealtime();
    String failure = "callback";
    try {
      job.next.useBuffer(() -> {});
      long checked = SystemClock.elapsedRealtime();
      if (!task.canContinue(checked)) {
        return;
      }
      failure = "detach";
      old.setOutputSurface(job.parking);
      long detached = SystemClock.elapsedRealtime();
      if (!task.canContinue(detached) || !surface.isValid()) {
        return;
      }
      failure = "attach";
      job.next.setOutputSurface(surface);
      long attached = SystemClock.elapsedRealtime();
      job.switchMs = attached - before;
      failure = null;
      job.log("parts check=" + (checked - before) + " detach=" + (detached - checked)
          + " attach=" + (attached - detached));
    } catch (RuntimeException e) {
      failure += " " + e.getClass().getSimpleName();
    } finally {
      task.complete(SystemClock.elapsedRealtime(), failure);
      wakeup.run();
    }
  }

  // The caller must fence even a timed-out transfer before reusing or destroying the surface.
  void finish(String reason) {
    MediaCodecAdapter old = outgoing;
    if (old == null) {
      return;
    }
    long before = SystemClock.elapsedRealtime();
    boolean switching = transfer != null;
    if (switching) {
      transfer.cancelAndWait();
      transfer = null;
      target = null;
    }
    boolean owned = claimed != null;
    Job job = owned ? claimed : pending;
    awaiting = false;
    pending = null;
    claimed = null;
    outgoing = null;
    try {
      old.release();
    } catch (RuntimeException ignored) {
      // stop can fail on a reclaimed codec. Both adapters release it in finally.
    } finally {
      if (owned) {
        job.close(job.next);
      } else {
        // prepare() can still be inside the factory. Only the worker may close it.
        job.discard(reason);
      }
      job.log("discarded " + reason + " blockedMs="
          + ((switching ? blockedMs : 0) + SystemClock.elapsedRealtime() - before));
    }
  }

  private final class Job {
    final Configuration config;
    long switchMs; // Published with KlippCodecSwitch.complete().
    final Key key;
    final long startMs = SystemClock.elapsedRealtime();
    @Nullable PlaceholderSurface staging;
    @Nullable PlaceholderSurface parking;
    @Nullable MediaCodecAdapter next;

    Job(Configuration config) {
      this.config = config;
      key = new Key(config.codecInfo.name, config.codecInfo.codecMimeType, snapshot(config.mediaFormat));
    }

    boolean matches(Configuration actual) {
      return actual.crypto == null && !actual.codecInfo.secure
          && actual.format.cryptoType == C.CRYPTO_TYPE_NONE && actual.format.drmInitData == null
          && config.format.equals(actual.format)
          && key.matches(actual.codecInfo.name, actual.codecInfo.codecMimeType, snapshot(actual.mediaFormat));
    }

    void prepare() {
      try {
        if (!slot.active(this) || !enabled() || lowMemory()) {
          discard("pressure");
          return;
        }
        staging = PlaceholderSurface.newInstance(context, false);
        parking = PlaceholderSurface.newInstance(context, false);
        if (!slot.active(this)) {
          return;
        }
        next = factory.createAdapter(Configuration.createForVideoDecoding(
            config.codecInfo, config.mediaFormat, config.format, staging, null));
        if (!slot.active(this) || !enabled() || lowMemory()) {
          discard("pressure");
        } else if (slot.publish(this)) {
          log("ready");
          // A pause during drain must not keep another hardware decoder indefinitely.
          worker.schedule(() -> checkPressure(8), 250, TimeUnit.MILLISECONDS);
        }
      } catch (IOException | RuntimeException | OutOfMemoryError e) {
        discard(e.getClass().getSimpleName());
      }
    }

    void checkPressure(int remaining) {
      if (!slot.active(this)) {
        return;
      }
      try {
        if (!enabled() || lowMemory()) {
          discard("pressure");
        } else if (remaining == 1) {
          discard("timeout");
        } else {
          worker.schedule(() -> checkPressure(remaining - 1), 250, TimeUnit.MILLISECONDS);
        }
      } catch (RuntimeException e) {
        discard(e.getClass().getSimpleName());
      }
    }

    void discard(String reason) {
      if (slot.cancel(this)) {
        worker.execute(() -> close(next));
        log("discarded " + reason);
      }
    }

    void close(@Nullable MediaCodecAdapter adapter) {
      try {
        if (adapter != null) {
          adapter.release();
        }
      } catch (RuntimeException ignored) {
        // A decoder reclaimed by the system can already be stopped.
      } finally {
        next = null;
        if (staging != null) {
          staging.release();
        }
        if (parking != null) {
          parking.release();
        }
        slot.finish(this);
      }
    }

    void log(String event) {
      try {
        trace.accept("warm " + event + " codec=" + config.codecInfo.name
            + " ms=" + (SystemClock.elapsedRealtime() - startMs));
      } catch (RuntimeException ignored) {
        // Diagnostics must not interrupt a handover.
      }
    }
  }

  private boolean lowMemory() {
    ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
    context.getSystemService(ActivityManager.class).getMemoryInfo(info);
    return info.lowMemory;
  }

  static final class Key {
    private final String name;
    private final String mime;
    private final CodecParameters parameters;

    Key(String name, String mime, CodecParameters parameters) {
      this.name = name;
      this.mime = mime;
      this.parameters = parameters;
    }

    boolean matches(String name, String mime, CodecParameters parameters) {
      return this.name.equals(name) && this.mime.equals(mime) && this.parameters.equals(parameters);
    }
  }

  // Includes the CSD bytes, colour and transfer request, rotation, max sizes, rate and session.
  private static CodecParameters snapshot(MediaFormat format) {
    CodecParameters values = CodecParameters.createFrom(format, format.getKeys()).build();
    if (!format.getFeatures().isEmpty() || !values.keySet().equals(format.getKeys())) {
      throw new IllegalArgumentException();
    }
    return values;
  }
}
