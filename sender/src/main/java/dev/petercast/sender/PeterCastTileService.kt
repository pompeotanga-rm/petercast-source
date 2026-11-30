package dev.petercast.sender

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Riquadro "PeterCast" nelle Impostazioni rapide: un tocco avvia il mirroring verso l'ultimo
 * televisore abbinato, un altro tocco lo ferma.
 */
class PeterCastTileService : TileService() {

    private val listener: (CastState.Snapshot) -> Unit = { refresh(it) }

    override fun onStartListening() {
        super.onStartListening()
        CastState.observe(listener)
    }

    override fun onStopListening() {
        CastState.remove(listener)
        super.onStopListening()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val phase = CastState.current.phase
        if (phase == CastState.Phase.CASTING || phase == CastState.Phase.CONNECTING) {
            startService(Intent(this, CastService::class.java).setAction(CastService.ACTION_STOP))
            return
        }
        val intent = Intent(this, QuickCastActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Android 14+: startActivityAndCollapse accetta solo un PendingIntent.
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh(s: CastState.Snapshot) {
        val tile = qsTile ?: return
        val active = s.phase == CastState.Phase.CASTING || s.phase == CastState.Phase.CONNECTING
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (active) getString(R.string.tile_casting) else Pairings(this).last()?.name
        }
        tile.updateTile()
    }

    companion object {
        /** Chiede al sistema di aggiornare il riquadro quando cambia lo stato della trasmissione. */
        fun requestRefresh(context: Context) {
            try {
                requestListeningState(context, ComponentName(context, PeterCastTileService::class.java))
            } catch (_: Exception) {
                // riquadro non aggiunto dall'utente: niente da aggiornare
            }
        }
    }
}
