package se.gendut.klipp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.TrackCoverageImage;
import android.net.Uri;
import android.view.Surface;
import androidx.media3.inspector.MediaExtractorCompat;
import com.google.mediapipe.framework.image.BitmapExtractor;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import se.gendut.klipp.engine.Engine;

/**
 * What the tracking stands on, without a phone: a synthetic film ({@link Film}) read through a stand-in for the
 * extractor and the decoder, and stand-ins for the engine's trackers and MediaPipe's models. The models find the light
 * rectangles in the very pixels Klipp hands them, so a wrong crop, stride, rotation or time shows in the result.
 */
public final class TrackCoverageShadows {
  private TrackCoverageShadows() {}

  /** The light rectangles in a frame: {centre x, centre y, half width, half height}, fractions of the upright picture. */
  public interface Scene { double[][] at(int frame); }

  public static final class Film {
    private Film() {}

    public static volatile int fps, frames, width, height, rotation;
    public static volatile Scene scene;
    /** The file can't be opened / holds sound only / its picture size isn't told / gives no still. */
    public static volatile boolean unreadable, soundOnly, sizeUnknown, noStill;
    /** The decoder refuses to be set up with an operating rate. */
    public static volatile boolean refusesRate;
    /** The decoder breaks at this frame; -1 = never. */
    public static volatile int failAt;
    /** The decoder waits at this frame until {@link #open} is let go; -1 = never. */
    public static volatile int gateAt;
    public static volatile CountDownLatch reached, open;
    /** This landmarker call fails (counted from 1, once); the calls before it put every face {@link #bias} aside. 0 = never. */
    public static volatile int landmarkerFailsAt;
    public static volatile double bias;
    public static volatile boolean detectorFails;
    /** Run in every person detection. */
    public static volatile Runnable onDetect;

    public static final AtomicInteger extractors = new AtomicInteger();
    public static final AtomicInteger codecs = new AtomicInteger();
    public static final AtomicInteger images = new AtomicInteger();
    public static final AtomicInteger trackers = new AtomicInteger();
    public static final AtomicInteger resets = new AtomicInteger();
    public static final AtomicInteger landmarkerCalls = new AtomicInteger();

    /** The engine's commands (id, parameters), and the project it answers with. */
    public static final List<String[]> commands = Collections.synchronizedList(new ArrayList<>());
    public static volatile String snapshot;

    public static void reset() {
      fps = 30; frames = 61; width = 320; height = 180; rotation = 0;
      scene = f -> new double[0][];
      unreadable = soundOnly = sizeUnknown = noStill = refusesRate = detectorFails = false;
      failAt = gateAt = -1;
      reached = new CountDownLatch(1); open = new CountDownLatch(1);
      landmarkerFailsAt = 0; bias = 0;
      onDetect = null;
      for (AtomicInteger n : new AtomicInteger[] {extractors, codecs, images, trackers, resets, landmarkerCalls}) n.set(0);
      commands.clear();
      snapshot = "{}";
    }

    /** Frame times as a file gives them: whole microseconds, rounded down. */
    static long timeUs(int frame) { return frame * 1_000_000L / fps; }
    static int frameAt(long us) { return (int) Math.round(us * (double) fps / 1e6); }

    static boolean lit(double[][] things, double x, double y) {
      for (double[] t : things) if (Math.abs(x - t[0]) < t[2] && Math.abs(y - t[1]) < t[3]) return true;
      return false;
    }

    /** The frame's luma as the file stores it (turned {@link #rotation}), rows padded, not at the buffer's beginning. */
    static Image picture(int frame) {
      int w = width, h = height, rot = rotation, row = w + 13, lead = 7;
      int dw = rot % 180 == 0 ? w : h, dh = rot % 180 == 0 ? h : w;
      double[][] things = scene.at(frame);
      ByteBuffer b = ByteBuffer.allocateDirect(lead + row * h);
      for (int v = 0; v < h; v++) for (int u = 0; u < w; u++) {
        int x, y;
        switch (rot) {
          case 90: x = h - 1 - v; y = u; break;
          case 180: x = w - 1 - u; y = h - 1 - v; break;
          case 270: x = v; y = w - 1 - u; break;
          default: x = u; y = v;
        }
        b.put(lead + v * row + u, (byte) (lit(things, (x + 0.5) / dw, (y + 0.5) / dh) ? 235 : 40));
      }
      b.position(lead);
      images.incrementAndGet();
      return new TrackCoverageImage(w, h, b, row, images::decrementAndGet);
    }

