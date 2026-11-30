package dev.petercast.receiver.cast

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.security.auth.x500.X500Principal

private const val TAG = "PeterCast/CastTls"

/**
 * Modulo 2 — Certificato TLS autofirmato per la porta 8009.
 *
 * La coppia di chiavi RSA viene generata nell'AndroidKeyStore, che crea automaticamente un
 * certificato X.509 autofirmato (nessuna libreria esterna). La chiave privata non lascia mai
 * il keystore. Il certificato cifra il canale ma NON è un certificato di dispositivo Cast:
 * non autentica PeterCast verso Chrome/Android (vedi deviceauth in CastServer).
 */
object CastTls {
    private const val ALIAS = "petercast-cast-tls"
    private const val VALIDITY_MS = 365L * 24 * 3600 * 1000

    @Volatile private var cached: SSLSocketFactory? = null

    @Synchronized
    fun socketFactory(): SSLSocketFactory {
        cached?.let { return it }
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val cert = ks.getCertificate(ALIAS) as? X509Certificate
        val expiring = cert == null || cert.notAfter.time - System.currentTimeMillis() < 7L * 24 * 3600 * 1000
        if (expiring) {
            if (cert != null) ks.deleteEntry(ALIAS)
            generate()
            Log.i(TAG, "generato nuovo certificato TLS autofirmato ($ALIAS)")
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, null)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, null)
        return ctx.socketFactory.also { cached = it }
    }

    private fun generate() {
        val now = System.currentTimeMillis()
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(2048)
            .setCertificateSubject(X500Principal("CN=PeterCast Cast receiver"))
            .setCertificateSerialNumber(BigInteger.valueOf(now))
            .setCertificateNotBefore(Date(now - 3600_000))
            .setCertificateNotAfter(Date(now + VALIDITY_MS))
            // TLS 1.2 (Conscrypt firma digest già calcolati → DIGEST_NONE) e TLS 1.3 (PSS).
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE, KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
            initialize(spec)
            generateKeyPair()
        }
    }
}
