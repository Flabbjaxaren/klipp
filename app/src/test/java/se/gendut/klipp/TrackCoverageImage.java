// (in android.media: a decoded picture's constructor is open to its own package only)
package android.media;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import java.nio.ByteBuffer;

/** A decoded frame of the synthetic film (se.gendut.klipp.TrackCoverageShadows): a luma plane, no colour. */
public final class TrackCoverageImage extends Image {
  private final int width;
  private final int height;
  private final Plane[] planes;
  private final Runnable closed;

  /** {@code luma}: positioned at the first pixel. */
  public TrackCoverageImage(int width, int height, ByteBuffer luma, int rowStride, Runnable closed) {
    this.width = width;
    this.height = height;
    this.planes = new Plane[] {new Luma(luma, rowStride)};
    this.closed = closed;
  }

  @Override public int getFormat() { return ImageFormat.YUV_420_888; }
  @Override public int getWidth() { return width; }
  @Override public int getHeight() { return height; }
  @Override public long getTimestamp() { return 0; }
  @Override public Rect getCropRect() { return new Rect(0, 0, width, height); }
  @Override public Plane[] getPlanes() { return planes; }
  @Override public void close() { closed.run(); }

  private static final class Luma extends Plane {
    private final ByteBuffer buffer;
    private final int rowStride;

    Luma(ByteBuffer buffer, int rowStride) {
      this.buffer = buffer;
      this.rowStride = rowStride;
    }

    @Override public int getRowStride() { return rowStride; }
    @Override public int getPixelStride() { return 1; }
    @Override public ByteBuffer getBuffer() { return buffer; }
  }
}
