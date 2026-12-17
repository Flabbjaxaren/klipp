/*
 * Klipp's AC-3 / E-AC-3 decoder (engine/Ac3Decoder.kt): FFmpeg's decoders, used instead of the phone's. The phone's
 * decoder levels the sound for its speaker – quiet passages raised by up to 22 dB, loud ones limited at full scale,
 * its gain depending on the level and on the stream's dialogue level – and with two channels asked for it folds and
 * spatializes a 5.1 itself. None of that can be undone afterwards, so an edit of such a file sounded neither like the
 * file nor like itself (a tone 20 dB below full scale came out clipped). Here the samples come out as they were coded:
 * every channel, no dynamic range compression (drc_scale 0), the dialogue level not applied.
 *
 * Pure C on FFmpeg's libavcodec, shared by the JNI side (klipp_prores.c) and the computer's check (ac3_check.c).
 */
#ifndef KLIPP_AC3_CORE_H
#define KLIPP_AC3_CORE_H

#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/dict.h>
#include <libavutil/frame.h>

typedef struct {
    AVCodecContext *ctx;
    AVPacket *pkt;
    AVFrame *frame;
    uint8_t *in;     /* the packet's bytes and FFmpeg's zeroed padding */
    int in_cap;
    int rate, channels;
    uint64_t mask;   /* FFmpeg's (= WAVE's) channel mask, 0 when the order isn't a native one */
} Ka;

static void ka_close(Ka *a) {
    if (!a) return;
    av_frame_free(&a->frame);
    av_packet_free(&a->pkt);
    avcodec_free_context(&a->ctx);
    free(a->in);
    free(a);
}

/* eac3: E-AC-3 (FFmpeg's eac3 decoder, which reads AC-3 frames too), else AC-3. NULL when it can't be opened. */
static Ka *ka_open(int eac3) {
    const AVCodec *codec = avcodec_find_decoder(eac3 ? AV_CODEC_ID_EAC3 : AV_CODEC_ID_AC3);
    if (!codec) return NULL;
    Ka *a = calloc(1, sizeof(Ka));
    if (!a) return NULL;
    a->ctx = avcodec_alloc_context3(codec);
    a->pkt = av_packet_alloc();
    a->frame = av_frame_alloc();
    if (!a->ctx || !a->pkt || !a->frame) { ka_close(a); return NULL; }
    AVDictionary *o = NULL;
    /* the coded samples: no dynamic range compression from the stream's gain words */
    av_dict_set(&o, "drc_scale", "0", 0);
    int r = avcodec_open2(a->ctx, codec, &o);
    av_dict_free(&o);
    if (r < 0) { ka_close(a); return NULL; }
    return a;
}

/* Appends the decoder's waiting frames to out (interleaved float, cap floats); the frames added, or -1 when out is full. */
static int ka_drain(Ka *a, float *out, int cap, int at) {
    int frames = 0;
    while (avcodec_receive_frame(a->ctx, a->frame) == 0) {
        AVFrame *f = a->frame;
        int ch = f->ch_layout.nb_channels;
        if (ch <= 0 || f->nb_samples <= 0) { av_frame_unref(f); continue; }
        /* a new layout or rate mid-stream (a changed programme): the samples follow it, the caller sees it in ka_*() */
        a->rate = f->sample_rate;
        a->channels = ch;
        a->mask = f->ch_layout.order == AV_CHANNEL_ORDER_NATIVE ? f->ch_layout.u.mask : 0;
        int n = f->nb_samples;
        if ((at + frames + n) * ch > cap) { av_frame_unref(f); return -1; }
        float *dst = out + (size_t)(at + frames) * ch;
        if (f->format == AV_SAMPLE_FMT_FLTP) {
            for (int c = 0; c < ch; c++) {
                const float *src = (const float *)f->extended_data[c];
                for (int i = 0; i < n; i++) dst[(size_t)i * ch + c] = src[i];
            }
        } else if (f->format == AV_SAMPLE_FMT_FLT) {
            memcpy(dst, f->data[0], (size_t)n * ch * sizeof(float));
        } else if (f->format == AV_SAMPLE_FMT_S16P) {
            for (int c = 0; c < ch; c++) {
                const int16_t *src = (const int16_t *)f->extended_data[c];
                for (int i = 0; i < n; i++) dst[(size_t)i * ch + c] = src[i] / 32768.0f;
            }
        } else { av_frame_unref(f); continue; }
        frames += n;
        av_frame_unref(f);
    }
    return frames;
}

/*
 * Decodes one packet of size bytes (one or more whole frames, as the container stores them; size 0: the end – what is
 * held back comes out) into out: interleaved float, at most cap floats. Returns the sample frames written, -1 when out
 * was too small, -2 for an error of the decoder (a damaged frame is skipped by FFmpeg and gives 0 frames instead).
 */
static int ka_decode(Ka *a, const uint8_t *data, int size, float *out, int cap) {
    int frames = 0;
    if (size > 0) {
        int need = size + AV_INPUT_BUFFER_PADDING_SIZE;
        if (need > a->in_cap) {
            uint8_t *b = realloc(a->in, need);
            if (!b) return -2;
            a->in = b; a->in_cap = need;
        }
        memcpy(a->in, data, size);
        memset(a->in + size, 0, AV_INPUT_BUFFER_PADDING_SIZE);
        av_packet_unref(a->pkt);
        a->pkt->data = a->in;
        a->pkt->size = size;
        int r = avcodec_send_packet(a->ctx, a->pkt);
        a->pkt->data = NULL; a->pkt->size = 0;
        if (r == AVERROR(EAGAIN)) {
            /* (never with these decoders: one packet in, its frames out) */
            int got = ka_drain(a, out, cap, 0);
            if (got < 0) return -1;
            frames += got;
            r = avcodec_send_packet(a->ctx, a->pkt);
        }
        /* a damaged frame: FFmpeg says so and skips it – the stream goes on */
        if (r < 0 && r != AVERROR_INVALIDDATA && r != AVERROR(EAGAIN)) return -2;
    } else {
        if (avcodec_send_packet(a->ctx, NULL) < 0) return frames;
    }
    int got = ka_drain(a, out, cap, frames);
    if (got < 0) return -1;
    return frames + got;
}

/* After the start of a new place (a seek): nothing from before it comes out. */
static void ka_flush(Ka *a) { avcodec_flush_buffers(a->ctx); }

#endif
