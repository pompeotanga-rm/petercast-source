package dev.petercast.receiver

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import dev.petercast.receiver.net.SenderDownloadServer
import dev.petercast.receiver.util.Stats
import io.nayuki.qrcodegen.QrCode

/**
 * UI TV in grafica "Pop" (sempre gialla), interamente navigabile con D-pad:
 *  - schermata d'attesa con nome mDNS, IP:porta e due pulsanti focusabili;
 *  - durante la sessione: video a schermo intero; OK/MENU = statistiche on/off;
 *    BACK = disconnette il sender, secondo BACK = esce.
 */
class MainActivity : Activity(), SurfaceHolder.Callback, ReceiverService.StatusListener {

    private lateinit var surfaceView: SurfaceView
    private lateinit var idlePanel: View
    private lateinit var titleText: TextView
    private lateinit var addressText: TextView
    private lateinit var stateText: TextView
    private lateinit var pinText: TextView
    private lateinit var qrImage: android.widget.ImageView
    private lateinit var qrLabel: TextView
    private var qrUrl: String? = null
    private lateinit var btnAbout: Button
    private lateinit var statsTable: TableLayout
    private lateinit var btnRestart: Button
    private lateinit var btnStats: Button
    private lateinit var pinCaption: TextView
    private lateinit var qrCard: View
    private lateinit var qrHint: View
    private lateinit var connectedPanel: View
    private lateinit var connectedPeer: TextView
    private lateinit var idleAnim: PopAnim
    private lateinit var connAnim: PopAnim

    private var service: ReceiverService? = null
    private var surfaceReady = false
    private var statsVisible = false
    private var lastStatus: ReceiverService.Status? = null
    private var connected = false
    private var lastBackMs = 0L
    private var videoW = 16
    private var videoH = 9
    private val main = Handler(Looper.getMainLooper())

    private val statsTicker = object : Runnable {
        override fun run() {
            service?.let { if (statsVisible) showStats(it.stats) }
            main.postDelayed(this, 1000)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as ReceiverService.LocalBinder).service
            service = s
            s.setStatusListener(this@MainActivity)
            if (surfaceReady) s.attachSurface(surfaceView.holder.surface)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        surfaceView = findViewById(R.id.surface)
        idlePanel = findViewById(R.id.idle_panel)
        titleText = findViewById(R.id.title)
        addressText = findViewById(R.id.address)
        stateText = findViewById(R.id.state)
        pinText = findViewById(R.id.pin)
        qrImage = findViewById(R.id.qr)
        qrLabel = findViewById(R.id.qr_label)
        btnAbout = findViewById(R.id.btn_about)
        statsTable = findViewById(R.id.stats)
        btnRestart = findViewById(R.id.btn_restart)
        btnStats = findViewById(R.id.btn_stats)
        pinCaption = findViewById(R.id.pin_caption)
        qrCard = findViewById(R.id.qr_card)
        qrHint = findViewById(R.id.qr_hint)
        connectedPanel = findViewById(R.id.connected_panel)
        connectedPeer = findViewById(R.id.connected_peer)
        idleAnim = PopAnim(listOf(findViewById(R.id.idle_wave1), findViewById(R.id.idle_wave2), findViewById(R.id.idle_wave3)),
            findViewById(R.id.idle_rays))
        connAnim = PopAnim(listOf(findViewById(R.id.conn_wave1), findViewById(R.id.conn_wave2), findViewById(R.id.conn_wave3)),
            findViewById(R.id.conn_rays))

        surfaceView.holder.addCallback(this)
        btnRestart.setOnClickListener {
            service?.restartReceiver()
            Toast.makeText(this, R.string.restarting, Toast.LENGTH_SHORT).show()
        }
        btnStats.setOnClickListener { toggleStats() }
        btnAbout.setOnClickListener { showAbout() }
        findViewById<View>(R.id.logo).clipToOutline = true
        applyPopFont(findViewById(android.R.id.content))
        btnRestart.requestFocus()

        val intent = Intent(this, ReceiverService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    override fun onResume() {
        super.onResume()
        if (idlePanel.visibility == View.VISIBLE) idleAnim.start()
    }

    override fun onPause() {
        idleAnim.stop()
        connAnim.stop()
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, ReceiverService::class.java), connection, Context.BIND_AUTO_CREATE)
        main.post(statsTicker)
    }

    override fun onStop() {
        main.removeCallbacks(statsTicker)
        service?.setStatusListener(null)
        service?.detachSurface()
        unbindService(connection)
        service = null
        super.onStop()
    }

