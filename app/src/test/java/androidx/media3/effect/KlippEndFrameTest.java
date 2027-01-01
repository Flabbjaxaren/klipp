package androidx.media3.effect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.os.SystemClock;
import android.view.Surface;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.GlTextureInfo;
import androidx.media3.common.SurfaceInfo;
import androidx.media3.common.VideoFrameProcessor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * The last stage and the frames that only end their item (KlippPrecision.FrameOwner.takeEndOnly): the texture goes back
 * at once, so the item's end comes through; the frame is still announced, and released once in its turn.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class KlippEndFrameTest {
  private final ExecutorService gl = Executors.newSingleThreadExecutor();
  private final List<Exception> errors = Collections.synchronizedList(new ArrayList<>());
  private final List<Long> announced = new ArrayList<>();
  private final List<Long> counted = new ArrayList<>();
  private final List<Integer> returned = new ArrayList<>();
  private final Set<Long> ends = new HashSet<>();
  private KlippPrecision.FrameReceipt receipt;
  private int streamsDone;
  private int oldDone;
  private VideoFrameProcessingTaskExecutor tasks;
  private FinalShaderProgramWrapper stage;
  private SurfaceTexture texture;
  private Surface surface;

  @Before
  public void setUp() throws Exception {
    tasks = new VideoFrameProcessingTaskExecutor(gl, /* shouldShutdownExecutorService= */ false, errors::add);
    stage = newStage(/* textureOutput= */ null, /* automatic= */ false);
    texture = new SurfaceTexture(0);
    surface = new Surface(texture);
    stage.setOutputSurfaceInfo(new SurfaceInfo(surface, 16, 16));
    stage.frameOwner =
        new KlippPrecision.FrameOwner() {
          @Override
          public KlippPrecision.FrameReceipt receiptFor(Surface output) {
            return receipt;
          }

          @Override
          public boolean takeEndOnly(long ptsUs) {
            return ends.remove(ptsUs);
          }
        };
    tasks.invoke(
        () -> {
          stage.setListener(
              new FinalShaderProgramWrapper.Listener() {
                @Override
                public void onInputStreamProcessed() {
                  streamsDone++;
                }

                @Override
                public void onFrameRendered(long presentationTimeUs) {
                  counted.add(presentationTimeUs);
                }

                @Override
                public boolean klippReleaseEarly() {
                  return true;
                }

                @Override
                public void klippOldFramesDone() {
                  oldDone++;
                }
              });
          stage.setInputListener(
              new GlShaderProgram.InputListener() {
                @Override
                public void onInputFrameProcessed(GlTextureInfo inputTexture) {
                  returned.add(inputTexture.texId);
                }
              });
        });
  }

  @After
  public void tearDown() {
    gl.shutdownNow();
    surface.release();
    texture.release();
    assertTrue("GL thread errors: " + errors, errors.isEmpty());
  }

  private FinalShaderProgramWrapper newStage(
      GlTextureProducer.Listener textureOutput, boolean automatic) {
    return new FinalShaderProgramWrapper(
        /* context= */ null,
        /* eglDisplay= */ null,
        /* eglContext= */ null,
        /* placeholderSurface= */ null,
        ColorInfo.SDR_BT709_LIMITED,
        tasks,
        Runnable::run,
        new VideoFrameProcessor.Listener() {
          @Override
          public void onOutputFrameAvailableForRendering(long ptsUs, boolean isRedrawnFrame) {
            announced.add(ptsUs);
          }
        },
        textureOutput,
        /* textureOutputCapacity= */ 1,
        DefaultVideoFrameProcessor.WORKING_COLOR_SPACE_DEFAULT,
        automatic);
  }

  private static Field field(String name) throws Exception {
    Field f = FinalShaderProgramWrapper.class.getDeclaredField(name);
    f.setAccessible(true);
    return f;
  }

  private static boolean flag(FinalShaderProgramWrapper of, String name) throws Exception {
    return field(name).getBoolean(of);
  }

  /** As after a drawn frame: the shader is built (drawing itself needs a GPU). */
  private static void shaderBuilt(FinalShaderProgramWrapper of) throws Exception {
    field("matrixTransformationsChanged").setBoolean(of, false);
    field("outputSurfaceInfoChanged").setBoolean(of, false);
  }

  private void matrices(FinalShaderProgramWrapper of, GlMatrixTransformation... list)
      throws Exception {
    tasks.invoke(
        () -> of.setMatrixTransformations(Arrays.asList(list), Collections.emptyList()));
  }

  private void queue(int tex, long ptsUs) throws Exception {
    tasks.invoke(() -> stage.queueInputFrame(null, new GlTextureInfo(tex, -1, -1, 16, 16), ptsUs));
  }

  /** Releases the oldest frame as dropped (drawing needs a GPU); the late-frame rescue is used up first. */
  private void release() throws Exception {
    tasks.invoke(
        () -> {
          KlippPrecision.takeLateFrame(SystemClock.uptimeMillis());
          stage.renderOutputFrame(null, VideoFrameProcessor.DROP_OUTPUT_FRAME);
        });
  }

  @Test
  public void endFramesGiveTheirTexturesBackAtOnceAndAreStillReleasedInTurn() throws Exception {
    ends.addAll(Arrays.asList(2_781_000L, 2_781_001L));
    long late = KlippPrecision.framesLate;
    queue(1, 2_760_000);
    queue(2, 2_781_000);
    queue(3, 2_781_001);
    // both announced (Media3 ends the item by them), and only the picture keeps its texture
    assertEquals(Arrays.asList(2_760_000L, 2_781_000L, 2_781_001L), announced);
    assertEquals(Arrays.asList(2, 3), returned);
    // the next stream's effects may be built while the last picture still waits
    tasks.invoke(stage::signalEndOfCurrentInputStream);
    assertEquals(1, streamsDone);
    assertEquals(0, oldDone);
    release();
    assertEquals("a real frame dropped late is counted", late + 1, KlippPrecision.framesLate);
    release();
    assertEquals("one old frame is left", 0, oldDone);
    release();
    assertEquals(1, oldDone);
    assertEquals(Arrays.asList(2_760_000L, 2_781_000L, 2_781_001L), counted);
    assertEquals("no texture twice", Arrays.asList(2, 3, 1), returned);
  }

  /** A clip so short that it ends while the one before it still waits: its matrices wait too, and must reach its frames. */
  @Test
  public void aStreamWhoseMatricesStillWaitEndsWithItsLastFrame() throws Exception {
    queue(1, 1_960_000);
    tasks.invoke(stage::signalEndOfCurrentInputStream);
    assertEquals(1, streamsDone);
    GlMatrixTransformation own = (MatrixTransformation) ptsUs -> new Matrix();
    tasks.invoke(
        () ->
            stage.setMatrixTransformations(
                Collections.singletonList(own), Collections.emptyList()));
    queue(2, 2_000_000);
    tasks.invoke(stage::signalEndOfCurrentInputStream);
    assertEquals("the third stream must not replace the waiting matrices", 1, streamsDone);
    release();
    assertEquals("the second stream's matrices are in place for its frame", 1, oldDone);
    assertEquals(1, streamsDone);
    release();
    assertEquals(2, streamsDone);
    assertEquals(Arrays.asList(1, 2), returned);
  }

  /** Without matrices of its own (Klipp's playback) the short clip ends early as before. */
  @Test
  public void overlappingStreamEndsWithoutMatricesStayEarly() throws Exception {
    queue(1, 1_960_000);
    tasks.invoke(stage::signalEndOfCurrentInputStream);
    queue(2, 2_000_000);
    tasks.invoke(stage::signalEndOfCurrentInputStream);
    assertEquals(2, streamsDone);
    release();
    assertEquals("the old effects are kept for the second frame", 0, oldDone);
    release();
    assertEquals(1, oldDone);
  }

  @Test
  public void anEndFrameIsDrawnWhenNothingElseIsThere() throws Exception {
    // the first frame after a start, and after a flush
    ends.add(1_999_998L);
    queue(1, 1_999_998);
    assertTrue(returned.isEmpty());
    tasks.invoke(stage::flush);
    queue(2, 1_960_000);
    tasks.invoke(stage::flush);
    ends.add(1_999_998L);
    queue(3, 1_999_998);
    assertTrue(returned.isEmpty());
  }

  @Test
  public void aSeekWaitingForItsPictureAndANewSurfaceGetTheFrame() throws Exception {
    queue(1, 1_960_000);
    receipt = (pts, present, done) -> {};
    ends.add(1_999_998L);
    queue(2, 1_999_998);
    assertTrue(returned.isEmpty());
    receipt = null;
    SurfaceTexture t = new SurfaceTexture(1);
    Surface other = new Surface(t);
    stage.setOutputSurfaceInfo(new SurfaceInfo(other, 16, 16));
    ends.add(2_781_000L);
    queue(3, 2_781_000);
    assertTrue(returned.isEmpty());
    other.release();
    t.release();
  }

  /** A picture that came while there was no surface is not on the next one: its end frame is drawn. */
  @Test
  public void aFrameWithoutASurfaceIsNoPictureForTheNextOne() throws Exception {
    queue(1, 1_960_000);
    stage.setOutputSurfaceInfo(null);
    queue(2, 1_980_000);
    stage.setOutputSurfaceInfo(new SurfaceInfo(surface, 16, 16));
    ends.add(1_999_998L);
    queue(3, 1_999_998);
    assertTrue(returned.isEmpty());
    // that frame is the surface's picture: the next end frame goes undrawn again
    ends.add(1_999_999L);
    queue(4, 1_999_999);
    assertEquals(Collections.singletonList(4), returned);
  }

  @Test
  public void aClipChangeWithoutFinalMatricesKeepsTheShader() throws Exception {
    shaderBuilt(stage);
    matrices(stage);
    assertFalse(flag(stage, "matrixTransformationsChanged"));
    // also while the old clip's last frame waits: that frame paid for the rebuild
    queue(1, 1_321_000);
    tasks.invoke(stage::signalEndOfCurrentInputStream);
    matrices(stage);
    assertFalse(flag(stage, "matrixTransformationsChanged"));
    release();
    assertEquals(1, oldDone);
    assertFalse(flag(stage, "matrixTransformationsChanged"));
  }

  @Test
  public void realChangesStillRebuildTheShader() throws Exception {
    GlMatrixTransformation own = (MatrixTransformation) ptsUs -> new Matrix();
    shaderBuilt(stage);
    matrices(stage, own);
    assertTrue(flag(stage, "matrixTransformationsChanged"));
    shaderBuilt(stage);
    matrices(stage, own);
    assertTrue("equal but not empty: as before", flag(stage, "matrixTransformationsChanged"));
    shaderBuilt(stage);
    matrices(stage);
    assertTrue("the old matrices are gone", flag(stage, "matrixTransformationsChanged"));
    matrices(stage);
    assertTrue("a change not yet drawn stays noted", flag(stage, "matrixTransformationsChanged"));
    // a new size has a flag of its own, and a clip change doesn't clear it
    shaderBuilt(stage);
    stage.setOutputSurfaceInfo(new SurfaceInfo(surface, 32, 16));
    matrices(stage);
    assertTrue(flag(stage, "outputSurfaceInfoChanged"));
  }

  @Test
  public void matricesThatWaitedRebuildTheShaderWhenTheyAreApplied() throws Exception {
    GlMatrixTransformation own = (MatrixTransformation) ptsUs -> new Matrix();
    queue(1, 1_960_000);
    tasks.invoke(stage::signalEndOfCurrentInputStream);
    shaderBuilt(stage);
    matrices(stage, own);
    assertFalse("the old frame keeps its shader", flag(stage, "matrixTransformationsChanged"));
    release();
    assertTrue(flag(stage, "matrixTransformationsChanged"));
  }

  @Test
  public void encodersAutomaticRenderingAndTexturesRebuildAsBefore() throws Exception {
    stage.setOutputSurfaceInfo(
        new SurfaceInfo(
            surface, 16, 16, /* orientationDegrees= */ 0, /* isEncoderInputSurface= */ true));
    FinalShaderProgramWrapper automatic = newStage(/* textureOutput= */ null, /* automatic= */ true);
    automatic.setOutputSurfaceInfo(new SurfaceInfo(surface, 16, 16));
    FinalShaderProgramWrapper textures =
        newStage((producer, output, ptsUs, sync) -> {}, /* automatic= */ false);
    for (FinalShaderProgramWrapper of : Arrays.asList(stage, automatic, textures)) {
      shaderBuilt(of);
      matrices(of);
      assertTrue(flag(of, "matrixTransformationsChanged"));
    }
  }

  @Test
  public void aRedrawDoesNotHandAnEndFramesTextureBackTwice() throws Exception {
    queue(1, 1_960_000);
    ends.add(1_999_998L);
    queue(2, 1_999_998);
    tasks.invoke(() -> stage.prepareToRedraw(1_960_000));
    assertEquals(Arrays.asList(2, 1), returned);
  }
}
