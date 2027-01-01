package androidx.media3.exoplayer.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.os.Looper;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.DebugViewProvider;
import androidx.media3.common.Format;
import androidx.media3.common.VideoGraph;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The player gets a turn as soon as a stream's effects are configured (PlaybackVideoGraphWrapper, KLIPP.md 2027-01-01):
 * on the playback thread, once per stream, without a frame being announced, and not after a release or within a flush.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class KlippInputReadyTest {
  /** What the graph was asked to run when its input is ready, one per registered stream (the GL thread runs it). */
  private final List<Runnable> waiting = new ArrayList<>();

  private final List<String> calls = new ArrayList<>();
  private final Format format =
      new Format.Builder().setWidth(16).setHeight(16).setColorInfo(ColorInfo.SDR_BT709_LIMITED).build();
  private int ready;
  private int frames;
  private PlaybackVideoGraphWrapper wrapper;
  private VideoSink sink;

  private final VideoGraph graph =
      (VideoGraph)
          Proxy.newProxyInstance(
              VideoGraph.class.getClassLoader(),
              new Class<?>[] {VideoGraph.class},
              (proxy, method, args) -> {
                if (method.getName().equals("registerInputStream")) {
                  calls.add("stream");
                } else if (method.getName().equals("setOnInputSurfaceReadyListener")) {
                  calls.add("listener " + args[0]);
                  waiting.add((Runnable) args[1]);
                }
                return null;
              });

  @Before
  public void setUp() throws Exception {
    Context context = RuntimeEnvironment.getApplication();
    VideoFrameReleaseControl.FrameTimingEvaluator never =
        new VideoFrameReleaseControl.FrameTimingEvaluator() {
          @Override
          public boolean shouldForceReleaseFrame(long earlyUs, long elapsedSinceLastReleaseUs) {
            return false;
          }

          @Override
          public boolean shouldDropFrame(long earlyUs, long elapsedRealtimeUs, boolean isLastFrame) {
            return false;
          }

          @Override
          public boolean shouldIgnoreFrame(
              long earlyUs,
              long positionUs,
              long elapsedRealtimeUs,
              boolean isLastFrame,
              boolean treatDroppedBuffersAsSkipped) {
            return false;
          }
        };
    wrapper =
        new PlaybackVideoGraphWrapper.Builder(
                context, new VideoFrameReleaseControl(context, never, /* allowedJoiningTimeMs= */ 0))
            .setVideoGraphFactory(
                new VideoGraph.Factory() {
                  @Override
                  public VideoGraph create(
                      Context context,
                      ColorInfo outputColorInfo,
                      DebugViewProvider debugViewProvider,
                      VideoGraph.Listener listener,
                      Executor listenerExecutor,
                      long initialTimestampOffsetUs,
                      boolean renderFramesAutomatically) {
                    return graph;
                  }

                  @Override
                  public boolean supportsMultipleInputs() {
                    return false;
                  }
                })
            .build();
    wrapper.setTotalVideoInputCount(1);
    sink = wrapper.getSink(0);
    sink.setListener(
        new KlippInputReadyListener() {
          @Override
          public void klippOnInputReady() {
            ready++;
          }

          @Override
          public void onFrameAvailableForRendering() {
            frames++;
          }
        },
        Runnable::run);
    sink.initialize(format);
  }

  private void stream() {
    sink.onInputStreamChanged(
        VideoSink.INPUT_TYPE_SURFACE,
        format,
        /* startPositionUs= */ 0,
        VideoSink.RELEASE_FIRST_FRAME_IMMEDIATELY,
        Collections.emptyList());
  }

  /** The stream registered last is configured, told from another thread, as the GL thread does. */
  private void configured() throws Exception {
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread gl = new Thread(waiting.get(waiting.size() - 1));
    gl.setUncaughtExceptionHandler((t, e) -> error.set(e));
    gl.start();
    gl.join();
    assertNull(error.get());
  }

  private static void playbackThread() {
    shadowOf(Looper.getMainLooper()).idle();
  }

  @Test
  public void theRendererIsToldOnceOnThePlaybackThreadAndNoFrameIsAnnounced() throws Exception {
    stream();
    assertEquals("asked for after the registration", List.of("stream", "listener 0"), calls);
    playbackThread();
    assertEquals("not before the effects are there", 0, ready);
    configured();
    assertEquals("not on the GL thread", 0, ready);
    playbackThread();
    assertEquals(1, ready);
    stream();
    configured();
    playbackThread();
    assertEquals("each stream once", 2, ready);
    assertEquals(0, frames);
  }

  @Test
  public void aFlushDropsItAndTheNextStreamIsToldAgain() throws Exception {
    stream();
    configured();
    sink.flush(/* resetPosition= */ true);
    playbackThread();
    assertEquals(0, ready);
    stream();
    configured();
    playbackThread();
    assertEquals(1, ready);
  }

  @Test
  public void nothingIsToldAfterARelease() throws Exception {
    stream();
    wrapper.release();
    configured();
    playbackThread();
    assertEquals(0, ready);
  }

  @Test
  public void anOrdinaryListenerIsLeftAlone() throws Exception {
    sink.setListener(
        new VideoSink.Listener() {
          @Override
          public void onFrameAvailableForRendering() {
            frames++;
          }
        },
        Runnable::run);
    stream();
    configured();
    playbackThread();
    assertEquals(0, ready);
    assertEquals(0, frames);
  }
}
