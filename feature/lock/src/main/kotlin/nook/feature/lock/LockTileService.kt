package nook.feature.lock

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dagger.hilt.android.AndroidEntryPoint
import nook.core.designsystem.secure.DiscreetMode
import javax.inject.Inject

/**
 * The Quick Settings tile (FR-SEC-6, ADR-098 item 4): one tap runs the panic lock from anywhere, the lock screen
 * included, without opening Nook. It reads nothing private. Its manifest label is the neutral "Quick lock", which the
 * tile list shows and the system draws before the service first binds; once bound it reads "Lock Nook" and shows
 * whether Nook is open, except under discreet mode, where it keeps "Quick lock" and a fixed state, so a person holding
 * the locked phone learns from Quick Settings neither that this tile is Nook's nor whether Nook is open.
 *
 * Bound only by the system: the manifest requires BIND_QUICK_SETTINGS_TILE, a permission only the system holds, so
 * no other app can call it even though the platform needs the service exported. A tap on a locked phone never asks
 * to unlock the phone first: locking needs no authentication.
 */
@AndroidEntryPoint
class LockTileService : TileService() {
    @Inject
    lateinit var panic: PanicLock

    @Inject
    lateinit var lock: AppLockController

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        panic.trigger(PanicTrigger.Tile)
        refresh()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val discreet = DiscreetMode.on.value
        tile.label = getString(if (discreet) R.string.panic_tile_label_discreet else R.string.panic_tile_label)
        tile.contentDescription = tile.label
        tile.state = tileState(discreet, lock.contentMayShow())
        tile.updateTile()
    }

    internal companion object {
        /** Pure, tested: under discreet mode the state is fixed and says nothing about Nook. O(1). */
        fun tileState(discreet: Boolean, contentMayShow: Boolean): Int =
            if (!discreet && contentMayShow) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
    }
}
