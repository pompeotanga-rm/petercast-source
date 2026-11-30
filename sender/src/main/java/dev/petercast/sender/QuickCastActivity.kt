package dev.petercast.sender

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast

/**
 * Avvio con un tocco dal riquadro delle Impostazioni rapide (nessuna interfaccia propria).
 *
 * 1. prende l'ultimo televisore abbinato; se non c'è, apre l'app normale;
 * 2. lo cerca via mDNS per 3 s tramite il suo id (l'IP può cambiare con il DHCP),
 *    altrimenti usa l'ultimo IP noto;
 * 3. chiede la conferma di sistema per la cattura dello schermo (obbligatoria a ogni avvio
 *    su Android 14+, non aggirabile da nessuna app);
 * 4. avvia CastService con il token di abbinamento (niente PIN) e si chiude.
 */
class QuickCastActivity : Activity() {
    companion object {
        private const val TAG = "PeterCast/Quick"
        private const val REQ_CAPTURE = 10
        private const val SEARCH_MS = 3000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val pairings by lazy { Pairings(this) }
    private var target: Pairings.Receiver? = null
    private var nsd: NsdManager? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var lock: WifiManager.MulticastLock? = null
    private var resolved = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val last = pairings.last()
        if (last == null || pairings.token(last.id) == null) {
            Toast.makeText(this, R.string.quick_no_receiver, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SenderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return
        }
        target = last
        Toast.makeText(this, getString(R.string.quick_searching, last.name), Toast.LENGTH_SHORT).show()
        if (last.id != null) searchById(last.id) else requestCapture()
    }

    private fun searchById(id: String) {
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        lock = wifi.createMulticastLock("petercast-quick").apply { setReferenceCounted(false); acquire() }
        val mgr = getSystemService(NsdManager::class.java)
        nsd = mgr
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { main.post { finishSearch() } }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                mgr.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(si: NsdServiceInfo) {
                        val sid = si.attributes["id"]?.let { String(it, Charsets.UTF_8) }
                        @Suppress("DEPRECATION")
                        val host = si.host?.hostAddress
                        if (sid == id && host != null) main.post {
                            if (!resolved) {
                                resolved = true
                                target = target?.copy(host = host, port = si.port)
                                Log.i(TAG, "trovato ${si.serviceName} su $host:${si.port}")
                                finishSearch()
                            }
                        }
                    }
                })
            }
        }
        discovery = l
        mgr.discoverServices(PeterCastProtocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        main.postDelayed({ finishSearch() }, SEARCH_MS)
    }

    private fun finishSearch() {
        if (discovery == null && lock == null) return
        discovery?.let { try { nsd?.stopServiceDiscovery(it) } catch (_: IllegalArgumentException) {} }
        discovery = null
        lock?.let { if (it.isHeld) it.release() }
        lock = null
        main.removeCallbacksAndMessages(null)
        requestCapture()
    }

    private fun requestCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("API Activity classica, compatibile con API 29")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val t = target
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null && t != null) {
            startForegroundService(Intent(this, CastService::class.java)
                .putExtra(CastService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(CastService.EXTRA_RESULT_DATA, data)
                .putExtra(CastService.EXTRA_HOST, t.host)
                .putExtra(CastService.EXTRA_PORT, t.port)
                .putExtra(CastService.EXTRA_PIN, "")
                .putExtra(CastService.EXTRA_QUALITY, pairings.quality.key)
                .putExtra(CastService.EXTRA_RECEIVER_ID, t.id)
                .putExtra(CastService.EXTRA_RECEIVER_NAME, t.name))
        }
        finish()
    }

    override fun onDestroy() {
        discovery?.let { try { nsd?.stopServiceDiscovery(it) } catch (_: IllegalArgumentException) {} }
        lock?.let { if (it.isHeld) it.release() }
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
