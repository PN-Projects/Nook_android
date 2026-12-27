package nook.feature.location

import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Hkdf
import nook.core.location.EdgeSecret
import nook.core.location.GridEdge
import nook.core.location.GridKey
import java.io.Closeable

/**
 * The pairing's grid (ADR-106 item 4 and amendment), derived from the 16-byte seed in the `location.gridSeed` row with
 * HKDF-SHA256: the grid offsets under [DomainLabel.LocationGridOffset], and each edge's secret shift under
 * [DomainLabel.LocationGridEdge]. The partner learns the offsets from shared points but, HKDF being one-way, never the
 * seed, so an edge they have not observed stays secret. The seed stays in this object until [close] (unpairing).
 */
internal class GridSeed private constructor(private val seed: SecretBytes, val key: GridKey) : Closeable {
    override fun close() = seed.close()

    override fun toString(): String = "GridSeed(redacted)"

    /** Each edge's fraction: HKDF over the seed with the edge (level, direction, row, column) in the info. O(1). */
    private class Edges(private val seed: SecretBytes) : EdgeSecret {
        override fun fraction(edge: GridEdge): Double {
            val context = ByteArray(2 + EDGE_LONGS * Long.SIZE_BYTES)
            context[0] = edge.level.ordinal.toByte()
            context[1] = if (edge.horizontal) 1 else 0
            writeLong(context, 2, edge.row)
            writeLong(context, 2 + Long.SIZE_BYTES, edge.column)
            val info = DomainLabel.LocationGridEdge.associatedData(context)
            // A shift that cannot be derived is none: the edge stays where the offsets put it (bound unchanged).
            return when (val out = Hkdf.sha256(seed, EMPTY, info, Integer.BYTES)) {
                is Outcome.Failure -> UNSHIFTED
                is Outcome.Success -> out.value.use { bytes -> bytes.read { GridKey.unitFraction(it) } }
            }
        }
    }

    companion object {
        private val EMPTY = ByteArray(0)
        private const val EDGE_LONGS = 2
        private const val UNSHIFTED = 0.5
        private const val BYTE_BITS = 8
        private const val BYTE_MASK = 0xFFL

        /** The grid for [seed] (exactly [GridKey.SIZE] bytes, zeroed here), or null when it cannot be derived. */
        fun of(seed: ByteArray): GridSeed? {
            if (seed.size != GridKey.SIZE) {
                seed.fill(0)
                return null
            }
            val secret = SecretBytes.adopt(seed)
            val offsets = Hkdf.sha256(secret, EMPTY, DomainLabel.LocationGridOffset.associatedData(), GridKey.SIZE)
            val key = (offsets as? Outcome.Success)?.value?.use { bytes ->
                bytes.read { GridKey.of(it, Edges(secret)) }
            }
            if (key == null) {
                secret.close()
                return null
            }
            return GridSeed(secret, key)
        }

        private fun writeLong(target: ByteArray, at: Int, value: Long) {
            for (i in 0 until Long.SIZE_BYTES) {
                target[at + i] = ((value ushr ((Long.SIZE_BYTES - 1 - i) * BYTE_BITS)) and BYTE_MASK).toByte()
            }
        }
    }
}
