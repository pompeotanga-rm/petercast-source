package dev.petercast.sender.adb

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/**
 * Client ADB minimale su TCP (porta 5555, "Debug ADB" della Fire TV), senza dipendenze esterne.
 *
 * Implementa solo cio' che serve a PeterCast: connessione autenticata con chiave RSA, comandi shell
 * e installazione di un APK in streaming (`exec:cmd package install -S`, Android 7+ / Fire OS 6+).
 * Protocollo: https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/protocol.txt
 *
 * Uso solo nella rete locale: la chiave privata resta nello storage privato dell'app e la TV la autorizza
 * una volta (dialogo "Consentire debug USB?"); si revoca dalle Opzioni sviluppatore della TV.
 */
class AdbClient private constructor(private val socket: Socket) : AutoCloseable {

    companion object {
        const val DEFAULT_PORT = 5555
        private const val CNXN = 0x4e584e43
        private const val AUTH = 0x48545541
        private const val OPEN = 0x4e45504f
        private const val OKAY = 0x59414b4f
        private const val CLSE = 0x45534c43
        private const val WRTE = 0x45545257
        private const val VERSION = 0x01000001
        private const val MAX_DATA = 256 * 1024
        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3
        private const val MAX_PAYLOAD_IN = 16 * 1024 * 1024

        /** Prefisso DigestInfo SHA-1: adbd verifica la firma del token come se fosse un digest SHA-1. */
        private val SHA1_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )

