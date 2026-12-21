package androidx.media3.transformer;

import static org.junit.Assert.*;
import org.junit.Test;

public class KlippAacTest {
  @Test public void delayedTailFitsAndNoWholeSilentPacketRemains() {
    assertEquals(0, KlippAac.inputTarget(0));
    for (long n : new long[] {1, 1023, 1024, 1025, 176400, 192000, 48000L * 3600 * 24}) {
      long target = KlippAac.inputTarget(n);
      assertEquals(0, target % 1024);
      assertTrue(target - 2048 >= n);
      assertTrue(target - 2048 < n + 1024);
    }
  }
}
