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
package androidx.media3.transformer;

import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Klipp: the HDR transfer an export that keeps HDR writes, chosen by the app per output file.
 *
 * <p>Media3 takes the output's colour from whichever sequence's first input format reaches the sample exporter first –
 * with several layers, the upper layer's first clip (measured: PQ under HLG gave an HLG file, HLG under PQ a PQ file).
 * The app decides the transfer before the export (titles at its SDR white, the black for empty stretches, whether Dolby
 * Vision 8.4 can be made), so it names it here for the file it writes, and {@code TransformerInternal} uses it in place
 * of the first input's transfer – only for HDR · keep and when that input is HDR. Every input is still converted from
 * its own transfer (the OOTF between PQ and HLG, see the effect module's {@code uKlippOotf}).
 */
@UnstableApi
public final class KlippHdrOutput {
  private static final ConcurrentHashMap<String, Integer> transfers = new ConcurrentHashMap<>();

  private KlippHdrOutput() {}

  /** The file at {@code path} is written with {@code transfer} (C.COLOR_TRANSFER_ST2084 or C.COLOR_TRANSFER_HLG). */
  public static void set(String path, int transfer) {
    transfers.put(path, transfer);
  }

  /** The export of {@code path} has ended. */
  public static void clear(String path) {
    transfers.remove(path);
  }

  /** The transfer named for {@code path}, or null. */
  @Nullable
  static Integer transferFor(@Nullable String path) {
    return path == null ? null : transfers.get(path);
  }
}
