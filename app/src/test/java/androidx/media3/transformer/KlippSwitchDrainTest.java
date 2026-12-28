package androidx.media3.transformer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public final class KlippSwitchDrainTest {
  private long nowMs;
  private final ArrayDeque<long[]> dueAt = new ArrayDeque<>();
  private final ArrayDeque<Runnable> queued = new ArrayDeque<>();
  private final List<String> switches = new ArrayList<>();
  private int pending;
  private boolean stopped;
  private int posts;

  private void start() {
    KlippSwitchDrain.start(
        () -> pending,
        () -> stopped,
        () -> nowMs,
        (check, delayMs) -> {
          posts++;
          dueAt.add(new long[] {nowMs + delayMs});
          queued.add(check);
        },
        (left, stalled) -> switches.add(left + (stalled ? " stalled" : " drained") + " @" + nowMs));
  }

  /** Runs the next posted check at its time; false when none is left. */
  private boolean step() {
    Runnable check = queued.poll();
    if (check == null) {
      return false;
    }
    nowMs = dueAt.poll()[0];
    check.run();
    return true;
  }

  private void runUntil(long ms) {
    while (!queued.isEmpty() && dueAt.peek()[0] <= ms) {
      step();
    }
  }

  @Test
  public void nothingLeftSwitchesAtOnceWithoutPosting() {
    pending = 0;
    start();
    assertEquals(List.of("0 drained @0"), switches);
    assertEquals(0, posts);
  }

  @Test
  public void waitsUntilEveryRegisteredFrameIsTakenThenSwitchesAtOnce() {
    pending = 3;
    start();
    runUntil(40);
    assertTrue(switches.isEmpty());
    pending = 1;
    runUntil(80);
    assertTrue(switches.isEmpty());
    pending = 0;
    step();
    assertEquals(List.of("0 drained @" + (80 + KlippSwitchDrain.POLL_MS)), switches);
    assertFalse(step());
  }

  @Test
  public void aFrameThatNeverComesGivesUpAfterTheStallLimitAndStillSwitches() {
    pending = 2;
    start();
    runUntil(KlippSwitchDrain.STALL_MS - 1);
    assertTrue(switches.isEmpty());
    runUntil(KlippSwitchDrain.STALL_MS + KlippSwitchDrain.POLL_MS);
    assertEquals(1, switches.size());
    assertTrue(switches.get(0), switches.get(0).startsWith("2 stalled"));
    assertFalse(step());
  }

  @Test
  public void eachTakenFrameRestartsTheStallLimitSoASlowGraphIsNotCutShort() {
    pending = 2;
    start();
    runUntil(KlippSwitchDrain.STALL_MS - 100);
    pending = 1;
    runUntil(2 * KlippSwitchDrain.STALL_MS - 200);
    assertTrue(switches.isEmpty());
    runUntil(3 * KlippSwitchDrain.STALL_MS);
    assertEquals(1, switches.size());
    assertTrue(switches.get(0).startsWith("1 stalled"));
  }

  @Test
  public void cancelOrReleaseWhileWaitingStopsWithoutSwitchingOrPostingMore() {
    pending = 4;
    start();
    runUntil(20);
    stopped = true;
    int postsBefore = posts;
    step();
    assertEquals(postsBefore, posts);
    assertFalse(step());
    assertTrue(switches.isEmpty());
  }

  @Test
  public void stoppedBeforeTheFirstCheckDoesNothing() {
    pending = 0;
    stopped = true;
    start();
    assertTrue(switches.isEmpty());
    assertEquals(0, posts);
  }

  @Test
  public void aCountThatCannotBeReadSwitchesAtOnceAsBefore() {
    KlippSwitchDrain.start(
        () -> {
          throw new IllegalStateException("graph released");
        },
        () -> false,
        () -> nowMs,
        (check, delayMs) -> posts++,
        (left, stalled) -> switches.add(left + " " + stalled));
    assertEquals(List.of("0 false"), switches);
    assertEquals(0, posts);
  }

  @Test
  public void neverHangsWhenTheCountOnlyGoesDown() {
    pending = 8;
    start();
    // Worst case: every frame takes just under the stall limit.
    while (step()) {
      if (nowMs % (KlippSwitchDrain.STALL_MS - 10) < KlippSwitchDrain.POLL_MS && pending > 0) {
        pending--;
      }
    }
    assertEquals(1, switches.size());
    assertTrue(nowMs <= 9 * KlippSwitchDrain.STALL_MS);
  }
}
