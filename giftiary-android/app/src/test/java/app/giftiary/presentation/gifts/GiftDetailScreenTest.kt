package app.giftiary.presentation.gifts

import android.content.ActivityNotFoundException
import android.content.Context
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performScrollTo
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import app.giftiary.R
import app.giftiary.testing.assertNear
import app.giftiary.testing.assertNoClippedText
import org.junit.Assert.assertTrue
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.giftiary.domain.model.GiftDirection
import app.giftiary.domain.model.Money
import app.giftiary.domain.model.OccasionType
import app.giftiary.domain.repository.GiftEntry
import app.giftiary.domain.repository.OccasionDetails
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.giftDetails
import app.giftiary.testing.giftEntry
import app.giftiary.testing.RecordingUriHandler
import app.giftiary.testing.occasion
import app.giftiary.testing.person
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayOutputStream
import java.time.LocalDate

/** The phone Gift detail: its hero, the approved order, what it leaves out, and where its actions went. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h3000dp")
class GiftDetailScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private val peter = person("Peter", relationship = "Husband")
    private val bare = giftEntry(giftDetails(GiftDirection.GIVEN, peter, "Wireless headphones", LocalDate.of(2026, 10, 12)), peter)
    private val full = bare.copy(
        gift = bare.gift.copy(
            price = Money(42990, "HUF"),
            note = "He wanted something comfortable for travelling.",
            productUrl = "https://example.com/headphones",
            photoPath = "headphones.jpg",
        ),
        occasion = occasion(peter.id, OccasionDetails(OccasionType.BIRTHDAY, null, 12, 10, null, true)),
    )
    private val actions = mutableListOf<String>()
    private var state by mutableStateOf(GiftDetailUiState())

    private var shown = false
    private lateinit var view: View
    private val opened = mutableListOf<String>()
    private var uriHandler: UriHandler = RecordingUriHandler(opened)

    private fun show(state: GiftDetailUiState) {
        this.state = state
        if (shown) return
        shown = true
        compose.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                GiftiaryTheme {
                    GiftDetailScreen(
                        state = this.state,
                        onBack = { actions += "back" },
                        onEditGift = { actions += "edit ${it.gift.name}" },
                        onOpenPerson = { actions += "person ${it.name}" },
                        onDeleteRequested = { actions += "delete requested" },
                        onDeleteConfirmed = { actions += "delete confirmed" },
                        onDeleteDismissed = { actions += "delete dismissed" },
                        onDeleteErrorShown = { actions += "error shown" },
                    )
                }
            }
        }
    }

    private fun loaded(entry: GiftEntry, photo: GiftDetailPhoto? = null, waitingToSync: Boolean = false) =
        GiftDetailUiState(content = GiftDetailContent.Loaded(entry), photo = photo, waitingToSync = waitingToSync)

    private fun top(text: String) = compose.onNodeWithText(text, substring = true).getBoundsInRoot().top

    private fun jpeg(): LoadedPhoto {
        val bitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF5A4032.toInt()) }
        return LoadedPhoto(ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray())
    }

    @Test
    fun `the page reads hero, person, facts, then the note`() {
        show(loaded(full, photo = GiftDetailPhoto(jpeg(), loading = false)))
        // The photo is decoded off the main thread, which waiting for Compose to be idle does not cover.
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithContentDescription("Photo of the gift").fetchSemanticsNodes().isNotEmpty()
        }

        val order = listOf("Given to Peter", "Wireless headphones", "Husband", "Birthday · October 12, 2026", "42,990", "example.com", "comfortable")
        val tops = order.map(::top)
        assertEquals("top to bottom: $order", tops.sorted(), tops)
        compose.onNodeWithText("Wireless headphones").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithContentDescription("Photo of the gift").assertExists()
    }

    @Test
    fun `without a photo the branded fallback keeps the hero, and nothing claims a photo`() {
        show(loaded(full.copy(gift = full.gift.copy(photoPath = null))))
        compose.onNodeWithContentDescription("Photo of the gift").assertDoesNotExist()
        compose.onNodeWithText("Wireless headphones").assertExists()

        // A photo still being read, or not readable now, holds its place with the same fallback.
        show(loaded(full, photo = GiftDetailPhoto(photo = null, loading = true)))
        compose.onNodeWithContentDescription("Photo of the gift").assertDoesNotExist()
        compose.onNodeWithText("Given to Peter").assertExists()
    }

    @Test
    fun `facts the gift does not have are left out, the date always stays`() {
        show(loaded(bare))

        compose.onNodeWithText("October 12, 2026").assertExists()
        compose.onNodeWithText("HUF", substring = true).assertDoesNotExist()
        compose.onNodeWithText("example.com", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Birthday", substring = true).assertDoesNotExist()
        compose.onNodeWithText("comfortable", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Waiting to sync", substring = true).assertDoesNotExist()
    }

    @Test
    fun `the product link opens the stored address as it is`() {
        val link = "https://example.com/headphones?colour=black#specs"
        show(loaded(full.copy(gift = full.gift.copy(productUrl = link))))

        compose.onNodeWithText(link).performClick()

        assertEquals(listOf(link), opened)
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `with no app to open the link, the tap says so`() {
        uriHandler = RecordingUriHandler(opened) { ActivityNotFoundException() }
        show(loaded(full))

        compose.onNodeWithText("https://example.com/headphones").performClick()

        assertEquals("No app on this device can open this link.", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a stored link that is not a web address is not offered`() {
        listOf("example.com/headphones", "javascript:alert(1)", "https://exa mple.com").forEach { legacy ->
            show(loaded(full.copy(gift = full.gift.copy(productUrl = legacy))))
            compose.onNodeWithText(legacy, substring = true).assertDoesNotExist()
            compose.onNodeWithText("42,990", substring = true).assertExists()
        }
    }

    @Test
    fun `direction is stated in words, received gifts name the giver`() {
        val received = giftEntry(giftDetails(GiftDirection.RECEIVED, peter, "Perfume"), peter)
        show(loaded(received))

        compose.onNodeWithText("Received from Peter").assertExists()
    }

    @Test
    fun `the person row opens that person, and a gift between two others shows both`() {
        val grandma = person("Grandma")
        val martin = person("Martin")
        show(loaded(bare))
        compose.onNodeWithText("Peter").performClick()

        show(loaded(bare.copy(giver = grandma, recipient = martin)))
        compose.onNodeWithText("Grandma → Martin").assertExists()
        compose.onNodeWithText("Grandma").performClick()
        compose.onNodeWithText("Martin").performClick()

        assertEquals(listOf("person Peter", "person Grandma", "person Martin"), actions)
    }

    @Test
    fun `a change or a photo not yet synced says it is saved on this device`() {
        show(loaded(bare, waitingToSync = true))
        compose.onNodeWithText("Waiting to sync · Saved on this device").assertExists()

        show(loaded(full, photo = GiftDetailPhoto(jpeg(), loading = false, uploadPending = true)))
        compose.onNodeWithText("Waiting to sync · Saved on this device").assertExists()
        // Never presented as a failure: the local save succeeded.
        compose.onNodeWithText("fail", substring = true, ignoreCase = true).assertDoesNotExist()
    }

    @Test
    fun `edit and delete wait in the hero's options, and deleting still asks first`() {
        show(loaded(bare))
        compose.onNodeWithText("Edit").assertDoesNotExist()
        compose.onNodeWithText("Delete gift").assertDoesNotExist()

        compose.onNodeWithContentDescription("Options for Wireless headphones").performClick()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithContentDescription("Options for Wireless headphones").performClick()
        compose.onNodeWithText("Delete gift").performClick()
        assertEquals(listOf("edit Wireless headphones", "delete requested"), actions)

        show(loaded(bare).copy(actions = GiftDetailActions(confirmingDelete = true)))
        compose.onNodeWithText("Delete Wireless headphones?").assertExists()
        compose.onNodeWithText("Delete").performClick()
        assertEquals("delete confirmed", actions.last())
    }

    @Test
    fun `a failed delete is reported and the gift stays`() {
        show(loaded(bare).copy(actions = GiftDetailActions(deleteFailed = true)))

        compose.onNodeWithText("Could not delete. Please try again.").assertExists()
        compose.onNodeWithText("Wireless headphones").assertExists()
    }

    @Test
    fun `back is in the hero on its own screen`() {
        show(loaded(bare))
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf("back"), actions)
    }

    @Test
    fun `a gift that is gone says so`() {
        show(GiftDetailUiState(content = GiftDetailContent.NotFound))
        compose.onNodeWithText("This gift no longer exists.").assertExists()
    }

    // ---- large text (A11Y-006) ----

    private val longName = "Kézzel festett porcelán teáskészlet a nagymama kedvenc virágmintájával, arany széllel"
    private val kovacs = person("Kovács Péter")
    private fun received(name: String) = giftEntry(giftDetails(GiftDirection.RECEIVED, kovacs, name, LocalDate.of(2026, 10, 12)), kovacs)

    private fun statusBar(dp: Int) {
        compose.runOnUiThread {
            val px = (dp * view.resources.displayMetrics.density).roundToInt()
            ViewCompat.dispatchApplyWindowInsets(view, WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, px, 0, 0)).build())
        }
        compose.waitForIdle()
    }

    @Test
    @Config(qualifiers = "hu-w360dp-h3000dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `in Hungarian at large text a long name grows the hero below the status bar and its buttons`() = assertNameClear(longName)

    @Test
    @Config(qualifiers = "hu-w320dp-h3000dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `at 320dp too`() = assertNameClear(longName)

    @Test
    @Config(qualifiers = "hu-w360dp-h3000dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `with a photo the hero grows with the name and the photo with it`() = assertNameClear(longName, photo = true)

    @Test
    @Config(qualifiers = "w320dp-h3000dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a long unbroken name at large text wraps inside the hero instead of running off it`() =
        assertNameClear("Supercalifragilisticexpialidocious-umbrellacollection")

    // Font scale 2, a 24 dp status bar: the direction line and the name sit below the inset and the
    // hero buttons, laid out whole, before the facts, and a photo covers all of it.
    private fun assertNameClear(name: String, photo: Boolean = false) {
        RuntimeEnvironment.setFontScale(2f)
        val entry = received(name).let { if (photo) it.copy(gift = it.gift.copy(photoPath = "p.jpg")) else it }
        show(loaded(entry, photo = if (photo) GiftDetailPhoto(jpeg(), loading = false) else null))
        statusBar(24)
        val context = ApplicationProvider.getApplicationContext<Context>()

        val back = compose.onNodeWithContentDescription(context.getString(R.string.navigate_back)).getBoundsInRoot()
        val more = compose.onNodeWithContentDescription(context.getString(R.string.gift_detail_more, name)).getBoundsInRoot()
        val directionNode = compose.onNodeWithText(context.getString(R.string.gift_received_from, kovacs.name), useUnmergedTree = true)
        val titleNode = compose.onNodeWithText(name, useUnmergedTree = true)
        directionNode.assertNoClippedText()
        titleNode.assertNoClippedText()
        val direction = directionNode.getBoundsInRoot()
        val title = titleNode.getBoundsInRoot()
        val date = compose.onNodeWithText("2026", substring = true).getBoundsInRoot()

        assertTrue("buttons below the status bar: $back", back.top >= 24.dp)
        assertTrue("direction ${direction.top} below the buttons ${back.bottom}, ${more.bottom}", direction.top >= back.bottom && direction.top >= more.bottom)
        assertTrue("name ${title.top} below the direction ${direction.bottom}", title.top >= direction.bottom)
        assertTrue("the facts ${date.top} below the name ${title.bottom}", date.top >= title.bottom)
        if (photo) {
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithContentDescription(context.getString(R.string.gift_photo_description)).fetchSemanticsNodes().isNotEmpty()
            }
            val image = compose.onNodeWithContentDescription(context.getString(R.string.gift_photo_description)).getBoundsInRoot()
            assertTrue("the photo $image reaches from the top past the name ${title.bottom}", image.top <= 0.dp && image.bottom >= title.bottom)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `at the default text size the hero keeps its approved 400dp`() {
        show(loaded(full, photo = GiftDetailPhoto(jpeg(), loading = false)))
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithContentDescription("Photo of the gift").fetchSemanticsNodes().isNotEmpty()
        }
        val photo = compose.onNodeWithContentDescription("Photo of the gift").getBoundsInRoot()
        assertNear(400.dp, photo.height, "hero height")
    }

    @Test
    @Config(qualifiers = "hu-w640dp-h320dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `on a short landscape screen at large text the page scrolls and the hero's actions stay reachable`() {
        RuntimeEnvironment.setFontScale(2f)
        show(loaded(received(longName)))
        val context = ApplicationProvider.getApplicationContext<Context>()

        compose.onNodeWithContentDescription(context.getString(R.string.navigate_back)).assertIsDisplayed()
        // Taller than this screen, the name is laid out whole and read by scrolling past it.
        val title = compose.onNodeWithText(longName, useUnmergedTree = true)
        assertTrue("the name has the height its lines need", title.fetchSemanticsNode().layoutResult().didOverflowHeight.not())
        val date = compose.onNodeWithText("2026", substring = true).performScrollTo().assertIsDisplayed().getBoundsInRoot()
        assertTrue("the facts follow the name", date.top >= title.getBoundsInRoot().bottom)

        compose.onNodeWithContentDescription(context.getString(R.string.gift_detail_more, longName)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.gift_edit)).performClick()
        assertEquals(listOf("edit $longName"), actions)
    }

    private fun SemanticsNode.layoutResult(): TextLayoutResult =
        mutableListOf<TextLayoutResult>().also { config[SemanticsActions.GetTextLayoutResult].action?.invoke(it) }.single()
}
