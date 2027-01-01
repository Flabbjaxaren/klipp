package androidx.media3.exoplayer.video;

/**
 * Klipp: a {@link VideoSink.Listener} that also wants to know when a stream's effects are in place, so the sink takes
 * its frames. No frame is announced by it: the renderer only tries again at once instead of at its next turn.
 */
/* package */ interface KlippInputReadyListener extends VideoSink.Listener {

  /** Called when the input stream registered last has been configured. May be called more often than needed. */
  void klippOnInputReady();
}
