package dev.petercast.sender.adb

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.math.BigInteger
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Il client ADB contro un adbd simulato che applica le stesse regole del vero adbd:
 * firma del token verificata con la chiave pubblica nel formato mincrypt, controllo di flusso OKAY/WRTE,
 * install in streaming con dimensione esatta. Il test [realDevice] gira in CI contro l'adbd dell'emulatore.
 */
class AdbClientTest {

    private val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private var server: ServerSocket? = null

    @After fun tearDown() { server?.close() }

    @Test fun publicKeyFormatRoundTrips() {
        val pub = keys.public as RSAPublicKey
        val blob = AdbClient.androidPublicKey(pub, "test@host")
        val text = String(blob, Charsets.US_ASCII)
        assertTrue(text.endsWith(" test@host\u0000"))
        val raw = Base64.getDecoder().decode(text.substringBefore(' '))
        assertEquals(524, raw.size)
        val decoded = parseMincrypt(raw)
        assertEquals(pub.modulus, decoded.modulus)
        assertEquals(pub.publicExponent, decoded.publicExponent)
        // n0inv * n[0] == -1 mod 2^32 e rr == 2^4096 mod n, come li calcola adbd
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        b.int
        val n0inv = b.int.toLong() and 0xFFFFFFFFL
        val n0 = pub.modulus.and(BigInteger.valueOf(0xFFFFFFFFL)).toLong()
        assertEquals(0xFFFFFFFFL, (n0inv * n0) and 0xFFFFFFFFL)
    }

    @Test fun authenticatesShellAndInstallsWithUnknownKey() = runFake(knownKey = false)

    @Test fun authenticatesWithAlreadyAuthorizedKey() = runFake(knownKey = true)

    private fun runFake(knownKey: Boolean) {
        val apk = Random(7).nextBytes(700_000)   // > maxData: obbliga a piu' pacchetti con controllo di flusso
        val fake = FakeAdbd(if (knownKey) keys.public as RSAPublicKey else null, apk.size)
        val ss = ServerSocket(0).also { server = it }
        val t = thread { ss.accept().use { fake.serve(it.getInputStream(), it.getOutputStream()) } }
        var waited = false
        AdbClient.connect("127.0.0.1", ss.localPort, keys, onWaitingForUser = { waited = true }).use { c ->
            assertEquals(!knownKey, waited)
            assertTrue(c.banner.contains("ro.product.model=AFTFAKE"))
            assertEquals("AFTFAKE\n", c.shell("getprop ro.product.model"))
            var last = 0L
            val out = c.install(ByteArrayInputStream(apk), apk.size.toLong()) { last = it }
            assertEquals(apk.size.toLong(), last)
            assertEquals("Success", out)
        }
        t.join(5000)
        assertArrayEquals(apk, fake.received.toByteArray())
        assertEquals(fake.error, null)
    }

