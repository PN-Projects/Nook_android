package nook.feature.intimacy.gallery

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import nook.feature.intimacy.ui.BrushMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The identity-protection edits (ADR-121 item 2): Cover leaves nothing of a region, Blur leaves only coarse block
 * averages, nothing outside the region changes, regions are clamped to the photo, a face's region covers the detected
 * face, and a touch maps to the right pixel of a fitted photo.
 */
class MosaicTest {
    private val width = 120
    private val height = 90

    private fun noise(seed: Int): IntArray {
        val random = Random(seed)
        return IntArray(width * height) { -0x1000000 or random.nextInt(0x1000000) }
    }

    @Test
    fun `cover fills the region with one opaque colour and changes nothing else`() {
        val before = noise(1)
        val pixels = before.copyOf()
        val region = Region(10, 20, 70, 60)
        Mosaic.hide(pixels, width, height, region, HideStyle.Cover, 0x123456)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val inside = x in 10 until 70 && y in 20 until 60
                val p = pixels[y * width + x]
                if (inside) assertEquals(-0x1000000 or 0x123456, p) else assertEquals(before[y * width + x], p)
            }
        }
    }

    @Test
    fun `blur leaves coarse uniform blocks of at least the minimum size`() {
        val before = noise(2)
        val pixels = before.copyOf()
        val region = Region(0, 0, 96, 72)
        Mosaic.hide(pixels, width, height, region, HideStyle.Blur, 0)
        val block = Mosaic.blockFor(region)
        assertTrue(block >= Mosaic.MIN_BLOCK)
        for (top in 0 until 72 step block) {
            for (left in 0 until 96 step block) {
                val first = pixels[top * width + left]
                for (y in top until minOf(top + block, 72)) {
                    for (x in left until minOf(left + block, 96)) assertEquals(first, pixels[y * width + x])
                }
            }
        }
        for (x in 96 until width) assertEquals(before[x], pixels[x])
        // Fewer distinct colours than blocks: nothing of the noise survives at pixel level.
        val distinct = (0 until 72).flatMap { y -> (0 until 96).map { x -> pixels[y * width + x] } }.toSet().size
        assertTrue(distinct <= (96 / block + 1) * (72 / block + 1))
    }

    @Test
    fun `regions are clamped, and an empty one changes nothing`() {
        val before = noise(3)
        val pixels = before.copyOf()
        Mosaic.hide(pixels, width, height, Region(-50, -50, -1, -1), HideStyle.Cover, 0)
        Mosaic.hide(pixels, width, height, Region(width + 5, 0, width + 50, 10), HideStyle.Blur, 0)
        assertTrue(before.contentEquals(pixels))
        Mosaic.hide(pixels, width, height, Region(-10, -10, 5, 5), HideStyle.Cover, 0)
        assertEquals(-0x1000000, pixels[0])
        assertEquals(before[5], pixels[5])
    }

    @Test
    fun `a face's region covers the detected eyes and the face around them`() {
        // Detected on a half-size copy: eyes 20 px apart around (50, 40) there, so (100, 80) and 40 px in the photo.
        val region = FaceBox.around(50f, 40f, 20f, 0.5f, 400, 300)
        assertTrue(region.left <= 100 - 40 && region.right >= 100 + 40)
        assertTrue(region.top <= 80 - 40 && region.bottom >= 80 + 80)
        val edge = FaceBox.around(2f, 2f, 20f, 1f, 400, 300)
        assertEquals(0, edge.left)
        assertEquals(0, edge.top)
    }

    @Test
    fun `a touch lands on the right pixel of a fitted photo`() {
        // A 400 x 300 photo fitted into a 200 x 300 box: scale 0.5, letterboxed 75 px top and bottom.
        val p = BrushMath.toImage(Offset(100f, 150f), IntSize(200, 300), 400, 300)
        assertEquals(200f, p.x, 0.01f)
        assertEquals(150f, p.y, 0.01f)
        val corner = BrushMath.toImage(Offset(0f, 75f), IntSize(200, 300), 400, 300)
        assertEquals(0f, corner.x, 0.01f)
        assertEquals(0f, corner.y, 0.01f)
        assertEquals(Offset(-1f, -1f), BrushMath.toImage(Offset(1f, 1f), IntSize.Zero, 400, 300))
    }
}
