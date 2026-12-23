package androidx.media3.transformer;

import static org.junit.Assert.assertEquals;

import androidx.media3.common.C;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.exoplayer.FormatHolder;
import androidx.media3.exoplayer.source.ClippingMediaPeriod;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.trackselection.FixedTrackSelection;
import androidx.media3.exoplayer.upstream.DefaultAllocator;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class KlippSilenceMediaSourceTest {
  private static final long START_US = 299_000;
  private static final long END_US = START_US + 2_500_000;

  @Test
  public void clippedSilenceDoesNotAccumulateExtraPcm() {
    // Previously only the outer ClippingMediaPeriod knew the cut.
    int oldExcess = readFrames(C.TIME_END_OF_SOURCE, START_US) - 120_000;
    assertEquals(832, oldExcess);
    assertEquals(24_128, 29 * oldExcess); // Just over one 500 ms mixer buffer.
    assertEquals(120_000, readFrames(END_US, START_US));
    assertEquals(48_000, readFrames(END_US, END_US - 1_000_000));
    assertEquals(0, readFrames(END_US, END_US));
  }

  private static int readFrames(long pcmEndUs, long positionUs) {
    KlippSilenceMediaSource source = new KlippSilenceMediaSource(300_000_000L, 48_000, pcmEndUs);
    ClippingMediaPeriod period =
        new ClippingMediaPeriod(
            source.createPeriod(
                new MediaSource.MediaPeriodId(new Object()), new DefaultAllocator(true, 65536), positionUs),
            false, START_US, END_US);
    SampleStream[] streams = new SampleStream[1];
    period.selectTracks(
        new ExoTrackSelection[] {new FixedTrackSelection(period.getTrackGroups().get(0), 0)},
        new boolean[1], streams, new boolean[1], positionUs);
    FormatHolder format = new FormatHolder();
    DecoderInputBuffer buffer = new DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL);
    assertEquals(C.RESULT_FORMAT_READ, streams[0].readData(format, buffer, 0));
    int frames = 0;
    while (true) {
      buffer.clear();
      assertEquals(C.RESULT_BUFFER_READ, streams[0].readData(format, buffer, 0));
      if (buffer.isEndOfStream()) {
        return frames;
      }
      frames += buffer.data.position() / 4; // Stereo PCM16
    }
  }
}
