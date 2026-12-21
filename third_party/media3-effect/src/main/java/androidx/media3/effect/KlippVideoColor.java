package androidx.media3.effect;

/**
 * Display-light transforms for video, based on ITU-R BT.2446-1 Method A,
 * tables 2–4 (1000 cd/m² HDR, 100 cd/m² SDR). Shared by the input sampler,
 * film simulation and HLG output. The SDR interface is Rec.709 RGB code.
 */
public final class KlippVideoColor {
  private KlippVideoColor() {}

  public static final String VERSION = "-video2446a1";

  public static final String GLSL = """
      const highp vec3 videoLuma = vec3(0.2627, 0.6780, 0.0593);
      const highp mat3 videoTo2020 = mat3(
        0.627404, 0.069097, 0.016391,
        0.329283, 0.919540, 0.088013,
        0.043313, 0.011363, 0.895596);
      const highp mat3 videoTo709 = mat3(
        1.660491, -0.124550, -0.018151,
        -0.587641, 1.132900, -0.100579,
        -0.072850, -0.008350, 1.118730);

      // Linear BT.2020 display light, 1 = 1000 cd/m², to SDR video code.
      highp vec3 videoSdr(highp vec3 display) {
        highp vec3 rgb = pow(clamp(display, 0.0, 1.0), vec3(1.0 / 2.4));
        highp float y = dot(rgb, videoLuma);
        if (y <= 0.0) return vec3(0.0);
        highp float rh = 1.0 + 32.0 * pow(0.1, 1.0 / 2.4);
        highp float rs = 1.0 + 32.0 * pow(0.01, 1.0 / 2.4);
        highp float p = log(1.0 + (rh - 1.0) * y) / log(rh);
        highp float c = p <= 0.7399 ? 1.0770 * p :
            (p < 0.9909 ? (-1.1510 * p + 2.7811) * p - 0.6302 : 0.5 * p + 0.5);
        highp float l = (pow(rs, c) - 1.0) / (rs - 1.0);
        highp vec3 delta = (rgb - y) * (l / (1.1 * y));
        highp vec3 code = vec3(l - max(0.1 * delta.r / 1.4746, 0.0)) + delta;
        highp vec3 linear = videoTo709 * pow(clamp(code, 0.0, 1.0), vec3(2.4));
        return pow(clamp(linear, 0.0, 1.0), vec3(1.0 / 2.4));
      }

      // SDR video code to linear BT.2020 display light. Graphics use BT.2408 separately.
      highp vec3 videoHdr(highp vec3 sdr) {
        highp vec3 rgb = pow(videoTo2020 * pow(clamp(sdr, 0.0, 1.0), vec3(2.4)), vec3(1.0 / 2.4));
        highp float y = dot(rgb, videoLuma);
        if (y <= 0.0) return vec3(0.0);
        highp float v = 255.0 * y;
        highp float exponent = v <= 70.0
            ? (1.8712e-5 * v - 2.7334e-3) * v + 1.3141
            : (2.8305e-6 * v - 7.4622e-4) * v + 1.2528;
        highp float l = pow(v, exponent) / 1000.0;
        highp vec3 code = vec3(l) + (rgb - y) * (1.075 * l / y);
        return pow(clamp(code, 0.0, 1.0), vec3(2.4));
      }
      """;
}
