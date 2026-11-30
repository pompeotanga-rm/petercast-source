package dev.petercast.receiver.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log

private const val TAG = "PeterCast/NSD"

/**
 * Pubblica il servizio mDNS/DNS-SD `_petercast._tcp` tramite NsdManager.
 * Tiene un MulticastLock finché il servizio è pubblicato: su alcuni Fire TV
 * il filtro multicast del chip Wi-Fi scarta le query mDNS in arrivo.
 */
class NsdAdvertiser(context: Context) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var listener: NsdManager.RegistrationListener? = null

    @Volatile var registeredName: String? = null
        private set

    fun register(
        name: String,
        serviceType: String,
        port: Int,
        txt: Map<String, String>,
        onResult: (registeredName: String?, error: String?) -> Unit,
    ) {
        unregister()
        multicastLock = wifi.createMulticastLock("petercast-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
        val info = NsdServiceInfo().apply {
            serviceName = name
            this.serviceType = serviceType
            setPort(port)
            txt.forEach { (k, v) ->
                try { setAttribute(k, v) } catch (e: IllegalArgumentException) { Log.w(TAG, "TXT '$k' scartato: ${e.message}") }
            }
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(si: NsdServiceInfo) {
                // Il nome può cambiare in caso di conflitto (es. "Fire TV (2)").
                registeredName = si.serviceName
                Log.i(TAG, "registrato '${si.serviceName}' $serviceType porta $port")
                onResult(si.serviceName, null)
            }

            override fun onRegistrationFailed(si: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "registrazione fallita, codice $errorCode")
                registeredName = null
                onResult(null, "NSD errore $errorCode")
            }

            override fun onServiceUnregistered(si: NsdServiceInfo) {
                Log.i(TAG, "deregistrato '${si.serviceName}'")
            }

            override fun onUnregistrationFailed(si: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "deregistrazione fallita, codice $errorCode")
            }
        }
        listener = l
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
    }

    fun unregister() {
        listener?.let {
            try { nsd.unregisterService(it) } catch (e: IllegalArgumentException) {
                Log.w(TAG, "listener non registrato: ${e.message}")
            }
        }
        listener = null
        registeredName = null
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    companion object {
        fun defaultTxt(receiverId: String? = null): Map<String, String> = listOfNotNull(
            receiverId?.let { "id" to it },
            "proto" to "1",
            "model" to Build.MODEL.take(40),
            "vcodec" to "h264",
            "acodec" to "aac",
        ).toMap()
    }
}
