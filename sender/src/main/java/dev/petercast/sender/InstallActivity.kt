package dev.petercast.sender

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import dev.petercast.sender.adb.AdbAuthRejected
import dev.petercast.sender.adb.AdbClient
import dev.petercast.sender.adb.AdbKeys
import dev.petercast.sender.adb.FireTvFinder
import java.io.EOFException
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors

/**
 * Installa o aggiorna PeterCast sulla Fire TV dal telefono, via "Debug ADB" in rete locale.
 * La Fire TV viene trovata da sola (mDNS + scansione della sottorete); l'APK della TV e' incluso nel sender.
 */
class InstallActivity : Activity() {

    companion object {
        const val ASSET = "receiver.apk"
        private const val RECEIVER_PKG = "dev.petercast.receiver"

        fun isAvailable(ctx: Context): Boolean =
            try { ctx.assets.list("")?.contains(ASSET) == true } catch (_: Exception) { false }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "petercast-install") }
    private lateinit var finder: FireTvFinder
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var statusText: TextView
    private lateinit var searchState: TextView
    private lateinit var progress: ProgressBar
    private var devices: List<FireTvFinder.Device> = emptyList()
    @Volatile private var busy = false
    @Volatile private var apkFile: File? = null
    @Volatile private var apkVersion: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_install)
        statusText = findViewById(R.id.status)
        searchState = findViewById(R.id.search_state)
        progress = findViewById(R.id.progress)
        val list = findViewById<ListView>(R.id.devices)
        adapter = ArrayAdapter(this, R.layout.item_receiver, ArrayList())
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> devices.getOrNull(pos)?.let { confirmInstall(it) } }

        val ipEdit = findViewById<EditText>(R.id.manual_ip)
        findViewById<Button>(R.id.add).setOnClickListener {
            val ip = ipEdit.text.toString().trim()
            if (Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(ip)) finder.addManual(ip)
            else statusText.text = "Indirizzo IP non valido."
        }
        findViewById<TextView>(R.id.forget).setOnClickListener {
            AdbKeys.forget(this)
            statusText.text = "Autorizzazione dimenticata: alla prossima installazione la TV chiederà di nuovo «Consenti»."
        }

        // Copia l'APK incluso in un file temporaneo (serve la dimensione esatta) e ne legge la versione.
        worker.execute {
            val f = File(cacheDir, ASSET)
            assets.open(ASSET).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
            @Suppress("DEPRECATION")
            val v = packageManager.getPackageArchiveInfo(f.path, 0)?.versionName
            apkFile = f
            apkVersion = v
            main.post {
                findViewById<TextView>(R.id.apk_info).text =
                    "Versione da installare: ${v ?: "?"} (${f.length() / (1024 * 1024)} MB)"
            }
        }

        finder = FireTvFinder(this) { d -> devices = d; render() }
    }

    override fun onStart() {
        super.onStart()
        finder.start()
        main.postDelayed(searchTicker, 1000)
    }

    override fun onStop() {
        main.removeCallbacks(searchTicker)
        finder.stop()
        finder = FireTvFinder(this) { d -> devices = d; render() }
        super.onStop()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private val searchTicker = object : Runnable {
        override fun run() {
            render()
            if (!finder.finishedScan) main.postDelayed(this, 1000)
        }
    }

    private fun render() {
        adapter.clear()
        adapter.addAll(devices.map { d ->
            val name = d.name ?: "Dispositivo"
            val adb = adbHint(d)
            val pc = if (d.hasPeterCast && d.adbOpen) " · PeterCast già installato" else ""
            "$name — ${d.ip}\n$adb$pc"
        })
        searchState.text = when {
            !finder.finishedScan -> getString(R.string.install_searching)
            devices.none { it.adbOpen } && devices.any { it.hasPeterCast } ->
                "PeterCast è già installato sulla TV: questa schermata serve solo per aggiornarlo. Controllo ogni 5 secondi…"
            devices.none { it.adbOpen } -> getString(R.string.install_none)
            else -> "Tocca la Fire TV su cui installare PeterCast."
        }
    }

    /** Cosa fare, in base a cio' che la TV stessa riferisce (PeterCast /status.json) e a cosa risponde in rete. */
    private fun adbHint(d: FireTvFinder.Device): String = when {
        d.adbOpen -> "Debug ADB attivo: pronta"
        !d.reachable -> "Non risponde: TV spenta o in standby. Accendila (basta il telecomando)"
        d.adbEnabled == false -> "«Debug ADB» è spento: attivalo nelle Opzioni sviluppatore della TV"
        d.adbEnabled == true && d.adbListening == false ->
            "«Debug ADB» è attivo ma bloccato (capita a Fire OS dopo lo standby): disattivalo e riattivalo, senza riavviare"
        d.adbEnabled == true && d.adbListening == true ->
            "La TV è pronta ma il telefono non la raggiunge sulla porta 5555 (Wi-Fi in risparmio energetico?): nuovo tentativo…"
        else -> "Debug ADB non risponde: controlla che sia attivo; se lo è, disattivalo e riattivalo"
    }

    private fun confirmInstall(d: FireTvFinder.Device) {
        if (busy) return
        if (!d.adbOpen) {
            // Si prova comunque: la verifica puo' essere stata sfortunata (Wi-Fi della TV appena uscito dal risparmio).
            statusText.text = "${adbHint(d)}. Provo comunque a collegarmi…"
            finder.addManual(d.ip)
        }
        AlertDialog.Builder(this)
            .setTitle("Installare PeterCast?")
            .setMessage("PeterCast ${apkVersion ?: ""} verrà installato su ${d.name ?: d.ip}. Se è già presente viene aggiornato, mantenendo impostazioni e abbinamenti.")
            .setPositiveButton("Installa") { _, _ -> install(d.ip, uninstallFirst = false) }
            .setNegativeButton("Annulla", null)
            .show()
    }

    private fun status(msg: String, p: Int? = null) = main.post {
        statusText.text = msg
        if (p == null) progress.visibility = View.GONE
        else { progress.visibility = View.VISIBLE; progress.progress = p }
    }

    private fun install(ip: String, uninstallFirst: Boolean) {
        busy = true
        worker.execute {
            try {
                val apk = apkFile ?: throw IllegalStateException("APK non ancora pronto, riprova tra un istante")
                status("Connessione a $ip…")
                AdbClient.connect(ip, keys = AdbKeys.load(this), connectTimeoutMs = 8000, onWaitingForUser = {
                    status("Sulla TV compare «Consentire debug USB?»: spunta «Consenti sempre da questo computer» e premi OK.")
                }).use { adb ->
                    val before = adb.shell("dumpsys package $RECEIVER_PKG | grep -m1 versionName").substringAfter("versionName=", "").trim()
                    if (uninstallFirst) {
                        status("Rimozione della versione precedente…")
                        adb.shell("pm uninstall $RECEIVER_PKG")
                    }
                    val total = apk.length()
                    var lastPct = -1
                    val result = apk.inputStream().buffered().use { input ->
                        adb.install(input, total) { sent ->
                            val pct = (sent * 100 / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                status(if (sent < total) "Invio dell'app alla TV… $pct%" else "Installazione sulla TV…", pct * 10)
                            }
                        }
                    }
                    when {
                        result.contains("Success") -> {
                            adb.shell("am start -n $RECEIVER_PKG/.MainActivity")
                            val what = if (before.isNotEmpty() && !uninstallFirst) "aggiornato ($before → ${apkVersion ?: "?"})" else "installato"
                            status("PeterCast $what e aperto sulla TV. ✓")
                        }
                        result.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE") && !uninstallFirst -> main.post { askUninstall(ip) }
                        result.contains("INSTALL_FAILED_VERSION_DOWNGRADE") ->
                            status("Sulla TV c'è già una versione più recente ($before): nessuna modifica.")
                        else -> status("Installazione non riuscita: $result")
                    }
                }
            } catch (e: AdbAuthRejected) {
                status("La TV ha rifiutato l'autorizzazione. Riprova e premi OK sul messaggio della TV.")
            } catch (e: EOFException) {
                status("La TV ha chiuso la connessione (autorizzazione negata o scaduta?). Riprova.")
            } catch (e: SocketTimeoutException) {
                status("Nessuna risposta dalla TV: conferma il messaggio «Consenti» sulla TV e riprova.")
            } catch (e: ConnectException) {
                status("Impossibile collegarsi a $ip:5555: «Debug ADB» è attivo sulla TV?")
            } catch (e: Exception) {
                status("Errore: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                busy = false
            }
        }
    }

    private fun askUninstall(ip: String) {
        AlertDialog.Builder(this)
            .setTitle("Versione non compatibile")
            .setMessage("Sulla TV c'è una versione di PeterCast firmata in modo diverso (per esempio una build di prova). Va disinstallata prima: impostazioni e dispositivi abbinati della TV andranno persi. Procedere?")
            .setPositiveButton("Disinstalla e installa") { _, _ -> install(ip, uninstallFirst = true) }
            .setNegativeButton("Annulla") { _, _ -> status("Installazione annullata.") }
            .show()
    }
}
