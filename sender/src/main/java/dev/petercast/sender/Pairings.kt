package dev.petercast.sender

import android.content.Context

/**
 * Memoria locale del sender (SharedPreferences private dell'app):
 *  - token di abbinamento per ogni ricevitore (chiave = id stabile del ricevitore);
 *  - ultimo ricevitore usato (per il riquadro delle Impostazioni rapide);
 *  - qualità di trasmissione scelta.
 * Il token vale come una "password" per quel televisore: resta nello storage privato dell'app
 * (non accessibile ad altre app senza root) ed è revocabile dalla TV.
 */
class Pairings(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("pairings", Context.MODE_PRIVATE)

    data class Receiver(val id: String?, val host: String, val port: Int, val name: String)

    fun token(receiverId: String?): String? = receiverId?.let { p.getString("token_$it", null) }

    fun saveToken(receiverId: String, token: String) {
        p.edit().putString("token_$receiverId", token).apply()
    }

    fun forgetToken(receiverId: String?) {
        if (receiverId != null) p.edit().remove("token_$receiverId").apply()
    }

    fun last(): Receiver? {
        val host = p.getString("last_host", null) ?: return null
        return Receiver(p.getString("last_id", null), host, p.getInt("last_port", PeterCastProtocol.DEFAULT_PORT),
            p.getString("last_name", host) ?: host)
    }

    fun saveLast(r: Receiver) {
        p.edit().putString("last_id", r.id).putString("last_host", r.host).putInt("last_port", r.port)
            .putString("last_name", r.name).apply()
    }

    var quality: Quality
        get() = Quality.fromKey(p.getString("quality", null))
        set(v) { p.edit().putString("quality", v.key).apply() }
}

/** Preset di qualità: lato lungo/corto massimi della cattura, fps e bitrate massimo dell'encoder. */
enum class Quality(val key: String, val label: String, val maxLong: Int, val maxShort: Int, val fps: Int, val maxBitrate: Int) {
    HD30("720p30", "720p · 30 fps (Wi-Fi debole)", 1280, 720, 30, 6_000_000),
    FHD30("1080p30", "1080p · 30 fps", 1920, 1080, 30, 10_000_000),
    FHD60("1080p60", "1080p · 60 fps (consigliato)", 1920, 1080, 60, 12_000_000);

    companion object {
        val DEFAULT = FHD60
        fun fromKey(k: String?): Quality = entries.firstOrNull { it.key == k } ?: DEFAULT
    }
}