        /**
         * Connette e autentica. Se la chiave non e' ancora autorizzata, invia la chiave pubblica: la TV mostra
         * il dialogo di conferma e [onWaitingForUser] viene chiamato; si attende fino a [userTimeoutMs].
         */
        fun connect(
            host: String,
            port: Int = DEFAULT_PORT,
            keys: KeyPair,
            keyName: String = "petercast-sender",
            connectTimeoutMs: Int = 4000,
            userTimeoutMs: Int = 90_000,
            onWaitingForUser: () -> Unit = {},
        ): AdbClient {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), connectTimeoutMs)
                s.soTimeout = 10_000
                val c = AdbClient(s)
                c.handshake(keys, keyName, userTimeoutMs, onWaitingForUser)
                return c
            } catch (e: Exception) {
                try { s.close() } catch (_: IOException) {}
                throw e
            }
        }

        /** Chiave pubblica nel formato di adbd (struttura RSAPublicKey di mincrypt, base64 + nome). */
        fun androidPublicKey(pub: RSAPublicKey, name: String): ByteArray {
            val words = 2048 / 32
            require(pub.modulus.bitLength() <= 2048) { "chiave RSA > 2048 bit non supportata da adbd" }
            val n = pub.modulus
            val r32 = BigInteger.ONE.shiftLeft(32)
            val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32)
            val rr = BigInteger.ONE.shiftLeft(2048).modPow(BigInteger.valueOf(2), n)
            val buf = ByteBuffer.allocate(4 + 4 + words * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(words)
            buf.putInt(n0inv.toInt())
            putLittleEndianWords(buf, n, words)
            putLittleEndianWords(buf, rr, words)
            buf.putInt(pub.publicExponent.toInt())
            val b64 = Base64.getEncoder().encodeToString(buf.array())
            return "$b64 $name\u0000".toByteArray(Charsets.US_ASCII)
        }

        private fun putLittleEndianWords(buf: ByteBuffer, v: BigInteger, words: Int) {
            val mask = BigInteger.valueOf(0xFFFFFFFFL)
            var x = v
            repeat(words) {
                buf.putInt(x.and(mask).toLong().toInt())
                x = x.shiftRight(32)
            }
        }

        internal fun signToken(keys: KeyPair, token: ByteArray): ByteArray {
            val sig = Signature.getInstance("NONEwithRSA")
            sig.initSign(keys.private)
            sig.update(SHA1_PREFIX)
            sig.update(token)
            return sig.sign()
        }
    }

    private class Message(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output: OutputStream = socket.getOutputStream().buffered()
    private var maxData = 4096
    private var nextLocalId = 1

    /** Proprieta' annunciate dal dispositivo nel CNXN (es. "device::ro.product.model=AFTMM;..."). */
    var banner: String = ""
        private set

    private fun handshake(keys: KeyPair, keyName: String, userTimeoutMs: Int, onWaitingForUser: () -> Unit) {
        send(CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())
        var signatureSent = false
        var keySent = false
        while (true) {
            val m = read()
            when (m.command) {
                CNXN -> {
                    maxData = m.arg1.coerceIn(4096, MAX_DATA)
                    banner = String(m.data, Charsets.UTF_8).trimEnd('\u0000')
                    socket.soTimeout = 30_000
                    return
                }
                AUTH -> {
                    if (m.arg0 != AUTH_TOKEN) throw IOException("AUTH inatteso: tipo ${m.arg0}")
                    if (!signatureSent) {
                        signatureSent = true
                        send(AUTH, AUTH_SIGNATURE, 0, signToken(keys, m.data))
                    } else if (!keySent) {
                        // Chiave non ancora autorizzata: la TV chiede conferma all'utente.
                        keySent = true
                        send(AUTH, AUTH_RSAPUBLICKEY, 0, androidPublicKey(keys.public as RSAPublicKey, keyName))
                        socket.soTimeout = userTimeoutMs
                        onWaitingForUser()
                    } else {
                        throw AdbAuthRejected()
                    }
                }
                else -> throw IOException("risposta inattesa durante la connessione: ${cmdName(m.command)}")
            }
        }
    }

    /** Esegue `shell:<cmd>` e restituisce l'output completo. */
    fun shell(command: String): String {
        val out = ByteArrayOutputStream()
        openStream("shell:$command").use { st -> st.readAll(out) }
        return out.toString(Charsets.UTF_8.name())
    }

    /**
     * Installa (o aggiorna, -r) un APK inviandolo in streaming. [onProgress] riceve i byte inviati.
     * Restituisce l'output di `cmd package` ("Success" se riuscita).
     */
    fun install(apk: InputStream, size: Long, onProgress: (Long) -> Unit = {}): String {
        val out = ByteArrayOutputStream()
        openStream("exec:cmd package install -r -S $size").use { st ->
            val buf = ByteArray(maxData)
            var sent = 0L
            while (sent < size) {
                val n = apk.read(buf, 0, minOf(buf.size.toLong(), size - sent).toInt())
                if (n < 0) throw EOFException("APK piu' corto del previsto ($sent/$size)")
                st.write(buf, n)
                sent += n
                onProgress(sent)
            }
            st.readAll(out)
        }
        return out.toString(Charsets.UTF_8.name()).trim()
    }

    private fun openStream(service: String): Stream {
        val local = nextLocalId++
        send(OPEN, local, 0, (service + "\u0000").toByteArray())
        while (true) {
            val m = read()
            when {
                m.command == OKAY && m.arg1 == local -> return Stream(local, m.arg0)
                m.command == CLSE && m.arg1 == local -> throw IOException("servizio rifiutato dal dispositivo: $service")
                else -> continue   // messaggi di altri stream (non usati): ignorati
            }
        }
    }

    private inner class Stream(val local: Int, val remote: Int) : AutoCloseable {
        private var closed = false

        fun write(data: ByteArray, len: Int) {
            send(WRTE, local, remote, data.copyOf(len))
            // attende l'OKAY prima del pacchetto successivo (controllo di flusso di adb)
            while (true) {
                val m = read()
                if (m.arg1 != local) continue
                when (m.command) {
                    OKAY -> return
                    WRTE -> { pendingOutput.write(m.data); send(OKAY, local, remote, ByteArray(0)) }
                    CLSE -> { closed = true; throw IOException("il dispositivo ha chiuso lo stream durante l'invio") }
                }
            }
        }

        private val pendingOutput = ByteArrayOutputStream()

        fun readAll(out: ByteArrayOutputStream) {
            out.write(pendingOutput.toByteArray())
            while (!closed) {
                val m = read()
                if (m.arg1 != local) continue
                when (m.command) {
                    WRTE -> {
                        if (out.size() + m.data.size > MAX_PAYLOAD_IN) throw IOException("output troppo grande")
                        out.write(m.data)
                        send(OKAY, local, remote, ByteArray(0))
                    }
                    CLSE -> closed = true
                }
            }
        }

        override fun close() {
            if (!closed) {
                closed = true
                try { send(CLSE, local, remote, ByteArray(0)) } catch (_: IOException) {}
            }
        }
    }

    private fun send(cmd: Int, arg0: Int, arg1: Int, data: ByteArray) {
        val h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0
        for (b in data) sum += (b.toInt() and 0xFF)
        h.putInt(cmd).putInt(arg0).putInt(arg1).putInt(data.size).putInt(sum).putInt(cmd.inv())
        synchronized(output) {
            output.write(h.array())
            output.write(data)
            output.flush()
        }
    }

    private fun read(): Message {
        val h = ByteArray(24)
        input.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int
        val a0 = b.int
        val a1 = b.int
        val len = b.int
        b.int // checksum: non verificato (TCP garantisce l'integrita'; adbd recenti mandano 0)
        val magic = b.int
        if (magic != cmd.inv()) throw IOException("intestazione ADB non valida")
        if (len < 0 || len > MAX_PAYLOAD_IN) throw IOException("pacchetto ADB troppo grande ($len)")
        val data = ByteArray(len)
        input.readFully(data)
        return Message(cmd, a0, a1, data)
    }

    private fun cmdName(c: Int) = String(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(c).array(), Charsets.US_ASCII)

    override fun close() {
        try { socket.close() } catch (_: IOException) {}
    }
}

/** La TV ha rifiutato la chiave (dialogo negato o scaduto). */
class AdbAuthRejected : IOException("autorizzazione negata sulla TV")
