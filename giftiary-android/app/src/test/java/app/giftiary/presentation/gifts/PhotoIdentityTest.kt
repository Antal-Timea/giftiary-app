package app.giftiary.presentation.gifts

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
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
import kotlin.math.abs

/**
 * A decoded photo belongs to the photo it was decoded from: when the photo changes, the old one's
 * pixels are never shown for the new one, not even for a frame. Photos of the same size are told
 * apart by their colour.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h914dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoIdentityTest {

    @get:Rule
    val compose = createComposeRule()

    private val red = solid(600, 800, Color.RED)
    private val blue = solid(600, 800, Color.BLUE)
    private val green = solid(600, 800, Color.GREEN)
    private val corrupt = LoadedPhoto(byteArrayOf(1, 2, 3))
    private val colours = mapOf(red to Color.RED, blue to Color.BLUE, green to Color.GREEN)
    private val box = PhotoBox(300, 300, crop = true)

    /** Every frame's photo and what [rememberDecoded] returned for it. */
    private val frames = mutableListOf<Pair<LoadedPhoto, DecodedPhoto>>()

    @Test
    fun `a new photo of the same size never shows the old one's pixels`() {
        var photo by mutableStateOf(red)
        compose.setContent { frames += photo to rememberDecoded(photo, box) }
        awaitReady(red)

        change { photo = blue }
        awaitReady(blue)

        assertOnlyOwnPixels()
        assertEquals("the new photo starts from nothing", DecodedPhoto.Decoding, frames.first { it.first === blue }.second)
    }

    @Test
    fun `a photo replaced by unreadable bytes never shows the old one, and the next photo never shows it as unreadable`() {
        var photo by mutableStateOf(red)
        compose.setContent { frames += photo to rememberDecoded(photo, box) }
        awaitReady(red)

        change { photo = corrupt }
        compose.waitUntil(TIMEOUT) { frames.last().let { it.first === corrupt && it.second == DecodedPhoto.Unreadable } }
        change { photo = green }
        awaitReady(green)

        assertOnlyOwnPixels()
        assertTrue("never Ready while unreadable", frames.none { it.first === corrupt && it.second is DecodedPhoto.Ready })
        assertTrue("never unreadable while green", frames.none { it.first === green && it.second == DecodedPhoto.Unreadable })
    }

    @Test
    fun `photos changed one after another, before any finished, show only their own pixels`() {
        var photo by mutableStateOf(red)
        compose.setContent { frames += photo to rememberDecoded(photo, box) }
        change { photo = blue }
        change { photo = green }
        change { photo = red }
        change { photo = blue }
        awaitReady(blue)
        compose.waitForIdle()

        assertOnlyOwnPixels()
        assertEquals(Color.BLUE, colourOf(frames.last().second))
    }

    @Test
    fun `a photo shown again after leaving starts from nothing`() {
        var photo by mutableStateOf(red)
        var shown by mutableStateOf(true)
        compose.setContent { if (shown) frames += photo to rememberDecoded(photo, box) }
        awaitReady(red)

        change { shown = false }
        change {
            photo = blue
            shown = true
        }
        awaitReady(blue)

        assertOnlyOwnPixels()
    }

    @Test
    fun `the same photo in a new box keeps its own pixels until decoded for the new box`() {
        var size by mutableStateOf(300)
        compose.setContent { frames += red to rememberDecoded(red, PhotoBox(size, size, crop = true)) }
        awaitReady(red)
        val first = (frames.last().second as DecodedPhoto.Ready).image

        change { size = 75 }
        // Cropped to 75px, a quarter more of each side would be too few: 75×100.
        compose.waitUntil(TIMEOUT) { (frames.last().second as? DecodedPhoto.Ready)?.image?.width == 75 }

        assertOnlyOwnPixels()
        assertTrue(
            "between the boxes, the photo's own earlier pixels or nothing",
            frames.all { (_, decoded) -> decoded == DecodedPhoto.Decoding || decoded is DecodedPhoto.Ready },
        )
        // Cropped to 300px first: 300×400.
        assertEquals(300, first.width)
    }

    @Test
    fun `odd sizes keep the photo's shape within a pixel when drawn fitted`() {
        for ((width, height) in listOf(1199 to 1601, 1601 to 1199, 1597 to 899, 799 to 1601, 1601 to 401)) {
            val photo = solid(width, height, Color.RED)
            val fit = PhotoBox(974, 735, crop = false)
            val decoded = (decodePhoto(photo.bytes, fit) as DecodedPhoto.Ready).image
            val sample = sampleSizeFor(width, height, fit)
            // The decoder rounds a sampled side up or down by at most one pixel.
            assertTrue("$width×$height", abs(decoded.width - width.toDouble() / sample) <= 1)
            assertTrue("$width×$height", abs(decoded.height - height.toDouble() / sample) <= 1)
            // Drawn at most PHOTO_MAX_HEIGHT (735px) high, the sampled shape is off by under a pixel.
            val drawnHeight = minOf(735.0, 974.0 * height / width)
            val error = abs(decoded.width.toDouble() / decoded.height - width.toDouble() / height) * drawnHeight
            assertTrue("$width×$height drawn off by $error px", error < 1)
        }
    }

    @Test
    fun `an odd-sized portrait is drawn at its own shape`() {
        compose.setContent { GiftiaryTheme { PhotoOrPlaceholder(solid(1199, 1601, Color.RED), "A photo") } }
        compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasTestTag(PHOTO_TAG)).fetchSemanticsNodes().isNotEmpty() }

        val bounds = compose.onNodeWithTag(PHOTO_TAG).getUnclippedBoundsInRoot()
        assertEquals(280f, bounds.height.value, 0.5f)
        // 280dp × 1199 / 1601 = 209.7dp.
        assertEquals(209.7f, bounds.width.value, 0.5f)
    }

    @Test
    fun `in a parent shorter than PHOTO_MAX_HEIGHT the photo is drawn smaller, still covered by what was decoded`() {
        compose.setContent { GiftiaryTheme { Box(Modifier.height(100.dp)) { PhotoOrPlaceholder(solid(1200, 1600, Color.RED), "A photo") } } }
        compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasTestTag(PHOTO_TAG)).fetchSemanticsNodes().isNotEmpty() }

        val bounds = compose.onNodeWithTag(PHOTO_TAG).getUnclippedBoundsInRoot()
        // Decoded for 280dp (600×800px), drawn at most 100dp (262px) high: more than enough.
        assertTrue("drawn ${bounds.height}", bounds.height.value <= 100.5f)
        assertEquals(2, sampleSizeFor(1200, 1600, fitBox(androidx.compose.ui.unit.Constraints(maxWidth = 1079), 735)))
    }

    /** A state change as a user's would arrive: applied, then the frame it causes. */
    private fun change(block: () -> Unit) {
        compose.runOnIdle { Snapshot.withMutableSnapshot(block) }
        compose.waitForIdle()
    }

    private fun awaitReady(photo: LoadedPhoto) = try {
        compose.waitUntil(TIMEOUT) {
            frames.lastOrNull()?.let { it.first === photo && it.second is DecodedPhoto.Ready } == true
        }
    } catch (e: Throwable) {
        throw AssertionError("frames=" + frames.map { "${colours[it.first]?.let(::name) ?: "corrupt"}:${it.second::class.simpleName}" }, e)
    }

    private fun assertOnlyOwnPixels() {
        for ((photo, decoded) in frames) {
            if (decoded !is DecodedPhoto.Ready) continue
            assertEquals("pixels shown for the ${colours[photo]?.let(::name)} photo", colours[photo], colourOf(decoded))
        }
    }

    private fun name(colour: Int) = when (colour) {
        Color.RED -> "red"
        Color.BLUE -> "blue"
        else -> "green"
    }

    /** The photo's colour, from its centre pixel, rounded to the nearest of the three. */
    private fun colourOf(decoded: DecodedPhoto): Int {
        val bitmap = (decoded as DecodedPhoto.Ready).image.asAndroidBitmap()
        val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        return listOf(Color.RED, Color.BLUE, Color.GREEN).minBy { colour ->
            abs(Color.red(pixel) - Color.red(colour)) + abs(Color.green(pixel) - Color.green(colour)) + abs(Color.blue(pixel) - Color.blue(colour))
        }
    }

    private fun solid(width: Int, height: Int, colour: Int): LoadedPhoto {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(colour) }
        return LoadedPhoto(ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray())
    }

    private companion object {
        const val TIMEOUT = 20_000L
    }
}
