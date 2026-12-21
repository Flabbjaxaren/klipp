// SPDX-License-Identifier: Apache-2.0
package androidx.media3.transformer;

/** Timing of the Android C2 AAC-LC encoder, in PCM sample frames per channel. */
final class KlippAac {
  static final int BLOCK = 1024;
  // Measured PCM impulse to decoded AAC impulse, including the decoder's filter bank.
  static final int DELAY = 2 * BLOCK;

  static long inputTarget(long frames) {
    return frames == 0 ? 0 : ((frames + BLOCK - 1) / BLOCK) * BLOCK + DELAY;
  }

  private KlippAac() {}
}
