package androidx.media3.effect;

import android.content.Context;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Effect;
import androidx.media3.common.VideoFrameProcessingException;
import androidx.media3.common.util.UnstableApi;
import java.util.List;

/**
 * Klipp: a marker in a clip's effects in an export that writes HLG from an SDR chain (the chain's output is SDR, the
 * encoder is told BT.2020 / HLG). Where the clip's input is HDR (HLG or PQ, not tone mapped by the decoder), it is
 * sampled straight to HLG BT.2020 code values ({@link InputSwitcher}) instead of being tone mapped to SDR and then
 * widened back with BT.2408 – which left HDR clips about as dark and flat as their SDR versions. The marker itself
 * is no shader: {@link DefaultVideoFrameProcessor} puts {@link #hlgSignal} in its place for HDR input and {@link
 * #sdrToHlg} for SDR input (the BT.2408 conversion the clip had before); either may be absent (nothing in its place).
 */
@UnstableApi
public final class KlippHlgPass implements GlEffect {
  /** The conversion an SDR input gets in the marker's place (null: none). */
  @androidx.annotation.Nullable public final Effect sdrToHlg;

  /** What a marked HDR input – the HLG signal – gets in the marker's place (null: none). */
  @androidx.annotation.Nullable public final Effect hlgSignal;

  public KlippHlgPass(Effect sdrToHlg) {
    this(sdrToHlg, null);
  }

  public KlippHlgPass(
      @androidx.annotation.Nullable Effect sdrToHlg, @androidx.annotation.Nullable Effect hlgSignal) {
    this.sdrToHlg = sdrToHlg;
    this.hlgSignal = hlgSignal;
  }

  @Override
  public GlShaderProgram toGlShaderProgram(Context context, boolean useHdr)
      throws VideoFrameProcessingException {
    throw new VideoFrameProcessingException("KlippHlgPass is resolved before the chain is built");
  }

  /**
   * An effect that works on the picture's colors and needs to know that a marked HDR input reaches it as the HLG
   * signal (not SDR): {@link DefaultVideoFrameProcessor} puts {@link #forHlgSignal} in its place then.
   */
  public interface Aware extends Effect {
    Effect forHlgSignal();
  }

  /** The HLG signal the sampling writes for a marked HDR input. */
  static final ColorInfo HLG_OUT =
      new ColorInfo.Builder()
          .setColorSpace(C.COLOR_SPACE_BT2020)
          .setColorRange(C.COLOR_RANGE_LIMITED)
          .setColorTransfer(C.COLOR_TRANSFER_HLG)
          .build();

  static boolean marked(List<Effect> effects) {
    for (Effect e : effects) if (e instanceof KlippHlgPass) return true;
    return false;
  }

  /** Whether a marked input of [inputColorInfo] is sampled to HLG (HDR in, SDR chain). */
  static boolean applies(
      boolean marked, @androidx.annotation.Nullable ColorInfo inputColorInfo, ColorInfo outputColorInfo) {
    return marked
        && ColorInfo.isTransferHdr(inputColorInfo)
        && !ColorInfo.isTransferHdr(outputColorInfo);
  }
}
