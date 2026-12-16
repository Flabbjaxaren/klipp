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
 * Klipp: an overlay of ordinary SDR pictures (titles, captions) on HDR video.
 *
 * On HDR, Media3 takes every BitmapOverlay that isn't a TextOverlay for an Ultra HDR picture and requires a gain map –
 * a title has none, and the export stopped at once (IllegalArgumentException). An overlay that implements this is drawn
 * as a TextOverlay is: its sRGB colours made linear, then multiplied by sdrToHdrMatrix().
 */
package androidx.media3.effect;

import androidx.media3.common.util.UnstableApi;

/** A {@link BitmapOverlay} of SDR pictures, drawn on HDR video with its own matrix (see the file's comment). */
@UnstableApi
public interface KlippSdrOverlay {
  /**
   * Column-major 4×4 matrix from linear BT.709 (1 = SDR white) to the chain's linear BT.2020 light, the white at the HDR
   * signal's reference white; alpha unchanged.
   */
  float[] sdrToHdrMatrix();
}
