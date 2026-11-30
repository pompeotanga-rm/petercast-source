package dev.petercast.receiver

import dev.petercast.receiver.media.AudioPipeline
import dev.petercast.receiver.media.AvClock
import dev.petercast.receiver.media.H264
import dev.petercast.receiver.net.Hello
import dev.petercast.receiver.net.PairingManager
import dev.petercast.receiver.net.Protocol
import dev.petercast.receiver.net.ProtocolException
import dev.petercast.receiver.net.encodePacket
import dev.petercast.receiver.net.readPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream

/** Test JVM (./gradlew testDebugUnitTest): logica pura, nessun dispositivo. */
class CoreLogicTest {

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    // AU tipica: AUD + SPS + PPS + IDR (start code da 4 e da 3 byte)
    private val idrAu = b(0, 0, 0, 1, 0x09, 0xF0,
        0, 0, 0, 1, 0x67, 0x4D, 0x40, 0x1F,
        0, 0, 0, 1, 0x68, 0xEE, 0x3C, 0x80,
        0, 0, 1, 0x65, 0x88, 0x84, 0x00)
    private val pAu = b(0, 0, 0, 1, 0x09, 0xF0, 0, 0, 1, 0x41, 0x9A, 0x02)

    @Test fun h264_nalTypes() {
        assertEquals(listOf(9, 7, 8, 5), H264.nalUnits(idrAu).map { it.type })
        assertEquals(listOf(9, 1), H264.nalUnits(pAu).map { it.type })
    }

    @Test fun h264_idrDetection() {
        assertTrue(H264.containsIdr(idrAu))
        assertFalse(H264.containsIdr(pAu))
    }

    @Test fun h264_extractParamsWithStartCodes() {
        val p = H264.extractParams(idrAu)
        assertNotNull(p)
        assertArrayEquals(b(0, 0, 0, 1, 0x67, 0x4D, 0x40, 0x1F), p!!.sps)
        assertArrayEquals(b(0, 0, 0, 1, 0x68, 0xEE, 0x3C, 0x80), p.pps)
        assertTrue(p.sameAs(H264.extractParams(idrAu.copyOf())))
        assertNull(H264.extractParams(pAu))
    }

    @Test fun h264_truncatedInputDoesNotCrash() {
        assertTrue(H264.nalUnits(b(0, 0, 1)).isEmpty())
        assertTrue(H264.nalUnits(ByteArray(0)).isEmpty())
        H264.nalUnits(b(0, 0, 0, 1)) // start code finale senza payload
    }