    /**
     * Test reale (CI): connessione all'adbd dell'emulatore con la chiave gia' autorizzata dell'host
     * (~/.android/adbkey), installazione di un APK vero e avvio dell'app.
     *   PETERCAST_ADB_TARGET=127.0.0.1:5555 PETERCAST_ADB_APK=app-release.apk ./gradlew :sender:testDebugUnitTest
     */
    @Test fun realDevice() {
        val target = System.getenv("PETERCAST_ADB_TARGET")
        val apkPath = System.getenv("PETERCAST_ADB_APK")
        assumeTrue("PETERCAST_ADB_TARGET non impostata", target != null && apkPath != null)
        val pem = File(System.getProperty("user.home"), ".android/adbkey").readText()
        val der = Base64.getMimeDecoder().decode(pem.lines().filter { !it.startsWith("-----") }.joinToString(""))
        val kf = KeyFactory.getInstance("RSA")
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(der)) as RSAPrivateCrtKey
        val hostKeys = KeyPair(kf.generatePublic(RSAPublicKeySpec(priv.modulus, priv.publicExponent)), priv)
        val (host, port) = target!!.split(":").let { it[0] to it[1].toInt() }
        val apk = File(apkPath!!)
        AdbClient.connect(host, port, hostKeys).use { c ->
            println("banner: ${c.banner}")
            assertTrue(c.shell("getprop ro.build.version.sdk").trim().toInt() >= 25)
            c.shell("pm uninstall dev.petercast.receiver")
            val res = apk.inputStream().buffered().use { c.install(it, apk.length()) }
            println("install: $res")
            assertEquals("Success", res)
            assertTrue(c.shell("pm list packages dev.petercast.receiver").contains("package:dev.petercast.receiver"))
            println("am start: " + c.shell("am start -n dev.petercast.receiver/.MainActivity"))
        }
    }

    // ---------------------------------------------------------------- adbd simulato

    private fun parseMincrypt(raw: ByteArray): RSAPublicKey {
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val words = b.int
        b.int
        var n = BigInteger.ZERO
        val ws = IntArray(words) { b.int }
        for (i in words - 1 downTo 0) n = n.shiftLeft(32).or(BigInteger.valueOf(ws[i].toLong() and 0xFFFFFFFFL))
        repeat(words) { b.int }
        val e = BigInteger.valueOf(b.int.toLong())
        return KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e)) as RSAPublicKey
    }

    private inner class FakeAdbd(private var authorized: RSAPublicKey?, private val expectSize: Int) {
        val received = ByteArrayOutputStream()
        var error: String? = null
        private val token = Random(1).nextBytes(20)
        private val prefix = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)

        fun serve(ins: java.io.InputStream, outs: OutputStream) {
            val din = DataInputStream(ins)
            fun send(cmd: String, a0: Int, a1: Int, data: ByteArray) {
                val c = ByteBuffer.wrap(cmd.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).int
                val h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                h.putInt(c).putInt(a0).putInt(a1).putInt(data.size).putInt(0).putInt(c.inv())
                outs.write(h.array()); outs.write(data); outs.flush()
            }
            fun read(): Triple<String, IntArray, ByteArray> {
                val h = ByteArray(24); din.readFully(h)
                val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
                val c = b.int; val a0 = b.int; val a1 = b.int; val len = b.int; b.int
                check(b.int == c.inv()) { "magic" }
                val d = ByteArray(len); din.readFully(d)
                val name = String(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(c).array())
                return Triple(name, intArrayOf(a0, a1), d)
            }
            try {
                val (c0, a, _) = read()
                check(c0 == "CNXN" && a[0] == 0x01000001)
                send("AUTH", 1, 0, token)
                while (true) {
                    val (c, aa, d) = read()
                    check(c == "AUTH")
                    when (aa[0]) {
                        2 -> {
                            val k = authorized
                            val ok = k != null && Signature.getInstance("NONEwithRSA").run {
                                initVerify(k); update(prefix); update(token); verify(d)
                            }
                            if (ok) break else send("AUTH", 1, 0, token)
                        }
                        3 -> { authorized = parseMincrypt(Base64.getDecoder().decode(String(d).substringBefore(' '))); break }
                        else -> error("tipo AUTH ${aa[0]}")
                    }
                }
                send("CNXN", 0x01000001, 64 * 1024, "device::ro.product.model=AFTFAKE;\u0000".toByteArray())
                var remote = 100
                while (true) {
                    val (c, aa, d) = try { read() } catch (_: Exception) { return }
                    if (c != "OPEN") continue
                    val svc = String(d).trimEnd('\u0000')
                    val local = aa[0]; val me = remote++
                    send("OKAY", me, local, ByteArray(0))
                    if (svc.startsWith("shell:")) {
                        send("WRTE", me, local, "AFTFAKE\n".toByteArray())
                        check(read().first == "OKAY")
                        send("CLSE", me, local, ByteArray(0))
                    } else if (svc == "exec:cmd package install -r -S $expectSize") {
                        while (received.size() < expectSize) {
                            val (wc, wa, wd) = read()
                            check(wc == "WRTE" && wa[1] == me) { "atteso WRTE, ricevuto $wc" }
                            check(wd.size <= 64 * 1024) { "pacchetto oltre maxData" }
                            received.write(wd)
                            send("OKAY", me, local, ByteArray(0))
                        }
                        send("WRTE", me, local, "Success\n".toByteArray())
                        check(read().first == "OKAY")
                        send("CLSE", me, local, ByteArray(0))
                    } else error("servizio inatteso: $svc")
                }
            } catch (e: Exception) {
                error = e.toString()
            }
        }
    }
}
