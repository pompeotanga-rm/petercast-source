package dev.petercast.receiver.net

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "PeterCast/Download"

/**
 * Mini server HTTP che consegna al telefono l'app PeterCast Sender inclusa nell'APK del
 * ricevitore (asset "sender.apk"), così basta inquadrare il QR code mostrato sulla TV.
 * La build per lo store non può contenere un APK: lì il QR porta a [PUBLIC_URL].
 *
 * Superficie minima: solo GET di "/" (pagina con il pulsante), "/petercast-sender.apk" e "/status.json"
 * (stato del Debug ADB della TV, letto dal Sender per spiegare perche' l'installazione non riesce);
 * richieste limitate a 8 KiB e 5 s, massimo 4 download contemporanei, solo client in rete locale.
 */
class SenderDownloadServer(private val context: Context, private val port: Int = DEFAULT_PORT) {
    companion object {
        const val DEFAULT_PORT = 7251
        const val ASSET = "sender.apk"
        const val APK_PATH = "/petercast-sender.apk"
        /** Ogni release pubblica deve allegare il Sender con questo nome, altrimenti il link si rompe. */
        const val PUBLIC_URL =
            "https://github.com/pompeotanga-rm/petercast-source/releases/latest/download/PeterCast-Sender.apk"
        private const val MAX_CONCURRENT = 4

        /** true se l'APK del sender è stato incluso in fase di build (proprietà Gradle embedSender). */
        fun isAvailable(context: Context): Boolean =
            try { context.assets.open(ASSET).use { true } } catch (_: IOException) { false }

        fun isLocal(a: InetAddress) = a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress ||
            (a is java.net.Inet6Address && (a.address[0].toInt() and 0xfe) == 0xfc)

        /** Prima riga della richiesta → percorso, oppure null se non è un GET valido. */
        fun parseGet(requestLine: String): String? {
            val parts = requestLine.trim().split(' ')
            if (parts.size != 3 || parts[0] != "GET" || !parts[2].startsWith("HTTP/1.")) return null
            return parts[1].substringBefore('?').takeIf { it.startsWith("/") && it.length <= 256 }
        }
    }

    private var server: ServerSocket? = null
    private val pool = java.util.concurrent.ThreadPoolExecutor(MAX_CONCURRENT, MAX_CONCURRENT, 30, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue()) { r -> Thread(r, "petercast-dlconn") }.apply { allowCoreThreadTimeOut(true) }
    private val active = AtomicInteger(0)
    @Volatile private var running = false

