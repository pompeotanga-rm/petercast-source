/*
 * PeterCast - nucleo AirPlay: API C minimale sopra la libreria di UxPlay.
 * Usata dal bridge JNI (Android) e dall'harness di test su Linux.
 *
 * Copyright (C) 2026 PeterCast contributors. GPL-3.0-or-later.
 */
#ifndef PETERCAST_AIRPLAY_CORE_H
#define PETERCAST_AIRPLAY_CORE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Formati audio AirPlay (campo "ct" del protocollo). */
#define LC_AUDIO_ALAC    2
#define LC_AUDIO_AAC_LC  4
#define LC_AUDIO_AAC_ELD 8

/* Controllo accessi. */
#define LC_ACCESS_OPEN 0  /* nessun PIN (sconsigliato, solo test) */
#define LC_ACCESS_PIN  1  /* PIN a 4 cifre mostrato sulla TV al primo abbinamento */

typedef struct {
    void *user;
    /* mDNS: add=1 pubblica, add=0 ritira. ref identifica la registrazione. */
    void (*on_service)(void *user, int add, intptr_t ref, const char *name, const char *regtype,
                       int port, const unsigned char *txt, int txt_len);
    /* Video H.264 Annex-B (SPS/PPS in linea prima di ogni IDR). pts in microsecondi,
     * sulla stessa base dei pts audio. */
    void (*on_video)(void *user, const unsigned char *data, int len, int64_t pts_us, int is_h265);
    void (*on_video_size)(void *user, int src_w, int src_h, int w, int h);
    /* Pausa (schermo fermo / client in background), flush o fine del mirroring. */
    void (*on_video_event)(void *user, int event);
    void (*on_audio_format)(void *user, int ct, int spf, int using_screen);
    void (*on_audio)(void *user, const unsigned char *data, int len, int ct, int64_t pts_us);
    void (*on_volume)(void *user, float volume_db);
    void (*on_pin)(void *user, const char *pin);
    /* Richiesta di connessione (prima dell'autenticazione). */
    void (*on_client)(void *user, const char *name, const char *model, const char *device_id);
    void (*on_connections)(void *user, int open_connections);
    void (*on_log)(void *user, int level, const char *msg);
    /* Registro dei client abbinati (chiave pubblica Ed25519 in base64). */
    int  (*is_registered)(void *user, const char *pk_b64);
    void (*on_registered)(void *user, const char *device_id, const char *pk_b64, const char *name);
} lc_airplay_callbacks_t;

#define LC_VIDEO_PAUSE   1
#define LC_VIDEO_RESUME  2
#define LC_VIDEO_FLUSH   3
#define LC_VIDEO_STOPPED 4  /* fine sessione mirroring (teardown, timeout, nuovo client) */

typedef struct {
    const char *name;           /* nome mostrato su Mac/iPhone (UTF-8, max 60 byte) */
    unsigned char hw_addr[6];   /* identificativo stabile (non serve sia il MAC reale) */
    const char *keyfile;        /* file per la chiave Ed25519 persistente */
    int access;                 /* LC_ACCESS_* */
    int width, height, fps;     /* risoluzione annunciata al client */
    int log_level;              /* 0..7 come syslog; 4=warning, 6=info, 7=debug */
} lc_airplay_config_t;

/* Avvia server + pubblicazione. Ritorna 0 e scrive la porta TCP; <0 in errore.
 * Una sola istanza per processo. */
int lc_airplay_start(const lc_airplay_config_t *cfg, const lc_airplay_callbacks_t *cb,
                     unsigned short *out_port);
void lc_airplay_stop(void);
int lc_airplay_is_running(void);

/* Limitatore tentativi PIN (anche usato dalla patch in raop_handlers.h). */
int petercast_pin_attempt_allowed(void);
void lc_airplay_pin_limiter_reset(void);
/* Parametri del limitatore: max richieste di PIN per finestra, durata blocco. */
#define LC_PIN_MAX_ATTEMPTS 5
#define LC_PIN_WINDOW_MS    60000
#define LC_PIN_LOCKOUT_MS   300000

#ifdef __cplusplus
}
#endif
#endif
