package dev.petercast.receiver.media

/** Utility minime per H.264 Annex-B: scansione NAL ed estrazione SPS/PPS. */
object H264 {
    const val NAL_IDR = 5
    const val NAL_SPS = 7
    const val NAL_PPS = 8

    /** Intervallo [start, end) del payload NAL (senza start code). */
    data class Nal(val type: Int, val start: Int, val end: Int)

    fun nalUnits(d: ByteArray): List<Nal> {
        val res = ArrayList<Nal>(8)
        var i = 0
        var curStart = -1
        while (i + 2 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                val scStart = if (i > 0 && d[i - 1].toInt() == 0) i - 1 else i
                if (curStart >= 0 && curStart < d.size) {
                    res += Nal(d[curStart].toInt() and 0x1F, curStart, scStart)
                }
                curStart = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (curStart in 0 until d.size) res += Nal(d[curStart].toInt() and 0x1F, curStart, d.size)
        return res
    }

    fun containsIdr(d: ByteArray): Boolean = nalUnits(d).any { it.type == NAL_IDR }

    class Params(val sps: ByteArray, val pps: ByteArray) {
        fun sameAs(o: Params?): Boolean =
            o != null && sps.contentEquals(o.sps) && pps.contentEquals(o.pps)
    }

    private val START = byteArrayOf(0, 0, 0, 1)

    /** Restituisce csd-0/csd-1 (con start code) se l'access unit contiene SPS e PPS. */
    fun extractParams(d: ByteArray): Params? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (n in nalUnits(d)) {
            if (n.type == NAL_SPS && sps == null) sps = START + d.copyOfRange(n.start, n.end)
            if (n.type == NAL_PPS && pps == null) pps = START + d.copyOfRange(n.start, n.end)
        }
        return if (sps != null && pps != null) Params(sps, pps) else null
    }

    /**
     * Larghezza e altezza visibili dichiarate nell'SPS (con il cropping), es. 1080x1920 per un telefono in verticale.
     * Serve quando il sender cambia risoluzione a meta' sessione (rotazione del telefono). null se non leggibile.
     */
    fun spsSize(spsWithStartCode: ByteArray): Pair<Int, Int>? = try {
        var off = 0
        while (off < spsWithStartCode.size && spsWithStartCode[off].toInt() == 0) off++
        if (off < spsWithStartCode.size && spsWithStartCode[off].toInt() == 1) off++
        val rbsp = unescape(spsWithStartCode, off + 1)   // salta l'header NAL
        val r = Bits(rbsp)
        val profile = r.u(8); r.u(8); r.u(8)                // profile_idc, constraint flags, level_idc
        r.ue()                                             // seq_parameter_set_id
        var chromaFormat = 1
        var separateColourPlane = 0
        if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chromaFormat = r.ue()
            if (chromaFormat == 3) separateColourPlane = r.u(1)
            r.ue(); r.ue()                                 // bit depth luma/chroma
            r.u(1)                                         // qpprime_y_zero_transform_bypass
            if (r.u(1) == 1) {                             // seq_scaling_matrix_present
                for (i in 0 until if (chromaFormat != 3) 8 else 12) {
                    if (r.u(1) == 1) skipScalingList(r, if (i < 6) 16 else 64)
                }
            }
        }
        r.ue()                                             // log2_max_frame_num
        val pocType = r.ue()
        if (pocType == 0) r.ue()
        else if (pocType == 1) {
            r.u(1); r.se(); r.se()
            repeat(r.ue()) { r.se() }
        }
        r.ue(); r.u(1)                                     // max_num_ref_frames, gaps
        val wMbs = r.ue() + 1
        val hMapUnits = r.ue() + 1
        val frameMbsOnly = r.u(1)
        if (frameMbsOnly == 0) r.u(1)
        r.u(1)                                             // direct_8x8_inference
        var w = wMbs * 16
        var h = (2 - frameMbsOnly) * hMapUnits * 16
        if (r.u(1) == 1) {                                 // frame_cropping
            val cl = r.ue(); val cr = r.ue(); val ct = r.ue(); val cb = r.ue()
            val arrayType = if (separateColourPlane == 1) 0 else chromaFormat
            val cropX = if (arrayType == 0) 1 else if (chromaFormat == 3) 1 else 2
            val cropY = (if (arrayType == 0) 1 else if (chromaFormat == 1) 2 else 1) * (2 - frameMbsOnly)
            w -= (cl + cr) * cropX
            h -= (ct + cb) * cropY
        }
        if (w in 16..8192 && h in 16..8192) w to h else null
    } catch (_: Exception) { null }

    private fun skipScalingList(r: Bits, size: Int) {
        var last = 8
        var next = 8
        for (j in 0 until size) {
            if (next != 0) next = (last + r.se() + 256) % 256
            last = if (next == 0) last else next
        }
    }

    /** Rimuove gli emulation prevention byte (00 00 03 -> 00 00). */
    private fun unescape(d: ByteArray, from: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(d.size)
        var zeros = 0
        for (i in from until d.size) {
            val b = d[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) { zeros = 0; continue }
            out.write(b)
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private class Bits(private val d: ByteArray) {
        private var pos = 0
        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                if (pos >= d.size * 8) throw IllegalStateException("SPS troncato")
                v = (v shl 1) or ((d[pos ushr 3].toInt() ushr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }
        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) { zeros++; if (zeros > 31) throw IllegalStateException("exp-Golomb non valido") }
            return ((1 shl zeros) - 1) + if (zeros > 0) u(zeros) else 0
        }
        fun se(): Int { val k = ue(); return if (k and 1 == 1) (k + 1) / 2 else -(k / 2) }
    }
}
