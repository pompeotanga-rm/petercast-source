package dev.petercast.sender.adb

import android.content.Context
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * Coppia di chiavi RSA 2048 con cui il telefono si presenta alla Fire TV via ADB.
 * Generata al primo uso, salvata nello storage privato dell'app (escluso dal backup: allowBackup=false).
 */
object AdbKeys {
    private const val PRIV = "adb_key.pk8"
    private const val PUB = "adb_key.x509"

    @Synchronized
    fun load(ctx: Context): KeyPair {
        val dir = File(ctx.filesDir, "adb").apply { mkdirs() }
        val fPriv = File(dir, PRIV)
        val fPub = File(dir, PUB)
        val kf = KeyFactory.getInstance("RSA")
        if (fPriv.isFile && fPub.isFile) {
            try {
                return KeyPair(
                    kf.generatePublic(X509EncodedKeySpec(fPub.readBytes())),
                    kf.generatePrivate(PKCS8EncodedKeySpec(fPriv.readBytes())),
                )
            } catch (_: Exception) {
                // file danneggiati: si rigenera (la TV chiedera' di nuovo l'autorizzazione)
            }
        }
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        fPriv.writeBytes(kp.private.encoded)
        fPub.writeBytes(kp.public.encoded)
        return kp
    }

    /** Elimina la chiave: alla prossima installazione la TV chiedera' di nuovo "Consenti". */
    fun forget(ctx: Context) {
        File(ctx.filesDir, "adb").deleteRecursively()
    }
}
