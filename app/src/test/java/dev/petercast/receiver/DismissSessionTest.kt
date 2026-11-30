package dev.petercast.receiver

import dev.petercast.receiver.net.Hello
import dev.petercast.receiver.net.Packet
import dev.petercast.receiver.net.Protocol
import dev.petercast.receiver.net.StreamServer
import dev.petercast.receiver.net.encodePacket
import dev.petercast.receiver.net.readPacket
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket

class DismissSessionTest {
    private object SilentListener : StreamServer.Listener {
        override fun onSessionStarted(session: StreamServer.Session, hello: Hello) {}
        override fun onPacket(session: StreamServer.Session, packet: Packet) {}
        override fun onSessionEnded(session: StreamServer.Session, reason: String) {}
    }

    @Test fun senderIsToldBeforeTheTvClosesTheSession() {
        val port = ServerSocket(0).use { it.localPort }
        val server = StreamServer(port, "TV", SilentListener, requirePin = false)
        server.start()
        try {
            Socket("127.0.0.1", port).use { sender ->
                sender.soTimeout = 3000
                val hello = """{"proto":1,"video":{"codec":"h264","width":1280,"height":720},"audio":null}"""
                sender.getOutputStream().write(encodePacket(Protocol.T_HELLO, 0, 0, hello.toByteArray()))
                val incoming = DataInputStream(sender.getInputStream())
                assertEquals(Protocol.T_HELLO_ACK, incoming.readPacket().type)
                while (server.current == null) Thread.sleep(10)

                server.disconnectCurrent()

                val notice = incoming.readPacket()
                assertEquals(Protocol.T_ERROR, notice.type)
                assertEquals("closed", JSONObject(String(notice.payload)).getString("code"))
                assertEquals(-1, incoming.read())
            }
        } finally {
            server.stop()
        }
    }
}