    static Bitmap still(int frame) {
      int dw = rotation % 180 == 0 ? width : height, dh = rotation % 180 == 0 ? height : width;
      double[][] things = scene.at(frame);
      int[] px = new int[dw * dh];
      for (int y = 0; y < dh; y++) for (int x = 0; x < dw; x++)
        px[y * dw + x] = lit(things, (x + 0.5) / dw, (y + 0.5) / dh) ? 0xFFEBEBEB : 0xFF282828;
      Bitmap out = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888);
      out.setPixels(px, 0, dw, 0, 0, dw, dh);
      return out;
    }
  }

  // ------------------------------------------------------------------ finding the light rectangles

  /** The connected light areas: {left, top, right, bottom}, right and bottom not included. */
  private static List<int[]> areas(boolean[] on, int w, int h) {
    List<int[]> out = new ArrayList<>();
    int[] stack = new int[w * h];
    for (int i = 0; i < on.length; i++) {
      if (!on[i]) continue;
      int n = 0, l = w, t = h, r = 0, b = 0;
      stack[n++] = i;
      on[i] = false;
      while (n > 0) {
        int p = stack[--n], x = p % w, y = p / w;
        l = Math.min(l, x); r = Math.max(r, x + 1); t = Math.min(t, y); b = Math.max(b, y + 1);
        if (x > 0 && on[p - 1]) { on[p - 1] = false; stack[n++] = p - 1; }
        if (x < w - 1 && on[p + 1]) { on[p + 1] = false; stack[n++] = p + 1; }
        if (y > 0 && on[p - w]) { on[p - w] = false; stack[n++] = p - w; }
        if (y < h - 1 && on[p + w]) { on[p + w] = false; stack[n++] = p + w; }
      }
      out.add(new int[] {l, t, r, b});
    }
    return out;
  }

  private static List<int[]> areas(MPImage image) {
    Bitmap b = BitmapExtractor.extract(image);
    int w = b.getWidth(), h = b.getHeight();
    int[] px = new int[w * h];
    b.getPixels(px, 0, w, 0, 0, w, h);
    boolean[] on = new boolean[w * h];
    for (int i = 0; i < on.length; i++) on[i] = (px[i] & 255) > 200;
    return areas(on, w, h);
  }

  /** The light area nearest (x, y) in a luma plane: {centre x, centre y, width}, fractions; null = none. */
  private static double[] nearest(ByteBuffer buf, int off, int row, int step, int w, int h, double x, double y) {
    boolean[] on = new boolean[w * h];
    for (int v = 0; v < h; v++) for (int u = 0; u < w; u++) on[v * w + u] = (buf.get(off + v * row + u * step) & 255) > 200;
    double[] best = null;
    double least = Double.MAX_VALUE;
    for (int[] a : areas(on, w, h)) {
      double cx = (a[0] + a[2]) / 2.0 / w, cy = (a[1] + a[3]) / 2.0 / h, d = Math.hypot(cx - x, cy - y);
      if (d < least) { least = d; best = new double[] {cx, cy, (a[2] - a[0]) / (double) w}; }
    }
    return best;
  }

  /** An instance of a class whose constructors are hidden, with [given] for the parameters they fit and nothing for the rest. */
  private static Object make(Class<?> type, Object... given) {
    try {
      Constructor<?> widest = null;
      for (Constructor<?> c : type.getDeclaredConstructors())
        if (widest == null || c.getParameterCount() > widest.getParameterCount()) widest = c;
      Class<?>[] want = widest.getParameterTypes();
      Object[] args = new Object[want.length];
      for (int i = 0; i < want.length; i++) {
        if (want[i] == long.class) args[i] = 0L;
        else if (want[i] == int.class) args[i] = 0;
        else if (want[i] == float.class) args[i] = 0f;
        else if (want[i] == boolean.class) args[i] = false;
        else if (want[i] == Optional.class) args[i] = Optional.empty();
        else for (Object g : given) if (want[i].isInstance(g)) args[i] = g;
      }
      widest.setAccessible(true);
      return widest.newInstance(args);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("no instance of " + type, e);
    }
  }

  private static Object makeValue(String type, Object... given) {
    try {
      return make(Class.forName(type, true, TrackCoverageShadows.class.getClassLoader()), given);
    } catch (ClassNotFoundException e) {
      throw new AssertionError(e);
    }
  }

  // ------------------------------------------------------------------ the file

  @Implements(value = MediaExtractorCompat.class, isInAndroidSdk = false)
  public static class Extractor {
    private int next;
    private boolean opened;

    @Implementation protected void setDataSource(Uri uri, long offset) throws IOException {
      opened = true;
      Film.extractors.incrementAndGet();
      if (Film.unreadable) throw new IOException("unreadable");
    }

    @Implementation protected int getTrackCount() { return Film.soundOnly ? 1 : 2; }

    @Implementation protected MediaFormat getTrackFormat(int track) {
      if (track == 0) return MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 2);
      MediaFormat f = MediaFormat.createVideoFormat("video/avc", Film.width, Film.height);
      f.setInteger(MediaFormat.KEY_FRAME_RATE, Film.fps);
      if (Film.rotation != 0) f.setInteger(MediaFormat.KEY_ROTATION, Film.rotation);
      return f;
    }

    @Implementation protected void selectTrack(int track) {
      if (track != 1) throw new IllegalArgumentException("not the picture's track: " + track);
    }

    /** A keyframe every half second: reading begins before the time asked for. */
    @Implementation protected void seekTo(long us, int mode) {
      int gop = Math.max(1, Film.fps / 2);
      next = Math.min(Film.frameAt(us), Film.frames - 1) / gop * gop;
    }

    @Implementation protected int readSampleData(ByteBuffer to, int offset) {
      if (next >= Film.frames) return -1;
      to.position(offset);
      to.put((byte) 1);
      return 1;
    }

    @Implementation protected long getSampleTime() { return next >= Film.frames ? -1 : Film.timeUs(next); }
    @Implementation protected boolean advance() { return ++next < Film.frames; }

    @Implementation protected void release() {
      if (opened) Film.extractors.decrementAndGet();
      opened = false;
    }
  }

  @Implements(MediaMetadataRetriever.class)
  public static class Retriever {
    @Implementation protected void setDataSource(Context context, Uri uri) {}

    @Implementation protected String extractMetadata(int key) {
      if (Film.sizeUnknown) return null;
      switch (key) {
        case MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH: return "" + Film.width;
        case MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT: return "" + Film.height;
        case MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION: return "" + Film.rotation;
        default: return null;
      }
    }

    @Implementation protected Bitmap getScaledFrameAtTime(long us, int option, int w, int h) {
      return Film.noStill ? null : Film.still(Math.min(Film.frameAt(us), Film.frames - 1));
    }

    @Implementation protected void release() {}
  }

  // ------------------------------------------------------------------ the decoder

  @Implements(MediaCodec.class)
  public static class Codec {
    private final ByteBuffer input = ByteBuffer.allocateDirect(16);
    /** {time, size, flags} */
    private final ArrayDeque<long[]> queued = new ArrayDeque<>();
    private long shown;

    @Implementation protected static MediaCodec createDecoderByType(String type) {
      if (!type.equals("video/avc")) throw new IllegalArgumentException("not the film's codec: " + type);
      Film.codecs.incrementAndGet();
      return Shadow.newInstanceOf(MediaCodec.class);
    }

    @Implementation protected void configure(MediaFormat f, Surface s, MediaCrypto c, int flags) {
      if (Film.refusesRate && f.containsKey(MediaFormat.KEY_OPERATING_RATE)) throw new IllegalArgumentException("operating rate");
    }

    @Implementation protected void reset() { Film.resets.incrementAndGet(); }
    @Implementation protected void start() {}
    @Implementation protected void stop() {}
    @Implementation protected void release() { Film.codecs.decrementAndGet(); }
    @Implementation protected String getName() { return "film"; }
    @Implementation protected MediaFormat getOutputFormat() { return new MediaFormat(); }
    @Implementation protected ByteBuffer getInputBuffer(int index) { return input; }
    @Implementation protected int dequeueInputBuffer(long timeoutUs) { return 0; }

    @Implementation protected void queueInputBuffer(int index, int offset, int size, long us, int flags) {
      queued.add(new long[] {us, size, flags});
    }

    @Implementation protected int dequeueOutputBuffer(MediaCodec.BufferInfo info, long timeoutUs) {
      long[] f = queued.poll();
      if (f == null) return MediaCodec.INFO_TRY_AGAIN_LATER;
      shown = f[0];
      info.set(0, (int) f[1], f[0], (int) f[2]);
      return 0;
    }

    @Implementation protected Image getOutputImage(int index) {
      int frame = Film.frameAt(shown);
      if (frame == Film.failAt) throw new IllegalStateException("the decoder broke");
      if (frame == Film.gateAt) {
        Film.reached.countDown();
        try {
          if (!Film.open.await(30, TimeUnit.SECONDS)) throw new AssertionError("the gate was never opened");
        } catch (InterruptedException e) {
          throw new IllegalStateException(e);
        }
      }
      return Film.picture(frame);
    }

    @Implementation protected void releaseOutputBuffer(int index, boolean render) {}
  }

  // ------------------------------------------------------------------ the engine

  /** A tracker of the engine's: what it follows, where it was at the start and where it was last seen. */
  private static final class Following {
    int w, h, rotation;
    double[] first, last;
    boolean seen;
  }

  @Implements(value = Engine.class, isInAndroidSdk = false)
  public static class Native {
    private static final AtomicLong ids = new AtomicLong();
    private static final Map<Long, Following> all = new ConcurrentHashMap<>();

    @Implementation protected long nativeNew() { return 1; }
    @Implementation protected void nativeFree(long h) {}

    @Implementation protected String nativeExecute(long h, String id, String params) {
      Film.commands.add(new String[] {id, params});
      return "{\"ok\":true,\"result\":{}}";
    }

    @Implementation protected String nativeSnapshot(long h) { return Film.snapshot; }

    private static long follow(int w, int h, int rotation) {
      Following f = new Following();
      f.w = w; f.h = h; f.rotation = rotation;
      long id = ids.incrementAndGet();
      all.put(id, f);
      Film.trackers.incrementAndGet();
      return id;
    }

    private static void free(long h) { if (all.remove(h) != null) Film.trackers.decrementAndGet(); }

    @Implementation protected static long nativeTrackNew(int w, int h) { return follow(w, h, 0); }
    @Implementation protected static void nativeTrackFree(long h) { free(h); }
    @Implementation protected static void nativeTrackDensity(long h, float d) {}

    /** {offset x, y, scale, turn, confidence, points, x, y …} in the stored picture. Lost: where it was, not confident. */
    @Implementation protected static float[] nativeTrackFrame(long h, ByteBuffer buf, int off, int row, int step, int w, int hh,
        boolean reset, float cx, float cy, float rx, float ry, int shape) {
      Following f = all.get(h);
      double[] at = nearest(buf, off, row, step, w, hh, reset ? cx : f.last[0], reset ? cy : f.last[1]);
      if (reset) f.first = f.last = at;
      if (at != null) f.last = at;
      return new float[] {(float) (f.last[0] - f.first[0]), (float) (f.last[1] - f.first[1]), (float) (f.last[2] / f.first[2]), 0f,
          at != null ? 1f : 0.1f, 1f, (float) f.last[0], (float) f.last[1]};
    }

    /** The motion since the frame before, in the tracker's pixels; null = too little to go by. */
    @Implementation protected static float[] nativeMotionFrame(long h, ByteBuffer buf, int off, int row, int step, int w, int hh) {
      Following f = all.get(h);
      double[] at = nearest(buf, off, row, step, w, hh, 0.5, 0.5);
      double[] was = f.last;
      f.last = at;
      if (at == null || was == null) return null;
      return new float[] {1f, 0f, (float) ((at[0] - was[0]) * f.w), (float) ((at[1] - was[1]) * f.h), 1f, 1f};
    }

    @Implementation protected static long nativeFaceNew(int w, int h, int rotation) { return follow(w, h, rotation); }
    @Implementation protected static void nativeFaceFree(long h) { free(h); }

    /** As {@link #nativeTrackFrame}, but upright, with the face's five landmarks; not seen: no confidence. */
    @Implementation protected static float[] nativeFaceFrame(long h, ByteBuffer buf, int off, int row, int step, int w, int hh,
        boolean reset, float cx, float cy, float rx, float ry) {
      Following f = all.get(h);
      double[] at = nearest(buf, off, row, step, w, hh, f.seen ? f.last[0] : cx, f.seen ? f.last[1] : cy);
      if (at == null) return new float[] {0f, 0f, 1f, 0f, 0f, 0f};
      if (!f.seen) f.first = at;
      f.seen = true;
      f.last = at;
      double[] p = upright(at, f.rotation), p0 = upright(f.first, f.rotation);
      float[] out = new float[16];
      out[0] = (float) (p[0] - p0[0]); out[1] = (float) (p[1] - p0[1]); out[2] = (float) (at[2] / f.first[2]); out[4] = 1f; out[5] = 5f;
      for (int i = 0; i < 5; i++) { out[6 + 2 * i] = (float) p[0]; out[7 + 2 * i] = (float) p[1]; }
      return out;
    }

    private static double[] upright(double[] b, int rotation) {
      switch (rotation) {
        case 90: return new double[] {1 - b[1], b[0]};
        case 180: return new double[] {1 - b[0], 1 - b[1]};
        case 270: return new double[] {b[1], 1 - b[0]};
        default: return b;
      }
    }
  }

  // ------------------------------------------------------------------ MediaPipe

  @Implements(value = FaceLandmarker.class, isInAndroidSdk = false)
  public static class Faces {
    @Implementation protected static void __staticInitializer__() {}

    @Implementation protected static FaceLandmarker createFromOptions(Context c, FaceLandmarker.FaceLandmarkerOptions o) {
      return (FaceLandmarker) make(FaceLandmarker.class);
    }

    @Implementation protected FaceLandmarkerResult detectForVideo(MPImage image, long ms) { return find(image); }
    @Implementation protected FaceLandmarkerResult detect(MPImage image) { return find(image); }

    private static FaceLandmarkerResult find(MPImage image) {
      int call = Film.landmarkerCalls.incrementAndGet();
      int fails = Film.landmarkerFailsAt;
      if (fails > 0 && call == fails) { Film.landmarkerFailsAt = 0; throw new IllegalStateException("the GPU gave up"); }
      double aside = fails > 0 ? Film.bias : 0;
      double w = image.getWidth(), h = image.getHeight();
      List<List<NormalizedLandmark>> faces = new ArrayList<>();
      for (int[] a : areas(image)) {
        // (cut off by the crop's edge: not a face the model would take)
        if (a[0] == 0 || a[1] == 0 || a[2] == (int) w || a[3] == (int) h) continue;
        faces.add(face((a[0] + a[2]) / 2 / w + (((a[0] + a[2]) & 1) / 2.0) / w + aside, (a[1] + a[3]) / 2.0 / h, (a[2] - a[0] + a[3] - a[1]) / 4.0 / w));
      }
      return (FaceLandmarkerResult) makeValue("com.google.mediapipe.tasks.vision.facelandmarker.AutoValue_FaceLandmarkerResult", faces);
    }

    /** 478 landmarks around (x, y); the eyes, the nose and the mouth's corners lie evenly about the middle. */
    private static List<NormalizedLandmark> face(double x, double y, double r) {
      List<NormalizedLandmark> out = new ArrayList<>();
      for (int i = 0; i < 478; i++) {
        double a = 2 * Math.PI * i / 478, dx = r * Math.cos(a), dy = r * Math.sin(a), e = r / 3;
        switch (i) {
          case 33: case 133: dx = -e; dy = -e; break;
          case 362: case 263: dx = e; dy = -e; break;
          case 1: dx = 0; dy = 0; break;
          case 61: dx = -e; dy = e; break;
          case 291: dx = e; dy = e; break;
          default:
        }
        out.add(NormalizedLandmark.create((float) (x + dx), (float) (y + dy), 0f));
      }
      return out;
    }
  }

  @Implements(value = ObjectDetector.class, isInAndroidSdk = false)
  public static class Persons {
    @Implementation protected static void __staticInitializer__() {}

    @Implementation protected static ObjectDetector createFromOptions(Context c, ObjectDetector.ObjectDetectorOptions o) {
      if (Film.detectorFails) throw new IllegalStateException("no detector");
      return (ObjectDetector) make(ObjectDetector.class);
    }

    @Implementation protected ObjectDetectorResult detect(MPImage image) {
      Runnable also = Film.onDetect;
      if (also != null) also.run();
      List<Object> found = new ArrayList<>();
      for (int[] a : areas(image)) {
        List<Category> person = Collections.singletonList(Category.create(0.9f, 0, "person", ""));
        found.add(makeValue("com.google.mediapipe.tasks.components.containers.AutoValue_Detection", person, new RectF(a[0], a[1], a[2], a[3])));
      }
      return (ObjectDetectorResult) makeValue("com.google.mediapipe.tasks.vision.objectdetector.AutoValue_ObjectDetectorResult", found);
    }
  }
}
