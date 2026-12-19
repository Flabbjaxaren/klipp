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
 * Klipp: item and frame times as Media3 forms them, for the test builds' trace (see KLIPP.md).
 */
package androidx.media3.transformer;

import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;

/**
 * Klipp (test builds, 525): the times Media3 forms for each item and frame, read where it forms them – the preview
 * renderer's stream offsets and buffer times, the export's decoder times and item offsets – for measuring an item's start
 * against the timeline's. Only read: nothing decides by it. Off ({@link #sink} null) unless the app's trace is on.
 */
@UnstableApi
public final class KlippTimeTrace {
  /** Where the lines go. */
  public interface Sink {
    void log(String line);
  }

  @Nullable public static volatile Sink sink;

  private KlippTimeTrace() {}

  static boolean on() {
    return sink != null;
  }

  static void log(String line) {
    @Nullable Sink s = sink;
    if (s != null) {
      s.log(line);
    }
  }
}
