/*
 * PeterCast - nucleo AirPlay: avvio del server RAOP/AirPlay di UxPlay, pubblicazione mDNS
 * tramite hook (NsdManager su Android) e inoltro di video/audio/eventi ai callback.
 *
 * Copyright (C) 2026 PeterCast contributors. GPL-3.0-or-later (deriva da UxPlay, GPL-3.0).
 */
#include "airplay_core.h"

#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sys/prctl.h>

#include "dns_sd.h"
#include "dnssd.h"
#include "raop.h"
#include "stream.h"

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static raop_t *g_raop = NULL;
static dnssd_t *g_dnssd = NULL;
static lc_airplay_callbacks_t g_cb;
static int g_open = 0;

/* ------------------------------------------------------------------ limitatore PIN */

static pthread_mutex_t g_pin_lock = PTHREAD_MUTEX_INITIALIZER;
static int64_t g_pin_times[LC_PIN_MAX_ATTEMPTS];
static int g_pin_count = 0;
static int64_t g_pin_locked_until = 0;

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

int petercast_pin_attempt_allowed(void) {
    int64_t t = now_ms();
    int ok;
    pthread_mutex_lock(&g_pin_lock);
    if (t < g_pin_locked_until) {
        ok = 0;
    } else {
        /* rimuove i tentativi fuori finestra */
        int n = 0;
        for (int i = 0; i < g_pin_count; i++)
            if (t - g_pin_times[i] < LC_PIN_WINDOW_MS) g_pin_times[n++] = g_pin_times[i];
        g_pin_count = n;
        if (g_pin_count >= LC_PIN_MAX_ATTEMPTS) {
            g_pin_locked_until = t + LC_PIN_LOCKOUT_MS;
            g_pin_count = 0;
            ok = 0;
        } else {
            g_pin_times[g_pin_count++] = t;
            ok = 1;
        }
    }
    pthread_mutex_unlock(&g_pin_lock);
    return ok;
}

void lc_airplay_pin_limiter_reset(void) {
    pthread_mutex_lock(&g_pin_lock);
    g_pin_count = 0;
    g_pin_locked_until = 0;
    pthread_mutex_unlock(&g_pin_lock);
}

/* ------------------------------------------------------------------ log */

static void logf_cb(int level, const char *fmt, ...) {
    if (!g_cb.on_log) return;
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    g_cb.on_log(g_cb.user, level, buf);
}

static void raop_log(void *cls, int level, const char *msg) {
    (void) cls;
    if (g_cb.on_log) g_cb.on_log(g_cb.user, level, msg);
}

/* ------------------------------------------------------------------ hook mDNS */

static int on_register(void *ctx, intptr_t ref, const char *name, const char *regtype,
                       uint16_t port, const unsigned char *txt, uint16_t txt_len) {
    (void) ctx;
    if (g_cb.on_service) g_cb.on_service(g_cb.user, 1, ref, name, regtype, port, txt, txt_len);
    return 0;
}

static void on_unregister(void *ctx, intptr_t ref) {
    (void) ctx;
    if (g_cb.on_service) g_cb.on_service(g_cb.user, 0, ref, NULL, NULL, 0, NULL, 0);
}

/* ------------------------------------------------------------------ callback UxPlay */

static void cb_conn_init(void *cls) {
    (void) cls;
    pthread_mutex_lock(&g_lock);
    int n = ++g_open;
    pthread_mutex_unlock(&g_lock);
    if (g_cb.on_connections) g_cb.on_connections(g_cb.user, n);
}

static void cb_conn_destroy(void *cls) {
    (void) cls;
    pthread_mutex_lock(&g_lock);
    int n = g_open > 0 ? --g_open : 0;
    pthread_mutex_unlock(&g_lock);
    if (g_cb.on_connections) g_cb.on_connections(g_cb.user, n);
    if (n == 0 && g_cb.on_video_event) g_cb.on_video_event(g_cb.user, LC_VIDEO_STOPPED);
}

static void cb_conn_reset(void *cls, int reason) {
    (void) cls;
    logf_cb(6, "connessione AirPlay azzerata (motivo %d)", reason);
    if (g_cb.on_video_event) g_cb.on_video_event(g_cb.user, LC_VIDEO_STOPPED);
}

static void cb_conn_feedback(void *cls) { (void) cls; }

static void cb_video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data) {
    (void) cls; (void) ntp;
    if (!g_cb.on_video || !data || !data->data || data->data_len <= 0) return;
    g_cb.on_video(g_cb.user, data->data, data->data_len, (int64_t) (data->ntp_time_remote / 1000),
                  data->is_h265 ? 1 : 0);
}

static void cb_audio_process(void *cls, raop_ntp_t *ntp, audio_decode_struct *data) {
    (void) cls; (void) ntp;
    if (!g_cb.on_audio || !data || !data->data || data->data_len <= 0) return;
    g_cb.on_audio(g_cb.user, data->data, data->data_len, data->ct, (int64_t) (data->ntp_time_remote / 1000));
}

