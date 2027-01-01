package androidx.media3.exoplayer.mediacodec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.media3.exoplayer.CodecParameters;
import java.nio.ByteBuffer;
import org.junit.Test;

public class KlippWarmCodecTest {
  private final KlippCodecSlot slot = new KlippCodecSlot();
  private final Object first = new Object();
  private final Object second = new Object();

  @Test
  public void preparationBudgetAccountsForTimeSpentDraining() {
    assertEquals(110, KlippCodecSlot.deadline(0, 10));
    assertEquals(150, KlippCodecSlot.deadline(0, 80));
    assertEquals(170, KlippCodecSlot.deadline(0, 130));
    assertEquals(1170, KlippCodecSlot.deadline(1000, 1130));
  }

  @Test
  public void publicationBetweenTimeoutAndRetirementDoesNotLeakTheSlot() {
    assertTrue(slot.reserve(first));
    assertFalse(slot.holdsReady(first, 150, 150));
    assertEquals(KlippCodecSlot.State.EXPIRED, slot.poll(first, 150, 150, () -> {}));
    assertTrue(slot.publish(first));
    assertTrue(slot.cancel(first));
    assertFalse(slot.cancel(first));
    assertFalse(slot.reserve(second));
    slot.finish(first);
    assertTrue(slot.reserve(second));
  }

  @Test
  public void shortDrainKeepsTheSameDecoderAndWakesOutsideTheLock() {
    int[] wakes = {0};
    assertTrue(slot.reserve(first));
    Runnable listener = () -> {
      assertFalse(Thread.holdsLock(slot));
      wakes[0]++;
    };
    assertEquals(KlippCodecSlot.State.PREPARING, slot.poll(first, 100, 140, listener));
    assertTrue(slot.preparing(first, 139, 140));
    assertFalse(slot.reserve(second));
    assertTrue(slot.publish(first));
    assertTrue(slot.holdsReady(first, 141, 140));
    assertFalse(slot.preparing(first, 139, 140));
    assertEquals(1, wakes[0]);
    assertEquals(KlippCodecSlot.State.CLAIMED, slot.poll(first, 141, 140, listener));
    assertFalse(slot.cancel(first));
    assertEquals(1, wakes[0]);
  }

  @Test
  public void expiredPreparationRetiresOnWorkerBeforeAnotherReservation() {
    assertTrue(slot.reserve(first));
    Runnable unexpected = () -> { throw new AssertionError(); };
    assertEquals(KlippCodecSlot.State.PREPARING, slot.poll(first, 139, 140, unexpected));
    assertFalse(slot.preparing(first, 140, 140));
    assertEquals(KlippCodecSlot.State.EXPIRED, slot.poll(first, 140, 140, unexpected));
    assertTrue(slot.cancel(first));
    assertFalse(slot.reserve(second));
    assertFalse(slot.publish(first));
    slot.finish(first);
    assertTrue(slot.reserve(second));
  }

  @Test
  public void cancelledPreparationWakesOnceAndCannotClaimTheReplacement() {
    int[] wakes = {0};
    assertTrue(slot.reserve(first));
    assertEquals(KlippCodecSlot.State.PREPARING, slot.poll(first, 1, 40, () -> wakes[0]++));
    assertTrue(slot.cancel(first));
    assertFalse(slot.cancel(first));
    assertFalse(slot.publish(first));
    assertEquals(1, wakes[0]);
    slot.finish(first);
    assertTrue(slot.reserve(second));
    assertTrue(slot.publish(second));
    assertEquals(KlippCodecSlot.State.GONE, slot.poll(first, 2, 40, () -> {}));
    assertEquals(KlippCodecSlot.State.CLAIMED, slot.poll(second, 2, 40, () -> wakes[0]++));
    assertEquals(1, wakes[0]);
  }

  @Test
  public void pauseAfterSuccessfulAttachDoesNotExpireResult() {
    KlippCodecSwitch task = new KlippCodecSwitch(10);
    assertTrue(task.ready(100));
    assertTrue(task.pending());
    task.complete(110, null);
    assertTrue(task.ready(10000));
    assertFalse(task.pending());
    assertFalse(task.canContinue(111));
    assertNull(task.failure());
  }

  @Test
  public void timeoutStopsAttachButCannotFreeSurfaceUntilNativeCallReturns() {
    KlippCodecSwitch task = new KlippCodecSwitch(10);
    long deadline = 10 + KlippCodecSwitch.TIMEOUT_MS;
    assertTrue(task.canContinue(deadline - 1));
    assertFalse(task.canContinue(deadline));
    assertFalse(task.ready(deadline));
    assertTrue(task.pending());
    task.complete(deadline + 1, null);
    assertFalse(task.pending());
    assertEquals("timeout", task.failure());
  }

