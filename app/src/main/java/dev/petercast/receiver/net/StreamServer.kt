package dev.petercast.receiver.net

import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "PeterCast/Net"

/**
 * Server TCP a sessione singola.
 *
 * Sicurezza:
 *  - una connessione diventa sessione attiva SOLO dopo un HELLO valido con PIN corretto:
 *    un host qualsiasi della LAN non può interrompere lo stream in corso;
 *  - handshake entro [HANDSHAKE_TIMEOUT_MS], max [MAX_PENDING_PER_IP] handshake per IP e
 *    [MAX_PENDING_TOTAL] in totale (niente esaurimento di thread/memoria);
 *  - limiti di dimensione per tipo verificati prima di allocare (vedi Protocol.maxPayload);
 *  - sessione attiva chiusa dopo 6 s senza dati.
 */
class StreamServer(
    private val port: Int,
    private val receiverName: String,
    private val listener: Listener,
    private val requirePin: Boolean = true,
    /** ID stabile del ricevitore, restituito nell'HELLO_ACK (il sender lo usa per ricordare l'abbinamento). */
    private val receiverId: String? = null,
) {
    interface Listener {
        fun onSessionStarted(session: Session, hello: Hello)
        fun onPacket(session: Session, packet: Packet)
        fun onSessionEnded(session: Session, reason: String)
        fun onAuthFailure(remote: String, rateLimited: Boolean) {}
    }

    companion object {
        const val HANDSHAKE_TIMEOUT_MS = 3000
        const val SESSION_TIMEOUT_MS = 6000
        const val MAX_PENDING_TOTAL = 16
        const val MAX_PENDING_PER_IP = 4
        private const val DISMISS_LINGER_MS = 200L
        const val MAX_UNKNOWN_PACKETS = 16
    }

    private val running = AtomicBoolean(false)
    private val lock = Any()
    private val pendingTotal = AtomicInteger(0)
    private val pendingByIp = ConcurrentHashMap<String, AtomicInteger>()
    /** Scadenza ASSOLUTA dell'handshake: soTimeout si azzera a ogni byte (slowloris). */
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "petercast-watchdog").apply { isDaemon = true }
    }
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile var current: Session? = null
        private set

    val isRunning: Boolean get() = running.get()

    @Throws(IOException::class)
    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.receiveBufferSize = 1 shl 20
            ss.bind(InetSocketAddress(port), 32)
        } catch (e: IOException) {
            running.set(false)
            ss.close()
            throw e
        }
        serverSocket = ss
        acceptThread = Thread({ acceptLoop(ss) }, "petercast-accept").also { it.start() }
        Log.i(TAG, "in ascolto su TCP $port (PIN ${if (requirePin) "obbligatorio" else "disattivato"})")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
        current?.close("ricevitore fermato")
        current = null
        acceptThread?.interrupt()
        acceptThread = null
        Log.i(TAG, "server fermato")
    }

    fun disconnectCurrent() {
        current?.dismiss("disconnesso dall'utente")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val socket = try {
                ss.accept()
            } catch (e: SocketException) {
                if (running.get()) Log.w(TAG, "accept fallita: ${e.message}")
                break
            } catch (e: IOException) {
                Log.w(TAG, "accept fallita: ${e.message}")
                continue
            }
            val ip = socket.inetAddress.hostAddress ?: "?"
            val perIp = pendingByIp.getOrPut(ip) { AtomicInteger(0) }
            if (pendingTotal.get() >= MAX_PENDING_TOTAL || perIp.get() >= MAX_PENDING_PER_IP) {
                Log.w(TAG, "troppi handshake in corso (totale ${pendingTotal.get()}, $ip ${perIp.get()}): connessione rifiutata")
                try { socket.close() } catch (_: IOException) {}
                continue
            }
            pendingTotal.incrementAndGet()
            perIp.incrementAndGet()
            Session(socket, ip).start()
        }
    }

    /** La sessione autenticata diventa quella attiva e chiude la precedente. */
    private fun promote(s: Session) {
        val old: Session?
        synchronized(lock) {
            old = current
            current = s
        }
        old?.close("sostituita da ${s.remote}")
    }

    inner class Session(private val socket: Socket, val remote: String) {
        private val closed = AtomicBoolean(false)
        private val handshakePending = AtomicBoolean(true)
        @Volatile private var started = false
        private val writer: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "petercast-writer").apply { isDaemon = true }
        }
        @Volatile var hello: Hello? = null
            private set

        fun start() {
            watchdog.schedule({
                if (handshakePending.get()) close("handshake non completato entro ${HANDSHAKE_TIMEOUT_MS / 1000} s (scadenza assoluta)")
            }, HANDSHAKE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            Thread({ readLoop() }, "petercast-reader").start()
        }

        private fun endHandshake() {
            if (handshakePending.compareAndSet(true, false)) {
                pendingTotal.decrementAndGet()
                pendingByIp[remote]?.let { if (it.decrementAndGet() <= 0) pendingByIp.remove(remote, it) }
            }
        }

        /** Errore inviato in modo sincrono prima della chiusura (il writer verrebbe chiuso subito). */
        private fun sendErrorNow(code: String, msg: String) {
            try {
                socket.getOutputStream().write(encodePacket(Protocol.T_ERROR, 0, 0, errorPayload(code, msg)))
            } catch (_: IOException) {}
        }

        private fun errorPayload(code: String, msg: String): ByteArray =
            JSONObject().put("code", code).put("message", msg).toString().toByteArray(Charsets.UTF_8)

        /** Chiusura voluta dalla TV: senza avviso il sender la scambia per rete persa e si ricollega da solo. */
        fun dismiss(reason: String) {
            send(Protocol.T_ERROR, 0, 0, errorPayload("closed", "trasmissione chiusa dal televisore"))
            // Chiudendo subito, il reset della connessione puo' arrivare al sender prima che legga l'avviso.
            Thread.sleep(DISMISS_LINGER_MS)
            close(reason)
        }

        private fun readLoop() {
            var reason = "fine stream"
            try {
                socket.tcpNoDelay = true
                socket.receiveBufferSize = 1 shl 20
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 1 shl 16))

                val first = input.readPacket()
                if (first.type != Protocol.T_HELLO) throw ProtocolException("atteso HELLO, ricevuto 0x%02x".format(first.type))
                val h = try {
                    Hello.parse(first.payload)
                } catch (e: ProtocolException) {
                    sendErrorNow("bad_hello", e.message ?: "HELLO non valido")
                    throw e
                }
                var issuedToken: String? = null
                if (requirePin) {
                    // Token valido = dispositivo già abbinato: nessun PIN. Altrimenti si verifica il PIN
                    // e, se corretto, si rilascia un nuovo token per i collegamenti successivi.
                    val tokenResult = h.token?.let { PairingManager.verifyToken(it, remote) }
                    val viaToken = tokenResult == PairingManager.Result.OK
                    if (!viaToken && h.token != null && h.pin.isNullOrEmpty()) {
                        // Token revocato/sconosciuto e nessun PIN: il sender deve chiedere di nuovo il PIN.
                        val limited = tokenResult == PairingManager.Result.RATE_LIMITED
                        sendErrorNow(if (limited) "rate_limited" else "auth", if (limited) "troppi tentativi, riprova tra qualche minuto" else "abbinamento non valido: inserisci il PIN")
                        listener.onAuthFailure(remote, limited)
                        throw ProtocolException("token non valido da $remote")
                    }
                    if (!viaToken) when (PairingManager.verify(h.pin, remote)) {
                        PairingManager.Result.OK -> issuedToken = PairingManager.issueToken()
                        PairingManager.Result.BAD_PIN -> {
                            sendErrorNow("auth", "PIN errato o mancante")
                            listener.onAuthFailure(remote, false)
                            throw ProtocolException("PIN errato da $remote")
                        }
                        PairingManager.Result.RATE_LIMITED -> {
                            sendErrorNow("rate_limited", "troppi tentativi, riprova tra qualche minuto")
                            listener.onAuthFailure(remote, true)
                            throw ProtocolException("tentativi limitati per $remote")
                        }
                    }
                }
                endHandshake()
                hello = h
                val ackJson = JSONObject().put("name", receiverName).put("proto", Protocol.VERSION)
                receiverId?.let { ackJson.put("id", it) }
                issuedToken?.let { ackJson.put("token", it) }
                val ack = ackJson.toString().toByteArray(Charsets.UTF_8)
                // L'ACK va accodato PRIMA di rendere corrente la sessione: dopo promote() la pipeline video
                // può chiedere subito un keyframe a questa sessione, e REQ_KEYFRAME non deve precedere l'ACK
                // (la coda di scrittura della sessione è FIFO).
                send(Protocol.T_HELLO_ACK, 0, 0, ack)
                promote(this)
                started = true
                socket.soTimeout = SESSION_TIMEOUT_MS
                Log.i(TAG, "HELLO da '${h.name}' ${h.width}x${h.height}@${h.fps} audio=${h.audio}")
                listener.onSessionStarted(this, h)

                var unknown = 0
                while (!closed.get()) {
                    val p = input.readPacket()
                    when (p.type) {
                        Protocol.T_VIDEO, Protocol.T_AUDIO -> listener.onPacket(this, p)
                        Protocol.T_PING -> send(Protocol.T_PONG, 0, p.ptsUs, p.payload)
                        Protocol.T_BYE -> { reason = "BYE dal sender"; break }
                        Protocol.T_HELLO -> throw ProtocolException("HELLO duplicato")
                        else -> if (++unknown > MAX_UNKNOWN_PACKETS) throw ProtocolException("troppi pacchetti sconosciuti")
                    }
                }
            } catch (e: SocketTimeoutException) {
                reason = if (started) "timeout (nessun dato da 6 s)" else "handshake non completato entro ${HANDSHAKE_TIMEOUT_MS / 1000} s"
            } catch (e: EOFException) {
                reason = "connessione chiusa dal sender"
            } catch (e: ProtocolException) {
                reason = "errore protocollo: ${e.message}"
            } catch (e: IOException) {
                reason = if (closed.get()) "chiusa localmente" else "errore I/O: ${e.message}"
            } catch (e: org.json.JSONException) {
                reason = "HELLO non valido: ${e.message}"
            } catch (e: RuntimeException) {
                reason = "errore inatteso: ${e.javaClass.simpleName}"
                Log.e(TAG, "eccezione nella sessione $remote", e)
            } finally {
                endHandshake()
            }
            close(reason)
        }

        fun send(type: Int, flags: Int, ptsUs: Long, payload: ByteArray) {
            if (closed.get()) return
            val bytes = encodePacket(type, flags, ptsUs, payload)
            try {
                writer.execute {
                    try {
                        socket.getOutputStream().write(bytes)
                    } catch (e: IOException) {
                        close("errore in scrittura: ${e.message}")
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // sessione in chiusura
            }
        }

        fun requestKeyframe() = send(Protocol.T_REQ_KEYFRAME, 0, 0, ByteArray(0))

        fun close(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            Log.i(TAG, "sessione $remote chiusa: $reason")
            try { socket.close() } catch (_: IOException) {}
            writer.shutdownNow()
            synchronized(lock) { if (current === this) current = null }
            // Le connessioni mai autenticate non toccano le pipeline della sessione attiva.
            if (started) listener.onSessionEnded(this, reason)
        }
    }
}
