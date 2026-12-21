/*
 * Copyright 2026 The Klipp contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * Klipp: each played frame's item and time, for the app's test-build prototype (see KLIPP.md).
 */
package androidx.media3.transformer;

import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;

/**
 * Klipp (test builds, 526): the playback renderer reports each frame it hands on – the item it belongs to (the item's
 * {@link KlippPreroll} object, which the app made for that item), its period in the composition's timeline and the
 * period's position in the window, and the frame's composition time – and each of its seeks, flushes and ends. Only
 * reported: Media3 decides nothing by it. Off ({@link #sink} null) unless the app's prototype is on.
 */
@UnstableApi
public final class KlippFrameTimes {
  /** Where the reports go. */
  public interface Sink {
    /** A frame handed on: {@code itemKey} is the item's KlippPreroll object, or null when it has none. */
    void onFrame(
        @Nullable Object itemKey,
        int renderer,
        long epoch,
        long graphGeneration,
        int period,
        long positionInWindowUs,
        long compositionTimeUs);

    /** Renderer reset or disable. This need not flush the graph. */
    void onReset(int renderer);
  }

  @Nullable public static volatile Sink sink;

  private KlippFrameTimes() {}
}
