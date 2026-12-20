package app.giftiary.presentation.gifts

import android.content.ActivityNotFoundException
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import app.giftiary.R
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.assertBreaksBetweenWords
import app.giftiary.testing.assertNear
import app.giftiary.testing.assertNoClippedText
import app.giftiary.testing.awaitPhoto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/**
 * The editor's photo field with the system camera and picker replaced by a fake result registry,
 * and how a photo is sized. SDK 34: see GiftEditorLayoutTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GiftPhotoFieldTest {

    @get:Rule
    val compose = createComposeRule()

    private val launched = mutableListOf<Any?>()
    private var cameraResult: Boolean? = true
    private var pickerResult: Uri? = Uri.parse("content://media/picker/1")
    private val registry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            launched += input
            when (contract) {
                is ActivityResultContracts.TakePicture -> {
                    val result = cameraResult ?: throw ActivityNotFoundException()
                    dispatchResult(requestCode, result)
                }
                is ActivityResultContracts.PickVisualMedia -> dispatchResult(requestCode, pickerResult)
            }
        }
    }

    private val events = mutableListOf<String>()
    private var targets = 0
    private val camera = GiftPhotoCamera(
        newTarget = { "content://app.giftiary.photos/camera/${++targets}.jpg" },
        onCaptured = { events += "captured $it" },
        onCancelled = { events += "cancelled $it" },
        onUnavailable = { events += "unavailable $it" },
    )

    // Robolectric's default screen is 320 dp wide.
    private fun showField(hasPhoto: Boolean = false, photo: LoadedPhoto? = null, width: Dp = 320.dp) {
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides object : ActivityResultRegistryOwner {
                override val activityResultRegistry = registry
            }) {
                GiftiaryTheme {
                    Box(Modifier.width(width)) {
                        GiftPhotoSources(onPick = { events += "picked $it" }, camera = camera) { choose ->
                            GiftPhotoTile(
                                hasPhoto = hasPhoto,
                                photo = photo,
                                busy = false,
                                enabled = true,
                                onChoose = choose,
                                onRemove = { events += "removed" },
                            )
                        }
                    }
                }
            }
        }
    }

    // ---- choosing a source ----

    @Test
    fun `adding a photo offers the camera and the gallery`() {
        showField()

        compose.onNodeWithText("Add photo").performClick()

        compose.onNodeWithText("Take photo").assertExists()
        compose.onNodeWithText("Choose from gallery").assertExists()
        assertTrue("nothing is launched before a choice", launched.isEmpty())
    }

    @Test
    fun `replacing a photo offers the same choice`() {
        showField(hasPhoto = true, photo = jpeg(400, 300))

        compose.onNodeWithText("Replace photo").performClick()

        compose.onNodeWithText("Take photo").assertExists()
        compose.onNodeWithText("Choose from gallery").assertExists()
    }

    @Test
    fun `the gallery is still the system photo picker`() {
        showField()

        compose.onNodeWithText("Add photo").performClick()
        compose.onNodeWithText("Choose from gallery").performClick()

        assertEquals(listOf("picked content://media/picker/1"), events)
        compose.onAllNodesWithText("Take photo").assertCountEquals(0)
    }

    // ---- touch targets ----

    @Test
    fun `each photo source is a full touch target of its own`() = assertPhotoSourceTargets()

    @Test
    fun `the photo sources stay full touch targets with large text`() {
        RuntimeEnvironment.setFontScale(2f)
        assertPhotoSourceTargets()
    }

    @Test
    @Config(qualifiers = "hu")
    fun `the Hungarian photo sources are full touch targets too`() = assertPhotoSourceTargets()

    // At least 48 dp tall, side by side without overlapping; a touch just inside either edge of an
    // option chooses that option and never its neighbour.
    private fun assertPhotoSourceTargets() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val take = context.getString(R.string.gift_photo_take)
        val choose = context.getString(R.string.gift_photo_choose)
        showField()
        val open = { compose.onNodeWithText(context.getString(R.string.gift_photo_add)).performClick() }

        open()
        val takeBounds = compose.onNodeWithText(take).assertHeightIsAtLeast(48.dp).getBoundsInRoot()
        val chooseBounds = compose.onNodeWithText(choose).assertHeightIsAtLeast(48.dp).getBoundsInRoot()
        assertTrue("the options do not overlap", takeBounds.bottom <= chooseBounds.top)

        compose.onNodeWithText(take).performTouchInput { click(Offset(centerX, 1.dp.toPx())) }
        open()
        compose.onNodeWithText(take).performTouchInput { click(Offset(centerX, height - 1.dp.toPx())) }
        open()
        compose.onNodeWithText(choose).performTouchInput { click(Offset(centerX, 1.dp.toPx())) }
        open()
        compose.onNodeWithText(choose).performTouchInput { click(Offset(centerX, height - 1.dp.toPx())) }

        assertEquals(
            listOf(
                "captured content://app.giftiary.photos/camera/1.jpg",
                "captured content://app.giftiary.photos/camera/2.jpg",
                "picked content://media/picker/1",
                "picked content://media/picker/1",
            ),
            events,
        )
    }

    // ---- the add tile at large text ----

    @Test
    fun `the add tile keeps the approved 84dp square at the default text size`() = assertAddTile(defaultSize = true)

    @Test
    @Config(qualifiers = "hu")
    fun `the Hungarian add tile keeps the approved 84dp square at the default text size`() = assertAddTile(defaultSize = true)

    @Test
    fun `with large text the add tile grows with its label instead of cutting it off`() {
        RuntimeEnvironment.setFontScale(2f)
        assertAddTile(defaultSize = false)
    }

    @Test
    @Config(qualifiers = "hu")
    fun `with large text the Hungarian add tile grows with its label instead of cutting it off`() {
        RuntimeEnvironment.setFontScale(2f)
        assertAddTile(defaultSize = false)
    }

    // On Robolectric's 320 dp screen, the narrowest phone width: the label is laid out whole, inside
    // the tile, between words, and the tile still offers the camera and the gallery.
    private fun assertAddTile(defaultSize: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val add = context.getString(R.string.gift_photo_add)
        showField()

        val tile = compose.onNodeWithText(add).getBoundsInRoot()
        val label = compose.onNodeWithText(add, useUnmergedTree = true)
        label.assertNoClippedText()
        label.assertBreaksBetweenWords()
        val text = label.getBoundsInRoot()
        assertTrue("label $text inside the tile $tile", text.left >= tile.left && text.right <= tile.right && text.top >= tile.top && text.bottom <= tile.bottom)
        if (defaultSize) {
            assertNear(84.dp, tile.width, "tile width")
            assertNear(84.dp, tile.height, "tile height")
        } else {
            assertTrue("tile at least 84dp: $tile", tile.width >= 84.dp && tile.height >= 84.dp)
        }

        compose.onNodeWithText(add).performClick()
        compose.onNodeWithText(context.getString(R.string.gift_photo_take)).assertExists()
        compose.onNodeWithText(context.getString(R.string.gift_photo_choose)).assertExists()
    }

    // ---- camera ----

    @Test
    fun `a photo taken with the camera app is written to the target and handed over`() {
        showField()

        compose.onNodeWithText("Add photo").performClick()
        compose.onNodeWithText("Take photo").performClick()

        assertEquals("the camera app writes into the target", listOf(Uri.parse("content://app.giftiary.photos/camera/1.jpg")), launched)
        assertEquals(listOf("captured content://app.giftiary.photos/camera/1.jpg"), events)
    }

    @Test
    fun `a camera that returns without a photo cancels the capture`() {
        cameraResult = false
        showField()

        compose.onNodeWithText("Add photo").performClick()
        compose.onNodeWithText("Take photo").performClick()

        assertEquals(listOf("cancelled content://app.giftiary.photos/camera/1.jpg"), events)
    }

    @Test
    fun `without a camera app the capture is reported as unavailable`() {
        cameraResult = null
        showField()

        compose.onNodeWithText("Add photo").performClick()
        compose.onNodeWithText("Take photo").performClick()

        assertEquals(listOf("unavailable content://app.giftiary.photos/camera/1.jpg"), events)
    }

    // ---- sizing ----

    @Test
    fun `a portrait photo is shown whole at its own aspect ratio, no taller than the limit`() {
        showField(hasPhoto = true, photo = jpeg(width = 600, height = 1200))

        compose.awaitPhoto(PHOTO_TAG)
        val bounds = compose.onNodeWithTag(PHOTO_TAG).getBoundsInRoot()
        assertNear(PHOTO_MAX_HEIGHT, bounds.bottom - bounds.top, "height")
        assertNear(PHOTO_MAX_HEIGHT / 2, bounds.right - bounds.left, "width")
    }

    @Test
    fun `a landscape photo takes the column's width at its own aspect ratio`() {
        showField(hasPhoto = true, photo = jpeg(width = 1600, height = 400), width = 300.dp)

        compose.awaitPhoto(PHOTO_TAG)
        val bounds = compose.onNodeWithTag(PHOTO_TAG).getBoundsInRoot()
        assertNear(300.dp, bounds.right - bounds.left, "width")
        assertNear(75.dp, bounds.bottom - bounds.top, "height")
    }

    private fun jpeg(width: Int, height: Int): LoadedPhoto {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF2A5A52.toInt()) }
        return LoadedPhoto(ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray())
    }
}
