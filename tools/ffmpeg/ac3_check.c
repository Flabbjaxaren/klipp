/*
 * The computer's check of ac3_core.h (tools/ffmpeg/build.sh --host builds it as build/ac3_check):
 *
 *   ac3_check ac3|eac3 PACKETS OUT.f32
 *
 * PACKETS: the stream as a container hands it over – per packet a 32-bit little-endian size and that many bytes (one or
 * more whole frames). Decodes them as Klipp does on the phone and writes the samples as interleaved 32-bit float to
 * OUT.f32; prints "rate channels mask frames". Compared with FFmpeg's own decoding (drc_scale 0) by the caller.
 */
#include <stdio.h>

#include "ac3_core.h"

int main(int argc, char **argv) {
    if (argc != 4) { fprintf(stderr, "usage: ac3_check ac3|eac3 PACKETS OUT.f32\n"); return 2; }
    Ka *a = ka_open(strcmp(argv[1], "eac3") == 0);
    if (!a) { fprintf(stderr, "decoder not available\n"); return 1; }
    FILE *in = fopen(argv[2], "rb"), *out = fopen(argv[3], "wb");
    if (!in || !out) { fprintf(stderr, "can't open files\n"); return 1; }
    const int cap = 1 << 20;
    float *buf = malloc(sizeof(float) * cap);
    uint8_t *pkt = malloc(1 << 20);
    long total = 0;
    for (;;) {
        uint8_t h[4];
        int size = 0;
        if (fread(h, 1, 4, in) == 4) {
            size = h[0] | h[1] << 8 | h[2] << 16 | h[3] << 24;
            if (size <= 0 || size > (1 << 20) || fread(pkt, 1, size, in) != (size_t)size) { fprintf(stderr, "bad packet\n"); return 1; }
        }
        int n = ka_decode(a, pkt, size, buf, cap);
        if (n < 0) { fprintf(stderr, "decode error %d\n", n); return 1; }
        fwrite(buf, sizeof(float) * a->channels, n, out);
        total += n;
        if (size == 0) break;
    }
    printf("%d %d 0x%llx %ld\n", a->rate, a->channels, (unsigned long long)a->mask, total);
    fclose(out); fclose(in);
    ka_close(a);
    free(buf); free(pkt);
    return 0;
}
