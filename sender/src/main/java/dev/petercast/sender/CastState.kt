package dev.petercast.sender

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/** Stato della trasmissione condiviso tra CastService e SenderActivity (notifiche sul main thread). */
object CastState {
    enum class Phase { IDLE, CONNECTING, CASTING, ERROR }

    data class Snapshot(
        val phase: Phase = Phase.IDLE,
        val message: String = "",
        val target: String? = null,
        val videoFrames: Long = 0,
        val audioFrames: Long = 0,
        val audio: Boolean = false,
        /** Il ricevitore ha rifiutato l'abbinamento salvato: serve di nuovo il PIN. */
        val needPin: Boolean = false,
    )

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(Snapshot) -> Unit>()

    @Volatile var current = Snapshot()
        private set

    fun update(transform: (Snapshot) -> Snapshot) {
        val s = synchronized(this) { transform(current).also { current = it } }
        main.post { listeners.forEach { it(s) } }
    }

    fun observe(l: (Snapshot) -> Unit) {
        listeners += l
        main.post { l(current) }
    }

    fun remove(l: (Snapshot) -> Unit) {
        listeners -= l
    }
}