static void cb_video_pause(void *cls) { (void) cls; if (g_cb.on_video_event) g_cb.on_video_event(g_cb.user, LC_VIDEO_PAUSE); }
static void cb_video_resume(void *cls) { (void) cls; if (g_cb.on_video_event) g_cb.on_video_event(g_cb.user, LC_VIDEO_RESUME); }
static void cb_video_flush(void *cls) { (void) cls; if (g_cb.on_video_event) g_cb.on_video_event(g_cb.user, LC_VIDEO_FLUSH); }
static void cb_audio_flush(void *cls) { (void) cls; }

static void cb_video_reset(void *cls, reset_type_t type) {
    (void) cls; (void) type;
    if (g_cb.on_video_event) g_cb.on_video_event(g_cb.user, LC_VIDEO_STOPPED);
}

static double cb_audio_set_client_volume(void *cls) { (void) cls; return 0.0; }

static void cb_audio_set_volume(void *cls, float volume) {
    (void) cls;
    if (g_cb.on_volume) g_cb.on_volume(g_cb.user, volume);
}

static void cb_audio_get_format(void *cls, unsigned char *ct, unsigned short *spf, bool *using_screen,
                                bool *is_media, uint64_t *audio_format) {
    (void) cls; (void) is_media; (void) audio_format;
    if (g_cb.on_audio_format && ct && spf && using_screen)
        g_cb.on_audio_format(g_cb.user, *ct, *spf, *using_screen ? 1 : 0);
}

static void cb_video_report_size(void *cls, float *ws, float *hs, float *w, float *h) {
    (void) cls;
    if (g_cb.on_video_size && ws && hs && w && h)
        g_cb.on_video_size(g_cb.user, (int) *ws, (int) *hs, (int) *w, (int) *h);
}

static void cb_mirror_running(void *cls, bool running) {
    (void) cls;
    if (!running && g_cb.on_video_event) g_cb.on_video_event(g_cb.user, LC_VIDEO_STOPPED);
}

static void cb_report_client_request(void *cls, char *deviceid, char *model, char *name, bool *admit) {
    (void) cls;
    if (admit) *admit = true; /* l'autenticazione vera è il PIN + registro chiavi */
    if (g_cb.on_client) g_cb.on_client(g_cb.user, name ? name : "", model ? model : "", deviceid ? deviceid : "");
}

static void cb_display_pin(void *cls, char *pin) {
    (void) cls;
    if (g_cb.on_pin && pin) g_cb.on_pin(g_cb.user, pin);
}

static void cb_register_client(void *cls, const char *device_id, const char *pk, const char *name) {
    (void) cls;
    if (g_cb.on_registered) g_cb.on_registered(g_cb.user, device_id ? device_id : "", pk ? pk : "", name ? name : "");
}

static bool cb_check_register(void *cls, const char *pk) {
    (void) cls;
    if (!g_cb.is_registered) return true;
    return g_cb.is_registered(g_cb.user, pk ? pk : "") != 0;
}

static const char *cb_passwd(void *cls, int *len) {
    (void) cls;
    if (len) *len = 0;
    return NULL;
}

static void cb_export_dacp(void *cls, const char *a, const char *b) { (void) cls; (void) a; (void) b; }

static int cb_video_set_codec(void *cls, video_codec_t codec) {
    (void) cls;
    /* Solo H.264 (il bit 42 "Screen Multi Codec" non è annunciato). */
    return codec == VIDEO_CODEC_H264 ? 0 : -1;
}

/* ------------------------------------------------------------------ avvio / arresto */

static void set_features(dnssd_t *d, int legacy_pairing) {
    /* Stesso insieme di funzioni di UxPlay 1.73.7 (mirroring H.264 + audio), HLS disattivato. */
    static const signed char bits[32] = {
        0, 1, 1, 0, 0, 1, 1, 1, 0, 1, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 1, 1, 1, 1, 0, 0, 1, 0, -1, 1, 0, 1, 0,
    };
    for (int i = 0; i < 32; i++) dnssd_set_airplay_features(d, i, bits[i] < 0 ? legacy_pairing : bits[i]);
    for (int i = 32; i < 54; i++) dnssd_set_airplay_features(d, i, 0);
}

