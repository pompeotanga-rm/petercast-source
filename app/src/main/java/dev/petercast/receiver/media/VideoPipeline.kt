package dev.petercast.receiver.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import dev.petercast.receiver.net.Packet
import dev.petercast.receiver.util.Stats
import java.nio.ByteBuffer

private const val TAG = "PeterCast/Video"

/**
 * Pipeline video: access unit H.264 (Annex-B) -> MediaCodec hardware (modalità asincrona)
 * -> Surface della SurfaceView (zero-copy, overlay hardware).
 *
 * Politica di latenza:
 *  - coda d'ingresso limitata (MAX_PENDING): se il decoder non tiene il passo si svuota,
 *    si attende il prossimo IDR e si chiede un keyframe al sender;
 *  - frame in uscita più in ritardo di LATE_DROP_US vengono scartati senza render.
 */
class VideoPipeline(
    private val clock: AvClock,
    private val stats: Stats,
    private val requestKeyframe: () -> Unit,
    private val onVideoSize: (Int, Int) -> Unit,
) {
    companion object {
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MAX_PENDING = 12
        /** AirPlay non rimanda l'IDR su richiesta: la coda deve assorbire i fotogrammi arrivati mentre il decoder parte. */
        const val MAX_PENDING_WITHOUT_KEYFRAME_REQUEST = 600
        private const val LATE_DROP_US = 50_000L
        private const val KEYFRAME_REQ_MIN_INTERVAL_US = 500_000L
    }

    private val lock = Object()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var codecThread: HandlerThread? = null
    private var params: H264.Params? = null
    private var width = 1920
    private var height = 1080
    private var fps = 60
    private var maxPending = MAX_PENDING
    private val pending = ArrayDeque<Packet>()
    private val freeInputs = ArrayDeque<Int>()
    private var waitingForKeyframe = true
    private var needsReset = false
    private var lastKeyReqUs = 0L
    /** Incrementato da ogni cambio di superficie/stream/reset: un decoder avviato nel frattempo e' obsoleto. */
    private var generation = 0L

    /** Decoder staccato dallo stato condiviso, da fermare e rilasciare FUORI dal lock. */
    private class Detached(val codec: MediaCodec, val thread: HandlerThread?)

    // Le operazioni lente del decoder (configure/start/stop/release) avvengono sempre FUORI dal lock:
    // il thread UI (setSurface) e i callback del codec non restano mai in attesa di un avvio in corso.

    fun configureStream(width: Int, height: Int, fps: Int, maxPending: Int = MAX_PENDING) {
        val old = synchronized(lock) {
            this.width = width
            this.height = height
            this.fps = fps
            this.maxPending = maxPending
            generation++
            waitingForKeyframe = true
            detachCodecLocked()
        }
        release(old)
    }

    fun setSurface(s: Surface?) {
        val old: Detached?
        synchronized(lock) {
            if (s === surface) return
            surface = s
            generation++
            waitingForKeyframe = true
            old = detachCodecLocked()
        }
        release(old)
        if (s != null) maybeRequestKeyframe(force = true)
    }

    fun reset() {
        val old = synchronized(lock) {
            params = null
            generation++
            waitingForKeyframe = true
            detachCodecLocked()
        }
        release(old)
    }

    /** Chiamato dal thread di rete per ogni access unit. Non blocca. */
    fun onAccessUnit(p: Packet) {
        stats.videoPackets.incrementAndGet()
        stats.videoBytes.addAndGet(p.payload.size.toLong())
        clock.observeArrival(p.ptsUs)
        val isKey = p.isKeyframe || H264.containsIdr(p.payload)
        if (isKey) stats.keyframes.incrementAndGet()

        var askKey = false
        // 1) eventuale (ri)avvio del decoder, con il lock tenuto solo per leggere/scrivere lo stato
        var startOn: Surface? = null
        var startParams: H264.Params? = null
        var startGen = 0L
        var old: Detached? = null
        var noSurface = false
        synchronized(lock) {
            if (needsReset) {
                old = detachCodecLocked()
                needsReset = false
                waitingForKeyframe = true
            }
            val s = surface
            if (s == null) {
                // Nessuna superficie (UI non visibile): scarta, all'arrivo della Surface si chiede un IDR.
                waitingForKeyframe = true
                noSurface = true
            } else if (isKey) {
                val newParams = H264.extractParams(p.payload)
                if (newParams != null && (codec == null || !newParams.sameAs(params))) {
                    params = newParams
                    // Il sender puo' cambiare risoluzione a meta' sessione (telefono ruotato): fa fede l'SPS.
                    H264.spsSize(newParams.sps)?.let { (sw, sh) ->
                        if (sw != width || sh != height) Log.i(TAG, "nuova risoluzione dallo stream: ${width}x$height -> ${sw}x$sh")
                        width = sw
                        height = sh
                    }
                    if (old == null) old = detachCodecLocked()
                    startOn = s
                    startParams = newParams
                    startGen = generation
                }
            }
        }
        release(old)
        if (noSurface) return
        val so = startOn
        val sp = startParams
        if (so != null && sp != null && !startCodec(so, sp, startGen)) askKey = true

        // 2) accodamento dell'access unit
        synchronized(lock) {
            if (codec == null) {
                stats.framesDroppedQueue.incrementAndGet()
                askKey = true
            } else if (waitingForKeyframe && !isKey) {
                stats.framesDroppedQueue.incrementAndGet()
                askKey = true
            } else {
                waitingForKeyframe = false
                if (pending.size >= maxPending) {
                    stats.framesDroppedQueue.addAndGet(pending.size.toLong() + 1)
                    pending.clear()
                    waitingForKeyframe = true
                    askKey = true
                    Log.w(TAG, "coda decoder piena: svuotata, attendo IDR")
                } else {
                    pending.addLast(p)
                    feedLocked()
                }
            }
        }
        if (askKey) maybeRequestKeyframe(force = false)
    }

    private fun maybeRequestKeyframe(force: Boolean) {
        val now = clock.nowUs()
        if (!force && now - lastKeyReqUs < KEYFRAME_REQ_MIN_INTERVAL_US) return
        lastKeyReqUs = now
        stats.keyframeRequests.incrementAndGet()
        requestKeyframe()
    }

    /**
     * Crea e avvia un decoder senza tenere il lock (configure/start possono durare secondi con un decoder software).
     * Il decoder viene installato solo se nel frattempo superficie e stream non sono cambiati (generation).
     */
    private fun startCodec(s: Surface, p: H264.Params, gen: Long): Boolean {
        val (w, h, f) = synchronized(lock) { Triple(width, height, fps) }
        val name = pickDecoder(baseFormat(p, w, h), w, h) ?: run {
            Log.e(TAG, "nessun decoder AVC per ${w}x$h")
            return false
        }
        val lowLatencySupported = Build.VERSION.SDK_INT >= 30 && try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first { it.name == name }
                .getCapabilitiesForType(MIME)
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        } catch (_: Exception) { false }
        // 1° tentativo: formato ottimizzato (priorità realtime, operating rate, low-latency se supportato).
        // 2° tentativo: formato base. Alcuni decoder rifiutano chiavi che non gestiscono e fanno fallire configure().
        for (tuned in listOf(true, false)) {
            val format = baseFormat(p, w, h).apply {
                if (tuned) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, f.coerceAtLeast(30))
                    if (lowLatencySupported && Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
            val t = HandlerThread("petercast-vcodec", android.os.Process.THREAD_PRIORITY_DISPLAY).also { it.start() }
            var c: MediaCodec? = null
            try {
                c = MediaCodec.createByCodecName(name)
                c.setCallback(Callback(c), Handler(t.looper))
                c.configure(format, s, null, 0)
            } catch (e: Exception) {
                Log.w(TAG, "configurazione decoder $name fallita (tuned=$tuned): ${e.message}")
                release(c?.let { Detached(it, t) } ?: run { t.quitSafely(); null })
                continue
            }
            // Installazione prima di start(): i primi callback (buffer d'ingresso liberi) trovano codec === owner.
            val installed = synchronized(lock) {
                if (gen == generation && surface === s && codec == null) {
                    codec = c
                    codecThread = t
                    freeInputs.clear()
                    pending.clear()
                    true
                } else false
            }
            if (!installed) {
                Log.i(TAG, "decoder $name scartato: superficie o stream cambiati durante l'avvio")
                release(Detached(c, t))
                return true   // non e' un errore: chi ha cambiato lo stato chiedera' un nuovo IDR
            }
            try {
                c.start()
            } catch (e: Exception) {
                Log.w(TAG, "avvio decoder $name fallito (tuned=$tuned): ${e.message}")
                release(synchronized(lock) { if (codec === c) detachCodecLocked() else null })
                continue
            }
            val mode = if (!tuned) "base" else if (lowLatencySupported) "low-latency" else "tuned"
            stats.decoderName = "$name [$mode]"
            Log.i(TAG, "decoder $name avviato ${w}x$h@$f modalità=$mode")
            onVideoSize(w, h)
            return true
        }
        Log.e(TAG, "avvio decoder $name fallito anche con formato base")
        return false
    }

    private fun baseFormat(p: H264.Params, width: Int, height: Int): MediaFormat =
        MediaFormat.createVideoFormat(MIME, width, height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(p.sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(p.pps))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (width * height).coerceAtLeast(1 shl 20))
        }

    /** Preferisce decoder hardware; il software (c2.android / OMX.google) solo come ripiego. */
    private fun pickDecoder(format: MediaFormat, width: Int, height: Int): String? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val candidates = list.codecInfos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(MIME, ignoreCase = true) }
        }
        fun isSoftware(info: MediaCodecInfo): Boolean {
            val n = info.name.lowercase()
            val byName = n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.contains(".sw.")
            return byName || (Build.VERSION.SDK_INT >= 29 && info.isSoftwareOnly)
        }
        val supported = candidates.filter { info ->
            try {
                info.getCapabilitiesForType(MIME).isFormatSupported(
                    MediaFormat.createVideoFormat(MIME, width, height)
                )
            } catch (_: Exception) { false }
        }
        val ordered = supported.sortedBy { if (isSoftware(it)) 1 else 0 }
        ordered.forEach { Log.d(TAG, "decoder candidato: ${it.name} sw=${isSoftware(it)}") }
        return ordered.firstOrNull()?.name ?: list.findDecoderForFormat(format)
    }

    private fun feedLocked() {
        val c = codec ?: return
        while (freeInputs.isNotEmpty() && pending.isNotEmpty()) {
            val idx = freeInputs.removeFirst()
            val p = pending.removeFirst()
            try {
                val buf = c.getInputBuffer(idx)
                if (buf == null || p.payload.size > buf.capacity()) {
                    Log.w(TAG, "AU da ${p.payload.size} B scartata (buffer ${buf?.capacity()})")
                    freeInputs.addFirst(idx)
                    stats.framesDroppedQueue.incrementAndGet()
                    continue
                }
                buf.clear()
                buf.put(p.payload)
                c.queueInputBuffer(idx, 0, p.payload.size, p.ptsUs, 0)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "queueInputBuffer fallita: ${e.message}")
                needsReset = true
                return
            }
        }
    }

    private inner class Callback(private val owner: MediaCodec) : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) {
            synchronized(lock) {
                if (codec !== owner) return
                freeInputs.addLast(index)
                feedLocked()
            }
        }

        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            synchronized(lock) { if (codec !== owner) return }
            try {
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    c.releaseOutputBuffer(index, false)
                    return
                }
                val now = clock.nowUs()
                val target = clock.renderTimeUs(info.presentationTimeUs)
                val late = now - target
                when {
                    late > LATE_DROP_US -> {
                        c.releaseOutputBuffer(index, false)
                        stats.framesDroppedLate.incrementAndGet()
                    }
                    target - now > 1_000_000 -> {
                        // Orologio incoerente (salto PTS del sender): mostra subito.
                        c.releaseOutputBuffer(index, true)
                        stats.framesRendered.incrementAndGet()
                    }
                    else -> {
                        c.releaseOutputBuffer(index, target * 1000)
                        stats.framesRendered.incrementAndGet()
                    }
                }
                stats.lastLatencyUs = (target - now).coerceAtLeast(0)
            } catch (e: IllegalStateException) {
                // codec rilasciato in concorrenza: ignorabile
            }
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "errore decoder (recoverable=${e.isRecoverable} transient=${e.isTransient})", e)
            synchronized(lock) {
                if (codec === owner) needsReset = true
            }
            maybeRequestKeyframe(force = true)
        }

        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            Log.i(TAG, "formato uscita: $format")
            // Area visibile: i decoder allineano larghezza/altezza (es. 1088), il crop indica i pixel reali.
            val w = if (format.containsKey("crop-right") && format.containsKey("crop-left"))
                format.getInteger("crop-right") - format.getInteger("crop-left") + 1 else format.getInteger(MediaFormat.KEY_WIDTH)
            val h = if (format.containsKey("crop-bottom") && format.containsKey("crop-top"))
                format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1 else format.getInteger(MediaFormat.KEY_HEIGHT)
            onVideoSize(w, h)
        }
    }

    /** Stacca il decoder dallo stato condiviso (veloce); stop/release si fanno dopo, con release(), fuori dal lock. */
    private fun detachCodecLocked(): Detached? {
        val c = codec ?: return null
        val t = codecThread
        codec = null
        codecThread = null
        freeInputs.clear()
        pending.clear()
        stats.decoderName = "-"
        return Detached(c, t)
    }

    /** Ferma e rilascia un decoder staccato. Da chiamare SENZA il lock (stop() attende i callback del codec). */
    private fun release(d: Detached?) {
        if (d == null) return
        try { d.codec.stop() } catch (_: Exception) {}
        try { d.codec.release() } catch (_: Exception) {}
        d.thread?.quitSafely()
        Log.i(TAG, "decoder rilasciato")
    }
}
