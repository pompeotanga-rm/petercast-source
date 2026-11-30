package dev.petercast.receiver.net

import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException

/**
 * PeterCast v1 — protocollo binario minimale su TCP (vedi PROTOCOL.md).
 *
 * Header 16 byte, big-endian:
 *   u16 magic (0x5043 "PC") | u8 type | u8 flags | i64 ptsUs | u32 length
 * seguito da `length` byte di payload.
 */
object Protocol {
    const val MAGIC = 0x5043
    const val VERSION = 1
    const val HEADER_SIZE = 16
    /** Limite assoluto (difesa in profondità); i limiti reali sono per tipo, vedi [maxPayload]. */
    const val MAX_PAYLOAD = 4 * 1024 * 1024
    const val DEFAULT_PORT = 7250
    const val SERVICE_TYPE = "_petercast._tcp"

    // sender -> receiver
    const val T_HELLO = 0x01
    const val T_VIDEO = 0x02
    const val T_AUDIO = 0x03
    const val T_PING = 0x04
    const val T_BYE = 0x05

    // receiver -> sender
    const val T_HELLO_ACK = 0x81
    const val T_REQ_KEYFRAME = 0x82
    const val T_ERROR = 0x83
    const val T_PONG = 0x84

    const val F_KEYFRAME = 0x01
    const val F_CONFIG = 0x02

    /** Dimensione massima del payload per tipo: verificata PRIMA di allocare memoria. */
    fun maxPayload(type: Int): Int = when (type) {
        T_HELLO -> 4 * 1024
        T_VIDEO -> MAX_PAYLOAD          // AU 1080p60 a 20 Mbit/s: IDR tipico < 1 MiB
        T_AUDIO -> 8 * 1024             // frame AAC-LC: < 1 KiB
        T_PING, T_PONG -> 64
        T_BYE -> 0
        else -> 1024
    }
}

class Packet(val type: Int, val flags: Int, val ptsUs: Long, val payload: ByteArray) {
    val isKeyframe: Boolean get() = (flags and Protocol.F_KEYFRAME) != 0
}

class ProtocolException(msg: String) : IOException(msg)

fun DataInputStream.readPacket(): Packet {
    val magic = try {
        readUnsignedShort()
    } catch (e: EOFException) {
        throw e
    }
    if (magic != Protocol.MAGIC) throw ProtocolException("magic errato 0x%04x".format(magic))
    val type = readUnsignedByte()
    val flags = readUnsignedByte()
    val pts = readLong()
    val len = readInt()
    if (len < 0 || len > Protocol.maxPayload(type)) {
        throw ProtocolException("lunghezza payload non valida: $len per tipo 0x%02x".format(type))
    }
    val payload = ByteArray(len)
    readFully(payload)
    return Packet(type, flags, pts, payload)
}

fun encodePacket(type: Int, flags: Int, ptsUs: Long, payload: ByteArray): ByteArray {
    val out = ByteArray(Protocol.HEADER_SIZE + payload.size)
    out[0] = (Protocol.MAGIC shr 8).toByte()
    out[1] = Protocol.MAGIC.toByte()
    out[2] = type.toByte()
    out[3] = flags.toByte()
    for (i in 0 until 8) out[4 + i] = (ptsUs shr (56 - 8 * i)).toByte()
    val len = payload.size
    out[12] = (len shr 24).toByte()
    out[13] = (len shr 16).toByte()
    out[14] = (len shr 8).toByte()
    out[15] = len.toByte()
    System.arraycopy(payload, 0, out, Protocol.HEADER_SIZE, len)
    return out
}

/**
 * Formato audio della sessione. Per PeterCast: AAC-LC (1024 campioni/frame, ASC calcolato).
 * Per AirPlay: AAC-ELD (480 campioni/frame) con AudioSpecificConfig esplicito [asc].
 */
data class AudioConfig(
    val codec: String,
    val sampleRate: Int,
    val channels: Int,
    val samplesPerFrame: Int = 1024,
    val eld: Boolean = false,
    val asc: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (other !is AudioConfig) return false
        val a = asc
        val b = other.asc
        val ascEq = if (a == null || b == null) a == b else a.contentEquals(b)
        return codec == other.codec && sampleRate == other.sampleRate && channels == other.channels &&
            samplesPerFrame == other.samplesPerFrame && eld == other.eld && ascEq
    }
    override fun hashCode(): Int = codec.hashCode() * 31 + sampleRate * 7 + channels + samplesPerFrame
}

data class Hello(
    val name: String,
    val proto: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
    val audio: AudioConfig?,
    val pin: String? = null,
    /** Token di abbinamento persistente (64 cifre hex) ottenuto dopo un PIN corretto. */
    val token: String? = null,
) {
    companion object {
        private val SAMPLE_RATES = setOf(16000, 22050, 24000, 32000, 44100, 48000)

        /** Valida e normalizza l'HELLO: tutto ciò che arriva dalla rete è non fidato. */
        fun parse(payload: ByteArray): Hello {
            val j = JSONObject(String(payload, Charsets.UTF_8))
            val proto = j.optInt("proto", 0)
            if (proto != Protocol.VERSION) throw ProtocolException("versione protocollo non supportata: $proto")
            val v = j.getJSONObject("video")
            val codec = v.optString("codec", "h264")
            if (codec != "h264") throw ProtocolException("codec video non supportato: $codec")
            val a = j.optJSONObject("audio")
            val audio = a?.let {
                val ac = it.optString("codec", "aac")
                if (ac != "aac") throw ProtocolException("codec audio non supportato: $ac")
                val sr = it.getInt("sampleRate")
                val ch = it.getInt("channels")
                if (sr !in SAMPLE_RATES || ch !in 1..2) throw ProtocolException("audio non supportato: $sr Hz $ch ch")
                AudioConfig(ac, sr, ch)
            }
            val w = v.getInt("width")
            val h = v.getInt("height")
            val fps = v.optInt("fps", 60)
            if (w !in 16..3840 || h !in 16..2160 || w % 2 != 0 || h % 2 != 0) throw ProtocolException("risoluzione non valida: ${w}x$h")
            if (fps !in 1..120) throw ProtocolException("fps non validi: $fps")
            // Il nome viene mostrato sulla TV: niente caratteri di controllo/bidi, lunghezza limitata.
            val name = j.optString("name", "sender")
                .filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }
                .trim().take(48).ifEmpty { "sender" }
            val pin = if (j.has("pin")) j.optString("pin").take(16) else null
            val token = j.optString("token", "").takeIf { t -> t.length == 64 && t.all { it in '0'..'9' || it in 'a'..'f' } }
            return Hello(name = name, proto = proto, width = w, height = h, fps = fps, audio = audio, pin = pin, token = token)
        }
    }
}
