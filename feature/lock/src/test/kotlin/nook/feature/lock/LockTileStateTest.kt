package nook.feature.lock

import android.service.quicksettings.Tile
import org.junit.Assert.assertEquals
import org.junit.Test

/** ADR-098 item 4 (security review L): under discreet mode the tile never says whether Nook is open. */
class LockTileStateTest {
    @Test
    fun `discreet mode fixes the tile state`() {
        assertEquals(Tile.STATE_INACTIVE, LockTileService.tileState(discreet = true, contentMayShow = true))
        assertEquals(Tile.STATE_INACTIVE, LockTileService.tileState(discreet = true, contentMayShow = false))
    }

    @Test
    fun `otherwise the tile shows whether Nook is open`() {
        assertEquals(Tile.STATE_ACTIVE, LockTileService.tileState(discreet = false, contentMayShow = true))
        assertEquals(Tile.STATE_INACTIVE, LockTileService.tileState(discreet = false, contentMayShow = false))
    }
}
