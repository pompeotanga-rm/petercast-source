package dev.petercast.receiver.cast

import android.content.Context
import android.os.Build
import dev.petercast.receiver.discovery.NsdAdvertiser
import java.util.UUID

/**
 * Modulo 1 — Discovery: pubblica `_googlecast._tcp` con NsdManager.
 *
 * Il MulticastLock è acquisito da [NsdAdvertiser] finché il servizio è pubblicato
 * (permesso CHANGE_WIFI_MULTICAST_STATE nel Manifest): sui Fire TV il filtro multicast
 * del chip Wi-Fi altrimenti scarta le query mDNS in arrivo.
 *
 * Record TXT (chiavi lette dai sender):
 *   id  identificativo stabile, 32 cifre esadecimali (persistito nelle preferenze)
 *   fn  nome mostrato nell'elenco del sender
 *   md  modello
 *   ca  capacità: 1 = uscita video | 4 = uscita audio
 *   ve  versione formato TXT ("05")
 *   ic  percorso dell'icona (non servito: solo per compatibilità)
 *   st  0 = nessuna app attiva, 1 = app in esecuzione
 *   rs  nome dell'app in esecuzione (vuoto se inattiva)
 *   nf, cd, rm, bs  campi accessori
 */
class CastDiscovery(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("cast", Context.MODE_PRIVATE)
    private val advertiser = NsdAdvertiser(context)

    val deviceId: String = prefs.getString("device_id", null) ?: UUID.randomUUID().toString()
        .replace("-", "").also { prefs.edit().putString("device_id", it).apply() }

    private var name = ""
    private var port = CastServer.DEFAULT_PORT
    private var running = false

    fun txt(friendlyName: String, appRunning: Boolean): Map<String, String> = linkedMapOf(
        "id" to deviceId,
        "cd" to deviceId.uppercase(),
        "rm" to "",
        "ve" to "05",
        "md" to "PeterCast ${Build.MODEL}".take(40),
        "ic" to "/setup/icon.png",
        "fn" to friendlyName.take(60),
        "ca" to "5",
        "st" to if (appRunning) "1" else "0",
        "bs" to "",
        "nf" to "1",
        "rs" to if (appRunning) "Default Media Receiver" else "",
    )

    fun start(friendlyName: String, port: Int, onResult: (String?, String?) -> Unit) {
        name = friendlyName
        this.port = port
        running = true
        // Nome d'istanza unico per dispositivo; il nome leggibile viaggia nel TXT "fn".
        advertiser.register("PeterCast-$deviceId", SERVICE_TYPE, port, txt(friendlyName, false), onResult)
    }

    /** Ripubblica il TXT quando l'app Cast parte o si ferma (st/rs). */
    fun updateAppRunning(appRunning: Boolean) {
        if (!running) return
        advertiser.register("PeterCast-$deviceId", SERVICE_TYPE, port, txt(name, appRunning)) { _, _ -> }
    }

    fun stop() {
        running = false
        advertiser.unregister()
    }

    companion object {
        const val SERVICE_TYPE = "_googlecast._tcp"
    }
}
