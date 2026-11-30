package dev.petercast.sender

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.Spinner
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.util.ArrayDeque

/**
 * Schermata del sender: ricevitori trovati in LAN (mDNS _petercast._tcp), IP manuale, PIN, avvio/arresto.
 * Funziona con touch e con D-pad (tablet Fire con tastiera/telecomando).
 */
class SenderActivity : Activity() {

    companion object {
        private const val TAG = "PeterCast/SenderUI"
        private const val REQ_CAPTURE = 1
        private const val REQ_PERMS = 2
    }

    private lateinit var list: ListView
    private lateinit var hostEdit: EditText
    private lateinit var portEdit: EditText
    private lateinit var pinEdit: EditText
    private lateinit var startBtn: Button
    private lateinit var statusText: TextView
    private lateinit var qualitySpinner: Spinner
    private lateinit var formScroll: View
    private lateinit var castingPanel: View
    private lateinit var castLive: TextView
    private lateinit var castTarget: TextView
    private lateinit var castQuality: TextView
    private lateinit var castAudio: TextView
    private lateinit var formAnim: PopAnim
    private lateinit var castAnim: PopAnim
    private val ui = Handler(Looper.getMainLooper())
    /** Inizio della trasmissione in corso (per il tempo mostrato), 0 = nessuna. */
    private var castStartMs = 0L
    private var started = false
    private val pairings by lazy { Pairings(this) }
    /** Ricevitore scelto dall'elenco (id stabile dal TXT "id" e nome leggibile). */
    private var selectedId: String? = null
    private var selectedName: String? = null
    private var selectedHost: String? = null

    private val found = ArrayList<NsdServiceInfo>()
    private lateinit var adapter: ArrayAdapter<String>
    private var nsd: NsdManager? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var autoStopAfter = 0

    private val stateListener: (CastState.Snapshot) -> Unit = { render(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sender)
        list = findViewById(R.id.receivers)
        hostEdit = findViewById(R.id.host)
        portEdit = findViewById(R.id.port)
        pinEdit = findViewById(R.id.pin)
        startBtn = findViewById(R.id.start)
        statusText = findViewById(R.id.status)
        qualitySpinner = findViewById(R.id.quality)
        formScroll = findViewById(R.id.form_scroll)
        castingPanel = findViewById(R.id.casting_panel)
        castLive = findViewById(R.id.cast_live)
        castTarget = findViewById(R.id.cast_target)
        castQuality = findViewById(R.id.cast_quality)
        castAudio = findViewById(R.id.cast_audio)
        formAnim = PopAnim(listOf(findViewById(R.id.form_wave1), findViewById(R.id.form_wave2), findViewById(R.id.form_wave3)),
            findViewById(R.id.form_rays))
        castAnim = PopAnim(listOf(findViewById(R.id.cast_wave1), findViewById(R.id.cast_wave2), findViewById(R.id.cast_wave3)),
            findViewById(R.id.cast_rays))
        findViewById<View>(R.id.cast_stop).setOnClickListener { stopCast() }
        qualitySpinner.adapter = ArrayAdapter(this, R.layout.item_spinner, Quality.entries.map { it.label }).apply { setDropDownViewResource(R.layout.item_spinner) }
        qualitySpinner.setSelection(pairings.quality.ordinal)
        qualitySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { pairings.quality = Quality.entries[pos] }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        // Precompila con l'ultimo televisore usato.
        pairings.last()?.let { r ->
            hostEdit.setText(r.host); portEdit.setText(r.port.toString())
            selectedId = r.id; selectedName = r.name; selectedHost = r.host
            updatePinHint()
        }

        adapter = ArrayAdapter(this, R.layout.item_receiver, ArrayList())
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            val si = found.getOrNull(pos) ?: return@setOnItemClickListener
            hostEdit.setText(hostOf(si))
            portEdit.setText(si.port.toString())
            selectedId = idOf(si)
            selectedName = si.serviceName
            selectedHost = hostOf(si)
            list.setItemChecked(pos, true)
            updatePinHint()
            if (pairings.token(selectedId) == null) pinEdit.requestFocus() else startBtn.requestFocus()
        }
        startBtn.setOnClickListener {
            if (CastState.current.phase == CastState.Phase.CASTING || CastState.current.phase == CastState.Phase.CONNECTING) stopCast()
            else beginCast()
        }
        // Tocco lungo sullo stato: copia negli appunti il registro dell'app (per segnalare un problema).
        statusText.setOnLongClickListener { copyDiagnostics(); true }
        // Presente solo nella build "completa" del sender (quella che contiene l'APK della TV).
        findViewById<View>(R.id.install_tv).apply {
            visibility = if (InstallActivity.isAvailable(this@SenderActivity)) View.VISIBLE else View.GONE
            setOnClickListener { startActivity(Intent(this@SenderActivity, InstallActivity::class.java)) }
        }
        handleAutomation(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAutomation(intent)
    }

