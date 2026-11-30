package dev.petercast.sender.adb

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "PeterCast/Finder"

/**
 * Trova da sola le Fire TV in rete locale:
 *  1. mDNS: le Fire TV annunciano `_amzn-wplay._tcp`; i ricevitori PeterCast gia' installati `_petercast._tcp`;
 *  2. scansione della sottorete Wi-Fi (max /22) sulla porta 5555: trova i dispositivi con "Debug ADB" attivo.
 * Per ogni dispositivo si verifica se la porta ADB e' aperta.
 */
class FireTvFinder(context: Context, private val onUpdate: (List<Device>) -> Unit) {

    data class Device(
        val ip: String,
        val name: String?,
        val adbOpen: Boolean,
        val hasPeterCast: Boolean,
        /** La TV risponde in rete (PeterCast 7250/7251 o ADB): false = spenta/in standby profondo. */
        val reachable: Boolean = adbOpen,
        /** Dallo /status.json di PeterCast sulla TV: impostazione "Debug ADB" attiva (null = sconosciuto). */
        val adbEnabled: Boolean? = null,
        /** Dallo /status.json: la porta 5555 e' in ascolto vista dalla TV stessa (null = sconosciuto). */
        val adbListening: Boolean? = null,
    )

    private val ctx = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val devices = ConcurrentHashMap<String, Device>()
    private val running = AtomicBoolean(false)
    private val pool = Executors.newFixedThreadPool(48) { r -> Thread(r, "petercast-scan").apply { isDaemon = true } }
    private val nsd = ctx.getSystemService(NsdManager::class.java)
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var scanDone = false

    val finishedScan: Boolean get() = scanDone

    fun start() {
        if (!running.compareAndSet(false, true)) return
        multicastLock = ctx.getSystemService(WifiManager::class.java)?.createMulticastLock("petercast-finder")?.apply {
            setReferenceCounted(false); acquire()
        }
        discover("_amzn-wplay._tcp", petercast = false)
        discover("_petercast._tcp", petercast = true)
        pool.execute { scanSubnet() }
        main.postDelayed(refresher, REFRESH_MS)
    }

