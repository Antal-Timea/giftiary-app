package app.giftiary.presentation.gifts

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import app.giftiary.presentation.theme.GiftiaryTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.random.Random

/**
 * How many pixels a photo is decoded with for where it is drawn: never fewer than it is shown
 * with, so it stays sharp, and no more than a power-of-two step above. Stored photos are at most
 * 1600px on their longer side and upright, so no orientation is applied here.
 */
// A Pixel 7-like phone: 411dp wide at 420dpi, 1080px.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h914dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoDecodeSizeTest {

    @get:Rule
    val compose = createComposeRule()

    private val landscape = jpeg(1600, 1200)
    private val portrait = jpeg(1200, 1600)

    // PHOTO_MAX_HEIGHT at 420dpi, and the column of a detail page or editor on that phone.
    private val maxHeight = 735
    private val column = 974

    @Test
    fun `a portrait photo fitted on a detail page decodes a quarter of its pixels`() {
        val box = PhotoBox(column, maxHeight, crop = false)

        val before = decoded(portrait, box = null)
        val after = decoded(portrait, box)

        assertEquals(listOf(1200, 1600), before.size())
        assertEquals(listOf(600, 800), after.size())
        // Shown 551×735: the decoded pixels still cover it.
        assertCovers(after, 1200, 1600, box)
        assertEquals(7_680_000, before.allocationByteCount)
        assertEquals(1_920_000, after.allocationByteCount)
    }

    @Test
    fun `a landscape photo fitted to the full width of a phone still decodes whole`() {
        // Shown 974×731: half the pixels would be enlarged on screen.
        assertEquals(listOf(1600, 1200), decoded(landscape, PhotoBox(column, maxHeight, crop = false)).size())
    }

    @Test
    fun `fitted on a narrow phone or a tablet, the sample follows the box the photo is shown in`() {
        // 360dp at 320dpi: a 640px column, PHOTO_MAX_HEIGHT 560px.
        assertEquals(2, sampleSizeFor(1600, 1200, PhotoBox(640, 560, crop = false)))
        assertEquals(2, sampleSizeFor(1200, 1600, PhotoBox(640, 560, crop = false)))
        // A tablet column wider than the photo: the height bound decides.
        assertEquals(1, sampleSizeFor(1600, 1200, PhotoBox(1800, 1120, crop = false)))
        assertEquals(2, sampleSizeFor(1200, 1600, PhotoBox(1800, 560, crop = false)))
        // A width that is not bounded leaves only the height to fit.
        assertEquals(2, sampleSizeFor(1200, 1600, PhotoBox(Int.MAX_VALUE, maxHeight, crop = false)))
    }

    @Test
    fun `a card on a narrow phone decodes only what covers the card, not its taller side squared`() {
        // A 34:40 card of a two-column grid, 290×341px. The shorter side had to reach 341px.
        val card = PhotoBox(290, 341, crop = true)
        val before = decoded(portrait, PhotoBox(341, 341, crop = true))
        val after = decoded(portrait, card)

        assertEquals(listOf(600, 800), before.size())
        assertEquals(listOf(300, 400), after.size())
        assertCovers(after, 1200, 1600, card)
    }

    @Test
    fun `a card on a Pixel 7-like phone decodes as before`() {
        val card = PhotoBox(504, 593, crop = true)
        assertEquals(listOf(800, 600), decoded(landscape, card).size())
        assertEquals(listOf(600, 800), decoded(portrait, card).size())
    }

    @Test
    fun `a photo smaller than where it is shown, or a very wide one, is never reduced`() {
        assertEquals(1, sampleSizeFor(400, 300, PhotoBox(column, maxHeight, crop = false)))
        assertEquals(1, sampleSizeFor(400, 300, PhotoBox(504, 593, crop = true)))
        // A panorama cropped to a portrait card is enlarged on screen already.
        assertEquals(1, sampleSizeFor(1600, 400, PhotoBox(504, 593, crop = true)))
        assertEquals(1, sampleSizeFor(1600, 1200, PhotoBox(0, 100, crop = false)))
        assertEquals(1, sampleSizeFor(1600, 1200, PhotoBox(Int.MAX_VALUE, Int.MAX_VALUE, crop = true)))
    }

    @Test
    fun `whatever the photo and the box, the decoded pixels cover the photo as shown, and one more step would not`() {
        val random = Random(20261210)
        repeat(2_000) {
            val width = random.nextInt(16, 1601)
            val height = random.nextInt(16, 1601)
            val box = PhotoBox(random.nextInt(8, 2400), random.nextInt(8, 2400), crop = random.nextBoolean())
            val sample = sampleSizeFor(width, height, box)
            val (shownWidth, shownHeight) = shown(width, height, box)
            val case = "$width×$height in $box"
            assertTrue(case, width / sample >= minOf(shownWidth, width.toDouble()) && height / sample >= minOf(shownHeight, height.toDouble()))
            assertTrue(case, width / (sample * 2) < shownWidth || height / (sample * 2) < shownHeight)
        }
    }

    @Test
    fun `the fitted photo is shown at the same size as when it was decoded whole`() {
        compose.setContent { GiftiaryTheme { Column { PhotoOrPlaceholder(portrait, "A photo") } } }
        compose.waitUntil(DECODE_TIMEOUT) { compose.onAllNodesWithTagExists() }

        val bounds = compose.onNodeWithTag(PHOTO_TAG).getUnclippedBoundsInRoot()
        assertEquals(280f, bounds.height.value, 0.5f)
        assertEquals(210f, bounds.width.value, 0.5f)
    }

    @Test
    fun `the box a fitted photo is decoded for is the width it is given`() {
        assertEquals(PhotoBox(974, 735, crop = false), fitBox(Constraints(maxWidth = 974), 735))
        assertEquals(PhotoBox(Int.MAX_VALUE, 735, crop = false), fitBox(Constraints(), 735))
    }

    @Test
    fun `a box that keeps changing decodes for the last one only`() {
        var box by mutableStateOf(PhotoBox(1600, 1600, crop = true))
        var latest: DecodedPhoto? = null
        compose.setContent { latest = rememberDecoded(portrait, box) }
        compose.runOnIdle { box = PhotoBox(600, 600, crop = true) }
        compose.runOnIdle { box = PhotoBox(137, 137, crop = true) }

        compose.waitUntil(DECODE_TIMEOUT) { (latest as? DecodedPhoto.Ready)?.image?.width == 150 }
        compose.waitForIdle()
        assertEquals(listOf(150, 200), (latest as DecodedPhoto.Ready).image.asAndroidBitmap().size())
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagExists() =
        onAllNodes(androidx.compose.ui.test.hasTestTag(PHOTO_TAG)).fetchSemanticsNodes().isNotEmpty()

    private fun decoded(photo: LoadedPhoto, box: PhotoBox?): Bitmap =
        (decodePhoto(photo.bytes, box) as DecodedPhoto.Ready).image.asAndroidBitmap()

    private fun Bitmap.size() = listOf(width, height)

    private fun shown(width: Int, height: Int, box: PhotoBox): Pair<Double, Double> {
        val toWidth = box.widthPx.toDouble() / width
        val toHeight = box.heightPx.toDouble() / height
        val scale = if (box.crop) maxOf(toWidth, toHeight) else minOf(toWidth, toHeight)
        return ceil(width * scale) to ceil(height * scale)
    }

    private fun assertCovers(bitmap: Bitmap, width: Int, height: Int, box: PhotoBox) {
        val (shownWidth, shownHeight) = shown(width, height, box)
        assertTrue("${bitmap.size()} covers $shownWidth×$shownHeight", bitmap.width >= shownWidth && bitmap.height >= shownHeight)
    }

    private companion object {
        // Decoding runs on a real background thread; a busy test machine may take a while.
        const val DECODE_TIMEOUT = 20_000L
    }

    private fun jpeg(width: Int, height: Int): LoadedPhoto {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return LoadedPhoto(ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray())
    }
}
