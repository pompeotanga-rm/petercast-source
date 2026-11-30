package dev.petercast.receiver

import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.petercast.receiver.net.PairingManager
import dev.petercast.receiver.net.Protocol
import dev.petercast.receiver.net.encodePacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Test strumentati del server di rete reale dell'app (porta 7250 su loopback del dispositivo):
 * handshake, ping, errori di protocollo, disconnessione brusca, timeout, sostituzione sessione.
 */
@RunWith(AndroidJUnit4::class)
class ReceiverProtocolTest {

    @get:Rule val rule = ActivityScenarioRule(MainActivity::class.java)

    private fun helloWith(pin: String?): ByteArray =
        ("""{"name":"instr-test","proto":1,"video":{"codec":"h264","width":1280,"height":720,"fps":30},"audio":null""" +
            (if (pin != null) ""","pin":"$pin"""" else "") + "}").toByteArray()

    private val hello: ByteArray get() = helloWith(PairingManager.pin)

    @Before fun waitForServer() {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            try { Socket().use { it.connect(InetSocketAddress("127.0.0.1", 7250), 300) }; Thread.sleep(300); return }
            catch (_: Exception) { Thread.sleep(100) }
        }
        throw AssertionError("server non in ascolto su 7250 entro 5 s")
    }

    private fun connect(): Socket = Socket().apply {
        connect(InetSocketAddress("127.0.0.1", 7250), 2000)
        tcpNoDelay = true
        soTimeout = 3000
    }

    private fun Socket.send(type: Int, payload: ByteArray = ByteArray(0), pts: Long = 0) =
        getOutputStream().write(encodePacket(type, 0, pts, payload))

    private data class Pkt(val type: Int, val pts: Long, val payload: ByteArray)

    private fun Socket.read(): Pkt {
        val d = DataInputStream(getInputStream())
        assertEquals(Protocol.MAGIC, d.readUnsignedShort())
        val type = d.readUnsignedByte(); d.readUnsignedByte()
        val pts = d.readLong()
        val p = ByteArray(d.readInt()); d.readFully(p)
        return Pkt(type, pts, p)
    }

    /** true se il server chiude la connessione entro timeoutMs. */
    private fun Socket.closedByPeerWithin(timeoutMs: Int): Boolean {
        soTimeout = timeoutMs
        return try {
            val input = getInputStream()
            while (input.read() >= 0) { /* scarta REQ_KEYFRAME/PONG residui */ }
            true
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: Exception) {
            true // reset/chiusura = sessione chiusa dal server
        }
    }

    @Test fun handshakeAckAndKeyframeRequest() {
        connect().use { s ->
            val t0 = System.nanoTime()
            s.send(Protocol.T_HELLO, hello)
            val ack = s.read()
            assertEquals(Protocol.T_HELLO_ACK, ack.type)
            assertTrue(String(ack.payload).contains("\"proto\":1"))
            assertTrue("handshake < 500 ms", (System.nanoTime() - t0) / 1_000_000 < 500)
            assertEquals("all'avvio sessione il ricevitore chiede un IDR", Protocol.T_REQ_KEYFRAME, s.read().type)
        }
    }

