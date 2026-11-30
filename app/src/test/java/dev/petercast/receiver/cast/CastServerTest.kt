package dev.petercast.receiver.cast

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.util.Random

class CastServerTest {

    // ---------------------------------------------------------------- codec

    @Test fun encodeMatchesProtobufReferenceBytes() {
        // Byte prodotti da protobuf ufficiale (python) per lo stesso messaggio PING.
        val expected = hex("0800120873656e6465722d301a0a72656365697665722d30222775726e3a782d636173743a636f6d2e676f6f676c652e636173742e74702e6865617274626561742800320f7b2274797065223a2250494e47227d")
        val msg = CastMessage("sender-0", "receiver-0", CastServer.NS_HEARTBEAT, payloadUtf8 = "{\"type\":\"PING\"}")
        assertArrayEquals(expected, msg.encode())
        assertEquals(msg, CastMessage.decode(expected))
    }

    @Test fun binaryPayloadRoundTrip() {
        val m = CastMessage("a", "b", CastServer.NS_DEVICEAUTH, payloadBinary = byteArrayOf(1, 2, 3))
        val d = CastMessage.decode(m.encode())
        assertArrayEquals(byteArrayOf(1, 2, 3), d.payloadBinary)
        assertNull(d.payloadUtf8)
    }

    @Test fun unicodeRoundTrip() {
        val m = CastMessage("a", "b", "ns", payloadUtf8 = "{\"title\":\"Città — 映画\"}")
        assertEquals(m.payloadUtf8, CastMessage.decode(m.encode()).payloadUtf8)
    }

    @Test fun randomGarbageNeverThrowsUnexpected() {
        val rnd = Random(42)
        repeat(20_000) {
            val b = ByteArray(rnd.nextInt(80)).also { rnd.nextBytes(it) }
            try { CastMessage.decode(b) } catch (_: CastDecodeException) {}
        }
    }

