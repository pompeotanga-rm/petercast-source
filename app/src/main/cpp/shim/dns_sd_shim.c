/*
 * PeterCast - implementazione dello shim dns_sd (vedi dns_sd.h).
 * Copyright (C) 2026 PeterCast contributors. GPL-3.0-or-later.
 */
#include "dns_sd.h"

#include <arpa/inet.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

typedef struct {
    unsigned char *buf;
    uint16_t len;
    uint16_t cap;
    int owned;
} txt_impl_t;

_Static_assert(sizeof(txt_impl_t) <= sizeof(TXTRecordRef), "TXTRecordRef troppo piccolo");

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static petercast_dnssd_register_hook g_reg = NULL;
static petercast_dnssd_unregister_hook g_unreg = NULL;
static void *g_ctx = NULL;
static intptr_t g_next_ref = 1;

void petercast_dnssd_set_hooks(petercast_dnssd_register_hook reg,
                             petercast_dnssd_unregister_hook unreg, void *ctx) {
    pthread_mutex_lock(&g_lock);
    g_reg = reg;
    g_unreg = unreg;
    g_ctx = ctx;
    pthread_mutex_unlock(&g_lock);
}

void TXTRecordCreate(TXTRecordRef *txtRecord, uint16_t bufferLen, void *buffer) {
    txt_impl_t *t = (txt_impl_t *) txtRecord;
    memset(txtRecord, 0, sizeof(*txtRecord));
    if (buffer && bufferLen) {
        t->buf = (unsigned char *) buffer;
        t->cap = bufferLen;
        t->owned = 0;
    } else {
        t->owned = 1;
    }
}

void TXTRecordDeallocate(TXTRecordRef *txtRecord) {
    txt_impl_t *t = (txt_impl_t *) txtRecord;
    if (t->owned) free(t->buf);
    memset(txtRecord, 0, sizeof(*txtRecord));
}

/* Rimuove una chiave già presente (stessa semantica di Bonjour: SetValue sostituisce). */
static void txt_remove_key(txt_impl_t *t, const char *key, size_t klen) {
    uint16_t i = 0;
    while (i < t->len) {
        uint8_t l = t->buf[i];
        const unsigned char *e = t->buf + i + 1;
        size_t n = 0;
        while (n < l && e[n] != '=') n++;
        if (n == klen && strncasecmp((const char *) e, key, klen) == 0) {
            memmove(t->buf + i, t->buf + i + 1 + l, t->len - (i + 1 + l));
            t->len = (uint16_t) (t->len - (1 + l));
            return;
        }
        i = (uint16_t) (i + 1 + l);
    }
}

DNSServiceErrorType TXTRecordSetValue(TXTRecordRef *txtRecord, const char *key,
                                      uint8_t valueSize, const void *value) {
    txt_impl_t *t = (txt_impl_t *) txtRecord;
    if (!key) return kDNSServiceErr_BadParam;
    size_t klen = strlen(key);
    if (klen == 0 || klen > 254 || strchr(key, '=')) return kDNSServiceErr_Invalid;
    size_t entry = klen + (value ? 1u + valueSize : 0u);
    if (entry > 255) return kDNSServiceErr_Invalid;
    txt_remove_key(t, key, klen);
    size_t need = (size_t) t->len + 1 + entry;
    if (need > 65535) return kDNSServiceErr_NoMemory;
    if (need > t->cap) {
        if (!t->owned) return kDNSServiceErr_NoMemory;
        size_t ncap = t->cap ? t->cap : 256;
        while (ncap < need) ncap *= 2;
        if (ncap > 65535) ncap = 65535;
        unsigned char *nb = (unsigned char *) realloc(t->buf, ncap);
        if (!nb) return kDNSServiceErr_NoMemory;
        t->buf = nb;
        t->cap = (uint16_t) ncap;
    }
    unsigned char *p = t->buf + t->len;
    *p++ = (unsigned char) entry;
    memcpy(p, key, klen);
    p += klen;
    if (value) {
        *p++ = '=';
        if (valueSize) memcpy(p, value, valueSize);
    }
    t->len = (uint16_t) need;
    return kDNSServiceErr_NoError;
}

uint16_t TXTRecordGetLength(const TXTRecordRef *txtRecord) {
    return ((const txt_impl_t *) txtRecord)->len;
}

const void *TXTRecordGetBytesPtr(const TXTRecordRef *txtRecord) {
    return ((const txt_impl_t *) txtRecord)->buf;
}

DNSServiceErrorType DNSServiceRegister(DNSServiceRef *sdRef, DNSServiceFlags flags,
                                       uint32_t interfaceIndex, const char *name,
                                       const char *regtype, const char *domain,
                                       const char *host, uint16_t port,
                                       uint16_t txtLen, const void *txtRecord,
                                       DNSServiceRegisterReply callBack, void *context) {
    (void) flags; (void) interfaceIndex; (void) domain; (void) host;
    (void) callBack; (void) context;
    if (!sdRef || !name || !regtype) return kDNSServiceErr_BadParam;
    pthread_mutex_lock(&g_lock);
    intptr_t ref = g_next_ref++;
    petercast_dnssd_register_hook reg = g_reg;
    void *ctx = g_ctx;
    pthread_mutex_unlock(&g_lock);
    uint16_t host_port = ntohs(port);
    if (reg) {
        int r = reg(ctx, ref, name, regtype, host_port, (const unsigned char *) txtRecord, txtLen);
        if (r != 0) return kDNSServiceErr_Unknown;
    }
    *sdRef = (DNSServiceRef) ref;
    return kDNSServiceErr_NoError;
}

void DNSServiceRefDeallocate(DNSServiceRef sdRef) {
    pthread_mutex_lock(&g_lock);
    petercast_dnssd_unregister_hook unreg = g_unreg;
    void *ctx = g_ctx;
    pthread_mutex_unlock(&g_lock);
    if (unreg && sdRef) unreg(ctx, (intptr_t) sdRef);
}
