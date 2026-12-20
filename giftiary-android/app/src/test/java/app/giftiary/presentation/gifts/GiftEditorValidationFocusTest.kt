package app.giftiary.presentation.gifts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import app.giftiary.R
import app.giftiary.domain.model.GiftDirection
import app.giftiary.domain.usecase.GiftInputError
import app.giftiary.presentation.components.WidthClass
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.hasError
import app.giftiary.testing.keyboardShown
import app.giftiary.testing.person
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/**
 * A failed save in the gift editor moves focus to the first error, in the order the steps read:
 * the person, the name, then the price and link in the details. The steps are one scrolling form,
 * so there is no page to change; focus scrolls to the field and opens the keyboard only for text.
 */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GiftEditorValidationFocusTest {

    @get:Rule
    val compose = createComposeRule()

    private val peter = person("Peter")
    private var state by mutableStateOf(
        GiftEditorUiState(
            isNew = true,
            status = GiftEditorStatus.EDITING,
            direction = GiftDirection.GIVEN,
            givenAt = LocalDate.of(2026, 10, 12),
            activePeople = listOf(peter, person("Mom")),
            peopleLoaded = true,
        ),
    )
    private var saves = 0
    private var reveals = 0

    // As the view model: the same checks, each failed save asking once for the first error.
    private val actions = GiftEditorActions(
        onBack = {},
        onOpenPeople = {},
        onAddPerson = {},
        onDirectionChange = {},
        onPersonChange = { person ->
            state = state.copy(personId = person.id, errors = state.errors - GiftInputError.RECIPIENT_REQUIRED)
        },
        onOccasionChange = {},
        onNameChange = { state = state.copy(name = it, errors = state.errors - GiftInputError.NAME_REQUIRED) },
        onDateChange = {},
        onPriceChange = { state = state.copy(price = it, priceError = null) },
        onProductUrlChange = {},
        onNoteChange = {},
        onSave = {
            val errors = buildSet {
                if (state.personId == null) add(GiftInputError.RECIPIENT_REQUIRED)
                if (state.name.isBlank()) add(GiftInputError.NAME_REQUIRED)
            }
            val priceError = PriceFormat.parse(state.price, state.currencyCode).toError()
            if (errors.isEmpty() && priceError == null) {
                saves++
            } else {
                state = state.copy(errors = errors, priceError = priceError, revealFirstError = true)
            }
        },
        onWriteErrorShown = {},
        onFirstErrorRevealed = {
            reveals++
            state = state.copy(revealFirstError = false)
        },
    )

    private fun show() {
        compose.setContent {
            GiftiaryTheme { GiftEditorScreen(state = state, actions = actions, widthClass = WidthClass.COMPACT) }
        }
    }

    private fun save() {
        compose.onNodeWithText(string(R.string.gift_editor_save)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun string(res: Int) = RuntimeEnvironment.getApplication().getString(res)

    @Test
    fun `opening the editor, even with errors restored, focuses nothing`() {
        state = state.copy(errors = setOf(GiftInputError.NAME_REQUIRED))
        show()
        compose.onAllNodes(isFocused()).assertCountEquals(0)
        assertFalse(keyboardShown())
    }

    @Test
    fun `an empty save focuses the person choice, with its error and without the keyboard`() {
        show()
        save()

        compose.onNode(hasError(R.string.gift_error_recipient_required)).assertIsFocused().assertIsDisplayed()
        compose.onNode(hasError(R.string.gift_error_name_required)).assertIsNotFocused()
        assertFalse("the person is chosen, not typed", keyboardShown())
        assertEquals(1, reveals)
        assertFalse(state.revealFirstError)
    }

    @Test
    fun `saving again with the same error focuses it again, after focus has moved on`() {
        show()
        save()
        compose.onNode(hasError(R.string.gift_error_name_required)).performClick()
        compose.onNode(hasError(R.string.gift_error_name_required)).assertIsFocused()

        save()

        compose.onNode(hasError(R.string.gift_error_recipient_required)).assertIsFocused()
        assertEquals(2, reveals)
    }

    @Test
    fun `once the person is chosen, the next failed save goes on to the name and opens the keyboard`() {
        show()
        save()
        compose.onNodeWithText("Peter").performClick()

        save()

        compose.onNode(hasError(R.string.gift_error_name_required)).assertIsFocused().assertIsDisplayed()
        assertTrue(keyboardShown())
    }

    @Test
    fun `from the name with the keyboard open, a missing person moves focus to the choice and hides the keyboard`() {
        state = state.copy(personId = peter.id)
        show()
        save()
        compose.onNode(hasError(R.string.gift_error_name_required)).assertIsFocused()
        assertTrue(keyboardShown())
        // The person is then cleared, as by choosing a direction, and the name is still empty.
        state = state.copy(personId = null)

        save()

        compose.onNode(hasError(R.string.gift_error_recipient_required)).assertIsFocused().assertIsDisplayed()
        assertFalse("the person is chosen, not typed", keyboardShown())
        assertEquals(2, reveals)
    }

    @Test
    fun `typing after a failed save keeps focus where the user put it`() {
        show()
        state = state.copy(personId = peter.id)
        save()
        compose.onNode(hasError(R.string.gift_error_name_required)).assertIsFocused().performTextInput("Scarf")

        compose.onNode(isFocused()).assertTextContains("Scarf")
        assertEquals(1, reveals)
    }

    @Test
    fun `a bad price in closed details opens them and focuses the price below the screen, keeping what was entered`() {
        state = state.copy(personId = peter.id, name = "Scarf", price = "abc")
        show()
        save()

        compose.onNode(hasError(R.string.gift_error_price_invalid)).assertIsFocused().assertIsDisplayed()
        assertEquals("Scarf", state.name)
        assertEquals(peter.id, state.personId)
        assertEquals(0, saves)
    }

    @Test
    fun `a valid save still saves, and focuses nothing`() {
        state = state.copy(personId = peter.id, name = "Scarf")
        show()
        save()

        assertEquals(1, saves)
        assertEquals(0, reveals)
    }

    @Test
    @Config(qualifiers = "hu-w390dp-h640dp")
    fun `in Hungarian the focused control carries the Hungarian error`() {
        state = state.copy(personId = peter.id)
        show()
        save()

        compose.onNode(hasError("Add meg, mi volt az ajándék")).assertIsFocused()
    }

    @Test
    fun `at twice the text size the focused price is still brought into view`() {
        RuntimeEnvironment.setFontScale(2f)
        state = state.copy(personId = peter.id, name = "Scarf", price = "-5")
        show()
        save()

        compose.onNode(hasError(R.string.gift_error_price_negative)).assertIsFocused().assertIsDisplayed()
    }
}
