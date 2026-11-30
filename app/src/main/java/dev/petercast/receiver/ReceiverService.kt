package dev.petercast.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Surface
import dev.petercast.receiver.airplay.AirPlayController
import dev.petercast.receiver.airplay.AirPlayNative
import dev.petercast.receiver.cast.CastDiscovery
import dev.petercast.receiver.cast.CastPlayer
import dev.petercast.receiver.cast.CastServer
import dev.petercast.receiver.cast.CastTls
import dev.petercast.receiver.discovery.NsdAdvertiser
import dev.petercast.receiver.media.AudioPipeline
import dev.petercast.receiver.media.AvClock
import dev.petercast.receiver.media.VideoPipeline
import dev.petercast.receiver.net.Hello
import dev.petercast.receiver.net.Packet
import dev.petercast.receiver.net.PairingManager
import dev.petercast.receiver.net.Protocol
import dev.petercast.receiver.net.SenderDownloadServer
import dev.petercast.receiver.net.StreamServer
import dev.petercast.receiver.util.NetUtils
import dev.petercast.receiver.util.Stats
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress

private const val TAG = "PeterCast/Service"

/**
 * Servizio in primo piano: possiede discovery mDNS, server TCP e pipeline media.
 * L'Activity si collega (bind) e fornisce solo la Surface; il ciclo di vita della rete
 * è quindi indipendente da rotazioni/ricreazioni della UI.
 */
class ReceiverService : Service(), StreamServer.Listener {

    enum class State { STOPPED, ADVERTISING, CONNECTED, ERROR }

    data class Status(
        val state: State,
        val serviceName: String?,
        val ip: String?,
        val port: Int,
        val peer: String?,
        val videoWidth: Int,
        val videoHeight: Int,
        val message: String,
        val pin: String = "",
        /** Indirizzo da cui il telefono scarica il sender (null se non incluso nella build). */
        val downloadUrl: String? = null,
        /** PIN AirPlay da mostrare durante l'abbinamento di un Mac/iPhone (null = nessuno). */
        val airplayPin: String? = null,
        /** true se il ricevitore AirPlay è attivo. */
        val airplay: Boolean = false,
    )

    interface StatusListener {
        fun onStatus(status: Status)
    }