    @Test fun pingIsEchoedAsPong() {
        connect().use { s ->
            s.send(Protocol.T_HELLO, hello)
            s.read(); s.read()
            s.send(Protocol.T_PING, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), pts = 42)
            var p = s.read()
            while (p.type == Protocol.T_REQ_KEYFRAME) p = s.read()
            assertEquals(Protocol.T_PONG, p.type)
            assertEquals(42L, p.pts)
            assertEquals(8, p.payload.size)
        }
    }

    @Test fun garbageClosesSessionAndServerKeepsListening() {
        connect().use { s ->
            s.getOutputStream().write(ByteArray(64) { 0x55 })
            assertTrue("magic errato: sessione chiusa", s.closedByPeerWithin(3000))
        }
        connect().use { s -> s.send(Protocol.T_HELLO, hello); assertEquals(Protocol.T_HELLO_ACK, s.read().type) }
    }

    @Test fun wrongPinIsRejectedAndDoesNotKickActiveSession() {
        val a = connect()
        a.send(Protocol.T_HELLO, hello); assertEquals(Protocol.T_HELLO_ACK, a.read().type)
        val wrong = if (PairingManager.pin == "000000") "111111" else "000000"
        connect().use { b ->
            b.send(Protocol.T_HELLO, helloWith(wrong))
            val err = b.read()
            assertEquals(Protocol.T_ERROR, err.type)
            assertTrue(String(err.payload).contains("auth"))
        }
        a.send(Protocol.T_PING, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1), pts = 1)
        var p = a.read()
        while (p.type == Protocol.T_REQ_KEYFRAME) p = a.read()
        assertEquals("la sessione autenticata resta attiva", Protocol.T_PONG, p.type)
        a.close()
    }

    @Test fun missingPinIsRejected() {
        connect().use { s ->
            s.send(Protocol.T_HELLO, helloWith(null))
            assertEquals(Protocol.T_ERROR, s.read().type)
            assertTrue(s.closedByPeerWithin(3000))
        }
    }

    @Test fun slowHandshakeIsDroppedByAbsoluteDeadline() {
        connect().use { s ->
            val bytes = encodePacket(Protocol.T_HELLO, 0, 0, hello)
            val t0 = System.currentTimeMillis()
            for (i in 0 until 8) {
                try { s.getOutputStream().write(bytes, i, 1) } catch (_: Exception) { break }
                Thread.sleep(600)
            }
            assertTrue(s.closedByPeerWithin(3000))
            assertTrue("chiusura entro ~3 s nonostante i byte goccia a goccia", System.currentTimeMillis() - t0 < 6500)
        }
    }

    @Test fun oversizedHelloIsRejectedBeforeAllocation() {
        connect().use { s ->
            s.getOutputStream().write(encodePacket(Protocol.T_HELLO, 0, 0, ByteArray(0)).also {
                it[12] = 0x7F; it[13] = 0xFF.toByte(); it[14] = 0xFF.toByte(); it[15] = 0xFF.toByte()
            })
            assertTrue(s.closedByPeerWithin(3000))
        }
    }

    @Test fun firstPacketMustBeHello() {
        connect().use { s ->
            s.send(Protocol.T_VIDEO, ByteArray(10))
            assertTrue(s.closedByPeerWithin(3000))
        }
    }

    @Test fun abruptResetThenImmediateReconnect() {
        connect().apply {
            send(Protocol.T_HELLO, hello); read()
            setSoLinger(true, 0) // RST
            close()
        }
        connect().use { s -> s.send(Protocol.T_HELLO, hello); assertEquals(Protocol.T_HELLO_ACK, s.read().type) }
    }

    @Test fun silentClientIsDroppedByTimeout() {
        connect().use { s ->
            s.send(Protocol.T_HELLO, hello); s.read()
            val t0 = System.currentTimeMillis()
            assertTrue("sessione muta chiusa entro 9 s", s.closedByPeerWithin(9000))
            val el = System.currentTimeMillis() - t0
            assertTrue("chiusura dopo ~6 s (misurati $el ms)", el in 4500..9000)
        }
    }

    @Test fun newConnectionReplacesActiveSession() {
        val a = connect()
        a.send(Protocol.T_HELLO, hello); a.read()
        connect().use { b ->
            b.send(Protocol.T_HELLO, hello)
            assertEquals(Protocol.T_HELLO_ACK, b.read().type)
            assertTrue("la sessione precedente viene chiusa", a.closedByPeerWithin(3000))
        }
        a.close()
    }

    @Test fun tenRapidSessionsWithoutFailures() {
        repeat(10) { i ->
            connect().use { s ->
                s.send(Protocol.T_HELLO, hello)
                assertEquals("sessione $i", Protocol.T_HELLO_ACK, s.read().type)
                s.send(Protocol.T_BYE)
            }
        }
    }
}
