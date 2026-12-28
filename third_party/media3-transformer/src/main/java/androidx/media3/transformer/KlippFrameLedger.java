package androidx.media3.transformer;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Klipp: which pictures the encoder has been sent and not given back, by time. Only diagnostics: the counts in
 * VideoSampleExporter decide whether a file is whole. A picture that comes back in another order is just waiting until it
 * comes, so only what is left at the end of the stream is missing. Frames come in on the GL thread and go out on the
 * exporter's.
 *
 * <p>"Sent" is when the frame processor is about to draw the picture: one lost between there and the encoder (a swap that
 * failed, a surface that refused its time) looks the same as one lost inside the encoder.
 */
public final class KlippFrameLedger {
  /** An encoder that writes times of its own never clears any: no more than this many are kept. */
  static final int MAX_WAITING = 4096;

  private static final int MAX_LISTED = 8;

  private static final class Sent {
    final long number;
    final long previousUs;
    final long inEncoder;
    final long atMs;
    final long pauseMs;

    Sent(long number, long previousUs, long inEncoder, long atMs, long pauseMs) {
      this.number = number;
      this.previousUs = previousUs;
      this.inEncoder = inEncoder;
      this.atMs = atMs;
      this.pauseMs = pauseMs;
    }
  }

  private final Map<Long, Sent> waiting = new HashMap<>();
  private long sent;
  private long returned;
  private long previousUs = Long.MIN_VALUE;
  private long firstNs;
  private long previousNs;
  private long notKept;
  private long notForward;
  private String firstNotForward = "";
  private long unknown;
  private long firstUnknownUs;
  private long empty;
  private long retimed;

  /** A new picture (not a redrawn one) on its way to the encoder. */
  public synchronized void sent(long timeUs, long nowNs) {
    if (sent == 0) {
      firstNs = nowNs;
      previousNs = nowNs;
    }
    sent++;
    if (sent > 1 && timeUs <= previousUs) {
      // an encoder's input surface drops a picture whose time does not go forward
      if (notForward++ == 0) {
        firstNotForward = "frame " + sent + " at " + timeUs + " µs after " + previousUs + " µs";
      }
    }
    if (waiting.size() >= MAX_WAITING) {
      notKept++;
    } else if (!waiting.containsKey(timeUs)) {
      waiting.put(
          timeUs,
          new Sent(
              sent,
              previousUs,
              sent - 1 - returned,
              (nowNs - firstNs) / 1_000_000,
              (nowNs - previousNs) / 1_000_000));
    }
    previousUs = timeUs;
    previousNs = nowNs;
  }

  /** A buffer from the encoder, written: the time in the file, and the encoder's own when Media3 replaced it. */
  public synchronized void returned(long timeUs, long encoderTimeUs, int size) {
    returned++;
    if (size == 0) {
      empty++;
    }
    if (timeUs != encoderTimeUs) {
      retimed++;
    }
    if (waiting.remove(timeUs) == null && unknown++ == 0) {
      firstUnknownUs = timeUs;
    }
  }

  /** What is missing. Only means something when the encoder has ended. */
  public synchronized String report() {
    StringBuilder s = new StringBuilder("not returned:");
    if (waiting.isEmpty()) {
      s.append(" no time of its own");
    }
    int listed = 0;
    for (Map.Entry<Long, Sent> e : new TreeMap<>(waiting).entrySet()) {
      if (listed++ == MAX_LISTED) {
        s.append(" … ").append(waiting.size()).append(" in all");
        break;
      }
      Sent f = e.getValue();
      s.append(listed > 1 ? "; " : " ").append(e.getKey()).append(" µs (frame ").append(f.number);
      if (f.number > 1) {
        s.append(", ").append(e.getKey() - f.previousUs).append(" µs after the one before");
      }
      s.append(", ").append(f.inEncoder).append(" waiting then, sent at ").append(f.atMs);
      s.append(" ms, pause ").append(f.pauseMs).append(" ms)");
    }
    if (notForward > 0) {
      s.append(", times not forward: ").append(notForward).append(" (").append(firstNotForward).append(")");
    }
    if (unknown > 0) {
      s.append(", returned with a time never sent or twice: ").append(unknown);
      s.append(" (first ").append(firstUnknownUs).append(" µs)");
    }
    if (empty > 0) {
      s.append(", empty buffers: ").append(empty);
    }
    if (retimed > 0) {
      s.append(", time 0 replaced: ").append(retimed);
    }
    if (notKept > 0) {
      s.append(", not followed: ").append(notKept);
    }
    return s.toString();
  }
}
