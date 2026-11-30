package dev.petercast.sender

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream

class PeterCastProtocolTest {

    @Test fun encodeReadRoundTrip() {
        val p = byteArrayOf(9, 8, 7)
        val m = PeterCastProtocol.read(DataInputStream(ByteArrayInputStream(PeterCastProtocol.encode(0x84, 0, 1234567L, p))))
        assertEquals(0x84, m.type)
        assertEquals(1234567L, m.ptsUs)
        assertArrayEquals(p, m.payload)
    }

    @Test fun headerLayoutMatchesProtocolMd() {
        val b = PeterCastProtocol.encode(PeterCastProtocol.T_VIDEO, PeterCastProtocol.F_KEYFRAME, 0x0102030405060708L, ByteArray(5))
        assertEquals(21, b.size)
        assertEquals(0x50, b[0].toInt()); assertEquals(0x43, b[1].toInt()) // "PC"
        assertEquals(0x02, b[2].toInt()); assertEquals(0x01, b[3].toInt())
        assertEquals(0x01, b[4].toInt()); assertEquals(0x08, b[11].toInt())
        assertEquals(5, b[15].toInt())
    }

    @Test fun helloCarriesPinAndOptionalAudio() {
        val j = JSONObject(String(PeterCastProtocol.hello("Pixel di Test", "123456", 1080, 2400 and 0x7FFFFFFE, 60, false)))
        assertEquals(1, j.getInt("proto"))
        assertEquals("123456", j.getString("pin"))
        assertTrue(j.isNull("audio"))
        val a = JSONObject(String(PeterCastProtocol.hello("x", "000000", 1920, 1080, 60, true))).getJSONObject("audio")
        assertEquals(48000, a.getInt("sampleRate")); assertEquals(2, a.getInt("channels"))
    }

    @Test fun captureSizeFitsReceiverLimits() {
        assertEquals(1920 to 1080, PeterCastProtocol.captureSize(2560, 1440))
        val (w, h) = PeterCastProtocol.captureSize(1080, 2400)     // smartphone verticale
        assertTrue(w <= 1080 && h <= 1920 && w % 2 == 0 && h % 2 == 0)
        assertEquals(1280 to 800, PeterCastProtocol.captureSize(1280, 800)) // tablet già entro i limiti
    }

    @Test fun spsDetection() {
        val idr = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0x11, 0, 0, 1, 0x65, 0x22)
        val p = byteArrayOf(0, 0, 0, 1, 0x41, 0x22)
        assertTrue(PeterCastProtocol.hasSps(idr, 0, idr.size))
        assertFalse(PeterCastProtocol.hasSps(p, 0, p.size))
    }

    @Test fun errorMessagesAreUserFriendly() {
        assertEquals("auth", PeterCastProtocol.errorMessage("""{"code":"auth","message":"x"}""".toByteArray()).first)
        assertTrue(PeterCastProtocol.errorMessage("""{"code":"rate_limited"}""".toByteArray()).second.contains("Troppi tentativi"))
        assertEquals("unknown", PeterCastProtocol.errorMessage("non json".toByteArray()).first)
    }
}