    /**
     * Ricontrollo periodico dei dispositivi gia' visti: una Fire TV che si sveglia dallo standby, o il cui Wi-Fi
     * esce dal risparmio energetico, viene vista senza dover riaprire la schermata.
     */
    private val refresher = object : Runnable {
        override fun run() {
            if (!running.get()) return
            devices.values.filter { !it.adbOpen }.forEach { d ->
                try { pool.execute { probe(d.ip, null, petercast = false) } } catch (_: Exception) {}
            }
            main.postDelayed(this, REFRESH_MS)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        main.removeCallbacks(refresher)
        listeners.forEach { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
        listeners.clear()
        multicastLock?.let { if (it.isHeld) it.release() }
        pool.shutdownNow()
    }

    /** Aggiunge un indirizzo inserito a mano e ne controlla la porta ADB. */
    fun addManual(ip: String) {
        pool.execute { probe(ip, null, petercast = false) }
    }

    private fun discover(type: String, petercast: Boolean) {
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { Log.w(TAG, "mDNS $type: errore $errorCode") }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(i: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(i: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val addr = i.host as? Inet4Address ?: return
                        val ip = addr.hostAddress ?: return
                        if (running.get()) pool.execute { probe(ip, cleanName(i.serviceName), petercast) }
                    }
                })
            }
        }
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l)
            listeners += l
        } catch (e: Exception) {
            Log.w(TAG, "mDNS $type non disponibile: ${e.message}")
        }
    }

    /**
     * Nomi leggibili: i servizi Whisperplay delle Fire TV hanno nomi tecnici ("amzn.dmgr:4DEF…:xnVDMM+4u1:262361"),
     * che si sostituiscono con "Fire TV"; il nome annunciato da PeterCast (quello della TV) ha la precedenza.
     */
    private fun cleanName(n: String?): String? {
        val t = n?.substringBefore("._")?.replace(Regex("-[0-9a-fA-F]{6,}$"), "")?.trim() ?: return null
        return if (t.isEmpty() || t.startsWith("amzn.") || Regex("^[0-9A-Fa-f:]{12,}").containsMatchIn(t)) "Fire TV" else t
    }

    private val probing = ConcurrentHashMap.newKeySet<String>()

    private fun probe(ip: String, name: String?, petercast: Boolean) {
        if (!probing.add(ip)) {
            // prova gia' in corso per questo indirizzo: si aggiornano solo nome/PeterCast
            if (name != null || petercast) devices.computeIfPresent(ip) { _, d ->
                d.copy(name = if (petercast && name != null) name else d.name ?: name, hasPeterCast = d.hasPeterCast || petercast)
            }
            return
        }
        try { probeNow(ip, name, petercast) } finally { probing.remove(ip) }
    }

    private fun probeNow(ip: String, name: String?, petercast: Boolean) {
        // Il Wi-Fi della Fire TV in risparmio energetico perde i primi pacchetti: timeout lunghi e piu' tentativi
        // (il SYN TCP viene ritrasmesso dopo 1 s e 3 s).
        val open = isPortOpen(ip, AdbClient.DEFAULT_PORT, 3000) || isPortOpen(ip, AdbClient.DEFAULT_PORT, 4000)
        val status = if (open) null else fetchStatus(ip)
        val pc = petercast || status != null
        val reachable = open || status != null || isPortOpen(ip, 7250, 1500)
        devices.compute(ip) { _, old ->
            val n = when {
                petercast && name != null -> name                       // nome della TV annunciato da PeterCast
                old?.name != null && old.name != "Fire TV" -> old.name
                else -> name ?: old?.name
            }
            // lo stato ADB e' "vivo": l'ultima prova vale (una porta chiusa dopo il riavvio di adbd va mostrata)
            Device(ip, n, open, pc || (old?.hasPeterCast ?: false), reachable,
                status?.optBoolean("adbEnabled"), status?.optBoolean("adbListening"))
        }
        publish()
    }

    /** Stato del Debug ADB letto da PeterCast sulla TV (http://tv:7251/status.json); null se non disponibile. */
    private fun fetchStatus(ip: String): org.json.JSONObject? = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(ip, 7251), 2500)
            s.soTimeout = 3000
            s.getOutputStream().write("GET /status.json HTTP/1.1\r\nHost: $ip\r\nConnection: close\r\n\r\n".toByteArray())
            val resp = s.getInputStream().readBytes().toString(Charsets.UTF_8)
            val body = resp.substringAfter("\r\n\r\n", "")
            org.json.JSONObject(body).takeIf { it.optString("app") == "petercast" }
        }
    } catch (_: Exception) { null }

    private fun scanSubnet() {
        val la = wifiAddress()
        if (la == null) { scanDone = true; publish(); return }
        val base = la.address.address
        val prefix = la.prefixLength.coerceIn(22, 30)
        val ipInt = ((base[0].toInt() and 0xFF) shl 24) or ((base[1].toInt() and 0xFF) shl 16) or
            ((base[2].toInt() and 0xFF) shl 8) or (base[3].toInt() and 0xFF)
        val mask = (-1 shl (32 - prefix))
        val net = ipInt and mask
        val count = (1 shl (32 - prefix)) - 2
        val tasks = (1..count).map { off ->
            val v = net + off
            val ip = "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"
            java.util.concurrent.Callable {
                if (v != ipInt && running.get() && isPortOpen(ip, AdbClient.DEFAULT_PORT, 600)) {
                    devices.compute(ip) { _, old -> (old ?: Device(ip, null, true, false)).copy(adbOpen = true, reachable = true) }
                    publish()
                }
            }
        }
        try { pool.invokeAll(tasks, 30, TimeUnit.SECONDS) } catch (_: Exception) {}
        scanDone = true
        publish()
    }

    private fun wifiAddress(): LinkAddress? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
    }

    private fun publish() {
        val list = devices.values.sortedWith(compareByDescending<Device> { it.adbOpen }.thenBy { it.name == null }.thenBy { it.ip })
        main.post { if (running.get()) onUpdate(list) }
    }

    companion object {
        private const val REFRESH_MS = 5000L

        fun isPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean = try {
            Socket().use { it.connect(InetSocketAddress(InetAddress.getByName(ip), port), timeoutMs); true }
        } catch (_: Exception) { false }
    }
}
