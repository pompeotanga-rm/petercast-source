/*
 * PeterCast - shim minimale dell'API Apple dns_sd.h usata da UxPlay (lib/dnssd.c).
 *
 * Su Android non esiste una libdns_sd pubblica nell'NDK: la pubblicazione mDNS
 * avviene in Kotlin con NsdManager. Questo shim implementa:
 *   - TXTRecord*  : codifica reale dei record TXT (RFC 6763, coppie key=value
 *                   prefissate dalla lunghezza), compatibile con Bonjour;
 *   - DNSServiceRegister / DNSServiceRefDeallocate : non pubblicano nulla, ma
 *     consegnano nome, tipo, porta e TXT a un hook impostato da airplay_core.c,
 *     che li inoltra a Java.
 *
 * Copyright (C) 2026 PeterCast contributors. GPL-3.0-or-later.
 */
#ifndef PETERCAST_DNS_SD_SHIM_H
#define PETERCAST_DNS_SD_SHIM_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct _DNSServiceRef_t *DNSServiceRef;
typedef union _TXTRecordRef_t { char PrivateData[16]; char *ForceNaturalAlignment; } TXTRecordRef;
typedef uint32_t DNSServiceFlags;
typedef int32_t DNSServiceErrorType;

enum {
    kDNSServiceErr_NoError = 0,
    kDNSServiceErr_Unknown = -65537,
    kDNSServiceErr_NoMemory = -65539,
    kDNSServiceErr_BadParam = -65540,
    kDNSServiceErr_Invalid = -65549,
    kDNSServiceErr_NoSuchRecord = -65554,
};

typedef void (*DNSServiceRegisterReply)(DNSServiceRef sdRef, DNSServiceFlags flags,
                                        DNSServiceErrorType errorCode, const char *name,
                                        const char *regtype, const char *domain, void *context);

DNSServiceErrorType DNSServiceRegister(DNSServiceRef *sdRef, DNSServiceFlags flags,
                                       uint32_t interfaceIndex, const char *name,
                                       const char *regtype, const char *domain,
                                       const char *host, uint16_t port /* network byte order */,
                                       uint16_t txtLen, const void *txtRecord,
                                       DNSServiceRegisterReply callBack, void *context);
void DNSServiceRefDeallocate(DNSServiceRef sdRef);

void TXTRecordCreate(TXTRecordRef *txtRecord, uint16_t bufferLen, void *buffer);
void TXTRecordDeallocate(TXTRecordRef *txtRecord);
DNSServiceErrorType TXTRecordSetValue(TXTRecordRef *txtRecord, const char *key,
                                      uint8_t valueSize, const void *value);
uint16_t TXTRecordGetLength(const TXTRecordRef *txtRecord);
const void *TXTRecordGetBytesPtr(const TXTRecordRef *txtRecord);

/* ---- estensione PeterCast: hook di pubblicazione ---- */
typedef int (*petercast_dnssd_register_hook)(void *ctx, intptr_t ref, const char *name,
                                           const char *regtype, uint16_t port_host_order,
                                           const unsigned char *txt, uint16_t txt_len);
typedef void (*petercast_dnssd_unregister_hook)(void *ctx, intptr_t ref);

void petercast_dnssd_set_hooks(petercast_dnssd_register_hook reg,
                             petercast_dnssd_unregister_hook unreg, void *ctx);

#ifdef __cplusplus
}
#endif
#endif