    @Test fun frameRejectsOversized() {
        val big = "x".repeat(70_000)
        try { CastMessage.frame(CastMessage("a", "b", "c", payloadUtf8 = big)); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun deviceAuthErrorIsDeviceAuthMessageWithError() {
        // campo 3 (AuthError), length 2, campo 1 varint = 0 (INTERNAL_ERROR)
        assertArrayEquals(byteArrayOf(0x1a, 0x02, 0x08, 0x00), CastMessage.deviceAuthError())
    }

    // ---------------------------------------------------------------- URL

    @Test fun urlPolicy() {
        assertNull(CastServer.rejectReason("http://192.168.1.10:8000/v.m3u8"))
        assertNull(CastServer.rejectReason("https://example.com/video.mp4"))
        assertNull(CastServer.rejectReason("http://10.0.2.2:8000/test.mp4"))
        assertNotNull(CastServer.rejectReason("file:///sdcard/x.mp4"))
        assertNotNull(CastServer.rejectReason("content://media/external/1"))
        assertNotNull(CastServer.rejectReason("http://127.0.0.1:5555/"))
        assertNotNull(CastServer.rejectReason("http://localhost:8080/"))
        assertNotNull(CastServer.rejectReason("http://[::1]/x"))
        assertNotNull(CastServer.rejectReason("http://169.254.1.1/x"))
        assertNotNull(CastServer.rejectReason("http://a/b\r\nX: y"))
        assertNotNull(CastServer.rejectReason(""))
        assertNotNull(CastServer.rejectReason("http://x/" + "a".repeat(5000)))
    }

    // ---------------------------------------------------------------- router

    private class FakeClient : CastServer.Client("10.0.0.5") {
        val sent = mutableListOf<CastMessage>()
        override fun send(msg: CastMessage) { sent += msg }
        override fun close() {}
        fun last(type: String): JSONObject = sent.map { JSONObject(it.payloadUtf8 ?: "{}") }.last { it.optString("type") == type }
    }

    private class Recorder : CastServer.Callbacks {
        val calls = mutableListOf<String>()
        override fun onLoad(url: String, contentType: String, startSec: Double, autoplay: Boolean) { calls += "load $url $contentType $startSec $autoplay" }
        override fun onPlay() { calls += "play" }
        override fun onPause() { calls += "pause" }
        override fun onSeek(sec: Double) { calls += "seek $sec" }
        override fun onStop() { calls += "stop" }
        override fun onVolume(level: Double, muted: Boolean) { calls += "volume $level $muted" }
        override fun onAppStopped() { calls += "appStopped" }
        override fun positionSec() = 12.5
        override fun durationSec() = 60.0
        override fun isPeerAllowed(addr: InetAddress) = true
    }

    private fun json(ns: String, src: String, dst: String, body: String) = CastMessage(src, dst, ns, payloadUtf8 = body)

    @Test fun fullFlow() {
        val rec = Recorder()
        val srv = CastServer(0, { throw UnsupportedOperationException() }, rec)
        val c = FakeClient()
        srv.dispatch(c, json(CastServer.NS_CONNECTION, "sender-0", "receiver-0", """{"type":"CONNECT"}"""))
        srv.dispatch(c, json(CastServer.NS_HEARTBEAT, "sender-0", "receiver-0", """{"type":"PING"}"""))
        assertEquals("PONG", c.last("PONG").getString("type"))

        srv.dispatch(c, json(CastServer.NS_RECEIVER, "sender-0", "receiver-0", """{"type":"GET_STATUS","requestId":1}"""))
        assertEquals(0, c.last("RECEIVER_STATUS").getJSONObject("status").getJSONArray("applications").length())

        srv.dispatch(c, json(CastServer.NS_RECEIVER, "sender-0", "receiver-0", """{"type":"LAUNCH","appId":"BADAPP","requestId":2}"""))
        assertEquals("NOT_FOUND", c.last("LAUNCH_ERROR").getString("reason"))

        srv.dispatch(c, json(CastServer.NS_RECEIVER, "sender-0", "receiver-0", """{"type":"LAUNCH","appId":"CC1AD845","requestId":3}"""))
        val st = c.sent.map { JSONObject(it.payloadUtf8!!) }.first { it.optInt("requestId") == 3 }
        val tid = st.getJSONObject("status").getJSONArray("applications").getJSONObject(0).getString("transportId")
        assertEquals(tid, srv.transportId)

        srv.dispatch(c, json(CastServer.NS_CONNECTION, "sender-0", tid, """{"type":"CONNECT"}"""))
        srv.dispatch(c, json(CastServer.NS_MEDIA, "sender-0", tid,
            """{"type":"LOAD","requestId":4,"autoplay":true,"currentTime":5,"media":{"contentId":"http://192.168.1.2/v.m3u8","contentType":"application/x-mpegURL","streamType":"BUFFERED"}}"""))
        assertEquals("load http://192.168.1.2/v.m3u8 application/x-mpegURL 5.0 true", rec.calls.last())
        val ms = c.last("MEDIA_STATUS").getJSONArray("status").getJSONObject(0)
        assertEquals("BUFFERING", ms.getString("playerState"))
        assertEquals(60.0, ms.getJSONObject("media").getDouble("duration"), 0.0)

        srv.onPlayerState("PLAYING")
        srv.dispatch(c, json(CastServer.NS_MEDIA, "sender-0", tid, """{"type":"PAUSE","requestId":5,"mediaSessionId":1}"""))
        assertEquals("PAUSED", c.last("MEDIA_STATUS").getJSONArray("status").getJSONObject(0).getString("playerState"))
        srv.dispatch(c, json(CastServer.NS_MEDIA, "sender-0", tid, """{"type":"SEEK","requestId":6,"currentTime":42}"""))
        assertTrue("seek 42.0" in rec.calls)
        srv.dispatch(c, json(CastServer.NS_RECEIVER, "sender-0", "receiver-0", """{"type":"SET_VOLUME","requestId":7,"volume":{"level":0.3}}"""))
        assertTrue("volume 0.3 false" in rec.calls)

        srv.dispatch(c, json(CastServer.NS_RECEIVER, "sender-0", "receiver-0", """{"type":"STOP","requestId":8}"""))
        assertNull(srv.transportId)
        assertTrue(rec.calls.containsAll(listOf("stop", "appStopped")))
    }

    @Test fun loadRejectsFileUrlAndWrongTransport() {
        val rec = Recorder()
        val srv = CastServer(0, { throw UnsupportedOperationException() }, rec)
        val c = FakeClient()
        srv.dispatch(c, json(CastServer.NS_MEDIA, "s", "nope", """{"type":"LOAD","requestId":1,"media":{"contentId":"http://a/b"}}"""))
        assertEquals("INVALID_MEDIA_SESSION_ID", c.last("INVALID_REQUEST").getString("reason"))
        srv.dispatch(c, json(CastServer.NS_RECEIVER, "s", "receiver-0", """{"type":"LAUNCH","appId":"CC1AD845","requestId":2}"""))
        val tid = srv.transportId!!
        srv.dispatch(c, json(CastServer.NS_MEDIA, "s", tid, """{"type":"LOAD","requestId":3,"media":{"contentId":"file:///etc/passwd"}}"""))
        assertEquals("LOAD_FAILED", c.last("LOAD_FAILED").getString("type"))
        assertTrue(rec.calls.none { it.startsWith("load") })
    }

    @Test fun deviceAuthGetsErrorAndMalformedJsonIgnored() {
        val srv = CastServer(0, { throw UnsupportedOperationException() }, Recorder())
        val c = FakeClient()
        srv.dispatch(c, CastMessage("s", "receiver-0", CastServer.NS_DEVICEAUTH, payloadBinary = byteArrayOf(0x0a, 0x00)))
        assertArrayEquals(CastMessage.deviceAuthError(), c.sent.single().payloadBinary)
        srv.dispatch(c, json(CastServer.NS_RECEIVER, "s", "receiver-0", "{non json"))
        srv.dispatch(c, json(CastServer.NS_RECEIVER, "s", "receiver-0", "[1,2]"))
        assertEquals(1, c.sent.size)
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
