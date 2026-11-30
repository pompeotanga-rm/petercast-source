# Protocollo PeterCast v1 — specifica

Trasporto: **TCP**, porta di default **7250**, `TCP_NODELAY`. Discovery: DNS-SD **`_petercast._tcp`**
con TXT `proto=1 vcodec=h264 acodec=aac model=…`.

## Framing
Ogni pacchetto ha un header di 16 byte, big-endian, seguito dal payload:

| Offset | Tipo | Campo |
|---|---|---|
| 0 | u16 | magic `0x5043` ("PC") |
| 2 | u8 | type |
| 3 | u8 | flags (`0x01` keyframe, `0x02` contiene SPS/PPS) |
| 4 | i64 | PTS in µs (clock monotono del sender) |
| 12 | u32 | lunghezza payload (max 8 MiB) |

## Messaggi
| Type | Direzione | Payload |
|---|---|---|
| `0x01 HELLO` | S→R (primo pacchetto obbligatorio) | JSON `{"name","proto":1,"video":{"codec":"h264","width","height","fps"},"audio":{"codec":"aac","sampleRate","channels"} \| null}` |
| `0x02 VIDEO` | S→R | Una **access unit** H.264 Annex-B completa, AUD in testa, SPS/PPS prima di ogni IDR, nessun B-frame |
| `0x03 AUDIO` | S→R | Un frame AAC-LC grezzo (senza ADTS), 1024 campioni |
| `0x04 PING` | S→R ogni 2 s | 8 byte: timestamp del sender |
| `0x05 BYE` | S→R | vuoto |
| `0x81 HELLO_ACK` | R→S | JSON `{"name","proto":1,"id"?,"token"?}`: `id` = identificativo stabile del ricevitore; `token` (64 hex) solo dopo un PIN corretto |
| `0x82 REQ_KEYFRAME` | R→S | vuoto: il sender dovrebbe emettere un IDR il prima possibile |
| `0x83 ERROR` | R→S | JSON `{"code","message"}`: il ricevitore sta per chiudere, il sender si ferma (codici `auth`, `rate_limited`, `bad_hello`, `closed`) |
| `0x84 PONG` | R→S | eco del payload PING (per il calcolo dell'RTT) |

## Regole di sessione
- Una sola sessione attiva: una nuova connessione **sostituisce** quella corrente.
- Se il ricevitore non riceve dati per **6 s**, chiude la sessione.
- Se la chiusura è voluta (tasto Indietro, AirPlay o Cast che prendono lo schermo, revoca), il ricevitore invia
  prima `ERROR {"code":"closed"}`: senza, il sender considera la rete persa e si ricollega.
- HELLO non valido o `proto` diverso da 1 → chiusura immediata.
- Il ricevitore costruisce `csd-0` AAC dal campo `sampleRate`/`channels` (AudioSpecificConfig LC).

## Abbinamento persistente (dalla 0.3.0)

- HELLO può contenere `"token"` (64 cifre esadecimali minuscole) al posto di `"pin"`.
- Se il token è valido la sessione parte senza PIN. Se è sconosciuto o revocato e manca il PIN, il ricevitore
  risponde `ERROR {"code":"auth"}`: il sender dimentica il token e chiede il PIN.
- Dopo un PIN corretto l'HELLO_ACK include un nuovo `"token"`; il ricevitore ne salva solo lo SHA-256
  (max 16, il meno recente viene rimosso). Token sconosciuti contano nel rate limit come PIN errati.
- Il TXT mDNS `_petercast._tcp` include `id` (lo stesso dell'HELLO_ACK) per ritrovare la TV anche se cambia IP.
- Il token viaggia in chiaro come il resto dello stream (rischio residuo R-01: rete fidata).
