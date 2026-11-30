/*
 * PeterCast - harness Linux del nucleo AirPlay (stesso codice compilato per Android).
 * Stampa una riga per evento ("EVT <tipo> ...") per i test automatici:
 *   EVT service add|del <ref> <nome> <tipo> <porta> <TXT k=v;...>
 *   EVT port <porta>        EVT pin <pin>        EVT client <nome>|<modello>|<id>
 *   EVT conn <n>            EVT video_event <n>  EVT audio_format <ct> <spf> <screen>
 *   EVT video <byte> <pts>  (prime 5, poi ogni 100)   EVT audio <byte> <ct> (idem)
 *
 * Uso: airplay_host [--name N] [--open] [--seconds S] [--keyfile F] [--log L] [--hold-ms]
 * Copyright (C) 2026 PeterCast contributors. GPL-3.0-or-later.
 */
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "airplay_core.h"

static volatile sig_atomic_t g_stop = 0;
static volatile sig_atomic_t g_reset_limiter = 0; /* SIGUSR1: azzera il limite PIN (solo per i test) */
static long g_video = 0, g_audio = 0;

static void on_sig(int s) { (void) s; g_stop = 1; }
static void on_usr1(int s) { (void) s; g_reset_limiter = 1; }

static void p_service(void *u, int add, intptr_t ref, const char *name, const char *type, int port,
                      const unsigned char *txt, int len) {
    (void) u;
    if (!add) { printf("EVT service del %ld\n", (long) ref); fflush(stdout); return; }
    printf("EVT service add %ld %s %s %d ", (long) ref, name, type, port);
    for (int i = 0; i < len;) {
        int l = txt[i++];
        if (i + l > len) break;
        fwrite(txt + i, 1, (size_t) l, stdout);
        putchar(';');
        i += l;
    }
    putchar('\n');
    fflush(stdout);
}

static void p_video(void *u, const unsigned char *d, int len, int64_t pts, int h265) {
    (void) u; (void) d; (void) h265;
    g_video++;
    if (g_video <= 5 || g_video % 100 == 0) { printf("EVT video %d %lld n=%ld\n", len, (long long) pts, g_video); fflush(stdout); }
}

static void p_audio(void *u, const unsigned char *d, int len, int ct, int64_t pts) {
    (void) u; (void) d; (void) pts;
    g_audio++;
    if (g_audio <= 5 || g_audio % 100 == 0) { printf("EVT audio %d %d n=%ld\n", len, ct, g_audio); fflush(stdout); }
}

static void p_size(void *u, int sw, int sh, int w, int h) { (void) u; printf("EVT size %dx%d %dx%d\n", sw, sh, w, h); fflush(stdout); }
static void p_vev(void *u, int e) { (void) u; printf("EVT video_event %d\n", e); fflush(stdout); }
static void p_afmt(void *u, int ct, int spf, int scr) { (void) u; printf("EVT audio_format %d %d %d\n", ct, spf, scr); fflush(stdout); }
static void p_vol(void *u, float v) { (void) u; printf("EVT volume %.1f\n", v); fflush(stdout); }
static void p_pin(void *u, const char *pin) { (void) u; printf("EVT pin %s\n", pin); fflush(stdout); }
static void p_client(void *u, const char *n, const char *m, const char *id) { (void) u; printf("EVT client %s|%s|%s\n", n, m, id); fflush(stdout); }
static void p_conn(void *u, int n) { (void) u; printf("EVT conn %d\n", n); fflush(stdout); }
static int g_log = 4;
static void p_log(void *u, int lvl, const char *m) { (void) u; if (lvl <= g_log) { printf("LOG %d %s\n", lvl, m); fflush(stdout); } }
static int p_isreg(void *u, const char *pk) { (void) u; (void) pk; return 0; }
static void p_reg(void *u, const char *id, const char *pk, const char *n) { (void) u; printf("EVT registered %s %s %s\n", id, pk, n); fflush(stdout); }

int main(int argc, char **argv) {
    const char *name = "PeterCast-test";
    const char *keyfile = "/tmp/petercast-airplay.pem";
    int access = LC_ACCESS_PIN, seconds = 0;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--name") && i + 1 < argc) name = argv[++i];
        else if (!strcmp(argv[i], "--open")) access = LC_ACCESS_OPEN;
        else if (!strcmp(argv[i], "--seconds") && i + 1 < argc) seconds = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--keyfile") && i + 1 < argc) keyfile = argv[++i];
        else if (!strcmp(argv[i], "--log") && i + 1 < argc) g_log = atoi(argv[++i]);
    }
    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);
    signal(SIGPIPE, SIG_IGN);
    signal(SIGUSR1, on_usr1);

    lc_airplay_callbacks_t cb = {0};
    cb.on_service = p_service; cb.on_video = p_video; cb.on_video_size = p_size; cb.on_video_event = p_vev;
    cb.on_audio_format = p_afmt; cb.on_audio = p_audio; cb.on_volume = p_vol; cb.on_pin = p_pin;
    cb.on_client = p_client; cb.on_connections = p_conn; cb.on_log = p_log;
    cb.is_registered = p_isreg; cb.on_registered = p_reg;

    lc_airplay_config_t cfg = {0};
    cfg.name = name;
    unsigned char hw[6] = { 0x02, 0x50, 0x43, 0x00, 0x00, 0x01 };
    memcpy(cfg.hw_addr, hw, 6);
    cfg.keyfile = keyfile;
    cfg.access = access;
    cfg.width = 1920; cfg.height = 1080; cfg.fps = 60;
    cfg.log_level = g_log;

    unsigned short port = 0;
    int r = lc_airplay_start(&cfg, &cb, &port);
    if (r) { printf("EVT error start %d\n", r); return 1; }
    printf("EVT port %u\n", port);
    fflush(stdout);
    for (int t = 0; !g_stop && (seconds == 0 || t < seconds * 50); t++) {
        if (g_reset_limiter) { g_reset_limiter = 0; lc_airplay_pin_limiter_reset(); printf("EVT limiter_reset\n"); fflush(stdout); }
        usleep(20000);
    }
    lc_airplay_stop();
    printf("EVT stopped video=%ld audio=%ld\n", g_video, g_audio);
    return 0;
}
