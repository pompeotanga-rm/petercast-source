package dev.petercast.receiver.airplay

/**
 * Ponte JNI verso il nucleo AirPlay nativo (libpetercast_airplay.so: UxPlay + libplist + OpenSSL).
 * I callback arrivano da thread nativi: le implementazioni non devono toccare la UI direttamente.
 */
object AirPlayNative {
    interface Listener {
        /** add=true pubblica, add=false ritira. txt = record TXT in formato DNS (lunghezza+chiave=valore). */
        fun onService(add: Boolean, ref: Long, name: String?, type: String?, port: Int, txt: ByteArray?)
        fun onVideo(data: ByteArray, ptsUs: Long)
        fun onVideoSize(srcW: Int, srcH: Int, w: Int, h: Int)
        fun onVideoEvent(event: Int)
        fun onAudioFormat(ct: Int, spf: Int, screen: Boolean)
        fun onAudio(data: ByteArray, ct: Int, ptsUs: Long)
        fun onVolume(db: Float)
        fun onPin(pin: String)
        fun onClient(name: String, model: String, deviceId: String)
        fun onConnections(open: Int)
        fun onLog(level: Int, msg: String)
        fun isRegistered(pk: String): Boolean
        fun onRegistered(deviceId: String, pk: String, name: String)
    }

    const val VIDEO_PAUSE = 1
    const val VIDEO_RESUME = 2
    const val VIDEO_FLUSH = 3
    const val VIDEO_STOPPED = 4
    const val AUDIO_ALAC = 2
    const val AUDIO_AAC_LC = 4
    const val AUDIO_AAC_ELD = 8

    @Volatile var loaded = false
        private set
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("petercast_airplay")
            loaded = true
        } catch (e: UnsatisfiedLinkError) {
            loadError = e.message
        }
    }

    /** Ritorna la porta TCP (>0) oppure un codice d'errore negativo. */
    @JvmStatic external fun nativeStart(name: String, hwAddr: ByteArray, keyfile: String, pinRequired: Boolean,
                                        width: Int, height: Int, fps: Int, logLevel: Int, listener: Listener): Int
    @JvmStatic external fun nativeStop()
    @JvmStatic external fun nativeIsRunning(): Boolean
}