  @Test(timeout = 3000)
  public void seekFencesWorkerEvenIfInterrupted() throws Exception {
    KlippCodecSwitch task = new KlippCodecSwitch(0);
    Thread playback = new Thread(task::cancelAndWait);
    playback.setDaemon(true);
    playback.start();
    try {
      while (task.canContinue(1)) {
        Thread.sleep(1);
      }
      playback.interrupt();
      assertTrue(playback.isAlive());
      assertTrue(task.pending());
    } finally {
      task.complete(2, null);
    }
    playback.join();
    assertTrue(playback.isInterrupted());
    assertEquals("cancelled", task.failure());
  }

  @Test
  public void failureStaysWithItsTransfer() {
    for (String stage : new String[] {"callback", "detach", "attach"}) {
      KlippCodecSwitch task = new KlippCodecSwitch(0);
      task.complete(1, stage);
      task.cancelAndWait();
      assertEquals(stage, task.failure());
      assertFalse(task.canContinue(2));
    }
  }

  @Test
  public void seekDuringStartKeepsSlotUntilWorkerHasReleased() {
    assertTrue(slot.reserve(first));
    assertFalse(slot.reserve(second));
    assertTrue(slot.cancel(first));
    assertFalse(slot.publish(first));
    assertFalse(slot.reserve(second));
    slot.finish(first);
    assertTrue(slot.reserve(second));
    assertFalse(slot.cancel(first));
    slot.finish(first);
    assertTrue(slot.publish(second));
    assertEquals(KlippCodecSlot.State.CLAIMED, slot.poll(second, 0, 40, () -> {}));
  }

  @Test
  public void lateAtEndOfDrainCannotBeTakenEvenIfReadyJustBeforeCancel() {
    assertTrue(slot.reserve(first));
    assertEquals(KlippCodecSlot.State.PREPARING, slot.poll(first, 0, 40, () -> {}));
    assertTrue(slot.publish(first));
    assertTrue(slot.cancel(first));
    assertEquals(KlippCodecSlot.State.GONE, slot.poll(first, 0, 40, () -> {}));
    assertFalse(slot.cancel(first));
    assertFalse(slot.reserve(second));
    slot.finish(first);
    assertTrue(slot.reserve(second));
  }

  @Test
  public void timeoutCannotReleaseHandedOverCodecOrStartAnotherDuringRetirement() {
    assertTrue(slot.reserve(first));
    assertTrue(slot.publish(first));
    assertEquals(KlippCodecSlot.State.CLAIMED, slot.poll(first, 0, 40, () -> {}));
    assertEquals(KlippCodecSlot.State.GONE, slot.poll(first, 0, 40, () -> {}));
    assertFalse(slot.cancel(first));
    assertFalse(slot.reserve(second));
    slot.finish(first);
    assertTrue(slot.reserve(second));
  }

  @Test
  public void exactDecoderAndTypedParametersIncludingCsd() {
    byte[] csd = {1, 2};
    CodecParameters params = new CodecParameters.Builder()
        .setInteger("rotation-degrees", 90)
        .setInteger("max-input-size", 65536)
        .setInteger("color-transfer", 6)
        .setInteger("color-transfer-request", 3)
        .setFloat("operating-rate", 60f)
        .setByteBuffer("csd-0", ByteBuffer.wrap(csd))
        .build();
    KlippWarmCodec.Key key = new KlippWarmCodec.Key("a", "video/avc", params);
    csd[1] = 3;
    assertTrue(key.matches("a", "video/avc", params.buildUpon()
        .setByteBuffer("csd-0", ByteBuffer.wrap(new byte[] {1, 2})).build()));
    assertFalse(key.matches("b", "video/avc", params));
    assertFalse(key.matches("a", "video/hevc", params));
    assertFalse(key.matches("a", "video/avc", params.buildUpon()
        .setByteBuffer("csd-0", ByteBuffer.wrap(csd)).build()));
    for (String field : params.keySet()) {
      assertFalse(key.matches("a", "video/avc", params.buildUpon().remove(field).build()));
    }
    assertFalse(key.matches("a", "video/avc", params.buildUpon().setInteger("operating-rate", 60).build()));
    assertFalse(key.matches("a", "video/avc", params.buildUpon().setInteger("rotation-degrees", 0).build()));
  }
}