    /** Solo build di debug (CI): avvio/arresto automatico con host, porta e PIN passati come extra. */
    private fun handleAutomation(i: Intent?) {
        if (!BuildConfig.DEBUG || i == null) return
        i.getStringExtra("host")?.let { hostEdit.setText(it) }
        if (i.hasExtra("port")) portEdit.setText(i.getIntExtra("port", PeterCastProtocol.DEFAULT_PORT).toString())
        i.getStringExtra("pin")?.let { pinEdit.setText(it) }
        autoStopAfter = i.getIntExtra("stop_after_s", 0)
        if (i.getBooleanExtra("stop", false)) stopCast()
        if (i.getBooleanExtra("autostart", false)) beginCast()
    }

    override fun onStart() {
        super.onStart()
        started = true
        CastState.observe(stateListener)
        startDiscovery()
        // dopo qualche secondo senza risultati: "Nessuna TV trovata" invece di "Cerco le TV…"
        ui.postDelayed(emptyTitleTask, 6000)
    }

    private val emptyTitleTask = Runnable {
        findViewById<TextView>(R.id.empty_title).setText(if (found.isEmpty()) R.string.empty_title else R.string.searching_title)
    }

    /** Aggiorna ogni secondo il tempo di trasmissione. */
    private val castTicker = object : Runnable {
        override fun run() {
            renderCasting(CastState.current)
            if (castingPanel.visibility == View.VISIBLE) ui.postDelayed(this, 1000)
        }
    }

    override fun onStop() {
        started = false
        ui.removeCallbacks(emptyTitleTask)
        ui.removeCallbacks(castTicker)
        formAnim.stop()
        castAnim.stop()
        stopDiscovery()
        CastState.remove(stateListener)
        super.onStop()
    }

    // ------------------------------------------------------------------ avvio

