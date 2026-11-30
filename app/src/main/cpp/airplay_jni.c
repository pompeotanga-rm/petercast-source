/*
 * PeterCast - JNI tra AirPlayNative (Kotlin) e il nucleo AirPlay (airplay_core.c).
 * I callback di UxPlay arrivano da thread nativi: ogni thread viene agganciato alla JVM una sola
 * volta e sganciato automaticamente alla sua uscita (pthread key con distruttore).
 *
 * Copyright (C) 2026 PeterCast contributors. GPL-3.0-or-later.
 */
#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <string.h>

#include "airplay_core.h"

#define TAG "PeterCast/AirPlayJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static JavaVM *g_vm = NULL;
static jobject g_listener = NULL; /* global ref */
static pthread_key_t g_env_key;
static pthread_once_t g_key_once = PTHREAD_ONCE_INIT;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static jmethodID m_service, m_video, m_size, m_vevent, m_afmt, m_audio, m_volume, m_pin, m_client,
    m_conn, m_log, m_isreg, m_reg;

static void detach_thread(void *env) {
    (void) env;
    if (g_vm) (*g_vm)->DetachCurrentThread(g_vm);
}

static void make_key(void) { pthread_key_create(&g_env_key, detach_thread); }

static JNIEnv *get_env(void) {
    JNIEnv *env = NULL;
    if (!g_vm) return NULL;
    jint r = (*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6);
    if (r == JNI_OK) return env;
    if (r == JNI_EDETACHED) {
        JavaVMAttachArgs args = { JNI_VERSION_1_6, "petercast-apjni", NULL };
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, &args) != JNI_OK) return NULL;
        pthread_once(&g_key_once, make_key);
        pthread_setspecific(g_env_key, env); /* sgancio automatico all'uscita del thread */
        return env;
    }
    return NULL;
}

/* Restituisce una local ref al listener (o NULL se fermato) per evitare race con nativeStop. */
static jobject listener(JNIEnv *env) {
    pthread_mutex_lock(&g_lock);
    jobject l = g_listener ? (*env)->NewLocalRef(env, g_listener) : NULL;
    pthread_mutex_unlock(&g_lock);
    return l;
}

