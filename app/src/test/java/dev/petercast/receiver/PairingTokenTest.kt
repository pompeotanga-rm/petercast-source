package dev.petercast.receiver

import dev.petercast.receiver.net.Hello
import dev.petercast.receiver.net.PairingManager
import dev.petercast.receiver.net.SenderDownloadServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class PairingTokenTest {
    private class MemStore : PairingManager.TokenStore {
        var saved: Map<String, Long> = emptyMap()
        override fun load() = saved
        override fun save(tokens: Map<String, Long>) { saved = HashMap(tokens) }
    }

    private lateinit var store: MemStore

    @Before fun setUp() {
        store = MemStore()
        PairingManager.init(store)
        PairingManager.regenerate()
    }

    @Test fun issuedTokenVerifiesAndOnlyHashIsStored() {
        val t = PairingManager.issueToken(1000)
        assertEquals(64, t.length)
        assertEquals(PairingManager.Result.OK, PairingManager.verifyToken(t, "10.0.0.2", 2000))
        assertEquals(1, store.saved.size)
        assert(!store.saved.containsKey(t)) { "il token in chiaro non deve essere salvato" }
    }

    @Test fun tokensSurviveRestart() {
        val t = PairingManager.issueToken(1000)
        PairingManager.init(store)          // nuovo avvio: ricarica dallo storage
        PairingManager.regenerate()         // nuovo PIN, ma l'abbinamento resta
        assertEquals(PairingManager.Result.OK, PairingManager.verifyToken(t, "10.0.0.2", 3000))
    }

    @Test fun unknownTokenIsRateLimitedLikePin() {
        val bad = "0".repeat(64)
        repeat(5) { assertEquals(PairingManager.Result.BAD_PIN, PairingManager.verifyToken(bad, "10.0.0.9", 1000L + it)) }
        assertEquals(PairingManager.Result.RATE_LIMITED, PairingManager.verifyToken(bad, "10.0.0.9", 2000))
    }

    @Test fun revokeAllInvalidates() {
        val t = PairingManager.issueToken(1000)
        PairingManager.revokeAll()
        assertEquals(PairingManager.Result.BAD_PIN, PairingManager.verifyToken(t, "10.0.0.3", 2000))
        assertEquals(0, PairingManager.trustedCount())
    }

    @Test fun keepsAtMostSixteenDevices() {
        val first = PairingManager.issueToken(1)
        for (i in 2..17) PairingManager.issueToken(i.toLong())
        assertEquals(PairingManager.MAX_TRUSTED, PairingManager.trustedCount())
        assertEquals(PairingManager.Result.BAD_PIN, PairingManager.verifyToken(first, "10.0.0.4", 100))
    }

    @Test fun helloTokenValidation() {
        fun hello(token: String) = """{"name":"p","proto":1,"token":"$token","video":{"codec":"h264","width":1280,"height":720,"fps":30}}""".toByteArray()
        val good = "ab".repeat(32)
        assertEquals(good, Hello.parse(hello(good)).token)
        assertNull(Hello.parse(hello("AB".repeat(32))).token)
        assertNull(Hello.parse(hello("ab".repeat(31))).token)
        assertNull(Hello.parse(hello("zz".repeat(32))).token)
    }

    @Test fun downloadServerOnlyAcceptsSimpleGets() {
        assertEquals("/", SenderDownloadServer.parseGet("GET / HTTP/1.1"))
        assertEquals(SenderDownloadServer.APK_PATH, SenderDownloadServer.parseGet("GET ${SenderDownloadServer.APK_PATH}?x=1 HTTP/1.1"))
        assertNull(SenderDownloadServer.parseGet("POST / HTTP/1.1"))
        assertNull(SenderDownloadServer.parseGet("GET http://evil/ HTTP/1.1"))
        assertNull(SenderDownloadServer.parseGet("GET / FTP/1.0"))
        assertNull(SenderDownloadServer.parseGet("GET /" + "a".repeat(300) + " HTTP/1.1"))
    }
}
