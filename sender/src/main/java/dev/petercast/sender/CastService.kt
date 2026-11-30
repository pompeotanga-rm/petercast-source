package dev.petercast.sender

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

private const val TAG = "PeterCast/Sender"

/**
 * Servizio in primo piano (tipo mediaProjection) che:
 *  1. ottiene la MediaProjection (consenso dell'utente già dato nell'Activity);
 *  2. prepara la cattura dell'audio di riproduzione (facoltativa);
 *  3. si collega al ricevitore e invia HELLO con il PIN: su T_ERROR si ferma e mostra il motivo;
 *  4. codifica lo schermo in H.264 (encoder hardware, input Surface, niente B-frame, SPS/PPS su ogni IDR)
 *     e l'audio in AAC-LC, inviando le access unit con PTS monotoni;
 *  5. risponde a REQ_KEYFRAME con un IDR immediato e invia PING ogni 2 s;
 *  6. se la rete cade (es. ci si allontana dal Wi-Fi) NON si ferma: mantiene cattura ed encoder e ritenta la
 *     connessione ogni 2 s per 2 minuti, riprendendo con un IDR appena il televisore torna raggiungibile;
 *  7. segue la rotazione del telefono: verticale/orizzontale cambiano risoluzione dell'encoder e del display virtuale,
 *     cosi' sulla TV l'immagine riempie sempre lo schermo nel modo giusto.
 */
