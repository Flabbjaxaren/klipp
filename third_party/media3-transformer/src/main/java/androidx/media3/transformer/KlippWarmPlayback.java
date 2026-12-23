package androidx.media3.transformer;

/** Klipp: read again at each cut, including on an existing player. */
final class KlippWarmPlayback {
  static volatile boolean enabled = true;

  private KlippWarmPlayback() {}
}