static void check_exc(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

static jbyteArray to_bytes(JNIEnv *env, const unsigned char *d, int len) {
    if (!d || len <= 0) return NULL;
    jbyteArray a = (*env)->NewByteArray(env, len);
    if (a) (*env)->SetByteArrayRegion(env, a, 0, len, (const jbyte *) d);
    return a;
}

static jstring to_jstr(JNIEnv *env, const char *s) {
    if (!s) return NULL;
    /* NewStringUTF richiede UTF-8 modificato: i nomi arrivano dalla rete, quindi filtriamo i byte non ASCII. */
    char buf[256];
    size_t n = 0;
    for (; s[n] && n < sizeof(buf) - 1; n++) buf[n] = (s[n] >= 0x20 && s[n] < 0x7f) ? s[n] : '?';
    buf[n] = 0;
    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ callback */

static void c_service(void *u, int add, intptr_t ref, const char *name, const char *type, int port,
                      const unsigned char *txt, int len) {
    (void) u;
    JNIEnv *env = get_env(); if (!env) return;
    jobject l = listener(env); if (!l) return;
    jstring jn = to_jstr(env, name), jt = to_jstr(env, type);
    jbyteArray jx = to_bytes(env, txt, len);
    (*env)->CallVoidMethod(env, l, m_service, (jboolean) (add != 0), (jlong) ref, jn, jt, (jint) port, jx);
    check_exc(env);
    (*env)->DeleteLocalRef(env, l);
    if (jn) (*env)->DeleteLocalRef(env, jn);
    if (jt) (*env)->DeleteLocalRef(env, jt);
    if (jx) (*env)->DeleteLocalRef(env, jx);
}

static void c_video(void *u, const unsigned char *d, int len, int64_t pts, int h265) {
    (void) u; (void) h265;
    JNIEnv *env = get_env(); if (!env) return;
    jobject l = listener(env); if (!l) return;
    jbyteArray a = to_bytes(env, d, len);
    if (a) {
        (*env)->CallVoidMethod(env, l, m_video, a, (jlong) pts);
        check_exc(env);
        (*env)->DeleteLocalRef(env, a);
    }
    (*env)->DeleteLocalRef(env, l);
}

static void c_audio(void *u, const unsigned char *d, int len, int ct, int64_t pts) {
    (void) u;
    JNIEnv *env = get_env(); if (!env) return;
    jobject l = listener(env); if (!l) return;
    jbyteArray a = to_bytes(env, d, len);
    if (a) {
        (*env)->CallVoidMethod(env, l, m_audio, a, (jint) ct, (jlong) pts);
        check_exc(env);
        (*env)->DeleteLocalRef(env, a);
    }
    (*env)->DeleteLocalRef(env, l);
}

#define SIMPLE_CB(fn_name, sig_args, call_args, mid)              \
    static void fn_name sig_args {                                \
        JNIEnv *env = get_env(); if (!env) return;                \
        jobject l = listener(env); if (!l) return;                \
        (*env)->CallVoidMethod call_args;                         \
        check_exc(env);                                           \
        (*env)->DeleteLocalRef(env, l);                           \
    }

SIMPLE_CB(c_size, (void *u, int sw, int sh, int w, int h), (env, l, m_size, (jint) sw, (jint) sh, (jint) w, (jint) h), m_size)
SIMPLE_CB(c_vevent, (void *u, int e), (env, l, m_vevent, (jint) e), m_vevent)
SIMPLE_CB(c_afmt, (void *u, int ct, int spf, int scr), (env, l, m_afmt, (jint) ct, (jint) spf, (jboolean) (scr != 0)), m_afmt)
SIMPLE_CB(c_volume, (void *u, float v), (env, l, m_volume, (jfloat) v), m_volume)
SIMPLE_CB(c_conn, (void *u, int n), (env, l, m_conn, (jint) n), m_conn)

static void c_pin(void *u, const char *pin) {
    (void) u;
    JNIEnv *env = get_env(); if (!env) return;
    jobject l = listener(env); if (!l) return;
    jstring p = to_jstr(env, pin);
    (*env)->CallVoidMethod(env, l, m_pin, p);
    check_exc(env);
    if (p) (*env)->DeleteLocalRef(env, p);
    (*env)->DeleteLocalRef(env, l);
}

static void c_client(void *u, const char *n, const char *m, const char *id) {
    (void) u;
    JNIEnv *env = get_env(); if (!env) return;
    jobject l = listener(env); if (!l) return;
    jstring a = to_jstr(env, n), b = to_jstr(env, m), c = to_jstr(env, id);
    (*env)->CallVoidMethod(env, l, m_client, a, b, c);
    check_exc(env);
    if (a) (*env)->DeleteLocalRef(env, a);
    if (b) (*env)->DeleteLocalRef(env, b);
    if (c) (*env)->DeleteLocalRef(env, c);
    (*env)->DeleteLocalRef(env, l);
}

static void c_log(void *u, int level, const char *msg) {
    (void) u;
    if (level <= 3) LOGE("%s", msg); else LOGI("%s", msg);
    JNIEnv *env = get_env(); if (!env) return;
    jobject l = listener(env); if (!l) return;
    jstring s = to_jstr(env, msg);
    (*env)->CallVoidMethod(env, l, m_log, (jint) level, s);
    check_exc(env);
    if (s) (*env)->DeleteLocalRef(env, s);
    (*env)->DeleteLocalRef(env, l);
}

static int c_isreg(void *u, const char *pk) {
    (void) u;
    JNIEnv *env = get_env(); if (!env) return 0;
    jobject l = listener(env); if (!l) return 0;
    jstring s = to_jstr(env, pk);
    jboolean r = (*env)->CallBooleanMethod(env, l, m_isreg, s);
    check_exc(env);
    if (s) (*env)->DeleteLocalRef(env, s);
    (*env)->DeleteLocalRef(env, l);
    return r ? 1 : 0;
}

static void c_reg(void *u, const char *id, const char *pk, const char *name) {
    (void) u;
    JNIEnv *env = get_env(); if (!env) return;
    jobject l = listener(env); if (!l) return;
    jstring a = to_jstr(env, id), b = to_jstr(env, pk), c = to_jstr(env, name);
    (*env)->CallVoidMethod(env, l, m_reg, a, b, c);
    check_exc(env);
    if (a) (*env)->DeleteLocalRef(env, a);
    if (b) (*env)->DeleteLocalRef(env, b);
    if (c) (*env)->DeleteLocalRef(env, c);
    (*env)->DeleteLocalRef(env, l);
}

/* ------------------------------------------------------------------ JNI */

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}

static int resolve_methods(JNIEnv *env, jobject l) {
    jclass c = (*env)->GetObjectClass(env, l);
    if (!c) return -1;
    m_service = (*env)->GetMethodID(env, c, "onService", "(ZJLjava/lang/String;Ljava/lang/String;I[B)V");
    m_video = (*env)->GetMethodID(env, c, "onVideo", "([BJ)V");
    m_size = (*env)->GetMethodID(env, c, "onVideoSize", "(IIII)V");
    m_vevent = (*env)->GetMethodID(env, c, "onVideoEvent", "(I)V");
    m_afmt = (*env)->GetMethodID(env, c, "onAudioFormat", "(IIZ)V");
    m_audio = (*env)->GetMethodID(env, c, "onAudio", "([BIJ)V");
    m_volume = (*env)->GetMethodID(env, c, "onVolume", "(F)V");
    m_pin = (*env)->GetMethodID(env, c, "onPin", "(Ljava/lang/String;)V");
    m_client = (*env)->GetMethodID(env, c, "onClient", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    m_conn = (*env)->GetMethodID(env, c, "onConnections", "(I)V");
    m_log = (*env)->GetMethodID(env, c, "onLog", "(ILjava/lang/String;)V");
    m_isreg = (*env)->GetMethodID(env, c, "isRegistered", "(Ljava/lang/String;)Z");
    m_reg = (*env)->GetMethodID(env, c, "onRegistered", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    (*env)->DeleteLocalRef(env, c);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return -1; }
    return (m_service && m_video && m_size && m_vevent && m_afmt && m_audio && m_volume && m_pin &&
            m_client && m_conn && m_log && m_isreg && m_reg) ? 0 : -1;
}

JNIEXPORT jint JNICALL
Java_dev_petercast_receiver_airplay_AirPlayNative_nativeStart(JNIEnv *env, jclass clazz, jstring name, jbyteArray hw,
                                                           jstring keyfile, jboolean pin, jint w, jint h, jint fps,
                                                           jint log_level, jobject l) {
    (void) clazz;
    if (!name || !hw || !keyfile || !l || (*env)->GetArrayLength(env, hw) != 6) return -100;
    if (resolve_methods(env, l)) return -101;
    lc_airplay_stop();
    pthread_mutex_lock(&g_lock);
    if (g_listener) (*env)->DeleteGlobalRef(env, g_listener);
    g_listener = (*env)->NewGlobalRef(env, l);
    pthread_mutex_unlock(&g_lock);

    lc_airplay_callbacks_t cb;
    memset(&cb, 0, sizeof(cb));
    cb.on_service = c_service; cb.on_video = c_video; cb.on_video_size = c_size; cb.on_video_event = c_vevent;
    cb.on_audio_format = c_afmt; cb.on_audio = c_audio; cb.on_volume = c_volume; cb.on_pin = c_pin;
    cb.on_client = c_client; cb.on_connections = c_conn; cb.on_log = c_log;
    cb.is_registered = c_isreg; cb.on_registered = c_reg;

    lc_airplay_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    const char *n = (*env)->GetStringUTFChars(env, name, NULL);
    const char *k = (*env)->GetStringUTFChars(env, keyfile, NULL);
    (*env)->GetByteArrayRegion(env, hw, 0, 6, (jbyte *) cfg.hw_addr);
    cfg.name = n;
    cfg.keyfile = k;
    cfg.access = pin ? LC_ACCESS_PIN : LC_ACCESS_OPEN;
    cfg.width = w; cfg.height = h; cfg.fps = fps;
    cfg.log_level = log_level;
    unsigned short port = 0;
    int r = lc_airplay_start(&cfg, &cb, &port);
    (*env)->ReleaseStringUTFChars(env, name, n);
    (*env)->ReleaseStringUTFChars(env, keyfile, k);
    if (r) {
        LOGE("avvio AirPlay fallito: %d", r);
        return r;
    }
    return (jint) port;
}

JNIEXPORT void JNICALL Java_dev_petercast_receiver_airplay_AirPlayNative_nativeStop(JNIEnv *env, jclass clazz) {
    (void) clazz;
    lc_airplay_stop();
    pthread_mutex_lock(&g_lock);
    if (g_listener) {
        (*env)->DeleteGlobalRef(env, g_listener);
        g_listener = NULL;
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jboolean JNICALL Java_dev_petercast_receiver_airplay_AirPlayNative_nativeIsRunning(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
    return lc_airplay_is_running() ? JNI_TRUE : JNI_FALSE;
}
