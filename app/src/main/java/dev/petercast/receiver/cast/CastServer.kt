package dev.petercast.receiver.cast

import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

private const val TAG = "PeterCast/Cast"

/**
 * Ricevitore Cast v2 (canale di controllo): TCP 8009 → filtro IP → TLS → CastMessage protobuf
 * con payload JSON, instradati per namespace. Riproduce solo URL http/https non protetti tramite
 * il Default Media Receiver (CC1AD845).
 *
 * LIMITE NOTO E VOLUTO: alla challenge deviceauth risponde con AuthError (nessuna credenziale
 * di dispositivo Google). Per questo Chrome e Android "Trasmetti" (Pixel) chiudono la
 * connessione; funzionano i sender che non verificano l'autenticità (catt, pychromecast,
 * Home Assistant, VLC in alcune versioni).
 */
class CastServer(
    private val port: Int,
    private val sslFactory: () -> SSLSocketFactory,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onLoad(url: String, contentType: String, startSec: Double, autoplay: Boolean)
        fun onPlay()
        fun onPause()
        fun onSeek(sec: Double)
        fun onStop()
        fun onVolume(level: Double, muted: Boolean)
        fun onAppStopped()
        fun positionSec(): Double
        fun durationSec(): Double?
        /** true se il sender può collegarsi (es. stessa rete locale). */
        fun isPeerAllowed(addr: InetAddress): Boolean
        fun onSenderEvent(text: String) {}
    }

    /** Astrazione del sender collegato (socket reale o finto nei test). */
    abstract class Client(val peer: String) {
        val virtual: MutableSet<Pair<String, String>> = java.util.Collections.synchronizedSet(HashSet())
        abstract fun send(msg: CastMessage)
        abstract fun close()
    }

    companion object {
        const val DEFAULT_PORT = 8009
        val ALT_PORTS = listOf(8010, 8011, 8012)
        const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
        const val NS_DEVICEAUTH = "urn:x-cast:com.google.cast.tp.deviceauth"
        const val RECEIVER_ID = "receiver-0"
        const val DEFAULT_MEDIA_RECEIVER = "CC1AD845"
        const val MAX_CLIENTS = 8
        const val HANDSHAKE_TIMEOUT_MS = 5_000
        const val IDLE_TIMEOUT_MS = 30_000
        const val MAX_URL_LEN = 4096
        /** PAUSE=1 | SEEK=2 | STREAM_VOLUME=4 | STREAM_MUTE=8 */
        const val SUPPORTED_MEDIA_COMMANDS = 15

        /** Solo http/https verso host non loopback/link-local. Ritorna null se l'URL è ammesso. */
        fun rejectReason(url: String?): String? {
            if (url.isNullOrEmpty() || url.length > MAX_URL_LEN) return "URL mancante o troppo lungo"
            if (url.any { it == '\r' || it == '\n' || it == '\u0000' }) return "caratteri di controllo"
            val uri = try { URI(url) } catch (e: Exception) { return "URL non valido" }
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return "schema non ammesso: ${scheme ?: "(nessuno)"}"
            val host = uri.host?.trim('[', ']')?.lowercase() ?: return "URL senza host"
            if (host == "localhost" || host.endsWith(".localhost")) return "destinazione loopback"
            if (looksLikeIp(host)) {
                val a = try { InetAddress.getByName(host) } catch (e: Exception) { return "IP non valido" }
                if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isAnyLocalAddress || a.isMulticastAddress)
                    return "destinazione loopback/link-local non ammessa"
            }
            return null
        }

        private fun looksLikeIp(h: String) = h.contains(':') || h.all { it.isDigit() || it == '.' }
    }

    // --------------------------------------------------------------- stato (sotto lock)

    private val lock = Any()
    private var appSessionId: String? = null
    private var mediaSessionId = 0
    private var media: JSONObject? = null
    private var playerState = "IDLE"
    private var idleReason: String? = null
    private var volumeLevel = 1.0
    private var muted = false

    private val clients = CopyOnWriteArraySet<Client>()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    /** Un thread per sender, che termina 30 s dopo la fine della connessione (nessun thread residuo). */
    private val pool = java.util.concurrent.ThreadPoolExecutor(MAX_CLIENTS, MAX_CLIENTS, 30, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue()) { r -> Thread(r, "petercast-castcon") }.apply { allowCoreThreadTimeOut(true) }
    /** Invii avviati da eventi del player (main thread): la rete non va mai toccata dal main thread. */
    private val notifier = java.util.concurrent.ThreadPoolExecutor(1, 1, 30, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue()) { r -> Thread(r, "petercast-castntf") }.apply { allowCoreThreadTimeOut(true) }
    private val active = AtomicInteger(0)
    @Volatile var isRunning = false
        private set
    /** Porta effettivamente in ascolto (8009 se libera, altrimenti la prima libera tra le alternative). */
    @Volatile var boundPort = 0
        private set

    val transportId: String? get() = synchronized(lock) { appSessionId }

    // --------------------------------------------------------------- rete

    /**
     * Apre la porta 8009; se è occupata (es. Chromecast integrato di Google Play Services su Android TV /
     * Google TV) usa la prima libera tra 8010-8012. I sender la leggono dal record SRV mDNS.
     */
    fun start() {
        if (isRunning) return
        var last: IOException? = null
        val candidates = if (port == 0) listOf(0) else listOf(port) + ALT_PORTS.filter { it != port }
        for (p in candidates) {
            val ss = ServerSocket()
            try {
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(p), 16)
            } catch (e: IOException) {
                ss.close()
                last = e
                Log.w(TAG, "porta $p occupata: ${e.message}")
                continue
            }
            serverSocket = ss
            boundPort = ss.localPort
            isRunning = true
            acceptThread = Thread({ acceptLoop(ss) }, "petercast-castsrv").also { it.start() }
            Log.i(TAG, "ricevitore Cast in ascolto su TCP $boundPort (TLS)")
            return
        }
        throw last ?: IOException("nessuna porta Cast disponibile")
    }

    fun stop() {
        isRunning = false
        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
        clients.forEach { it.close() }
        clients.clear()
        acceptThread?.join(1000)
        acceptThread = null
        synchronized(lock) { resetAppLocked() }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (isRunning) {
            val s = try { ss.accept() } catch (e: IOException) { if (isRunning) Log.w(TAG, "accept: ${e.message}"); break }
            val addr = s.inetAddress
            if (!callbacks.isPeerAllowed(addr) || active.get() >= MAX_CLIENTS) {
                Log.w(TAG, "connessione Cast rifiutata da ${addr.hostAddress} (rete non locale o limite client)")
                try { s.close() } catch (_: IOException) {}
                continue
            }
            active.incrementAndGet()
            pool.execute {
                try { serve(s) } finally { active.decrementAndGet() }
            }
        }
    }

    private fun serve(raw: Socket) {
        val peer = raw.inetAddress.hostAddress ?: "?"
        val tls: SSLSocket
        try {
            raw.soTimeout = HANDSHAKE_TIMEOUT_MS
            raw.tcpNoDelay = true
            tls = sslFactory().createSocket(raw, peer, raw.port, true) as SSLSocket
            tls.useClientMode = false
            tls.startHandshake()
            tls.soTimeout = IDLE_TIMEOUT_MS
        } catch (e: IOException) {
            Log.i(TAG, "handshake TLS fallito con $peer: ${e.javaClass.simpleName}")
            try { raw.close() } catch (_: IOException) {}
            return
        }
        val out: OutputStream = BufferedOutputStream(tls.outputStream)
        val client = object : Client(peer) {
            override fun send(msg: CastMessage) {
                val f = CastMessage.frame(msg)
                synchronized(this) {
                    try { out.write(f); out.flush() } catch (e: IOException) { close() }
                }
            }
            override fun close() { try { tls.close() } catch (_: IOException) {} }
        }
        clients.add(client)
        Log.i(TAG, "sender Cast collegato: $peer")
        callbacks.onSenderEvent("Sender Cast collegato: $peer")
        try {
            val input = DataInputStream(tls.inputStream.buffered())
            while (isRunning) dispatch(client, CastMessage.readFrame(input))
        } catch (e: SocketTimeoutException) {
            Log.i(TAG, "$peer inattivo da ${IDLE_TIMEOUT_MS / 1000} s: chiuso")
        } catch (e: CastDecodeException) {
            Log.w(TAG, "$peer: ${e.message}")
        } catch (e: IOException) {
            Log.i(TAG, "sender Cast $peer disconnesso")
        } finally {
            clients.remove(client)
            client.close()
        }
    }

    // --------------------------------------------------------------- instradamento

    fun dispatch(client: Client, msg: CastMessage) {
        if (msg.namespace == NS_DEVICEAUTH) {
            Log.i(TAG, "${client.peer}: challenge deviceauth → AuthError (ricevitore non certificato Google)")
            client.send(CastMessage(msg.destinationId, msg.sourceId, NS_DEVICEAUTH, payloadBinary = CastMessage.deviceAuthError()))
            return
        }
        val text = msg.payloadUtf8 ?: return
        val data = try { JSONObject(text) } catch (e: JSONException) { return }
        when (msg.namespace) {
            NS_CONNECTION -> onConnection(client, msg, data)
            NS_HEARTBEAT -> if (data.optString("type") == "PING") reply(client, msg, JSONObject().put("type", "PONG"))
            NS_RECEIVER -> onReceiver(client, msg, data)
            NS_MEDIA -> onMedia(client, msg, data)
        }
    }

    private fun reply(client: Client, req: CastMessage, payload: JSONObject) =
        client.send(CastMessage(req.destinationId, req.sourceId, req.namespace, payloadUtf8 = payload.toString()))

    private fun requestId(d: JSONObject): Int {
        val v = d.opt("requestId")
        return if (v is Number && v.toLong() in 0..Int.MAX_VALUE.toLong()) v.toInt() else 0
    }

    private fun onConnection(client: Client, msg: CastMessage, d: JSONObject) {
        val key = msg.sourceId to msg.destinationId
        when (d.optString("type")) {
            "CONNECT" -> client.virtual.add(key)
            "CLOSE" -> client.virtual.remove(key)
        }
    }

    // --------------------------------------------------------------- receiver

    private fun receiverStatusLocked(): JSONObject {
        val apps = JSONArray()
        appSessionId?.let { sid ->
            apps.put(JSONObject()
                .put("appId", DEFAULT_MEDIA_RECEIVER).put("displayName", "Default Media Receiver")
                .put("isIdleScreen", false).put("launchedFromCloud", false)
                .put("namespaces", JSONArray().put(JSONObject().put("name", NS_MEDIA)))
                .put("sessionId", sid).put("transportId", sid).put("statusText", "PeterCast")
                .put("universalAppId", DEFAULT_MEDIA_RECEIVER))
        }
        return JSONObject().put("applications", apps).put("isActiveInput", true).put("isStandBy", false)
            .put("volume", JSONObject().put("controlType", "attenuation").put("level", volumeLevel)
                .put("muted", muted).put("stepInterval", 0.05))
    }

    private fun receiverStatus(rid: Int): JSONObject = synchronized(lock) {
        JSONObject().put("type", "RECEIVER_STATUS").put("requestId", rid).put("status", receiverStatusLocked())
    }

    private fun broadcastReceiverStatus() {
        val p = receiverStatus(0).toString()
        clients.forEach { it.send(CastMessage(RECEIVER_ID, "*", NS_RECEIVER, payloadUtf8 = p)) }
    }

    private fun applyVolume(v: JSONObject?) {
        if (v == null) return
        synchronized(lock) {
            (v.opt("level") as? Number)?.let { volumeLevel = it.toDouble().coerceIn(0.0, 1.0) }
            (v.opt("muted") as? Boolean)?.let { muted = it }
        }
        callbacks.onVolume(volumeLevel, muted)
    }

    private fun onReceiver(client: Client, msg: CastMessage, d: JSONObject) {
        val rid = requestId(d)
        when (d.optString("type")) {
            "GET_STATUS" -> reply(client, msg, receiverStatus(rid))
            "LAUNCH" -> {
                if (d.optString("appId") != DEFAULT_MEDIA_RECEIVER) {
                    reply(client, msg, JSONObject().put("type", "LAUNCH_ERROR").put("requestId", rid).put("reason", "NOT_FOUND"))
                    return
                }
                synchronized(lock) { if (appSessionId == null) appSessionId = UUID.randomUUID().toString() }
                reply(client, msg, receiverStatus(rid))
                broadcastReceiverStatus()
            }
            "STOP" -> {
                stopApp()
                reply(client, msg, receiverStatus(rid))
                broadcastReceiverStatus()
            }
            "SET_VOLUME" -> { applyVolume(d.optJSONObject("volume")); reply(client, msg, receiverStatus(rid)) }
            "GET_APP_AVAILABILITY" -> {
                val avail = JSONObject()
                d.optJSONArray("appId")?.let { arr ->
                    for (i in 0 until minOf(arr.length(), 32)) {
                        val id = arr.optString(i, null) ?: continue
                        avail.put(id, if (id == DEFAULT_MEDIA_RECEIVER) "APP_AVAILABLE" else "APP_UNAVAILABLE")
                    }
                }
                reply(client, msg, JSONObject().put("type", "GET_APP_AVAILABILITY").put("requestId", rid)
                    .put("responseType", "GET_APP_AVAILABILITY").put("availability", avail))
            }
        }
    }

    /** Ferma l'app Cast (anche quando un'altra sorgente, PeterCast o AirPlay, prende lo schermo). */
    fun stopApp() {
        val wasRunning = synchronized(lock) { val r = appSessionId != null; resetAppLocked(); r }
        if (wasRunning) {
            callbacks.onStop()
            callbacks.onAppStopped()
        }
    }

    private fun resetAppLocked() {
        appSessionId = null
        media = null
        playerState = "IDLE"
        idleReason = null
    }

    // --------------------------------------------------------------- media

    private fun mediaStatusLocked(): JSONArray {
        val m = media ?: return JSONArray()
        val st = JSONObject().put("mediaSessionId", mediaSessionId).put("playbackRate", 1)
            .put("playerState", playerState)
            .put("currentTime", Math.round(callbacks.positionSec() * 1000) / 1000.0)
            .put("supportedMediaCommands", SUPPORTED_MEDIA_COMMANDS)
            .put("volume", JSONObject().put("level", volumeLevel).put("muted", muted))
            .put("media", JSONObject(m.toString()).also { mm -> callbacks.durationSec()?.let { mm.put("duration", it) } })
        idleReason?.let { st.put("idleReason", it) }
        return JSONArray().put(st)
    }

    private fun sendMediaStatus(client: Client?, req: CastMessage?, rid: Int) {
        val (payload, tid) = synchronized(lock) {
            JSONObject().put("type", "MEDIA_STATUS").put("requestId", rid).put("status", mediaStatusLocked()) to appSessionId
        }
        if (client != null && req != null) reply(client, req, payload)
        if (tid == null) return
        val text = payload.put("requestId", 0).toString()
        for (c in clients) {
            if (c === client) continue
            val targets = synchronized(c.virtual) { c.virtual.filter { it.second == tid }.map { it.first } }
            for (sender in targets) c.send(CastMessage(tid, sender, NS_MEDIA, payloadUtf8 = text))
        }
    }

    /** Chiamato dal player: BUFFERING→PLAYING, fine file (FINISHED) o errore (ERROR). */
    fun onPlayerState(state: String, reason: String? = null) {
        synchronized(lock) {
            if (media == null) return
            playerState = state
            idleReason = if (state == "IDLE") reason else null
        }
        notifier.execute { sendMediaStatus(null, null, 0) }
    }

    private fun invalid(client: Client, msg: CastMessage, rid: Int, reason: String) =
        reply(client, msg, JSONObject().put("type", "INVALID_REQUEST").put("requestId", rid).put("reason", reason))

    private fun onMedia(client: Client, msg: CastMessage, d: JSONObject) {
        val rid = requestId(d)
        val tid = transportId
        if (tid == null || msg.destinationId != tid) { invalid(client, msg, rid, "INVALID_MEDIA_SESSION_ID"); return }
        when (d.optString("type")) {
            "LOAD" -> {
                val m = d.optJSONObject("media") ?: JSONObject()
                val url = m.optString("contentUrl", "").ifEmpty { m.optString("contentId", "") }
                val reason = rejectReason(url)
                if (reason != null) {
                    Log.w(TAG, "${client.peer}: LOAD rifiutato ($reason)")
                    reply(client, msg, JSONObject().put("type", "LOAD_FAILED").put("requestId", rid).put("reason", "INVALID_REQUEST"))
                    return
                }
                val contentType = m.optString("contentType", "").take(128)
                val streamType = m.optString("streamType", "BUFFERED").takeIf { it in setOf("BUFFERED", "LIVE", "NONE") } ?: "BUFFERED"
                val start = (d.opt("currentTime") as? Number)?.toDouble()?.takeIf { it >= 0 && it.isFinite() } ?: 0.0
                val autoplay = d.opt("autoplay") != false
                synchronized(lock) {
                    mediaSessionId++
                    media = JSONObject().put("contentId", url).put("contentType", contentType).put("streamType", streamType)
                        .put("metadata", m.optJSONObject("metadata") ?: JSONObject())
                    playerState = "BUFFERING"
                    idleReason = null
                }
                Log.i(TAG, "${client.peer}: LOAD $url ($contentType)")
                callbacks.onSenderEvent("Cast da ${client.peer}")
                callbacks.onLoad(url, contentType, start, autoplay)
                sendMediaStatus(client, msg, rid)
            }
            "GET_STATUS" -> sendMediaStatus(client, msg, rid)
            "PLAY", "PAUSE", "SEEK", "STOP", "SET_VOLUME" -> {
                if (synchronized(lock) { media } == null) { invalid(client, msg, rid, "INVALID_MEDIA_SESSION_ID"); return }
                when (d.optString("type")) {
                    "PLAY" -> { callbacks.onPlay(); synchronized(lock) { playerState = "PLAYING" } }
                    "PAUSE" -> { callbacks.onPause(); synchronized(lock) { playerState = "PAUSED" } }
                    "SEEK" -> (d.opt("currentTime") as? Number)?.toDouble()?.takeIf { it >= 0 && it.isFinite() }?.let { callbacks.onSeek(it) }
                    "STOP" -> { callbacks.onStop(); synchronized(lock) { playerState = "IDLE"; idleReason = "CANCELLED" } }
                    "SET_VOLUME" -> applyVolume(d.optJSONObject("volume"))
                }
                sendMediaStatus(client, msg, rid)
            }
            else -> invalid(client, msg, rid, "INVALID_COMMAND")
        }
    }
}