    /** true se e' disponibile il download del sender (QR); il server parte comunque per /status.json. */
    fun start(): Boolean {
        if (running) return isAvailable(context)
        val ss = try {
            ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(port), 8) }
        } catch (e: IOException) {
            Log.w(TAG, "porta $port non disponibile: ${e.message}")
            return false
        }
        server = ss
        running = true
        Thread({ acceptLoop(ss) }, "petercast-dlsrv").start()
        Log.i(TAG, "download del sender su http://<ip>:$port/ (sender incluso: ${isAvailable(context)})")
        return isAvailable(context)
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: IOException) {}
        server = null
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val s = try { ss.accept() } catch (_: IOException) { break }
            if (!isLocal(s.inetAddress) || active.get() >= MAX_CONCURRENT) { try { s.close() } catch (_: IOException) {}; continue }
            active.incrementAndGet()
            pool.execute { try { handle(s) } finally { active.decrementAndGet() } }
        }
    }

    private fun handle(s: Socket) {
        s.use { sock ->
            try {
                sock.soTimeout = 5000
                val input = BufferedInputStream(sock.getInputStream())
                val head = readHead(input) ?: return
                val path = parseGet(head.lineSequence().first())
                val out = sock.getOutputStream()
                when (path) {
                    "/status.json" -> {
                        val body = statusJson().toByteArray(Charsets.UTF_8)
                        out.write(header(200, "application/json", body.size.toLong()))
                        out.write(body)
                    }
                    "/", "/index.html" -> if (!isAvailable(context)) notFound(out) else {
                        val body = page().toByteArray(Charsets.UTF_8)
                        out.write(header(200, "text/html; charset=utf-8", body.size.toLong()))
                        out.write(body)
                    }
                    APK_PATH -> if (!isAvailable(context)) notFound(out) else context.assets.open(ASSET).use { apk -> sendApk(out, apk) }
                    else -> {
                        val body = "Non trovato".toByteArray()
                        out.write(header(if (path == null) 400 else 404, "text/plain; charset=utf-8", body.size.toLong()))
                        out.write(body)
                    }
                }
                out.flush()
            } catch (e: IOException) {
                Log.i(TAG, "download interrotto: ${e.message}")
            }
        }
    }

    private fun notFound(out: java.io.OutputStream) {
        val body = "Non trovato".toByteArray()
        out.write(header(404, "text/plain; charset=utf-8", body.size.toLong()))
        out.write(body)
    }

    /**
     * Stato del Debug ADB visto DALLA TV: impostazione attiva e porta 5555 davvero in ascolto (prova su 127.0.0.1).
     * Se l'impostazione e' attiva ma la porta no, adbd di Fire OS ha smesso di ascoltare in rete (succede dopo
     * standby o riconnessioni Wi-Fi): basta disattivare e riattivare "Debug ADB", senza riavviare.
     */
    private fun statusJson(): String {
        val enabled = try {
            android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.ADB_ENABLED, 0) == 1
        } catch (_: Exception) { false }
        val listening = try {
            Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", 5555), 400); true }
        } catch (_: IOException) { false }
        val version = try { context.packageManager.getPackageInfo(context.packageName, 0).versionName } catch (_: Exception) { "?" }
        return org.json.JSONObject()
            .put("app", "petercast")
            .put("version", version)
            .put("adbEnabled", enabled)
            .put("adbListening", listening)
            .toString()
    }

    private fun sendApk(out: java.io.OutputStream, apk: InputStream) {
        val bytes = apk.readBytes()
        out.write(header(200, "application/vnd.android.package-archive", bytes.size.toLong(),
            "Content-Disposition: attachment; filename=\"petercast-sender.apk\"\r\n"))
        out.write(bytes)
        Log.i(TAG, "sender consegnato (${bytes.size} byte)")
    }

    /** Legge le intestazioni fino alla riga vuota (max 8 KiB). */
    private fun readHead(input: InputStream): String? {
        val buf = StringBuilder()
        while (buf.length < 8192) {
            val c = input.read()
            if (c < 0) return null
            buf.append(c.toChar())
            if (buf.endsWith("\r\n\r\n") || buf.endsWith("\n\n")) return buf.toString()
        }
        return null
    }

    private fun header(code: Int, type: String, len: Long, extra: String = ""): ByteArray {
        val reason = when (code) { 200 -> "OK"; 400 -> "Bad Request"; else -> "Not Found" }
        return ("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: $len\r\n" +
            "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n$extra\r\n")
            .toByteArray(Charsets.US_ASCII)
    }

    private fun page(): String = """<!doctype html><html lang="it"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>PeterCast Sender</title>
<style>body{font-family:sans-serif;background:#151a22;color:#eee;margin:0;padding:24px;line-height:1.5}
a.b{display:block;background:#4fc3f7;color:#000;text-align:center;padding:16px;border-radius:12px;
font-size:20px;font-weight:bold;text-decoration:none;margin:24px 0}ol{padding-left:20px}</style></head>
<body><h1>PeterCast Sender</h1><p>Trasmetti lo schermo del telefono Android su questa TV.</p>
<a class="b" href="$APK_PATH">Scarica l'app</a>
<ol><li>Tocca <b>Scarica l'app</b> e apri il file scaricato.</li>
<li>Se Android lo chiede, consenti l'installazione da questa origine (browser).</li>
<li>Apri PeterCast Sender, scegli il televisore e inserisci il PIN mostrato sulla TV (solo la prima volta).</li>
<li>Facoltativo: aggiungi il riquadro <b>PeterCast</b> alle Impostazioni rapide per avviare con un tocco.</li></ol>
</body></html>"""
}