    // ---------- Surface ----------

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        service?.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        service?.detachSurface()
    }

    // ---------- Stato dal servizio ----------

    override fun onStatus(status: ReceiverService.Status) {
        lastStatus = status
        val wasConnected = connected
        connected = status.state == ReceiverService.State.CONNECTED
        if (wasConnected && !connected) clearVideo()
        titleText.text = status.serviceName ?: getString(R.string.app_name)
        addressText.text = if (status.ip != null) "● pronto · ${status.ip}" + (if (status.airplay) " · AirPlay" else "") else "IP non disponibile"
        stateText.text = status.message
        // Durante l'abbinamento AirPlay il codice da digitare sul Mac/iPhone prende il posto del PIN del telefono.
        val ap = status.airplayPin
        pinCaption.setText(if (ap != null) R.string.pin_caption_airplay else R.string.pin_caption)
        pinText.setTextColor(getColor(if (ap != null) R.color.pop_blue else R.color.pop_red_text))
        pinText.text = if (ap != null) getString(R.string.airplay_pin_label, ap)
            else if (status.pin.length == 6) getString(R.string.pin_label, status.pin.substring(0, 3) + " " + status.pin.substring(3)) else ""
        showQr(status.downloadUrl)
        if (connected && !wasConnected) showConnected(status.peer)
        idlePanel.visibility = if (connected) View.GONE else View.VISIBLE
        if (connected) idleAnim.stop() else idleAnim.start()
        if (!connected) {
            hideConnected()
            btnRestart.requestFocus()
        }
        if (connected && status.videoWidth > 0) onVideoSize(status.videoWidth, status.videoHeight)
    }

    private fun onVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        videoW = width
        videoH = height
        fitSurface()
    }

    /**
     * A fine sessione il decoder rilasciato lascia sulla Surface l'ultimo fotogramma:
     * nascondere e rimostrare la SurfaceView distrugge e ricrea la superficie (nera).
     */
    private fun clearVideo() {
        surfaceView.visibility = View.INVISIBLE
        surfaceView.post { surfaceView.visibility = View.VISIBLE }
    }

    /** Letterbox: adatta la SurfaceView al rapporto d'aspetto del video. */
    private fun fitSurface() {
        val root = surfaceView.parent as View
        val rw = root.width
        val rh = root.height
        if (rw == 0 || rh == 0) {
            root.post { fitSurface() }
            return
        }
        val scale = minOf(rw.toFloat() / videoW, rh.toFloat() / videoH)
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        lp.width = (videoW * scale).toInt()
        lp.height = (videoH * scale).toInt()
        surfaceView.layoutParams = lp
    }

    /** Informazioni, privacy e licenze open-source (obbligo di attribuzione Apache-2.0). */
    private fun showAbout() {
        val notices = resources.openRawResource(R.raw.third_party_notices).bufferedReader().use { it.readText() }
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        val builder = AlertDialog.Builder(this)
        // Il messaggio standard di AlertDialog non prende il focus: col telecomando il testo non scorrerebbe.
        val scroller = ScrollView(builder.context).apply {
            isFocusable = true
            addView(TextView(context).apply {
                text = getString(R.string.about_body) + "\n\n" + notices
                val side = (24 * resources.displayMetrics.density).toInt()
                setPadding(side, side / 3, side, side / 3)
            })
        }
        // Altezza fissa: senza, il testo occupa tutta la finestra e nasconde titolo e pulsanti.
        val frame = FrameLayout(builder.context).apply {
            addView(scroller, FrameLayout.LayoutParams.MATCH_PARENT, resources.displayMetrics.heightPixels / 2)
        }
        builder
            .setTitle(getString(R.string.about_title, version))
            .setView(frame)
            .setPositiveButton(android.R.string.ok, null)
            .apply {
                val n = service?.trustedDevices() ?: 0
                if (n > 0) setNeutralButton(getString(R.string.revoke_devices, n)) { _, _ -> service?.revokeTrustedDevices() }
            }
            .show()
        scroller.requestFocus()
    }

    /** QR code (generatore Nayuki, MIT) con l'indirizzo di download del sender. */
    /**
     * Carattere "pop" (Archivo Black, OFL) sui testi con tag "pop". Caricato dagli asset e non da res/font:
     * i caratteri nei layout richiedono Android 8, mentre PeterCast gira anche su Fire OS 6 (Android 7.1).
     */
    private fun applyPopFont(v: View?) {
        val tf = popTypeface ?: try {
            android.graphics.Typeface.createFromAsset(assets, "fonts/archivo_black.ttf").also { popTypeface = it }
        } catch (_: Exception) { return }
        if (v is TextView && v.tag == "pop") v.typeface = tf
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) applyPopFont(v.getChildAt(i))
    }

    private var popTypeface: android.graphics.Typeface? = null

    /** "Collegato!" per 2 secondi quando arriva un telefono/Mac, poi il video. */
    private fun showConnected(peer: String?) {
        connectedPeer.text = peer?.substringBefore(" (")?.takeIf { it.isNotBlank() }?.let { "$it · l'immagine arriva tra un attimo" }
            ?: "L'immagine arriva tra un attimo"
        connectedPanel.visibility = View.VISIBLE
        connAnim.start()
        main.removeCallbacks(hideConnectedTask)
        main.postDelayed(hideConnectedTask, 2000)
    }

    private val hideConnectedTask = Runnable { hideConnected() }

    private fun hideConnected() {
        main.removeCallbacks(hideConnectedTask)
        connAnim.stop()
        connectedPanel.visibility = View.GONE
    }

    private fun showQr(url: String?) {
        if (url == qrUrl) return
        qrUrl = url
        if (url == null) {
            qrImage.visibility = View.GONE
            qrLabel.visibility = View.GONE
            qrCard.visibility = View.GONE
            qrHint.visibility = View.GONE
            return
        }
        val qr = QrCode.encodeText(url, QrCode.Ecc.MEDIUM)
        val scale = 8
        val bmp = android.graphics.Bitmap.createBitmap(qr.size * scale, qr.size * scale, android.graphics.Bitmap.Config.RGB_565)
        for (y in 0 until qr.size) for (x in 0 until qr.size) {
            val c = if (qr.getModule(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            for (dy in 0 until scale) for (dx in 0 until scale) bmp.setPixel(x * scale + dx, y * scale + dy, c)
        }
        qrImage.setImageBitmap(bmp)
        // L'indirizzo pubblico non sta nella scheda: lo legge il telefono dal QR.
        val shownSource = if (url == SenderDownloadServer.PUBLIC_URL) getString(R.string.qr_public_source) else url
        qrLabel.text = getString(R.string.qr_label, shownSource)
        qrImage.visibility = View.VISIBLE
        qrLabel.visibility = View.VISIBLE
        qrCard.visibility = View.VISIBLE
        qrHint.visibility = View.VISIBLE
    }

    private fun showStats(stats: Stats) {
        val session = lastStatus?.takeIf { it.state == ReceiverService.State.CONNECTED }
        val resolution = session?.takeIf { it.videoWidth > 0 }?.let { "${it.videoWidth}×${it.videoHeight}" } ?: "-"
        val version = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · build ${BuildConfig.BUILT_AT}"
        val rows = listOf("Versione" to version, "Sorgente" to (session?.peer ?: "-")) + stats.rows(resolution)
        rows.forEachIndexed { index, (label, value) ->
            val row = statsTable.getChildAt(index) as TableRow? ?: addStatsRow(label)
            val cell = row.getChildAt(1) as TextView
            // Riscrivere testi identici genera eventi continui: uiautomator (preflight) non trova mai la schermata ferma.
            if (cell.text.toString() != value) cell.text = value
        }
    }

    private fun addStatsRow(label: String): TableRow {
        val row = layoutInflater.inflate(R.layout.stats_row, statsTable, false) as TableRow
        (row.getChildAt(0) as TextView).text = label
        statsTable.addView(row)
        return row
    }

    private fun toggleStats() {
        statsVisible = !statsVisible
        statsTable.visibility = if (statsVisible) View.VISIBLE else View.GONE
        if (statsVisible) service?.let { showStats(it.stats) }
        btnStats.setText(if (statsVisible) R.string.hide_stats else R.string.show_stats)
    }

    // ---------- Telecomando ----------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (connected) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> {
                    toggleStats(); return true
                }
            }
        } else if (keyCode == KeyEvent.KEYCODE_MENU) {
            toggleStats(); return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Gestione BACK compatibile con Fire OS 6/7")
    override fun onBackPressed() {
        // Subito dopo il ritorno in primo piano lo Status puo' non essere ancora arrivato: si chiede al servizio.
        if (connected || service?.hasActiveSession() == true) {
            service?.disconnectCurrent()
            Toast.makeText(this, R.string.disconnected, Toast.LENGTH_SHORT).show()
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastBackMs < 2000) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        } else {
            lastBackMs = now
            Toast.makeText(this, R.string.press_back_again, Toast.LENGTH_SHORT).show()
        }
    }
}
