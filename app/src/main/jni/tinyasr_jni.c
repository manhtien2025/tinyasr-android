// JNI bridge between the Android app (com.manhtien.tinyasr.Native) and the tinyasr C API.
// Runs entirely on the phone: models are loaded from files extracted from APK assets.

#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "tinyasr.h"

static double mono_clock(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec / 1e9;
}

// Pin the calling thread to the SoC's big cores (per tinyasr.h Android notes).
static int pin_to_big_cores(void) {
    int cap[CPU_SETSIZE], n = 0, max = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[96];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) if (max > 0 && cap[i] * 10 >= max * 9) { CPU_SET(i, &set); big++; }
    if (big > 0) sched_setaffinity(0, sizeof set, &set);
    return big;
}

static jbyteArray to_jbytes(JNIEnv *env, const char *s) {
    if (s == NULL) return NULL;
    jsize len = (jsize)strlen(s);
    jbyteArray out = (*env)->NewByteArray(env, len);
    if (out == NULL) return NULL;
    (*env)->SetByteArrayRegion(env, out, 0, len, (const jbyte *)s);
    return out;
}

static const char *jstr(JNIEnv *env, jstring s) {
    if (s == NULL) return NULL;
    return (*env)->GetStringUTFChars(env, s, NULL);
}

static void release_jstr(JNIEnv *env, jstring s, const char *p) {
    if (s != NULL && p != NULL) (*env)->ReleaseStringUTFChars(env, s, p);
}

static void throw_err(JNIEnv *env, const char *msg) {
    jclass ex = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (ex != NULL) (*env)->ThrowNew(env, ex, msg ? msg : "tinyasr error");
}

JNIEXPORT jint JNICALL Java_com_manhtien_tinyasr_Native_version(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jint)tinyasr_version();
}

// (asrPath, vadPath, paraPath) -> model handle (0 on failure, exception carries the reason)
JNIEXPORT jlong JNICALL Java_com_manhtien_tinyasr_Native_load(JNIEnv *env, jclass cls,
        jstring asrPath, jstring vadPath, jstring paraPath) {
    (void)cls;
    const char *asr = jstr(env, asrPath);
    const char *vad = jstr(env, vadPath);
    const char *para = jstr(env, paraPath);
    char err[512];
    err[0] = 0;

    int big = pin_to_big_cores();
    tinyasr_models *m = tinyasr_load_file(asr, vad, err, sizeof err);
    if (m != NULL && para != NULL) {
        char perr[512];
        perr[0] = 0;
        if (!tinyasr_set_para_file(m, para, perr, sizeof perr)) {
            // paragraph model is optional: keep going without it
            fprintf(stderr, "tinyasr: para model failed: %s\n", perr);
        }
    }
    if (m != NULL) tinyasr_set_threads(m, (uint32_t)(big > 0 ? big : 1));

    if (asr != NULL) release_jstr(env, asrPath, asr);
    if (vad != NULL) release_jstr(env, vadPath, vad);
    if (para != NULL) release_jstr(env, paraPath, para);

    if (m == NULL) {
        throw_err(env, err[0] ? err : "tinyasr_load_file failed");
        return 0;
    }
    return (jlong)(intptr_t)m;
}

JNIEXPORT void JNICALL Java_com_manhtien_tinyasr_Native_freeModel(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    if (h != 0) tinyasr_free((tinyasr_models *)(intptr_t)h);
}

JNIEXPORT jint JNICALL Java_com_manhtien_tinyasr_Native_chunkMs(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    return (jint)tinyasr_chunk_ms((const tinyasr_models *)(intptr_t)h);
}

JNIEXPORT jint JNICALL Java_com_manhtien_tinyasr_Native_langCount(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    return (jint)tinyasr_lang_count((const tinyasr_models *)(intptr_t)h);
}

JNIEXPORT jbyteArray JNICALL Java_com_manhtien_tinyasr_Native_lang(JNIEnv *env, jclass cls, jlong h, jint i) {
    (void)cls;
    return to_jbytes(env, tinyasr_lang((const tinyasr_models *)(intptr_t)h, (uint32_t)i));
}