    inner class LocalBinder : Binder() {
        val service: ReceiverService get() = this@ReceiverService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private val port = Protocol.DEFAULT_PORT

    val stats = Stats()
    private val clock = AvClock(targetLatencyUs = 60_000)
    private lateinit var video: VideoPipeline
    private lateinit var audio: AudioPipeline
    private lateinit var server: StreamServer
    private lateinit var nsd: NsdAdvertiser
    private lateinit var download: dev.petercast.receiver.net.SenderDownloadServer
    private lateinit var castDiscovery: CastDiscovery
    private lateinit var castServer: CastServer
    private lateinit var castPlayer: CastPlayer
    private lateinit var airplay: AirPlayController
    /** Sessione AirPlay in corso (ha lo schermo) e sessione sospesa da un'altra sorgente. */
    @Volatile private var airplayActive = false
    @Volatile private var airplaySuppressed = false
    private val clearAirplayPin = Runnable { publish(status.copy(airplayPin = null)) }
    /** Surface della SurfaceView (se la UI è visibile) e sorgente che la sta usando. */
    private var surface: Surface? = null
    @Volatile private var castActive = false
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile private var status = Status(State.STOPPED, null, null, port, null, 0, 0, "")
    private var statusListener: StatusListener? = null
    @Volatile var uiAttached = false
        private set

    private val statsLogger = object : Runnable {
        override fun run() {
            if (status.state == State.CONNECTED) Log.i("PeterCast/Stats", stats.snapshot())
            main.postDelayed(this, 5000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startInForeground()
        video = VideoPipeline(
            clock, stats,
            requestKeyframe = { server.current?.requestKeyframe() },
            onVideoSize = { w, h -> main.post { showVideoSize(w, h) } },
        )
        audio = AudioPipeline(clock, stats)
        nsd = NsdAdvertiser(this)
        PairingManager.init(prefsTokenStore())
        server = StreamServer(port, deviceName(), this, receiverId = receiverId())
        download = dev.petercast.receiver.net.SenderDownloadServer(this)
        castDiscovery = CastDiscovery(this)
        castPlayer = CastPlayer(castPlayerListener)
        castServer = CastServer(CastServer.DEFAULT_PORT, { CastTls.socketFactory() }, castCallbacks)
        airplay = AirPlayController(this, airplaySink)
        startReceiver()
        main.postDelayed(statsLogger, 5000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        stopReceiver()
        airplayExecutor.shutdown() // esegue comunque l'arresto AirPlay già accodato
        super.onDestroy()
    }

    // ---------- API per l'Activity ----------

    fun setStatusListener(l: StatusListener?) {
        statusListener = l
        l?.onStatus(status)
    }

    fun attachSurface(surface: Surface) {
        uiAttached = true
        this.surface = surface
        if (castActive) castPlayer.setSurface(surface) else video.setSurface(surface)
    }

    fun detachSurface() {
        uiAttached = false
        surface = null
        castPlayer.setSurface(null)
        video.setSurface(null)
    }

    fun disconnectCurrent() = server.disconnectCurrent()

    /** Stato reale della sessione PeterCast, indipendente dal Status che la UI riceve in modo asincrono. */
    fun hasActiveSession(): Boolean = server.current != null

    fun restartReceiver() {
        stopReceiver()
        startReceiver()
    }

    // ---------- Ciclo di vita rete ----------

    private fun startReceiver() {
        PairingManager.regenerate()
        status = status.copy(pin = PairingManager.pin)
        acquireWifiLock()
        try {
            server.start()
        } catch (e: IOException) {
            Log.e(TAG, "bind porta $port fallito", e)
            publish(status.copy(state = State.ERROR, message = "Porta $port occupata: ${e.message}"))
            return
        }
        val ip = NetUtils.primaryIpv4()
        // start() va chiamato anche senza Sender incluso: il server espone pure lo stato del Debug ADB.
        val servedByTv = ip != null && download.start()
        val url = if (servedByTv) "http://$ip:${SenderDownloadServer.DEFAULT_PORT}/" else SenderDownloadServer.PUBLIC_URL
        publish(status.copy(state = State.ADVERTISING, ip = ip, peer = null, message = "Pubblicazione mDNS…", downloadUrl = url))
        startCast()
        startAirPlay()
        nsd.register(deviceName(), Protocol.SERVICE_TYPE, port, NsdAdvertiser.defaultTxt(receiverId())) { name, err ->
            main.post {
                if (err != null) {
                    // Il server TCP resta attivo: ci si può collegare con --host IP anche senza mDNS.
                    publish(status.copy(message = "mDNS non disponibile ($err): usa l'IP"))
                } else if (status.state != State.CONNECTED) {
                    publish(status.copy(serviceName = name, message = "In attesa di un sender"))
                } else {
                    publish(status.copy(serviceName = name))
                }
            }
        }
    }

    private fun stopReceiver() {
        stopAirPlay()
        stopCast()
        download.stop()
        nsd.unregister()
        server.stop()
        audio.stop()
        video.reset()
        releaseWifiLock()
        publish(status.copy(state = State.STOPPED, peer = null, message = "Ricevitore fermo"))
    }

    // ---------- StreamServer.Listener (thread di rete) ----------

    override fun onSessionStarted(session: StreamServer.Session, hello: Hello) {
        // La sorgente più recente prende lo schermo: una sessione PeterCast ferma l'app Cast.
        if (castActive) castServer.stopApp()
        suspendAirPlay()
        stats.reset()
        clock.reset()
        // Senza audio: modalità latenza minima, ogni frame mostrato appena decodificato.
        clock.lowLatencyNoSync = hello.audio == null
        video.configureStream(hello.width, hello.height, hello.fps)
        if (hello.audio != null) audio.start(hello.audio) else audio.stop()
        session.requestKeyframe()
        main.post {
            publish(status.copy(
                state = State.CONNECTED, peer = "${hello.name} (${session.remote})",
                videoWidth = hello.width, videoHeight = hello.height,
                message = "Connesso: ${hello.name}",
            ))
            bringUiToFront()
        }
    }

    override fun onAuthFailure(remote: String, rateLimited: Boolean) {
        main.post {
            val msg = if (rateLimited || PairingManager.isLocked()) "Troppi tentativi da $remote: pairing sospeso, nuovo PIN"
                else "PIN errato da $remote"
            publish(status.copy(pin = PairingManager.pin, message = msg))
        }
    }

    override fun onPacket(session: StreamServer.Session, packet: Packet) {
        when (packet.type) {
            Protocol.T_VIDEO -> video.onAccessUnit(packet)
            Protocol.T_AUDIO -> audio.onFrame(packet)
        }
    }

    override fun onSessionEnded(session: StreamServer.Session, reason: String) {
        // Una sessione sostituita non deve fermare le pipeline della nuova.
        if (server.current != null && server.current !== session) return
        audio.stop()
        video.reset()
        clock.reset()
        Log.i("PeterCast/Stats", "fine sessione: ${stats.snapshot()}")
        main.post {
            publish(status.copy(
                state = if (server.isRunning) State.ADVERTISING else State.STOPPED,
                peer = null, message = "Disconnesso: $reason",
            ))
        }
    }

    // ---------- AirPlay (Mac, iPhone, iPad) ----------

    /** Avvio/arresto AirPlay fuori dal main thread; il thread termina da solo dopo 1 s di inattività. */
    private val airplayExecutor = java.util.concurrent.ThreadPoolExecutor(1, 1, 1, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue()) { r -> Thread(r, "petercast-apctl") }.apply { allowCoreThreadTimeOut(true) }

    private fun startAirPlay() {
        if (!airplay.isAvailable) {
            Log.w(TAG, "AirPlay non disponibile: ${AirPlayNative.loadError}")
            return
        }
        val name = deviceName()
        airplayExecutor.execute {
            val ok = airplay.start(name)
            main.post { publish(status.copy(airplay = ok)) }
        }
    }

    private fun stopAirPlay() {
        airplayExecutor.execute { airplay.stop() }
        endAirPlay()
    }

    /** Un'altra sorgente prende lo schermo: i dati AirPlay vengono ignorati finché il Mac non chiude. */
    private fun suspendAirPlay() {
        if (airplayActive) {
            airplaySuppressed = true
            airplayActive = false
            audio.stop()
        }
    }

    private fun endAirPlay() {
        val was = airplayActive
        airplayActive = false
        airplaySuppressed = false
        if (was) {
            audio.stop()
            video.reset()
            clock.reset()
            Log.i("PeterCast/Stats", "fine sessione AirPlay: ${stats.snapshot()}")
            main.post {
                if (server.current == null && !castActive) publish(status.copy(
                    state = if (server.isRunning) State.ADVERTISING else State.STOPPED, peer = null, message = "AirPlay terminato"))
            }
        }
    }

    fun airplayDevices(): Int = if (::airplay.isInitialized) airplay.registeredCount() else 0

    private val airplaySink = object : AirPlayController.Sink {
        override fun onAirPlayVideo(data: ByteArray, ptsUs: Long) {
            if (airplaySuppressed) return
            if (!airplayActive) {
                // Primo fotogramma: AirPlay prende lo schermo (la sorgente più recente vince).
                airplayActive = true
                if (server.current != null) server.disconnectCurrent()
                if (castActive) castServer.stopApp()
                stats.reset()
                clock.reset()
                // L'audio AirPlay ha un proprio orologio: video mostrato appena decodificato.
                clock.lowLatencyNoSync = true
                video.configureStream(1920, 1080, 60, VideoPipeline.MAX_PENDING_WITHOUT_KEYFRAME_REQUEST)
                main.post {
                    main.removeCallbacks(clearAirplayPin)
                    publish(status.copy(state = State.CONNECTED, peer = "AirPlay", airplayPin = null,
                        message = "AirPlay: ${lastAirPlayClient ?: "Mac/iPhone"}"))
                    bringUiToFront()
                }
            }
            video.onAccessUnit(Packet(Protocol.T_VIDEO, 0, ptsUs, data))
        }

        override fun onAirPlayAudioFormat(ct: Int, spf: Int) {
            if (airplaySuppressed) return
            when (ct) {
                AirPlayNative.AUDIO_AAC_ELD -> audio.start(dev.petercast.receiver.net.AudioConfig("aac-eld", 44100, 2,
                    samplesPerFrame = if (spf > 0) spf else 480, eld = true, asc = AirPlayController.ASC_AAC_ELD_44100_STEREO))
                AirPlayNative.AUDIO_AAC_LC -> audio.start(dev.petercast.receiver.net.AudioConfig("aac", 44100, 2,
                    samplesPerFrame = 1024, asc = AirPlayController.ASC_AAC_LC_44100_STEREO))
                else -> { audio.stop(); Log.w(TAG, "formato audio AirPlay ct=$ct non supportato (ALAC): solo video") }
            }
        }

        override fun onAirPlayAudio(data: ByteArray, ptsUs: Long) {
            if (airplayActive) audio.onFrame(Packet(Protocol.T_AUDIO, 0, ptsUs, data))
        }

        override fun onAirPlayVideoSize(width: Int, height: Int) {
            if (width > 0 && height > 0) main.post { showVideoSize(width, height) }
        }

        override fun onAirPlayStopped() = endAirPlay()

        override fun onAirPlayPin(pin: String) {
            main.post {
                publish(status.copy(airplayPin = pin, message = "AirPlay: inserisci sul Mac/iPhone il codice $pin"))
                bringUiToFront()
                main.removeCallbacks(clearAirplayPin)
                main.postDelayed(clearAirplayPin, 90_000)
            }
        }

        override fun onAirPlayClient(name: String) { lastAirPlayClient = name.take(40) }

        override fun onAirPlayVolume(db: Float) { Log.i(TAG, "volume AirPlay ${"%.1f".format(db)} dB") }
    }
    @Volatile private var lastAirPlayClient: String? = null

    // ---------- Google Cast (Moduli 2-3) ----------

    private fun startCast() {
        try {
            castServer.start()
        } catch (e: IOException) {
            Log.e(TAG, "porta Cast ${CastServer.DEFAULT_PORT} non disponibile: ${e.message}")
            return
        }
        castDiscovery.start(deviceName(), castServer.boundPort) { name, err ->
            if (err != null) Log.w(TAG, "mDNS Cast non disponibile: $err")
            else Log.i(TAG, "Cast pubblicato come '$name'")
        }
    }

    private fun stopCast() {
        castServer.stop()
        castDiscovery.stop()
        main.post { endCastPlayback() }
    }

    /** Main thread: libera il player Cast e restituisce la Surface alla pipeline PeterCast. */
    private fun endCastPlayback() {
        if (!castActive) return
        castActive = false
        castPlayer.release()
        castPlayer.setSurface(null)
        video.setSurface(surface)
        castDiscovery.updateAppRunning(false)
        if (server.current == null) {
            publish(status.copy(state = if (server.isRunning) State.ADVERTISING else State.STOPPED,
                peer = null, message = "Cast terminato"))
        }
    }

    private val castCallbacks = object : CastServer.Callbacks {
        override fun onLoad(url: String, contentType: String, startSec: Double, autoplay: Boolean) {
            main.post {
                // Cast prende lo schermo: chiude un'eventuale sessione PeterCast e la sua pipeline.
                if (server.current != null) server.disconnectCurrent()
                suspendAirPlay()
                audio.stop()
                video.setSurface(null)
                castActive = true
                castPlayer.setSurface(surface)
                castPlayer.load(url, startSec, autoplay)
                castDiscovery.updateAppRunning(true)
                val host = try { java.net.URI(url).host } catch (_: Exception) { null } ?: "?"
                publish(status.copy(state = State.CONNECTED, peer = "Google Cast",
                    message = "Cast: riproduzione da $host"))
                bringUiToFront()
            }
        }
        override fun onPlay() { main.post { castPlayer.play() } }
        override fun onPause() { main.post { castPlayer.pause() } }
        override fun onSeek(sec: Double) { main.post { castPlayer.seek(sec) } }
        override fun onStop() { main.post { castPlayer.release() } }
        override fun onVolume(level: Double, muted: Boolean) { main.post { castPlayer.setVolume(level, muted) } }
        override fun onAppStopped() { main.post { endCastPlayback() } }
        override fun positionSec(): Double = castPlayer.positionSec
        override fun durationSec(): Double? = castPlayer.durationSec
        override fun isPeerAllowed(addr: InetAddress): Boolean = isLocalNetwork(addr)
        override fun onSenderEvent(text: String) { Log.i(TAG, text) }
    }

    private val castPlayerListener = object : CastPlayer.Listener {
        override fun onState(state: String, idleReason: String?) {
            castServer.onPlayerState(state, idleReason)
            if (state == "IDLE") main.post { endCastPlayback() }
        }
        override fun onVideoSize(width: Int, height: Int) = showVideoSize(width, height)
    }

    /** Solo sender in rete locale: indirizzi privati RFC 1918, ULA/link-local IPv6, loopback (adb forward). */
    private fun isLocalNetwork(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress) return true
        if (a is Inet6Address) return (a.address[0].toInt() and 0xfe) == 0xfc
        return false
    }

    // ---------- abbinamento persistente ----------

    /** ID stabile del ricevitore (TXT "id" e HELLO_ACK): il sender lo usa per ritrovare questa TV. */
    fun receiverId(): String {
        val p = getSharedPreferences("petercast", Context.MODE_PRIVATE)
        return p.getString("receiver_id", null) ?: java.util.UUID.randomUUID().toString().replace("-", "")
            .also { p.edit().putString("receiver_id", it).apply() }
    }

    private fun prefsTokenStore() = object : PairingManager.TokenStore {
        private val p = getSharedPreferences("pairing", Context.MODE_PRIVATE)
        override fun load(): Map<String, Long> = p.all.mapNotNull { (k, v) -> (v as? Long)?.let { k to it } }.toMap()
        override fun save(tokens: Map<String, Long>) {
            val e = p.edit().clear()
            tokens.forEach { (k, v) -> e.putLong(k, v) }
            e.apply()
        }
    }

    fun trustedDevices(): Int = PairingManager.trustedCount() + airplayDevices()

    fun revokeTrustedDevices() {
        PairingManager.revokeAll()
        if (::airplay.isInitialized) airplay.revokeAll()
        server.disconnectCurrent()
        publish(status.copy(message = "Dispositivi abbinati revocati: alla prossima connessione serve il PIN"))
    }

    // ---------- helper ----------

    /** Main thread. Le misure vanno tenute nello stato: ogni suo aggiornamento le riapplica allo schermo. */
    private fun showVideoSize(width: Int, height: Int) = publish(status.copy(videoWidth = width, videoHeight = height))

    private fun publish(s: Status) {
        status = s
        if (Looper.myLooper() == Looper.getMainLooper()) statusListener?.onStatus(s)
        else main.post { statusListener?.onStatus(s) }
    }

    private fun bringUiToFront() {
        if (uiAttached) return
        // Fire OS 6/7: consentito. Fire OS 8 (API 30): serve SYSTEM_ALERT_WINDOW concesso via adb.
        try {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } catch (e: Exception) {
            Log.w(TAG, "impossibile portare la UI in primo piano: ${e.message}")
        }
    }

    private fun deviceName(): String {
        val n = Settings.Global.getString(contentResolver, "device_name")
        return (if (n.isNullOrBlank()) "Fire TV ${Build.MODEL}" else n).take(60)
    }

    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "petercast-wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWifiLock() {
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    private fun startInForeground() {
        val channelId = "petercast"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification: Notification = if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(channelId, "Ricevitore", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setContentTitle(getString(R.string.app_name))
            .setContentText("Ricevitore attivo sulla porta $port")
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(1, notification)
        }
    }
}
