package dev.petercast.receiver.cast

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface

private const val TAG = "PeterCast/CastPlayer"

/**
 * Player per i LOAD Cast: MediaPlayer di sistema (HLS e MP4/HTTP progressivo su Fire OS),
 * renderizzato sulla stessa Surface della SurfaceView a schermo intero di PeterCast.
 * Tutti i metodi vanno chiamati sul main thread (li inoltra ReceiverService).
 */
class CastPlayer(private val listener: Listener) {
    interface Listener {
        /** "PLAYING", "PAUSED", "BUFFERING" oppure "IDLE" con motivo FINISHED/ERROR. */
        fun onState(state: String, idleReason: String?)
        fun onVideoSize(width: Int, height: Int)
    }

    private val main = Handler(Looper.getMainLooper())
    private var mp: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false
    private var playWhenReady = true
    private var pendingSeekMs = 0
    private var volume = 1f
    private var muted = false

    @Volatile var positionSec = 0.0
        private set
    @Volatile var durationSec: Double? = null
        private set
    val isActive: Boolean get() = mp != null

    private val ticker = object : Runnable {
        override fun run() {
            val p = mp ?: return
            if (prepared) {
                try {
                    positionSec = p.currentPosition / 1000.0
                } catch (_: IllegalStateException) {}
            }
            main.postDelayed(this, 500)
        }
    }

    fun setSurface(s: Surface?) {
        surface = s
        try { mp?.setSurface(s) } catch (e: IllegalStateException) { Log.w(TAG, "setSurface: ${e.message}") }
    }

    fun load(url: String, startSec: Double, autoplay: Boolean) {
        release()
        playWhenReady = autoplay
        pendingSeekMs = (startSec * 1000).toInt().coerceAtLeast(0)
        positionSec = startSec
        durationSec = null
        val p = MediaPlayer()
        mp = p
        try {
            p.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            p.setSurface(surface)
            p.setScreenOnWhilePlaying(true)
            p.setOnPreparedListener { onPrepared(it) }
            p.setOnCompletionListener { if (it === mp) { listener.onState("IDLE", "FINISHED"); release() } }
            p.setOnErrorListener { mpx, what, extra ->
                if (mpx === mp) {
                    Log.w(TAG, "errore riproduzione what=$what extra=$extra")
                    listener.onState("IDLE", "ERROR")
                    release()
                }
                true
            }
            p.setOnInfoListener { _, what, _ ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> listener.onState("BUFFERING", null)
                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> listener.onState(if (p.isPlaying) "PLAYING" else "PAUSED", null)
                }
                false
            }
            p.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) listener.onVideoSize(w, h) }
            // Solo URL già validati da CastServer.rejectReason (http/https).
            p.setDataSource(url)
            p.prepareAsync()
            main.post(ticker)
            Log.i(TAG, "preparazione $url")
        } catch (e: Exception) {
            Log.w(TAG, "impossibile aprire l'URL: ${e.message}")
            listener.onState("IDLE", "ERROR")
            release()
        }
    }

    private fun onPrepared(p: MediaPlayer) {
        if (p !== mp) return
        prepared = true
        durationSec = p.duration.takeIf { it > 0 }?.div(1000.0)
        if (pendingSeekMs > 0) p.seekTo(pendingSeekMs)
        applyVolume()
        if (playWhenReady) { p.start(); listener.onState("PLAYING", null) } else listener.onState("PAUSED", null)
    }

    fun play() {
        playWhenReady = true
        val p = mp ?: return
        if (prepared && !p.isPlaying) p.start()
    }

    fun pause() {
        playWhenReady = false
        val p = mp ?: return
        if (prepared && p.isPlaying) p.pause()
    }

    fun seek(sec: Double) {
        val ms = (sec * 1000).toInt().coerceAtLeast(0)
        val p = mp ?: return
        if (prepared) p.seekTo(ms) else pendingSeekMs = ms
        positionSec = sec
    }

    fun setVolume(level: Double, mute: Boolean) {
        volume = level.toFloat().coerceIn(0f, 1f)
        muted = mute
        applyVolume()
    }

    private fun applyVolume() {
        val v = if (muted) 0f else volume
        try { mp?.setVolume(v, v) } catch (_: IllegalStateException) {}
    }

    fun release() {
        main.removeCallbacks(ticker)
        mp?.let {
            try { it.reset() } catch (_: Exception) {}
            it.release()
        }
        mp = null
        prepared = false
    }
}