// Live session
JNIEXPORT jlong JNICALL Java_com_manhtien_tinyasr_Native_sessionNew(JNIEnv *env, jclass cls,
        jlong model, jstring lang) {
    (void)cls;
    const char *l = jstr(env, lang);
    char err[512];
    err[0] = 0;
    tinyasr_session *s = tinyasr_session_new((const tinyasr_models *)(intptr_t)model, l, mono_clock, 0, 0,
                                             err, sizeof err);
    if (l != NULL) release_jstr(env, lang, l);
    if (s == NULL) {
        throw_err(env, err[0] ? err : "tinyasr_session_new failed");
        return 0;
    }
    return (jlong)(intptr_t)s;
}

JNIEXPORT jbyteArray JNICALL Java_com_manhtien_tinyasr_Native_sessionPush(JNIEnv *env, jclass cls,
        jlong s, jfloatArray pcm, jint n) {
    (void)cls;
    if (s == 0 || pcm == NULL || n <= 0) return NULL;
    jfloat *p = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (p == NULL) return NULL;
    const char *ev = tinyasr_session_push((tinyasr_session *)(intptr_t)s, (const float *)p, (size_t)n);
    jbyteArray out = to_jbytes(env, ev);
    (*env)->ReleaseFloatArrayElements(env, pcm, p, JNI_ABORT);
    return out;
}

JNIEXPORT jbyteArray JNICALL Java_com_manhtien_tinyasr_Native_sessionFinish(JNIEnv *env, jclass cls, jlong s) {
    (void)cls;
    if (s == 0) return NULL;
    return to_jbytes(env, tinyasr_session_finish((tinyasr_session *)(intptr_t)s));
}

JNIEXPORT void JNICALL Java_com_manhtien_tinyasr_Native_sessionFree(JNIEnv *env, jclass cls, jlong s) {
    (void)env; (void)cls;
    if (s != 0) tinyasr_session_free((tinyasr_session *)(intptr_t)s);
}

// File transcription
JNIEXPORT jlong JNICALL Java_com_manhtien_tinyasr_Native_fileNew(JNIEnv *env, jclass cls,
        jlong model, jstring lang) {
    (void)cls;
    const char *l = jstr(env, lang);
    char err[512];
    err[0] = 0;
    tinyasr_file *f = tinyasr_file_new((const tinyasr_models *)(intptr_t)model, l, 0, err, sizeof err);
    if (l != NULL) release_jstr(env, lang, l);
    if (f == NULL) {
        throw_err(env, err[0] ? err : "tinyasr_file_new failed");
        return 0;
    }
    return (jlong)(intptr_t)f;
}

JNIEXPORT void JNICALL Java_com_manhtien_tinyasr_Native_filePush(JNIEnv *env, jclass cls,
        jlong f, jfloatArray pcm, jint n) {
    (void)cls;
    if (f == 0 || pcm == NULL || n <= 0) return;
    jfloat *p = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (p == NULL) return;
    tinyasr_file_push((tinyasr_file *)(intptr_t)f, (const float *)p, (size_t)n);
    (*env)->ReleaseFloatArrayElements(env, pcm, p, JNI_ABORT);
}

JNIEXPORT jbyteArray JNICALL Java_com_manhtien_tinyasr_Native_fileNext(JNIEnv *env, jclass cls, jlong f) {
    (void)cls;
    if (f == 0) return NULL;
    return to_jbytes(env, tinyasr_file_next((tinyasr_file *)(intptr_t)f));
}

JNIEXPORT jfloat JNICALL Java_com_manhtien_tinyasr_Native_fileProgress(JNIEnv *env, jclass cls, jlong f) {
    (void)env; (void)cls;
    return (jfloat)tinyasr_file_progress((const tinyasr_file *)(intptr_t)f);
}

JNIEXPORT jfloat JNICALL Java_com_manhtien_tinyasr_Native_filePosition(JNIEnv *env, jclass cls, jlong f) {
    (void)env; (void)cls;
    return (jfloat)tinyasr_file_position((const tinyasr_file *)(intptr_t)f);
}

JNIEXPORT void JNICALL Java_com_manhtien_tinyasr_Native_fileFinish(JNIEnv *env, jclass cls, jlong f) {
    (void)env; (void)cls;
    if (f != 0) tinyasr_file_finish((tinyasr_file *)(intptr_t)f);
}

JNIEXPORT void JNICALL Java_com_manhtien_tinyasr_Native_fileFree(JNIEnv *env, jclass cls, jlong f) {
    (void)env; (void)cls;
    if (f != 0) tinyasr_file_free((tinyasr_file *)(intptr_t)f);
}
