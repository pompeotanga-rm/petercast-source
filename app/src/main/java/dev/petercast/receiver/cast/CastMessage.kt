package dev.petercast.receiver.cast

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException

/**
 * Codec Protocol Buffers (formato wire proto2) del messaggio CastMessage del canale Cast v2.
 * Implementato a mano: nessuna dipendenza da protobuf-java (l'app non ha dipendenze runtime).
 *
 *   1 protocol_version (varint)   2 source_id     3 destination_id   4 namespace
 *   5 payload_type (0 STRING, 1 BINARY)          6 payload_utf8     7 payload_binary
 */
class CastDecodeException(msg: String) : IOException(msg)

data class CastMessage(
    val sourceId: String,
    val destinationId: String,
    val namespace: String,
    val payloadUtf8: String? = null,
    val payloadBinary: ByteArray? = null,
) {
    val isBinary: Boolean get() = payloadBinary != null

    fun encode(): ByteArray {
        val out = ByteArrayOutputStream(64 + (payloadUtf8?.length ?: payloadBinary?.size ?: 0))
        writeKey(out, 1, WT_VARINT); writeVarint(out, 0)
        writeBytes(out, 2, sourceId.toByteArray(Charsets.UTF_8))
        writeBytes(out, 3, destinationId.toByteArray(Charsets.UTF_8))
        writeBytes(out, 4, namespace.toByteArray(Charsets.UTF_8))
        writeKey(out, 5, WT_VARINT); writeVarint(out, if (isBinary) 1 else 0)
        if (payloadBinary != null) writeBytes(out, 7, payloadBinary)
        else writeBytes(out, 6, (payloadUtf8 ?: "").toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    override fun equals(other: Any?): Boolean {
        if (other !is CastMessage) return false
        if (sourceId != other.sourceId || destinationId != other.destinationId) return false
        if (namespace != other.namespace || payloadUtf8 != other.payloadUtf8) return false
        val a = payloadBinary
        val b = other.payloadBinary
        return if (a == null || b == null) a == b else a.contentEquals(b)
    }

    override fun hashCode(): Int = (sourceId + destinationId + namespace).hashCode()

    companion object {
        const val MAX_SIZE = 64 * 1024
        private const val WT_VARINT = 0
        private const val WT_I64 = 1
        private const val WT_LEN = 2
        private const val WT_I32 = 5

        fun decode(buf: ByteArray): CastMessage {
            var pos = 0
            var version: Long? = null
            var src: String? = null
            var dst: String? = null
            var ns: String? = null
            var ptype: Long? = null
            var utf8: String? = null
            var bin: ByteArray? = null
            fun varint(): Long {
                var result = 0L
                var shift = 0
                while (true) {
                    if (pos >= buf.size) throw CastDecodeException("varint troncato")
                    val b = buf[pos++].toInt() and 0xff
                    result = result or ((b and 0x7f).toLong() shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                    if (shift >= 64) throw CastDecodeException("varint troppo lungo")
                }
            }
            fun str(b: ByteArray): String {
                val d = Charsets.UTF_8.newDecoder()
                return try { d.decode(java.nio.ByteBuffer.wrap(b)).toString() }
                catch (e: java.nio.charset.CharacterCodingException) { throw CastDecodeException("stringa non UTF-8") }
            }
            while (pos < buf.size) {
                val key = varint()
                val field = (key ushr 3).toInt()
                val wt = (key and 7).toInt()
                if (field == 0) throw CastDecodeException("campo 0")
                when (wt) {
                    WT_VARINT -> {
                        val v = varint()
                        when (field) {
                            1 -> version = v
                            5 -> ptype = v
                            2, 3, 4, 6, 7 -> throw CastDecodeException("campo $field: tipo errato")
                        }
                    }
                    WT_LEN -> {
                        val len = varint()
                        if (len < 0 || len > buf.size - pos) throw CastDecodeException("lunghezza oltre il buffer")
                        val b = buf.copyOfRange(pos, pos + len.toInt())
                        pos += len.toInt()
                        when (field) {
                            2 -> src = str(b)
                            3 -> dst = str(b)
                            4 -> ns = str(b)
                            6 -> utf8 = str(b)
                            7 -> bin = b
                            1, 5 -> throw CastDecodeException("campo $field: tipo errato")
                        }
                    }
                    WT_I64 -> { if (buf.size - pos < 8) throw CastDecodeException("fixed64 troncato"); pos += 8 }
                    WT_I32 -> { if (buf.size - pos < 4) throw CastDecodeException("fixed32 troncato"); pos += 4 }
                    else -> throw CastDecodeException("tipo wire $wt")
                }
            }
            if (version == null || src == null || dst == null || ns == null || ptype == null)
                throw CastDecodeException("campi obbligatori mancanti")
            return if (ptype == 1L) CastMessage(src!!, dst!!, ns!!, payloadBinary = bin ?: ByteArray(0))
            else CastMessage(src!!, dst!!, ns!!, payloadUtf8 = utf8 ?: "")
        }

        /** DeviceAuthMessage{ error: AuthError{ error_type = INTERNAL_ERROR } } */
        fun deviceAuthError(): ByteArray = byteArrayOf(0x1a, 0x02, 0x08, 0x00)

        fun readFrame(input: DataInputStream): CastMessage {
            val len = input.readInt()
            if (len <= 0 || len > MAX_SIZE) throw CastDecodeException("frame di $len byte rifiutato")
            val body = ByteArray(len)
            input.readFully(body)
            return decode(body)
        }

        fun frame(msg: CastMessage): ByteArray {
            val body = msg.encode()
            require(body.size <= MAX_SIZE) { "messaggio troppo grande: ${body.size}" }
            val out = ByteArray(4 + body.size)
            out[0] = (body.size ushr 24).toByte(); out[1] = (body.size ushr 16).toByte()
            out[2] = (body.size ushr 8).toByte(); out[3] = body.size.toByte()
            System.arraycopy(body, 0, out, 4, body.size)
            return out
        }

        private fun writeKey(out: ByteArrayOutputStream, field: Int, wt: Int) = writeVarint(out, ((field shl 3) or wt).toLong())

        private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
            var v = value
            while (true) {
                if ((v and 0x7fL.inv()) == 0L) { out.write(v.toInt()); return }
                out.write(((v and 0x7f) or 0x80).toInt())
                v = v ushr 7
            }
        }

        private fun writeBytes(out: ByteArrayOutputStream, field: Int, b: ByteArray) {
            writeKey(out, field, WT_LEN); writeVarint(out, b.size.toLong()); out.write(b)
        }
    }
}