int lc_airplay_start(const lc_airplay_config_t *cfg, const lc_airplay_callbacks_t *cb, unsigned short *out_port) {
    if (!cfg || !cb || !cfg->name || !cfg->keyfile) return -1;
    pthread_mutex_lock(&g_lock);
    if (g_raop) {
        pthread_mutex_unlock(&g_lock);
        return -2;
    }
    g_cb = *cb;
    g_open = 0;
    pthread_mutex_unlock(&g_lock);

    petercast_dnssd_set_hooks(on_register, on_unregister, NULL);

    int err = 0;
    size_t name_len = strnlen(cfg->name, 60);
    unsigned char pin_mode = cfg->access == LC_ACCESS_PIN ? 1 : 0;
    dnssd_t *d = dnssd_init(cfg->name, (int) name_len, (const char *) cfg->hw_addr, 6, &err, pin_mode);
    if (!d || err) {
        logf_cb(3, "dnssd_init fallito (%d)", err);
        return -3;
    }
    set_features(d, pin_mode);

    raop_callbacks_t rc;
    memset(&rc, 0, sizeof(rc));
    rc.conn_init = cb_conn_init;
    rc.conn_destroy = cb_conn_destroy;
    rc.conn_reset = cb_conn_reset;
    rc.conn_feedback = cb_conn_feedback;
    rc.audio_process = cb_audio_process;
    rc.video_process = cb_video_process;
    rc.audio_flush = cb_audio_flush;
    rc.video_flush = cb_video_flush;
    rc.video_pause = cb_video_pause;
    rc.video_resume = cb_video_resume;
    rc.video_reset = cb_video_reset;
    rc.audio_set_client_volume = cb_audio_set_client_volume;
    rc.audio_set_volume = cb_audio_set_volume;
    rc.audio_get_format = cb_audio_get_format;
    rc.video_report_size = cb_video_report_size;
    rc.mirror_video_running = cb_mirror_running;
    rc.report_client_request = cb_report_client_request;
    rc.display_pin = cb_display_pin;
    rc.register_client = cb_register_client;
    rc.check_register = cb_check_register;
    rc.passwd = cb_passwd;
    rc.export_dacp = cb_export_dacp;
    rc.video_set_codec = cb_video_set_codec;

    raop_t *r = raop_init(&rc);
    if (!r) {
        dnssd_destroy(d);
        logf_cb(3, "raop_init fallito");
        return -4;
    }
    raop_set_log_callback(r, raop_log, NULL);
    raop_set_log_level(r, cfg->log_level > 0 ? cfg->log_level : 4);

    char mac[18];
    snprintf(mac, sizeof(mac), "%02x:%02x:%02x:%02x:%02x:%02x", cfg->hw_addr[0], cfg->hw_addr[1],
             cfg->hw_addr[2], cfg->hw_addr[3], cfg->hw_addr[4], cfg->hw_addr[5]);
    /* nohold = 1: un nuovo client (dopo autenticazione) può sostituire la sessione in corso */
    if (raop_init2(r, 1, mac, cfg->keyfile)) {
        raop_destroy(r);
        dnssd_destroy(d);
        logf_cb(3, "raop_init2 fallito (chiave %s)", cfg->keyfile);
        return -5;
    }
    if (cfg->width > 0) raop_set_plist(r, "width", cfg->width);
    if (cfg->height > 0) raop_set_plist(r, "height", cfg->height);
    if (cfg->fps > 0) {
        raop_set_plist(r, "refreshRate", cfg->fps);
        raop_set_plist(r, "maxFPS", cfg->fps);
    }
    if (pin_mode) raop_set_plist(r, "pin", 0); /* 0 = PIN casuale a ogni abbinamento */

    unsigned short tcp[3] = { 0, 0, 0 }, udp[3] = { 0, 0, 0 };
    raop_set_tcp_ports(r, tcp);
    raop_set_udp_ports(r, udp);
    unsigned short port = raop_get_port(r);
    /* I thread creati ereditano il nome del thread chiamante: il server HTTP di UxPlay (permanente) e i
     * thread di sessione prendono un nome proprio invece di quello del thread di controllo. */
    char prev_name[17] = {0};
    prctl(PR_GET_NAME, prev_name, 0, 0, 0);
    prctl(PR_SET_NAME, "petercast-apsrv", 0, 0, 0);
    int httpd_rc = raop_start_httpd(r, &port);
    prctl(PR_SET_NAME, prev_name, 0, 0, 0);
    if (httpd_rc < 0) {
        raop_destroy(r);
        dnssd_destroy(d);
        logf_cb(3, "avvio del server AirPlay fallito");
        return -6;
    }
    raop_set_port(r, port);
    raop_set_dnssd(r, d);

    pthread_mutex_lock(&g_lock);
    g_raop = r;
    g_dnssd = d;
    pthread_mutex_unlock(&g_lock);

    int e1 = dnssd_register_raop(d, port);
    int e2 = dnssd_register_airplay(d, port);
    if (e1 || e2) logf_cb(4, "registrazione mDNS: raop=%d airplay=%d", e1, e2);
    logf_cb(6, "server AirPlay in ascolto su TCP %u (features 0x%llX)", port,
            (unsigned long long) dnssd_get_airplay_features(d));
    if (out_port) *out_port = port;
    return 0;
}

void lc_airplay_stop(void) {
    pthread_mutex_lock(&g_lock);
    raop_t *r = g_raop;
    dnssd_t *d = g_dnssd;
    g_raop = NULL;
    g_dnssd = NULL;
    pthread_mutex_unlock(&g_lock);
    if (d) {
        dnssd_unregister_raop(d);
        dnssd_unregister_airplay(d);
    }
    if (r) raop_destroy(r); /* raop_destroy non libera il dnssd */
    if (d) dnssd_destroy(d);
    pthread_mutex_lock(&g_lock);
    g_open = 0;
    pthread_mutex_unlock(&g_lock);
}

int lc_airplay_is_running(void) {
    pthread_mutex_lock(&g_lock);
    int r = g_raop != NULL && raop_is_running(g_raop);
    pthread_mutex_unlock(&g_lock);
    return r;
}