class CastService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_PIN = "pin"
        const val EXTRA_STOP_AFTER_S = "stop_after_s"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_RECEIVER_ID = "receiver_id"
        const val EXTRA_RECEIVER_NAME = "receiver_name"
        const val ACTION_STOP = "dev.petercast.sender.STOP"
        private const val NOTIF_ID = 1
        @Volatile private var tileHooked = false

        /** Aggiorna il riquadro delle Impostazioni rapide a ogni cambio di stato (una sola registrazione). */
        fun registerTileRefresh(ctx: Context) {
            if (tileHooked) return
            tileHooked = true
            CastState.observe { PeterCastTileService.requestRefresh(ctx) }
        }
        private const val CHANNEL = "cast"
    }

    private val main = Handler(Looper.getMainLooper())
    private val control = Executors.newSingleThreadExecutor { r -> Thread(r, "petercast-control") }
    private val running = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    /** ReentrantLock (non synchronized): lo stop puo' rinunciare al BYE se un invio e' bloccato dalla rete. */
    private val writeLock = ReentrantLock()
    private val reconnecting = AtomicBoolean(false)
    /** Dopo una (ri)connessione si invia video solo a partire da un IDR: la TV riparte subito pulita. */
    @Volatile private var needKeyframe = true
    @Volatile private var host = ""
    @Volatile private var port = PeterCastProtocol.DEFAULT_PORT
    @Volatile private var pin = ""
    @Volatile private var audioReady = false
    @Volatile private var capW = 0
    @Volatile private var capH = 0
    @Volatile private var dpi = 0

    @Volatile private var socket: Socket? = null
    private var quality = Quality.DEFAULT
    private val fps: Int get() = quality.fps
    private var token: String? = null
    private var receiverId: String? = null
    private var receiverName: String? = null
    private val pairings by lazy { Pairings(this) }
    @Volatile private var out: OutputStream? = null
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var videoCodec: MediaCodec? = null
    @Volatile private var audioCodec: MediaCodec? = null
    @Volatile private var audioRecord: AudioRecord? = null


    override fun onCreate() {
        super.onCreate()
        registerTileRefresh(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            requestStop("Trasmissione interrotta", error = false)
            return START_NOT_STICKY
        }
        // Android 10+: il servizio mediaProjection deve essere in primo piano PRIMA di getMediaProjection().
        startForeground(NOTIF_ID, buildNotification("Avvio della trasmissione…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        if (intent == null || !running.compareAndSet(false, true)) return START_NOT_STICKY
        stopping.set(false)
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        port = intent.getIntExtra(EXTRA_PORT, PeterCastProtocol.DEFAULT_PORT)
        pin = intent.getStringExtra(EXTRA_PIN).orEmpty()
        reconnecting.set(false)
        val stopAfter = intent.getIntExtra(EXTRA_STOP_AFTER_S, 0)
        quality = Quality.fromKey(intent.getStringExtra(EXTRA_QUALITY))
        receiverId = intent.getStringExtra(EXTRA_RECEIVER_ID)
        receiverName = intent.getStringExtra(EXTRA_RECEIVER_NAME)
        token = intent.getStringExtra(EXTRA_TOKEN) ?: pairings.token(receiverId)
        CastState.update { CastState.Snapshot(CastState.Phase.CONNECTING, "Connessione a $host…", "$host:$port") }
        val h = host
        val p = port
        Thread({ runCast(resultCode, data, h, p) }, "petercast-cast").start()
        if (BuildConfig.DEBUG && stopAfter > 0) {
            main.postDelayed({ requestStop("Fine trasmissione di test", error = false) }, stopAfter * 1000L)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        requestStop("Servizio terminato", error = false)
        control.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ sessione

    private fun runCast(resultCode: Int, data: Intent?, host: String, port: Int) {
        try {
            if (resultCode != Activity.RESULT_OK || data == null) throw CastException("Permesso di cattura dello schermo negato")
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val mp = mpm.getMediaProjection(resultCode, data) ?: throw CastException("Impossibile avviare la cattura dello schermo")
            projection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { requestStop("Cattura interrotta dal sistema", error = false) }
            }, main)

            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
            val (w, h) = PeterCastProtocol.captureSize(dm.widthPixels, dm.heightPixels, quality.maxLong, quality.maxShort)
            capW = w
            capH = h
            dpi = dm.densityDpi

            audioReady = setupAudio(mp)
            connect(host, port, w, h, audioReady)
            startVideo(mp, w, h, dm.densityDpi)
            main.post { getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main) }
            CastState.update { it.copy(phase = CastState.Phase.CASTING, message = "In trasmissione verso $host (${w}x$h${if (audioReady) " + audio" else ", senza audio"})", audio = audioReady) }
            Log.i(TAG, "trasmissione avviata verso $host:$port ${w}x$h@$fps audio=$audioReady")
            updateNotification("In trasmissione verso $host")
            startThreads(audioReady)
        } catch (e: CastException) {
            Log.w(TAG, "trasmissione non avviata: ${e.message}")
            requestStop(e.message ?: "Errore", error = true)
        } catch (e: Exception) {
            Log.e(TAG, "errore di avvio", e)
            requestStop("Errore: ${e.message ?: e.javaClass.simpleName}", error = true)
        }
    }

    /** [retryable] = errore di rete (si puo' ritentare); false = rifiuto del ricevitore (PIN, incompatibilita'). */
    private class CastException(msg: String, val retryable: Boolean = false) : Exception(msg)

    private fun connect(host: String, port: Int, w: Int, h: Int, audio: Boolean) {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.sendBufferSize = 1 shl 20
            s.connect(InetSocketAddress(host, port), 4000)
        } catch (e: IOException) {
            s.close()
            throw CastException("Ricevitore non raggiungibile ($host:$port): ${e.message}", retryable = true)
        }
        socket = s   // per poterlo chiudere durante l'handshake; i flussi A/V scrivono solo dopo l'HELLO_ACK (out)
        val o = s.getOutputStream()
        s.soTimeout = 5000
        val name = (android.provider.Settings.Global.getString(contentResolver, "device_name") ?: Build.MODEL).take(48)
        val input = DataInputStream(BufferedInputStream(s.getInputStream()))
        val first = try {
            o.write(PeterCastProtocol.encode(PeterCastProtocol.T_HELLO, 0, nowUs(),
                PeterCastProtocol.hello(name, pin, w, h, fps, audio, token)))
            PeterCastProtocol.read(input)
        } catch (e: SocketTimeoutException) {
            try { s.close() } catch (_: IOException) {}
            throw CastException("Il ricevitore non risponde (versione incompatibile?)", retryable = true)
        } catch (e: IOException) {
            try { s.close() } catch (_: IOException) {}
            throw CastException("Connessione interrotta durante l'abbinamento: ${e.message}", retryable = true)
        }
        when (first.type) {
            PeterCastProtocol.T_HELLO_ACK -> onHelloAck(first.payload, host, port)
            PeterCastProtocol.T_ERROR -> {
                val (code, text) = PeterCastProtocol.errorMessage(first.payload)
                Log.w(TAG, "rifiutato dal ricevitore: $code")
                if (code == "auth" && token != null) {
                    // Abbinamento revocato sulla TV (o TV reinstallata): si torna al PIN.
                    pairings.forgetToken(receiverId)
                    CastState.update { it.copy(needPin = true) }
                }
                try { s.close() } catch (_: IOException) {}
                // "rate_limited": il televisore ha sospeso gli abbinamenti per qualche minuto, si puo' ritentare
                throw CastException(text, retryable = code == "rate_limited")
            }
            else -> {
                try { s.close() } catch (_: IOException) {}
                throw CastException("Risposta inattesa dal ricevitore (0x%02x)".format(first.type))
            }
        }
        // Il ricevitore risponde ai PING ogni 2 s: 6 s di silenzio = connessione persa (si passa alla riconnessione).
        s.soTimeout = 6_000
        needKeyframe = true
        out = o
        Thread({ readLoop(input, s) }, "petercast-rx").start()
    }

    /**
     * Rete persa (Wi-Fi debole, telefono in un'altra stanza, TV riavviata): la trasmissione resta attiva, cattura ed
     * encoder continuano (i frame vengono scartati) e si ritenta la connessione ogni 2 s per 2 minuti.
     */
    private fun connectionLost(reason: String) {
        if (!running.get() || stopping.get()) return
        if (!reconnecting.compareAndSet(false, true)) return
        Log.w(TAG, "connessione persa ($reason): riconnessione in corso")
        val s = socket
        out = null
        socket = null
        try { s?.close() } catch (_: IOException) {}
        CastState.update { it.copy(phase = CastState.Phase.CONNECTING, message = "Connessione con il televisore persa: nuovo tentativo…") }
        updateNotification("Connessione persa: nuovo tentativo…")
        Thread({ reconnectLoop() }, "petercast-reconnect").start()
    }

    private fun reconnectLoop() {
        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
        var attempt = 0
        while (running.get() && !stopping.get() && System.nanoTime() < deadline) {
            attempt++
            try {
                connect(host, port, capW, capH, audioReady)
                reconnecting.set(false)
                requestKeyframe()
                Log.i(TAG, "riconnesso a $host:$port al tentativo $attempt")
                CastState.update { it.copy(phase = CastState.Phase.CASTING, message = "Riconnesso a $host") }
                updateNotification("In trasmissione verso $host")
                return
            } catch (e: CastException) {
                Log.i(TAG, "tentativo $attempt di riconnessione fallito: ${e.message}")
                if (!e.retryable) {
                    reconnecting.set(false)
                    requestStop(e.message ?: "Connessione rifiutata", error = true)
                    return
                }
                CastState.update { it.copy(message = "Connessione con il televisore persa: nuovo tentativo ($attempt)…") }
            } catch (e: Exception) {
                Log.w(TAG, "tentativo $attempt: ${e.message}")
            }
            try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
        }
        reconnecting.set(false)
        if (running.get() && !stopping.get()) {
            requestStop("Televisore non raggiungibile da 2 minuti: trasmissione interrotta. Controlla il Wi-Fi e riprova.", error = true)
        }
    }

    /** HELLO_ACK: salva l'eventuale token rilasciato dopo il PIN e l'ultimo ricevitore usato. */
    private fun onHelloAck(payload: ByteArray, host: String, port: Int) {
        val j = try { org.json.JSONObject(String(payload, Charsets.UTF_8)) } catch (_: Exception) { org.json.JSONObject() }
        val id = j.optString("id", "").takeIf { it.length in 8..64 && it.all { c -> c.isLetterOrDigit() } } ?: receiverId
        val name = j.optString("name", "").take(60).ifEmpty { receiverName ?: host }
        val newToken = j.optString("token", "").takeIf { it.length == 64 }
        if (id != null && newToken != null) {
            pairings.saveToken(id, newToken)
            token = newToken   // le riconnessioni automatiche usano il token, non il PIN (che puo' cambiare)
            Log.i(TAG, "abbinamento salvato per '$name'")
        }
        receiverId = id
        pairings.saveLast(Pairings.Receiver(id, host, port, name))
        CastState.update { it.copy(needPin = false) }
    }

    private fun readLoop(input: DataInputStream, s: Socket) {
        try {
            while (running.get() && socket === s) {
                val m = PeterCastProtocol.read(input)
                when (m.type) {
                    PeterCastProtocol.T_REQ_KEYFRAME -> requestKeyframe()
                    PeterCastProtocol.T_ERROR -> {
                        requestStop(PeterCastProtocol.errorMessage(m.payload).second, error = true)
                        return
                    }
                }
            }
        } catch (e: IOException) {
            if (running.get() && socket === s) connectionLost("lettura: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ video

    /** Impostazioni facoltative dell'encoder, dalla più spesso non supportata alla più importante. */
    private enum class Opt { PREPEND_HEADERS, PRIORITY, NO_B_FRAMES, REPEAT_FRAME }

    private fun videoFormat(w: Int, h: Int, opts: Set<Opt>): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, (w.toLong() * h * fps / 16).coerceIn(2_000_000, quality.maxBitrate.toLong()).toInt())
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 2f)
            // SPS/PPS su ogni IDR (se assente, li anteponiamo noi dal csd)
            if (Opt.PREPEND_HEADERS in opts) setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            if (Opt.PRIORITY in opts) setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Opt.NO_B_FRAMES in opts) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            // schermo fermo: ripete l'ultimo frame ogni 100 ms (lo stream resta vivo e chi si collega riceve subito immagini)
            if (Opt.REPEAT_FRAME in opts) setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }

    private fun startVideo(mp: MediaProjection, w: Int, h: Int, dpi: Int) {
        val (c, surface) = createEncoder(w, h)
        videoCodec = c
        virtualDisplay = mp.createVirtualDisplay("PeterCast", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
    }

    private fun createEncoder(w: Int, h: Int): Pair<MediaCodec, android.view.Surface> {
        // Prima tutte le opzioni; se l'encoder ne rifiuta una, si tolgono una alla volta (non tutte insieme).
        val attempts = listOf(
            Opt.values().toSet(),
            setOf(Opt.PRIORITY, Opt.NO_B_FRAMES, Opt.REPEAT_FRAME),
            setOf(Opt.NO_B_FRAMES, Opt.REPEAT_FRAME),
            setOf(Opt.REPEAT_FRAME),
            emptySet(),
        )
        var lastError: Exception? = null
        for (opts in attempts) {
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                c.configure(videoFormat(w, h, opts), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = c.createInputSurface()
                c.start()
                Log.i(TAG, "encoder ${c.name} avviato ${w}x$h, opzioni=${opts.joinToString(",").ifEmpty { "nessuna" }}")
                return c to surface
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "encoder ${c.name}: opzioni ${opts.joinToString(",")} rifiutate: ${e.message}")
                try { c.release() } catch (_: Exception) {}
            }
        }
        throw CastException("Encoder video non disponibile: ${lastError?.message}")
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !running.get()) return
            try { control.execute { checkRotation() } } catch (_: java.util.concurrent.RejectedExecutionException) {}
        }
    }

    /** Telefono ruotato: nuova risoluzione (es. 864x1920 -> 1920x864) per encoder e display virtuale. */
    private fun checkRotation() {
        if (!running.get() || stopping.get()) return
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(dm) ?: return
        val (w, h) = PeterCastProtocol.captureSize(dm.widthPixels, dm.heightPixels, quality.maxLong, quality.maxShort)
        if (w == capW && h == capH) return
        val vd = virtualDisplay ?: return
        val (c, surface) = try { createEncoder(w, h) } catch (e: Exception) {
            Log.w(TAG, "rotazione: nuovo encoder non disponibile (${e.message}), resta ${capW}x$capH")
            return
        }
        val old = videoCodec
        videoCodec = c           // il thread video passa al nuovo encoder (SPS/PPS nuovi sul primo IDR)
        capW = w
        capH = h
        // Prima la superficie, poi le misure: e' il ridimensionamento a far ricalcolare ad Android il riquadro copiato.
        // Nell'ordine inverso puo' usare la vecchia superficie e lasciare l'immagine rimpicciolita e decentrata.
        vd.surface = surface
        vd.resize(w, h, dm.densityDpi)
        try { old?.stop() } catch (_: Exception) {}
        try { old?.release() } catch (_: Exception) {}
        Log.i(TAG, "rotazione: risoluzione ${w}x$h")
        CastState.update { it.copy(message = "In trasmissione verso $host (${w}x$h${if (audioReady) " + audio" else ", senza audio"})") }
    }

    private fun requestKeyframe() {
        try {
            videoCodec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: IllegalStateException) {}
    }

    private fun videoLoop() {
        val info = MediaCodec.BufferInfo()
        var cur: MediaCodec? = null
        var csd: ByteArray? = null
        while (running.get()) {
            val c = videoCodec ?: break
            if (c !== cur) { cur = c; csd = null }   // encoder sostituito (rotazione): nuovi SPS/PPS
            try {
                val idx = c.dequeueOutputBuffer(info, 100_000)
                if (idx < 0) continue
                val buf = c.getOutputBuffer(idx)
                if (buf != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.get(bytes)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        csd = bytes // SPS/PPS: inviati in testa al primo IDR se l'encoder non li ripete
                    } else {
                        val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        if (needKeyframe && !key) {
                            c.releaseOutputBuffer(idx, false)
                            continue
                        }
                        val cs = csd
                        val au = if (key && cs != null && !PeterCastProtocol.hasSps(bytes, 0, bytes.size)) cs + bytes else bytes
                        val flags = (if (key) PeterCastProtocol.F_KEYFRAME else 0) or
                            (if (key && PeterCastProtocol.hasSps(au, 0, au.size)) PeterCastProtocol.F_CONFIG else 0)
                        if (send(PeterCastProtocol.T_VIDEO, flags, info.presentationTimeUs, au)) {
                            if (key) needKeyframe = false
                            CastState.update { it.copy(videoFrames = it.videoFrames + 1) }
                        }
                    }
                }
                c.releaseOutputBuffer(idx, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            } catch (e: IllegalStateException) {
                // encoder fermato: per una rotazione si prosegue con quello nuovo, altrimenti e' lo stop
                if (videoCodec === c || !running.get()) break
            }
        }
    }

    // ------------------------------------------------------------------ audio

    /** Cattura l'audio riprodotto dalle app (non il microfono). Facoltativa: false = solo video. */
    private fun setupAudio(mp: MediaProjection): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "audio disattivato: permesso non concesso")
            return false
        }
        return try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48000)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(minBuf * 2, 16384))
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                Log.w(TAG, "AudioRecord non inizializzato: solo video")
                return false
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            enc.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            rec.startRecording()
            audioRecord = rec
            audioCodec = enc
            true
        } catch (e: Exception) {
            Log.w(TAG, "audio non disponibile, solo video: ${e.message}")
            false
        }
    }

    private fun audioLoop() {
        val rec = audioRecord ?: return
        val enc = audioCodec ?: return
        val pcm = ByteArray(4096) // 1024 campioni stereo 16 bit
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n <= 0) continue
                val ptsUs = nowUs() - (n / 4) * 1_000_000L / 48000
                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    enc.getInputBuffer(inIdx)?.apply { clear(); put(pcm, 0, n) }
                    enc.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                }
                var outIdx = enc.dequeueOutputBuffer(info, 0)
                while (outIdx >= 0) {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        val b = enc.getOutputBuffer(outIdx)
                        if (b != null) {
                            val frame = ByteArray(info.size)
                            b.position(info.offset)
                            b.get(frame)
                            if (send(PeterCastProtocol.T_AUDIO, 0, info.presentationTimeUs, frame)) {
                                CastState.update { it.copy(audioFrames = it.audioFrames + 1) }
                            }
                        }
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                    outIdx = enc.dequeueOutputBuffer(info, 0)
                }
            }
        } catch (e: IllegalStateException) {
            // encoder rilasciato durante lo stop
        }
    }

    // ------------------------------------------------------------------ rete e ciclo di vita

    private fun startThreads(audio: Boolean) {
        Thread({ videoLoop() }, "petercast-video").start()
        if (audio) Thread({ audioLoop() }, "petercast-audio").start()
        Thread({
            try {
                while (running.get()) {
                    Thread.sleep(2000)
                    val t = nowUs()
                    send(PeterCastProtocol.T_PING, 0, t, ByteArray(8) { i -> (t shr (56 - 8 * i)).toByte() })
                }
            } catch (_: InterruptedException) {
            }
        }, "petercast-ping").start()
    }

    /**
     * Invia un pacchetto. Non lancia eccezioni: senza connessione (riconnessione in corso) il pacchetto e' scartato
     * e si restituisce false; un errore di scrittura avvia la riconnessione.
     */
    private fun send(type: Int, flags: Int, ptsUs: Long, payload: ByteArray): Boolean {
        val o = out ?: return false
        val pkt = PeterCastProtocol.encode(type, flags, ptsUs, payload)
        writeLock.lock()
        try {
            if (out !== o) return false
            o.write(pkt)
            return true
        } catch (e: IOException) {
            if (out === o) connectionLost("scrittura: ${e.message}")
            return false
        } finally {
            writeLock.unlock()
        }
    }

    private fun nowUs() = System.nanoTime() / 1000

    /** Arresto idempotente, eseguito fuori dal main thread (il BYE usa la rete). */
    private fun requestStop(reason: String, error: Boolean) {
        if (!stopping.compareAndSet(false, true)) return
        try {
            control.execute { doStop(reason, error) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            doStop(reason, error)
        }
    }

    private fun doStop(reason: String, error: Boolean) {
        val wasRunning = running.getAndSet(false)
        main.post { try { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) } catch (_: Exception) {} }
        val o = out
        if (wasRunning && !error && o != null) {
            // BYE solo se la rete risponde: se un invio e' bloccato (Wi-Fi perso) non si aspetta all'infinito.
            if (writeLock.tryLock(300, TimeUnit.MILLISECONDS)) {
                try { o.write(PeterCastProtocol.encode(PeterCastProtocol.T_BYE, 0, nowUs(), ByteArray(0))) } catch (_: IOException) {}
                finally { writeLock.unlock() }
            }
        }
        try { socket?.close() } catch (_: IOException) {}
        socket = null
        out = null
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { videoCodec?.stop() } catch (_: Exception) {}
        try { videoCodec?.release() } catch (_: Exception) {}
        videoCodec = null
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioCodec?.stop() } catch (_: Exception) {}
        try { audioCodec?.release() } catch (_: Exception) {}
        audioCodec = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        Log.i(TAG, "trasmissione terminata: $reason")
        CastState.update { it.copy(phase = if (error) CastState.Phase.ERROR else CastState.Phase.IDLE, message = reason) }
        main.post {
            // Se nel frattempo e' partita una nuova trasmissione, il servizio deve restare vivo.
            if (!running.get()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    // ------------------------------------------------------------------ notifica

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, CastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 1, Intent(this, SenderActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_sender)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_sender), getString(R.string.stop), stop).build())
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}
