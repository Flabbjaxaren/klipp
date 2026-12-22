#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include "lame.h"

#define JNI(name) JNIEXPORT JNICALL Java_se_gendut_klipp_engine_Lame_##name
#define ENCODER ((lame_t)(intptr_t)handle)

jlong JNI(initEncoder)(JNIEnv *env, jobject self, jint rate, jint channels, jint kbps) {
    if (channels != 1 && channels != 2) return 0;
    lame_t g = lame_init();
    if (!g) return 0;
    lame_set_write_id3tag_automatic(g, 0);
    if (lame_set_num_channels(g, channels) ||
        lame_set_in_samplerate(g, rate) || lame_set_out_samplerate(g, rate) ||
        lame_set_mode(g, channels == 1 ? MONO : JOINT_STEREO) ||
        lame_set_VBR(g, vbr_off) || lame_set_brate(g, kbps) ||
        lame_set_quality(g, 2) || lame_set_bWriteVbrTag(g, 1) ||
        lame_init_params(g) < 0 || !lame_get_bWriteVbrTag(g) ||
        lame_get_brate(g) != kbps || lame_get_out_samplerate(g) != rate) {
        lame_close(g);
        return 0;
    }
    return (jlong)(intptr_t)g;
}

// No VM arrays pinned while the encoder runs. Both buffers are bounded by Kotlin's block size.
static jint deliver(JNIEnv *env, jbyteArray out, unsigned char *buf, int n) {
    if (n > 16384 || n > (*env)->GetArrayLength(env, out)) return -1;
    if (n > 0) (*env)->SetByteArrayRegion(env, out, 0, n, (jbyte *)buf);
    return n;
}

jint JNI(encode)(JNIEnv *env, jobject self, jlong handle, jfloatArray pcm, jint frames, jbyteArray out) {
    float samples[8192];
    unsigned char buf[16384];
    int ch = lame_get_num_channels(ENCODER);
    if (frames < 1 || frames > 4096 || frames * ch > (*env)->GetArrayLength(env, pcm)) return -1;
    (*env)->GetFloatArrayRegion(env, pcm, 0, frames * ch, samples);
    if ((*env)->ExceptionCheck(env)) return -1;
    int n = ch == 1
        ? lame_encode_buffer_ieee_float(ENCODER, samples, samples, frames, buf, sizeof buf)
        : lame_encode_buffer_interleaved_ieee_float(ENCODER, samples, frames, buf, sizeof buf);
    return deliver(env, out, buf, n);
}

jint JNI(flush)(JNIEnv *env, jobject self, jlong handle, jbyteArray out) {
    unsigned char buf[16384];
    int n = lame_encode_flush(ENCODER, buf, sizeof buf);
    return deliver(env, out, buf, n);
}

jint JNI(info)(JNIEnv *env, jobject self, jlong handle, jbyteArray out) {
    unsigned char buf[16384];
    size_t n = lame_get_lametag_frame(ENCODER, buf, sizeof buf);
    return n > sizeof buf ? -1 : deliver(env, out, buf, (int)n);
}

void JNI(release)(JNIEnv *env, jobject self, jlong handle) {
    lame_close(ENCODER);
}
