# PeterCast

**Lo schermo del telefono o del Mac sulla tua Fire TV, attraverso la rete di casa.**

Nessuna pubblicità, nessun account, nessuna raccolta di dati.

| In attesa | In trasmissione |
|---|---|
| ![Schermata di PeterCast con PIN e QR code](screenshots/attesa.png) | ![Immagine di esempio trasmessa sulla TV](screenshots/trasmissione.png) |

## Collegarsi

L'app per la TV richiede Fire OS 6 o successivo ed è in fase di pubblicazione sull'Amazon Appstore.
TV e dispositivo da trasmettere devono essere sulla **stessa rete locale**.

### Android

1. Scarica **[PeterCast Sender](https://github.com/pompeotanga-rm/petercast-source/releases/latest/download/PeterCast-Sender.apk)**
   (Android 10 o successivo), oppure inquadra il QR code mostrato sulla TV.
2. Apri il file e consenti l'installazione da quella fonte. Chi ha la versione `0.4.0-rc1` deve prima disinstallarla.
3. Apri PeterCast sulla TV e il Sender sul telefono, scegli la TV, inserisci il **PIN a 6 cifre** e tocca **Trasmetti**.
4. Accetta la richiesta di acquisizione dello schermo. Il permesso audio è facoltativo e serve per l'audio delle app,
   non per il microfono.

### Mac, iPhone e iPad

Non serve installare nulla: apri PeterCast sulla TV, scegli **Duplica schermo → PeterCast** e inserisci il codice che
compare sul televisore. Il collegamento è stato provato con un Mac.

## Telecomando

| Tasto | Azione |
|---|---|
| **OK** o **Menu** | mostra le statistiche |
| **Indietro** | chiude la trasmissione; premuto due volte in attesa, esce dall'app |
| **Home** | l'app continua ad ascoltare in secondo piano |

## Da sapere

- Il flusso **non è cifrato**: usa PeterCast su una rete di cui ti fidi.
- I contenuti protetti (DRM) possono apparire neri: è una scelta del sistema che li trasmette.
- [Informativa sulla privacy](PRIVACY_POLICY.md)

## In English

PeterCast mirrors your Android phone or Mac screen to Fire TV over your local network. Android 10+: install
[PeterCast Sender](https://github.com/pompeotanga-rm/petercast-source/releases/latest/download/PeterCast-Sender.apk),
select the TV and enter the 6-digit PIN. Apple devices: use Screen Mirroring. The app interface is in Italian.
The stream is not encrypted: use it on a trusted network.

## Codice sorgente

Ricevitore per Fire TV versione 0.5.0-rc2 e PeterCast Sender versione 0.4.0-rc2.
Licenza: GPL-3.0-or-later, vedi [LICENSE](LICENSE) e [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt).

Per compilare servono JDK 17, Android SDK 34, NDK e CMake.

```bash
export ANDROID_NDK_ROOT=<percorso dell'NDK> ANDROID_NDK_HOME=<percorso dell'NDK>
tools/build_openssl_android.sh                    # una volta: OpenSSL per AirPlay
./gradlew :app:assembleRelease -PembedSender=false  # ricevitore Fire TV
./gradlew :sender:assembleRelease                   # sender per Android
```

Fire TV, AirPlay, Mac, iPhone, iPad e Android sono marchi dei rispettivi titolari. PeterCast è un progetto
indipendente, non affiliato né approvato da loro.
