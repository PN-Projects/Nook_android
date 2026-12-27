package nook.feature.vault

import nook.core.common.error.ErrorCode
import nook.core.media.VaultEntry
import nook.core.media.VaultKind
import nook.core.media.VaultRef
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ADR-122: the vault shows placeholders while it loads, the grid once anything is there, the empty state only when
 * the load succeeded with nothing, and an error state (with Try again) when the first load failed. Before, a failed
 * load said "Nothing here yet".
 */
class VaultBodyTest {
    private val entry = VaultEntry(
        ref = VaultRef("a", "a.bin", ByteArray(0)),
        kind = VaultKind.Photos,
        mine = true,
        displayName = "",
        mediaType = "image/jpeg",
        byteSize = 1L,
        createdAt = 0L,
        durationMillis = 0L,
        captureProtected = false,
        exported = false,
        thumbnail = null,
    )

    @Test
    fun `a load in progress with nothing yet shows placeholders`() {
        assertEquals(VaultBody.Loading, vaultBody(VaultGrid(loading = true), problem = null))
    }

    @Test
    fun `a finished load with nothing shows the empty state`() {
        assertEquals(VaultBody.Empty, vaultBody(VaultGrid(loading = false), problem = null))
    }

    @Test
    fun `a failed load with nothing shows the error state, never the empty state`() {
        assertEquals(VaultBody.Error, vaultBody(VaultGrid(loading = false), ErrorCode.STORAGE_LOCKED))
        assertEquals(VaultBody.Error, vaultBody(VaultGrid(loading = false), ErrorCode.STORAGE_IO))
    }

    @Test
    fun `anything loaded shows the grid, whatever else is pending`() {
        val grid = VaultGrid(listOf(entry), more = true, loading = true)
        assertEquals(VaultBody.Grid, vaultBody(grid, problem = null))
        assertEquals(VaultBody.Grid, vaultBody(grid, ErrorCode.STORAGE_IO))
    }
}
