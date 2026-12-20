package app.giftiary.presentation.sharing

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import app.giftiary.domain.model.Money
import app.giftiary.domain.model.ReservationState
import app.giftiary.domain.model.SharedWish
import app.giftiary.domain.model.SharedWishlist
import app.giftiary.domain.repository.SharingFailure
import app.giftiary.presentation.components.ANONYMOUS_AVATAR_TAG
import app.giftiary.presentation.gifts.LoadedPhoto
import app.giftiary.presentation.gifts.ShownPhotos
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.presentation.wishlists.WISH_PHOTO_TAG
import app.giftiary.presentation.wishlists.WISH_THUMBNAIL_TAG
import app.giftiary.testing.WithFontScale
import app.giftiary.testing.awaitPhoto
import app.giftiary.testing.lineCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.UUID
import app.giftiary.testing.textColor
import app.giftiary.presentation.theme.GiftiaryColors
import app.giftiary.presentation.theme.LightGiftiaryColors
import app.giftiary.presentation.theme.DarkGiftiaryColors

/** A list shared with the user: the owner's context, no owner controls, and the guest's reservations. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h3000dp")
class SharedWishlistScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private val headphones = SharedWish(UUID.randomUUID(), "Wireless headphones", "For travelling", Money(45000, "HUF"), "https://example.com/h", ReservationState.AVAILABLE)
    private val coffee = SharedWish(UUID.randomUUID(), "Coffee subscription", null, null, null, ReservationState.RESERVED_BY_ME)
    private val backpack = SharedWish(UUID.randomUUID(), "Running backpack", null, null, null, ReservationState.RESERVED_BY_OTHER)
    private val unknown = SharedWish(UUID.randomUUID(), "Mystery", null, null, null, null)

    private val actions = mutableListOf<String>()
    private var state by mutableStateOf(OnlineState<SharedWishlist>())
    private var reservations by mutableStateOf(ReservationActions())
    private var leaving by mutableStateOf(LeaveState())
    private var photos = ShownPhotos.of(emptyMap())
    private var shown = false
    private var fontScale = 1f

    private fun show(
        state: OnlineState<SharedWishlist>,
        reservations: ReservationActions = ReservationActions(),
        leaving: LeaveState = LeaveState(),
    ) {
        this.state = state
        this.reservations = reservations
        this.leaving = leaving
        if (shown) return
        shown = true
        compose.setContent {
            WithFontScale(fontScale) {
                GiftiaryTheme {
                    SharedWishlistScreen(
                        state = this.state,
                        photos = photos,
                        leaving = this.leaving,
                        reservations = this.reservations,
                        actions = SharedWishlistActions(
                            onBack = { actions += "back" },
                            onRetry = { actions += "retry" },
                            onRefreshFailureShown = {},
                            onLeaveRequested = { actions += "leave requested" },
                            onLeaveConfirmed = { actions += "leave confirmed" },
                            onLeaveDismissed = {},
                            onLeaveFailureShown = {},
                            onReserve = { id -> actions += "reserve ${name(id)}" },
                            onReleaseRequested = { id -> actions += "release ${name(id)}" },
                            onReleaseConfirmed = { actions += "release confirmed" },
                            onReleaseDismissed = {},
                            onReservationMessageShown = {},
                        ),
                    )
                }
            }
        }
    }

    private fun name(id: UUID) = listOf(headphones, coffee, backpack, unknown).first { it.id == id }.name

    private fun loaded(vararg wishes: SharedWish, owner: String? = "Peter", personName: String? = null) =
        OnlineState(OnlineContent.Loaded(SharedWishlist(UUID.randomUUID(), "Peter’s wishlist", owner, wishes.toList(), personName)))

    private fun top(text: String) = compose.onNodeWithText(text).getBoundsInRoot().top

    @Test
    fun `the list reads its owner's context, then the wishes in the owner's order`() {
        show(loaded(headphones, coffee, backpack))

        val order = listOf("Peter’s wishlist", "Shared by Peter · 3\u00A0wishes", "Wishes", "Wireless headphones", "Coffee subscription", "Running backpack")
        val tops = order.map(::top)
        assertEquals("top to bottom: $order", tops.sorted(), tops)
        compose.onNodeWithText("Peter’s wishlist").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }

    @Test
    fun `an owner without a name is a neutral member`() {
        show(loaded(headphones, owner = null))

        compose.onNodeWithText("Shared by A Giftiary member · 1\u00A0wish").assertExists()
    }

    @Test
    fun `the header shows the people mark when there is no name, not a letter of the fallback`() {
        show(loaded(headphones, owner = null))
        compose.onAllNodesWithTag(ANONYMOUS_AVATAR_TAG, useUnmergedTree = true).assertCountEquals(1)

        show(loaded(headphones, owner = null, personName = "Alex"))
        compose.onAllNodesWithTag(ANONYMOUS_AVATAR_TAG, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    @Config(qualifiers = "hu-w390dp-h2000dp")
    fun `in Hungarian the count keeps to its noun too`() {
        show(loaded(headphones, coffee, backpack))

        compose.onNodeWithText("3\u00A0kívánság", substring = true).assertExists()
    }

    @Test
    fun `a list kept for a person says whom it is for and, apart, who shared it`() {
        show(loaded(headphones, personName = "Alex"))

        compose.onNodeWithText("For Alex · Shared by Peter · 1\u00A0wish").assertExists()
    }

    @Test
    @Config(qualifiers = "hu")
    fun `in Hungarian a person's list reads as for them, shared by its owner`() {
        show(loaded(headphones, personName = "Alex"))

        compose.onNodeWithText("Alex részére · Megosztotta: Peter · 1\u00A0kívánság").assertExists()
    }

    @Test
    fun `a guest has none of the owner's controls`() {
        show(loaded(headphones, coffee))

        listOf("Add wish", "Manage", "Edit list", "Edit wish", "Delete wishlist", "Share").forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }
        compose.onNodeWithContentDescription("Add a wish to this wishlist").assertDoesNotExist()
        compose.onNodeWithContentDescription("Options for Wireless headphones").assertDoesNotExist()
        // Wishes have no detail screen for guests: the row itself does not open anything.
        compose.onNodeWithText("Wireless headphones").assert(!hasClickAction())
    }

    @Test
    fun `each reservation is said in words and offers only its own action`() {
        show(loaded(headphones, coffee, backpack, unknown))

        compose.onNodeWithContentDescription("I’ll get Wireless headphones")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Available"))
        compose.onNodeWithText("You’re getting this").assertExists()
        compose.onNodeWithText("Reserved").assertExists()

        compose.onNodeWithContentDescription("I’ll get Wireless headphones").performClick()
        compose.onNodeWithContentDescription("Undo: you’re no longer getting Coffee subscription").performClick()
        assertEquals(listOf("reserve Wireless headphones", "release Coffee subscription"), actions)
    }

    @Test
    @Config(qualifiers = "hu-w390dp-h3000dp")
    // Real text measurement, so a squeezed or clipped word shows.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `in Hungarian at large text Undo stays a whole word beside or under its tag`() {
        fontScale = 2f
        show(loaded(coffee))

        val undo = compose.onNode(hasText("Visszavonás") and hasClickAction())
        assertEquals(1, compose.onNodeWithText("Visszavonás", useUnmergedTree = true).lineCount())
        val bounds = undo.getBoundsInRoot()
        assertTrue("inside the screen", bounds.right <= compose.onRoot().getBoundsInRoot().right)
        assertTrue("a 48dp target", bounds.bottom - bounds.top >= 48.dp)
        undo.performClick()
        assertEquals(listOf("release Coffee subscription"), actions)
    }

    @Test
    fun `someone else's reservation says nothing about who and offers nothing`() {
        show(loaded(backpack))

        compose.onNodeWithText("Reserved").assert(!hasClickAction())
        compose.onNodeWithText("I’ll get this").assertDoesNotExist()
        compose.onNodeWithText("Undo").assertDoesNotExist()
        // The header names who shared the list; the reservation itself names no one.
        compose.onNodeWithText("Reserved by", substring = true).assertDoesNotExist()
    }

    @Test
    fun `a state this version does not know shows and offers nothing`() {
        show(loaded(unknown))

        compose.onNodeWithText("Mystery").assertExists()
        compose.onNode(hasText("I’ll get this") or hasText("Reserved") or hasText("You’re getting this")).assertDoesNotExist()
    }

    @Test
    fun `while the server decides, the last state stays and its action waits`() {
        show(loaded(headphones, coffee), reservations = ReservationActions(inFlight = setOf(headphones.id, coffee.id)))

        compose.onNodeWithContentDescription("I’ll get Wireless headphones").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Undo: you’re no longer getting Coffee subscription").assertIsNotEnabled()
        compose.onNodeWithText("You’re getting this").assertExists()
    }

    @Test
    fun `releasing still asks first`() {
        show(loaded(coffee), reservations = ReservationActions(confirmingRelease = coffee.id))

        compose.onNodeWithText("Release Coffee subscription?").assertExists()
        compose.onNodeWithText("Release").performClick()
        assertEquals(listOf("release confirmed"), actions)
    }

    @Test
    fun `leaving waits in the list's options and asks first`() {
        show(loaded(headphones))

        compose.onNodeWithContentDescription("Options for Peter’s wishlist").performClick()
        compose.onNodeWithText("Leave this wishlist").performClick()
        assertEquals(listOf("leave requested"), actions)

        show(loaded(headphones), leaving = LeaveState(confirming = true))
        compose.onNodeWithText("Leave Peter’s wishlist?").assertExists()
    }

    @Test
    fun `a list without wishes says so`() {
        show(loaded())

        compose.onNodeWithText("No wishes on this list yet.").assertExists()
        compose.onNodeWithText("Shared by Peter · No wishes yet").assertExists()
    }

    @Test
    fun `a list that cannot be read keeps back, and retries only when that may help`() {
        show(OnlineState(OnlineContent.Failed(SharingFailure.NETWORK)))
        compose.onNodeWithText("Try again").performClick()
        compose.onNodeWithContentDescription("Back").performClick()

        show(OnlineState(OnlineContent.Failed(SharingFailure.UNAVAILABLE)))
        compose.onNodeWithText("This wishlist isn’t available.").assertExists()
        compose.onNodeWithText("Try again").assertDoesNotExist()

        assertEquals(listOf("retry", "back"), actions)
    }

    @Test
    fun `back leaves the list`() {
        show(loaded(headphones))

        compose.onNode(hasClickAction() and hasContentDescriptionExactly("Back")).performClick()
        assertEquals(listOf("back"), actions)
    }

    private fun hasContentDescriptionExactly(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(text))

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a guest sees the owner's wish photos with every reservation state, and nothing of who reserved`() {
        val withPhotos = listOf(headphones, coffee, backpack).mapIndexed { i, wish -> wish.copy(photoPath = "p$i.jpg") }
        photos = ShownPhotos.of(withPhotos.associate { it.photoPath!! to jpeg() })

        show(loaded(*withPhotos.toTypedArray(), unknown))
        compose.awaitPhoto(WISH_PHOTO_TAG)

        compose.onAllNodesWithTag(WISH_THUMBNAIL_TAG, useUnmergedTree = true).assertCountEquals(4)
        compose.onAllNodesWithTag(WISH_PHOTO_TAG, useUnmergedTree = true).assertCountEquals(3)
        compose.onNodeWithText("I’ll get this").assertExists()
        compose.onNodeWithText("You’re getting this").assertExists()
        compose.onNodeWithText("Reserved").assertExists()
        compose.onAllNodes(hasText("Reserved by", substring = true)).assertCountEquals(0)
    }

    private fun jpeg(): LoadedPhoto {
        val bitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF5A4032.toInt()) }
        return LoadedPhoto(ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray())
    }

    @Test
    fun `the get action is in the coral for text, light`() = assertGetColour(LightGiftiaryColors)

    @Test
    @Config(qualifiers = "+night")
    fun `the get action is in the coral for text, dark`() = assertGetColour(DarkGiftiaryColors)

    private fun assertGetColour(colors: GiftiaryColors) {
        show(loaded(headphones))

        assertEquals(colors.primaryActionText, compose.onNodeWithText("I’ll get this", useUnmergedTree = true).textColor())
    }
}