    @Test fun protocol_roundTrip() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val bytes = encodePacket(Protocol.T_VIDEO, Protocol.F_KEYFRAME, 123_456_789_012L, payload)
        assertEquals(Protocol.HEADER_SIZE + payload.size, bytes.size)
        val p = DataInputStream(ByteArrayInputStream(bytes)).readPacket()
        assertEquals(Protocol.T_VIDEO, p.type)
        assertTrue(p.isKeyframe)
        assertEquals(123_456_789_012L, p.ptsUs)
        assertArrayEquals(payload, p.payload)
    }

    @Test fun protocol_rejectsBadMagicAndHugeLength() {
        val bad = encodePacket(Protocol.T_PING, 0, 0, ByteArray(0)).also { it[0] = 0x00 }
        try { DataInputStream(ByteArrayInputStream(bad)).readPacket(); fail("magic errato accettato") } catch (_: ProtocolException) {}
        val huge = encodePacket(Protocol.T_VIDEO, 0, 0, ByteArray(0)).also { it[12] = 0x7F }
        try { DataInputStream(ByteArrayInputStream(huge)).readPacket(); fail("payload enorme accettato") } catch (_: ProtocolException) {}
    }

    @Test fun hello_parsesVideoAndAudio() {
        val h = Hello.parse("""{"name":"Mac","proto":1,"video":{"codec":"h264","width":1920,"height":1080,"fps":60},
            "audio":{"codec":"aac","sampleRate":48000,"channels":2}}""".toByteArray())
        assertEquals(1920, h.width); assertEquals(1080, h.height); assertEquals(60, h.fps)
        assertEquals(48000, h.audio!!.sampleRate); assertEquals(2, h.audio!!.channels)
        val noAudio = Hello.parse("""{"proto":1,"video":{"codec":"h264","width":1280,"height":720},"audio":null}""".toByteArray())
        assertNull(noAudio.audio)
    }

    @Test fun hello_rejectsWrongVersionOrCodec() {
        listOf(
            """{"proto":2,"video":{"codec":"h264","width":1,"height":1}}""",
            """{"proto":1,"video":{"codec":"hevc","width":1,"height":1}}""",
            """{"proto":1,"video":{"codec":"h264","width":1,"height":1},"audio":{"codec":"opus","sampleRate":48000,"channels":2}}""",
        ).forEach {
            try { Hello.parse(it.toByteArray()); fail("accettato: $it") } catch (_: ProtocolException) {}
        }
    }

    @Test fun aac_audioSpecificConfig() {
        assertArrayEquals(b(0x11, 0x90), AudioPipeline.aacLcAsc(48000, 2))
        assertArrayEquals(b(0x12, 0x10), AudioPipeline.aacLcAsc(44100, 2))
        assertArrayEquals(b(0x11, 0x88), AudioPipeline.aacLcAsc(48000, 1))
    }

    @Test fun clock_lowLatencyRendersNow() {
        val c = AvClock(60_000).apply { lowLatencyNoSync = true }
        c.observeArrival(5_000_000)
        val now = c.nowUs()
        assertTrue(kotlin.math.abs(c.renderTimeUs(5_000_000) - now) < 5_000)
    }

    @Test fun clock_jitterBufferAddsTargetLatency() {
        val c = AvClock(60_000)
        val t0 = c.nowUs()
        c.observeArrival(1_000_000)
        val r = c.renderTimeUs(1_033_333)
        val expected = t0 + 33_333 + 60_000
        assertTrue("render $r atteso ~$expected", kotlin.math.abs(r - expected) < 5_000)
    }

    @Test fun clock_audioMasterDrivesVideo() {
        val c = AvClock(60_000)
        val now = c.nowUs()
        c.updateFromAudio(ptsUs = 10_000_000, localUs = now + 40_000)
        assertTrue(c.isAudioMaster())
        assertEquals(now + 40_000 + 100_000, c.renderTimeUs(10_100_000))
    }

    @Test fun clock_lateArrivalsShiftAnchor() {
        val c = AvClock(60_000)
        c.observeArrival(0)
        Thread.sleep(200) // il pacchetto con pts 33 ms arriva 200 ms dopo: ritardo > latenza target
        c.observeArrival(33_333)
        val r = c.renderTimeUs(33_333)
        assertTrue("dopo un burst l'ancora deve slittare: il frame non deve risultare in ritardo",
            r >= c.nowUs())
    }

    // ---------------------------------------------------------------- sicurezza

    @Test fun pairing_pinFormatAndVerify() {
        val pin = PairingManager.regenerate()
        assertTrue(pin.matches(Regex("\\d{6}")))
        assertEquals(PairingManager.Result.OK, PairingManager.verify(pin, "10.0.0.1"))
        assertEquals(PairingManager.Result.BAD_PIN, PairingManager.verify(null, "10.0.0.1"))
        assertEquals(PairingManager.Result.BAD_PIN, PairingManager.verify("", "10.0.0.1"))
    }

    @Test fun pairing_rateLimitPerIp() {
        val pin = PairingManager.regenerate()
        val wrong = if (pin == "000000") "111111" else "000000"
        val t = 1_000_000L
        repeat(5) { assertEquals(PairingManager.Result.BAD_PIN, PairingManager.verify(wrong, "10.0.0.2", t + it)) }
        assertEquals("anche il PIN giusto è bloccato per quell'IP",
            PairingManager.Result.RATE_LIMITED, PairingManager.verify(pin, "10.0.0.2", t + 10))
        assertEquals("altri IP non sono bloccati", PairingManager.Result.OK, PairingManager.verify(pin, "10.0.0.3", t + 10))
        assertEquals("dopo 60 s la finestra scade", PairingManager.Result.OK, PairingManager.verify(pin, "10.0.0.2", t + 61_000))
    }

    @Test fun pairing_globalLockoutRotatesPin() {
        val pin = PairingManager.regenerate()
        val wrong = if (pin == "000000") "111111" else "000000"
        val t = 5_000_000L
        for (i in 0 until 20) PairingManager.verify(wrong, "10.1.0.$i", t + i)
        assertTrue(PairingManager.isLocked(t + 100))
        assertEquals(PairingManager.Result.RATE_LIMITED, PairingManager.verify(PairingManager.pin, "10.2.0.1", t + 100))
        assertTrue("dopo il blocco il PIN cambia", PairingManager.pin != pin)
        assertEquals(PairingManager.Result.OK, PairingManager.verify(PairingManager.pin, "10.2.0.1", t + 5 * 60_000 + 200))
        PairingManager.regenerate()
    }

    @Test fun hello_sanitizesNameAndRejectsBadRanges() {
        val h = Hello.parse("""{"proto":1,"name":"\u202eevil\u0007name","video":{"codec":"h264","width":1280,"height":720}}""".toByteArray())
        assertEquals("evilname", h.name)
        listOf(
            """{"proto":1,"video":{"codec":"h264","width":100000,"height":720}}""",
            """{"proto":1,"video":{"codec":"h264","width":1281,"height":720}}""",
            """{"proto":1,"video":{"codec":"h264","width":1280,"height":720,"fps":500}}""",
            """{"proto":1,"video":{"codec":"h264","width":1280,"height":720},"audio":{"codec":"aac","sampleRate":7350,"channels":2}}""",
            """{"proto":1,"video":{"codec":"h264","width":1280,"height":720},"audio":{"codec":"aac","sampleRate":48000,"channels":6}}""",
        ).forEach {
            try { Hello.parse(it.toByteArray()); fail("accettato: $it") } catch (_: ProtocolException) {}
        }
    }

    @Test fun protocol_perTypeLimitsBeforeAllocation() {
        assertEquals(4096, Protocol.maxPayload(Protocol.T_HELLO))
        assertEquals(8192, Protocol.maxPayload(Protocol.T_AUDIO))
        val hello5k = encodePacket(Protocol.T_HELLO, 0, 0, ByteArray(5000))
        try { DataInputStream(ByteArrayInputStream(hello5k)).readPacket(); fail("HELLO 5 KB accettato") } catch (_: ProtocolException) {}
    }
}
