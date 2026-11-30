package dev.petercast.receiver.airplay

import android.content.Context
import android.util.Log
import dev.petercast.receiver.discovery.NsdAdvertiser
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "PeterCast/AirPlay"

/**
 * Ricevitore AirPlay (mirroring da Mac/iPhone/iPad) basato su UxPlay.
 *
 * - Identità stabile: MAC "locale" casuale e chiave Ed25519 salvati nei file privati dell'app,
 *   così il Mac riconosce sempre lo stesso ricevitore.
 * - Accesso: al primo collegamento la TV mostra un PIN a 4 cifre; i dispositivi abbinati (chiave
 *   pubblica) vengono ricordati e non devono reinserirlo. Revoca: [revokeAll].
 * - Pubblicazione `_raop._tcp` e `_airplay._tcp` tramite NsdManager con i TXT generati da UxPlay.
 */
class AirPlayController(context: Context, private val sink: Sink) {

    /** Destinazione di video, audio ed eventi (ReceiverService). Chiamata da thread nativi. */
    interface Sink {
        fun onAirPlayVideo(data: ByteArray, ptsUs: Long)
        fun onAirPlayAudioFormat(ct: Int, spf: Int)
        fun onAirPlayAudio(data: ByteArray, ptsUs: Long)
        fun onAirPlayVideoSize(width: Int, height: Int)
        fun onAirPlayStopped()
        fun onAirPlayPin(pin: String)
        fun onAirPlayClient(name: String)
        fun onAirPlayVolume(db: Float)
    }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("airplay", Context.MODE_PRIVATE)
    private val ads = ConcurrentHashMap<Long, NsdAdvertiser>()
    @Volatile var port = 0
        private set
    @Volatile var lastError: String? = null
        private set

    val isAvailable: Boolean get() = AirPlayNative.loaded

    private fun hwAddr(): ByteArray {
        prefs.getString("hw", null)?.let { s ->
            val b = s.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray()
            if (b.size == 6) return b
        }
        val b = ByteArray(6).also { SecureRandom().nextBytes(it) }
        b[0] = ((b[0].toInt() and 0xfe) or 0x02).toByte() // unicast, amministrato localmente
        prefs.edit().putString("hw", b.joinToString("") { "%02x".format(it) }).apply()
        return b
    }

    private fun registered(): Set<String> = prefs.getStringSet("clients", emptySet()) ?: emptySet()

    fun registeredCount(): Int = registered().size

    fun revokeAll() {
        prefs.edit().remove("clients").apply()
    }

    /** Avvio (bloccante: la prima volta genera la chiave). Da chiamare fuori dal main thread. */
    @Synchronized
    fun start(name: String): Boolean {
        if (!AirPlayNative.loaded) {
            lastError = "libreria AirPlay non caricata: ${AirPlayNative.loadError}"
            Log.e(TAG, lastError!!)
            return false
        }
        val key = File(app.filesDir, "airplay_key.pem").absolutePath
        Log.i(TAG, "avvio AirPlay: inizio")
        val r = AirPlayNative.nativeStart(name.take(60), hwAddr(), key, true, 1920, 1080, 60, 4, listener)
        if (r <= 0) {
            lastError = "avvio fallito ($r)"
            Log.e(TAG, lastError!!)
            return false
        }
        port = r
        lastError = null
        Log.i(TAG, "AirPlay attivo su TCP $r")
        return true
    }

    @Synchronized
    fun stop() {
        Log.i(TAG, "arresto AirPlay: inizio")
        if (AirPlayNative.loaded) AirPlayNative.nativeStop()
        ads.values.forEach { it.unregister() }
        ads.clear()
        port = 0
        Log.i(TAG, "arresto AirPlay: fine")
    }

    private val listener = object : AirPlayNative.Listener {
        override fun onService(add: Boolean, ref: Long, name: String?, type: String?, port: Int, txt: ByteArray?) {
            if (!add) {
                ads.remove(ref)?.unregister()
                return
            }
            if (name == null || type == null) return
            val attrs = parseTxt(txt)
            val adv = NsdAdvertiser(app)
            ads[ref] = adv
            adv.register(name, type.removeSuffix("."), port, attrs) { reg, err ->
                if (err != null) Log.w(TAG, "mDNS $type non pubblicato: $err") else Log.i(TAG, "pubblicato '$reg' $type porta $port")
            }
        }
        override fun onVideo(data: ByteArray, ptsUs: Long) = sink.onAirPlayVideo(data, ptsUs)
        override fun onVideoSize(srcW: Int, srcH: Int, w: Int, h: Int) = sink.onAirPlayVideoSize(w, h)
        override fun onVideoEvent(event: Int) {
            if (event == AirPlayNative.VIDEO_STOPPED) sink.onAirPlayStopped()
        }
        override fun onAudioFormat(ct: Int, spf: Int, screen: Boolean) = sink.onAirPlayAudioFormat(ct, spf)
        override fun onAudio(data: ByteArray, ct: Int, ptsUs: Long) = sink.onAirPlayAudio(data, ptsUs)
        override fun onVolume(db: Float) = sink.onAirPlayVolume(db)
        override fun onPin(pin: String) = sink.onAirPlayPin(pin)
        override fun onClient(name: String, model: String, deviceId: String) {
            Log.i(TAG, "richiesta da '$name' ($model)")
            sink.onAirPlayClient(name)
        }
        override fun onConnections(open: Int) { Log.i(TAG, "connessioni AirPlay aperte: $open") }
        override fun onLog(level: Int, msg: String) {}
        override fun isRegistered(pk: String): Boolean = pk in registered()
        override fun onRegistered(deviceId: String, pk: String, name: String) {
            val set = registered().toMutableSet()
            set.add(pk)
            // al massimo 32 dispositivi Apple ricordati
            val trimmed = if (set.size > 32) set.toList().takeLast(32).toSet() else set
            prefs.edit().putStringSet("clients", trimmed).apply()
            Log.i(TAG, "dispositivo abbinato: '$name'")
        }
    }

    companion object {
        /** Record TXT in formato DNS (lunghezza + "chiave=valore") → mappa. */
        fun parseTxt(txt: ByteArray?): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            if (txt == null) return out
            var i = 0
            while (i < txt.size) {
                val len = txt[i].toInt() and 0xff
                i++
                if (len == 0 || i + len > txt.size) break
                val entry = String(txt, i, len, Charsets.UTF_8)
                i += len
                val eq = entry.indexOf('=')
                if (eq > 0) out[entry.substring(0, eq)] = entry.substring(eq + 1) else out[entry] = ""
            }
            return out
        }

        /** AudioSpecificConfig AAC-ELD 44,1 kHz stereo 480 campioni (come UxPlay: f8 e8 50 00). */
        val ASC_AAC_ELD_44100_STEREO = byteArrayOf(0xf8.toByte(), 0xe8.toByte(), 0x50, 0x00)
        /** AAC-LC 44,1 kHz stereo. */
        val ASC_AAC_LC_44100_STEREO = byteArrayOf(0x12, 0x10)
    }
}
