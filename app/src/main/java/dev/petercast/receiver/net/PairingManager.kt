package dev.petercast.receiver.net

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Autenticazione del sender con PIN a 6 cifre mostrato sulla TV (prova di presenza fisica).
 *
 * - PIN casuale (SecureRandom), rigenerato a ogni avvio del ricevitore.
 * - Confronto a tempo costante.
 * - Rate limit: max 5 errori/minuto per IP; oltre 20 errori/minuto in totale il pairing
 *   viene bloccato per 5 minuti e il PIN rigenerato (brute force non praticabile).
 * - Abbinamento persistente: dopo un PIN corretto il sender riceve un token casuale a 256 bit;
 *   il ricevitore conserva solo lo SHA-256 (max 16 dispositivi, il meno recente viene rimosso).
 *   Con il token valido non serve più il PIN (avvio con un tocco). Revocabili tutti dalla TV.
 */
object PairingManager {
    const val PIN_DIGITS = 6
    private const val WINDOW_MS = 60_000L
    private const val MAX_FAIL_PER_IP = 5
    private const val MAX_FAIL_GLOBAL = 20
    private const val LOCKOUT_MS = 5 * 60_000L

    private val rnd = SecureRandom()
    private val failuresByIp = HashMap<String, ArrayDeque<Long>>()
    private val failuresGlobal = ArrayDeque<Long>()
    private var lockedUntil = 0L

    @Volatile var pin: String = newPin()
        private set

    /** Persistenza dei token (SharedPreferences sul dispositivo, mappa in memoria nei test). */
    interface TokenStore {
        fun load(): Map<String, Long>
        fun save(tokens: Map<String, Long>)
    }

    const val MAX_TRUSTED = 16
    private var store: TokenStore? = null
    private val trusted = LinkedHashMap<String, Long>() // sha256 hex -> ultimo uso (ms)

    @Synchronized
    fun init(s: TokenStore) {
        store = s
        trusted.clear()
        trusted.putAll(s.load().entries.sortedBy { it.value }.takeLast(MAX_TRUSTED).associate { it.key to it.value })
    }

    @Synchronized
    fun trustedCount(): Int = trusted.size

    /** Dopo un PIN corretto: crea un token, ne salva solo l'hash, rimuove il dispositivo meno recente oltre 16. */
    @Synchronized
    fun issueToken(nowMs: Long = System.currentTimeMillis()): String {
        val raw = ByteArray(32).also { rnd.nextBytes(it) }
        val token = raw.joinToString("") { "%02x".format(it) }
        trusted[sha256(token)] = nowMs
        while (trusted.size > MAX_TRUSTED) trusted.remove(trusted.entries.minByOrNull { it.value }!!.key)
        store?.save(HashMap(trusted))
        return token
    }

    /** Verifica un token: un token sconosciuto conta come tentativo fallito (stesso rate limit del PIN). */
    @Synchronized
    fun verifyToken(token: String, ip: String, nowMs: Long = System.currentTimeMillis()): Result {
        prune(nowMs)
        if (nowMs < lockedUntil) return Result.RATE_LIMITED
        if ((failuresByIp[ip]?.size ?: 0) >= MAX_FAIL_PER_IP) return Result.RATE_LIMITED
        val h = sha256(token)
        // Confronto a tempo costante su tutte le voci.
        var match: String? = null
        for (k in trusted.keys) if (MessageDigest.isEqual(k.toByteArray(), h.toByteArray())) match = k
        if (match != null) {
            trusted[match] = nowMs
            store?.save(HashMap(trusted))
            failuresByIp.remove(ip)
            return Result.OK
        }
        failuresByIp.getOrPut(ip) { ArrayDeque() }.addLast(nowMs)
        failuresGlobal.addLast(nowMs)
        return Result.BAD_PIN
    }

    @Synchronized
    fun revokeAll() {
        trusted.clear()
        store?.save(emptyMap())
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** Chiamato a ogni avvio/riavvio del ricevitore. */
    @Synchronized
    fun regenerate(): String {
        pin = newPin()
        failuresByIp.clear()
        failuresGlobal.clear()
        lockedUntil = 0
        return pin
    }

    enum class Result { OK, BAD_PIN, RATE_LIMITED }

    @Synchronized
    fun verify(candidate: String?, ip: String, nowMs: Long = System.currentTimeMillis()): Result {
        prune(nowMs)
        if (nowMs < lockedUntil) return Result.RATE_LIMITED
        if ((failuresByIp[ip]?.size ?: 0) >= MAX_FAIL_PER_IP) return Result.RATE_LIMITED
        val ok = candidate != null &&
            MessageDigest.isEqual(candidate.toByteArray(Charsets.UTF_8), pin.toByteArray(Charsets.UTF_8))
        if (ok) {
            failuresByIp.remove(ip)
            return Result.OK
        }
        failuresByIp.getOrPut(ip) { ArrayDeque() }.addLast(nowMs)
        failuresGlobal.addLast(nowMs)
        if (failuresGlobal.size >= MAX_FAIL_GLOBAL) {
            lockedUntil = nowMs + LOCKOUT_MS
            pin = newPin()
            failuresGlobal.clear()
        }
        return Result.BAD_PIN
    }

    @Synchronized
    fun isLocked(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs < lockedUntil

    private fun prune(now: Long) {
        val it = failuresByIp.entries.iterator()
        while (it.hasNext()) {
            val q = it.next().value
            while (q.isNotEmpty() && now - q.first() > WINDOW_MS) q.removeFirst()
            if (q.isEmpty()) it.remove()
        }
        while (failuresGlobal.isNotEmpty() && now - failuresGlobal.first() > WINDOW_MS) failuresGlobal.removeFirst()
    }

    private fun newPin(): String {
        var max = 1
        repeat(PIN_DIGITS) { max *= 10 }
        return rnd.nextInt(max).toString().padStart(PIN_DIGITS, '0')
    }
}
