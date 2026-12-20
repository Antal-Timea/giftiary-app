package app.giftiary.presentation.wishlists

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.giftiary.R
import app.giftiary.domain.model.ProductUrl
import app.giftiary.presentation.gifts.PriceFormat
import app.giftiary.presentation.gifts.toError
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.hasError
import app.giftiary.testing.keyboardShown
import app.giftiary.testing.person
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A failed save of a wish or a wishlist moves focus to its first error, in reading order. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WishFormsValidationFocusTest {

    @get:Rule
    val compose = createComposeRule()

    private var wish by mutableStateOf(WishEditorUiState(isNew = true, status = WishEditorStatus.EDITING, wishlistName = "Peter’s wishlist"))
    private var saves = 0

    // As the view model: every check at once, and one request for the first error.
    private val wishActions = WishEditorActions(
        onBack = {},
        onNameChange = { wish = wish.copy(name = it, showNameRequired = false) },
        onPriceChange = { wish = wish.copy(price = it, priceError = null) },
        onProductUrlChange = { wish = wish.copy(productUrl = it, showInvalidProductUrl = false) },
        onNoteChange = {},
        onSave = {
            val priceError = PriceFormat.parse(wish.price, wish.currencyCode).toError()
            val nameRequired = wish.name.isBlank()
            val invalidUrl = wish.productUrl.isNotBlank() && !ProductUrl.isValid(wish.productUrl.trim())
            if (priceError != null || nameRequired || invalidUrl) {
                wish = wish.copy(priceError = priceError, showNameRequired = nameRequired, showInvalidProductUrl = invalidUrl, revealFirstError = true)
            } else {
                saves++
            }
        },
        onSaveErrorShown = {},
        onFirstErrorRevealed = { wish = wish.copy(revealFirstError = false) },
    )

    private fun string(res: Int) = RuntimeEnvironment.getApplication().getString(res)

    private fun saveWish() {
        compose.onNodeWithText(string(R.string.wish_editor_save)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test
    fun `a wish without a name and with a bad price focuses the name first, then the price in the opened details`() {
        wish = wish.copy(price = "abc")
        compose.setContent { GiftiaryTheme { WishEditorScreen(state = wish, actions = wishActions) } }
        saveWish()
        compose.onNode(hasError(R.string.wish_editor_name_required)).assertIsFocused()
        assertTrue(keyboardShown())

        wish = wish.copy(name = "Headphones", showNameRequired = false)
        saveWish()

        compose.onNode(hasError(R.string.gift_error_price_invalid)).assertIsFocused().assertIsDisplayed()
        assertEquals("Headphones", wish.name)
        assertEquals(0, saves)
    }

    @Test
    fun `a bad link alone is focused at the end of the details, below the screen`() {
        wish = wish.copy(name = "Headphones", productUrl = "example")
        compose.setContent { GiftiaryTheme { WishEditorScreen(state = wish, actions = wishActions) } }
        saveWish()
        compose.onNode(hasError(R.string.product_url_invalid)).assertIsFocused().assertIsDisplayed()
    }

    @Test
    fun `a wish shown with its errors, as after rotation, focuses nothing`() {
        wish = wish.copy(showNameRequired = true)
        compose.setContent { GiftiaryTheme { WishEditorScreen(state = wish, actions = wishActions) } }
        compose.onAllNodes(isFocused()).assertCountEquals(0)
    }

    @Test
    @Config(qualifiers = "w390dp-h480dp")
    fun `saving again from the bottom, with the name still focused but scrolled away, brings the name back`() {
        wish = wish.copy(isNew = false, note = "Over-ear", price = "45000")
        compose.setContent { GiftiaryTheme { WishEditorScreen(state = wish, actions = wishActions) } }
        saveWish()
        compose.onNode(hasError(R.string.wish_editor_name_required)).assertIsFocused().assertIsDisplayed()

        // Save is below the details: reaching it scrolls the focused name off the top.
        compose.onNodeWithText(string(R.string.wish_editor_save)).performScrollTo()
        compose.onNode(hasError(R.string.wish_editor_name_required)).assertIsFocused().assertIsNotDisplayed()
        saveWish()

        compose.onNode(hasError(R.string.wish_editor_name_required)).assertIsFocused().assertIsDisplayed()
        assertEquals(0, saves)
    }

    @Test
    fun `a wishlist without a name focuses its name`() {
        var list by mutableStateOf(
            WishlistEditorUiState(isNew = true, status = WishlistEditorStatus.EDITING, activePeople = listOf(person("Martin")), peopleLoaded = true),
        )
        val actions = WishlistEditorActions(
            onBack = {},
            onNameChange = {},
            onPersonChange = {},
            onSave = { list = list.copy(showNameRequired = true, revealFirstError = true) },
            onWriteErrorShown = {},
            onFirstErrorRevealed = { list = list.copy(revealFirstError = false) },
        )
        compose.setContent { GiftiaryTheme { WishlistEditorScreen(state = list, actions = actions) } }
        compose.onNodeWithText(string(R.string.wishlist_editor_create)).performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNode(hasError(R.string.wishlist_editor_name_required)).assertIsFocused().assertIsDisplayed()
    }
}
