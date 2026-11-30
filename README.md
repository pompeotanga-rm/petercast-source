# PeterCast — codice sorgente

Codice sorgente di PeterCast (ricevitore per Fire TV) e PeterCast Sender (Android), versione 0.5.0-rc2 (ricevitore) e 0.4.0-rc2 (Sender).
Licenza: GPL-3.0-or-later, vedi [LICENSE](LICENSE) e [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt).

## Compilazione

Servono JDK 17, Android SDK 34, NDK e CMake.

```bash
export ANDROID_NDK_ROOT=<percorso dell'NDK> ANDROID_NDK_HOME=<percorso dell'NDK>
tools/build_openssl_android.sh                    # una volta: OpenSSL per AirPlay
./gradlew :app:assembleRelease -PembedSender=false  # ricevitore Fire TV
./gradlew :sender:assembleRelease                   # sender per Android
```
