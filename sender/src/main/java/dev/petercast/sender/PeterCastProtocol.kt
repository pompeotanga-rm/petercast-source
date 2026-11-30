package dev.petercast.sender

import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException

/**
 * PeterCast v1 lato sender (vedi PROTOCOL.md). Stesso framing del ricevitore:
 * u16 magic 0x5043 | u8 type | u8 flags | i64 ptsUs | u32 length | payload.
 * La compatibilità con il ricevitore è verificata end-to-end in CI (tools/sender_e2e.sh).
 */
object PeterCastProtocol {
    const val MAGIC = 0x5043
    const val VERSION = 1
    const val DEFAULT_PORT = 7250
    const val SERVICE_TYPE = "_petercast._tcp"

    const val T_HELLO = 0x01
    const val T_VIDEO = 0x02
    const val T_AUDIO = 0x03
    const val T_PING = 0x04
    const val T_BYE = 0x05
    const val T_HELLO_ACK = 0x81
    const val T_REQ_KEYFRAME = 0x82
    const val T_ERROR = 0x83
    const val T_PONG = 0x84

    const val F_KEYFRAME = 0x01
    const val F_CONFIG = 0x02

    /** Limite di lettura per le risposte del ricevitore (sono tutte piccole). */
    const val MAX_INCOMING = 64 * 1024

    fun encode(type: Int, flags: Int, ptsUs: Long, payload: ByteArray, offset: Int = 0, len: Int = payload.size): ByteArray {
        val out = ByteArray(16 + len)
        out[0] = (MAGIC shr 8).toByte(); out[1] = MAGIC.toByte()
        out[2] = type.toByte(); out[3] = flags.toByte()
        for (i in 0 until 8) out[4 + i] = (ptsUs shr (56 - 8 * i)).toByte()
        out[12] = (len shr 24).toByte(); out[13] = (len shr 16).toByte(); out[14] = (len shr 8).toByte(); out[15] = len.toByte()
        System.arraycopy(payload, offset, out, 16, len)
        return out
    }

    class Message(val type: Int, val ptsUs: Long, val payload: ByteArray)

    fun read(input: DataInputStream): Message {
        val magic = input.readUnsignedShort()
        if (magic != MAGIC) throw IOException("risposta non PeterCast (magic 0x%04x)".format(magic))
        val type = input.readUnsignedByte()
        input.readUnsignedByte()
        val pts = input.readLong()
        val len = input.readInt()
        if (len < 0 || len > MAX_INCOMING) throw IOException("risposta troppo grande: $len")
        val p = ByteArray(len)
        input.readFully(p)
        return Message(type, pts, p)
    }

    fun hello(name: String, pin: String, width: Int, height: Int, fps: Int, audio: Boolean, token: String? = null): ByteArray =
        JSONObject()
            .put("name", name.take(48))
            .put("proto", VERSION)
            .apply { if (pin.isNotEmpty()) put("pin", pin) }
            .apply { if (token != null) put("token", token) }
            .put("video", JSONObject().put("codec", "h264").put("width", width).put("height", height).put("fps", fps))
            .put("audio", if (audio) JSONObject().put("codec", "aac").put("sampleRate", 48000).put("channels", 2) else JSONObject.NULL)
            .toString().toByteArray(Charsets.UTF_8)

    /** Messaggio per l'utente da un T_ERROR del ricevitore. */
    fun errorMessage(payload: ByteArray): Pair<String, String> {
        val j = try { JSONObject(String(payload, Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
        val code = j.optString("code", "unknown")
        val text = when (code) {
            "closed" -> "Trasmissione chiusa dal televisore."
            "auth" -> "PIN errato: controlla il codice a 6 cifre mostrato sul televisore."
            "rate_limited" -> "Troppi tentativi: il televisore ha sospeso l'accoppiamento. Attendi qualche minuto e usa il nuovo PIN."
            "bad_hello" -> "Ricevitore incompatibile o parametri non supportati (${j.optString("message")})."
            else -> "Il ricevitore ha rifiutato la connessione (${j.optString("message", code)})."
        }
        return code to text
    }

    /** Dimensioni di cattura: entro 1920x1080 (o 1080x1920), pari, proporzioni dello schermo. */
    fun captureSize(screenW: Int, screenH: Int, maxLong: Int = 1920, maxShort: Int = 1080): Pair<Int, Int> {
        val landscape = screenW >= screenH
        val (limW, limH) = if (landscape) maxLong to maxShort else maxShort to maxLong
        val scale = minOf(1.0, limW.toDouble() / screenW, limH.toDouble() / screenH)
        var w = (screenW * scale).toInt() and 0x7FFFFFFE
        var h = (screenH * scale).toInt() and 0x7FFFFFFE
        if (w < 16) w = 16
        if (h < 16) h = 16
        return w to h
    }

    /** true se l'access unit H.264 (Annex-B) contiene un SPS (NAL 7). */
    fun hasSps(d: ByteArray, off: Int, len: Int): Boolean {
        var i = off
        val end = off + len
        while (i + 3 < end) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                if ((d[i + 3].toInt() and 0x1F) == 7) return true
                i += 3
            } else i++
        }
        return false
    }
}