    private fun beginCast() {
        val host = hostEdit.text.toString().trim()
        val pin = pinEdit.text.toString().filter { it.isDigit() }
        if (host.isEmpty()) { showError(getString(R.string.err_no_host)); return }
        if (host != selectedHost) { selectedId = null; selectedName = null } // IP inserito a mano
        if (pin.length != 6 && pairings.token(selectedId) == null) { showError(getString(R.string.err_pin)); return }
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS) else requestCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Il microfono non viene mai usato: il permesso serve solo all'audio di riproduzione. Se negato, si va avanti senza audio.
        if (requestCode == REQ_PERMS) requestCapture()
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
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            showError(getString(R.string.err_capture_denied))
            return
        }
        val svc = Intent(this, CastService::class.java)
            .putExtra(CastService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(CastService.EXTRA_RESULT_DATA, data)
            .putExtra(CastService.EXTRA_HOST, hostEdit.text.toString().trim())
            .putExtra(CastService.EXTRA_PORT, portEdit.text.toString().toIntOrNull() ?: PeterCastProtocol.DEFAULT_PORT)
            .putExtra(CastService.EXTRA_PIN, pinEdit.text.toString().filter { it.isDigit() })
            .putExtra(CastService.EXTRA_STOP_AFTER_S, autoStopAfter)
            .putExtra(CastService.EXTRA_QUALITY, pairings.quality.key)
            .putExtra(CastService.EXTRA_RECEIVER_ID, selectedId)
            .putExtra(CastService.EXTRA_RECEIVER_NAME, selectedName)
        startForegroundService(svc)
    }

    private fun stopCast() {
        startService(Intent(this, CastService::class.java).setAction(CastService.ACTION_STOP))
    }

    // ------------------------------------------------------------------ stato

    private fun render(s: CastState.Snapshot) {
        val busy = s.phase == CastState.Phase.CASTING || s.phase == CastState.Phase.CONNECTING
        startBtn.setText(if (busy) R.string.stop else R.string.start)
        hostEdit.isEnabled = !busy
        portEdit.isEnabled = !busy
        pinEdit.isEnabled = !busy
        statusText.text = when (s.phase) {
            CastState.Phase.IDLE -> s.message.ifEmpty { getString(R.string.idle_hint) }
            CastState.Phase.CONNECTING -> s.message
            CastState.Phase.CASTING -> "${s.message}\n${getString(R.string.frames, s.videoFrames, s.audioFrames)}"
            CastState.Phase.ERROR -> "⚠ ${s.message}"
        }
        if (s.needPin) { updatePinHint(); if (!busy) pinEdit.requestFocus() }
        statusText.setTextColor(getColor(if (s.phase == CastState.Phase.ERROR) R.color.pop_red_text else R.color.pop_text))

        // Durante la trasmissione (o il collegamento) la schermata "In trasmissione" con il grande STOP.
        if (s.phase == CastState.Phase.CASTING && castStartMs == 0L) castStartMs = System.currentTimeMillis()
        if (!busy) castStartMs = 0L
        castingPanel.visibility = if (busy) View.VISIBLE else View.GONE
        formScroll.visibility = if (busy) View.GONE else View.VISIBLE
        if (started) {
            if (busy) { formAnim.stop(); castAnim.start(); ui.removeCallbacks(castTicker); ui.post(castTicker) }
            else { castAnim.stop(); formAnim.start() }
        }
        renderCasting(s)
    }

    private fun renderCasting(s: CastState.Snapshot) {
        if (s.phase == CastState.Phase.CASTING && castStartMs > 0) {
            val sec = (System.currentTimeMillis() - castStartMs) / 1000
            castLive.text = getString(R.string.cast_live, "%d:%02d".format(sec / 60, sec % 60))
        } else {
            castLive.setText(R.string.cast_reconnecting)
        }
        castTarget.text = selectedName ?: s.target ?: hostEdit.text.toString()
        castQuality.text = pairings.quality.label.substringBefore(" (")
        castAudio.setText(if (s.audio) R.string.cast_audio_on else R.string.cast_audio_off)
    }

    private fun showError(msg: String) {
        CastState.update { it.copy(phase = CastState.Phase.ERROR, message = msg) }
    }

    // ------------------------------------------------------------------ discovery mDNS

    private fun startDiscovery() {
        if (discovery != null) return
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        multicastLock = wifi.createMulticastLock("petercast-sender").apply { setReferenceCounted(false); acquire() }
        val mgr = getSystemService(NsdManager::class.java)
        nsd = mgr
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { Log.i(TAG, "discovery avviata") }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { Log.w(TAG, "discovery fallita $errorCode") }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                runOnUiThread { resolveQueue.add(info); resolveNext() }
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                runOnUiThread {
                    found.removeAll { it.serviceName == info.serviceName }
                    refreshList()
                }
            }
        }
        discovery = l
        mgr.discoverServices(PeterCastProtocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
    }

    /** resolveService accetta una risoluzione per volta: coda. */
    private fun resolveNext() {
        if (resolving) return
        val next = resolveQueue.poll() ?: return
        resolving = true
        @Suppress("DEPRECATION")
        nsd?.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                runOnUiThread { resolving = false; resolveNext() }
            }
            override fun onServiceResolved(info: NsdServiceInfo) {
                runOnUiThread {
                    found.removeAll { it.serviceName == info.serviceName }
                    found.add(info)
                    refreshList()
                    resolving = false
                    resolveNext()
                }
            }
        })
    }

    private fun refreshList() {
        adapter.clear()
        val tag = getString(R.string.paired_tag)
        adapter.addAll(found.map { "${it.serviceName}\n${hostOf(it)}${if (pairings.token(idOf(it)) != null) "  ·  ✓ $tag" else ""}" })
        findViewById<View>(R.id.empty).visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (found.isEmpty()) View.GONE else View.VISIBLE
        val sel = found.indexOfFirst { idOf(it) == selectedId && selectedId != null }
        if (sel >= 0) list.setItemChecked(sel, true) else list.clearChoices()
    }

    private fun idOf(si: NsdServiceInfo): String? =
        si.attributes["id"]?.let { String(it, Charsets.UTF_8) }?.takeIf { it.length in 8..64 && it.all { c -> c.isLetterOrDigit() } }

    private fun updatePinHint() {
        pinEdit.hint = getString(if (pairings.token(selectedId) != null) R.string.paired_hint else R.string.pin_hint)
    }

    private fun hostOf(si: NsdServiceInfo): String {
        @Suppress("DEPRECATION")
        return si.host?.hostAddress ?: ""
    }

    private fun stopDiscovery() {
        discovery?.let { try { nsd?.stopServiceDiscovery(it) } catch (_: IllegalArgumentException) {} }
        discovery = null
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    /** Solo il registro di QUESTA app (Android non permette di leggere quello delle altre). */
    private fun copyDiagnostics() {
        Thread({
            val text = try {
                val p = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "800", "--pid=${android.os.Process.myPid()}")
                    .redirectErrorStream(true).start()
                p.inputStream.bufferedReader().use { it.readText() }
            } catch (e: Exception) { "registro non disponibile: ${e.message}" }
            val header = "PeterCast Sender ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE} · ${Build.MODEL}\n" +
                "Stato: ${CastState.current.phase} — ${CastState.current.message}\n\n"
            runOnUiThread {
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("PeterCast diagnostica", header + text))
                Toast.makeText(this, "Diagnostica copiata negli appunti: incollala in un messaggio", Toast.LENGTH_LONG).show()
            }
        }, "petercast-diag").start()
    }
}
