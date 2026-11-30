package dev.petercast.receiver

import dev.petercast.receiver.airplay.AirPlayController
import org.junit.Assert.assertEquals
import org.junit.Test

class AirPlayTxtTest {
    private fun txt(vararg entries: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (e in entries) { val b = e.toByteArray(); out.write(b.size); out.write(b) }
        return out.toByteArray()
    }

    @Test fun parsesDnsTxtRecord() {
        val m = AirPlayController.parseTxt(txt("deviceid=02:50:43:00:00:01", "features=0x5A7FFEE6,0x0", "pw=true", "flag"))
        assertEquals("02:50:43:00:00:01", m["deviceid"])
        assertEquals("0x5A7FFEE6,0x0", m["features"])
        assertEquals("true", m["pw"])
        assertEquals("", m["flag"])
    }

    @Test fun truncatedRecordStopsSafely() {
        val good = txt("a=1")
        val broken = good + byteArrayOf(50, 'x'.code.toByte())
        assertEquals(mapOf("a" to "1"), AirPlayController.parseTxt(broken))
        assertEquals(emptyMap<String, String>(), AirPlayController.parseTxt(null))
    }

    @Test fun eldAscMatchesUxPlay() {
        assertEquals("f8e85000", AirPlayController.ASC_AAC_ELD_44100_STEREO.joinToString("") { "%02x".format(it) })
    }
}
