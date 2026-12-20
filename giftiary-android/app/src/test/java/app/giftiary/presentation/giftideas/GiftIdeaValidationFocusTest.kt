package app.giftiary.presentation.giftideas

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.giftiary.R
import app.giftiary.domain.model.Money
import app.giftiary.domain.usecase.GiftIdeaInputError
import app.giftiary.presentation.gifts.PriceError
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

/** A failed save of a gift idea, or of marking one as given, moves focus to the first error. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GiftIdeaValidationFocusTest {

    @get:Rule
    val compose = createComposeRule()

    private val peter = person("Peter")
    private var idea by mutableStateOf(
        GiftIdeaEditorUiState(isNew = true, status = GiftIdeaEditorStatus.EDITING, activePeople = listOf(peter), peopleLoaded = true),
    )
    private var answer = emptySet<GiftIdeaInputError>()
    private var estimateError: PriceError? = null

    private val ideaActions = GiftIdeaEditorActions(
        onBack = {},
        onOpenPeople = {},
        onRecipientChange = {},
        onOccasionChange = {},
        onNameChange = {},
        onStatusChange = {},
        onEstimatedPriceChange = {},
        onActualPriceChange = {},
        onProductUrlChange = {},
        onNoteChange = {},
        onSave = { idea = idea.copy(errors = answer, estimatedPriceError = estimateError, revealFirstError = true) },
        onWriteErrorShown = {},
        onFirstErrorRevealed = { idea = idea.copy(revealFirstError = false) },
    )

    private fun string(res: Int) = RuntimeEnvironment.getApplication().getString(res)

    private fun saveIdea() {
        compose.onNodeWithText(string(R.string.gift_idea_editor_save)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test
    fun `without a name and a recipient the name is focused first`() {
        answer = setOf(GiftIdeaInputError.NAME_REQUIRED, GiftIdeaInputError.RECIPIENT_REQUIRED)
        compose.setContent { GiftiaryTheme { GiftIdeaEditorScreen(state = idea, actions = ideaActions) } }
        saveIdea()

        compose.onNode(hasError(R.string.gift_idea_error_name_required)).assertIsFocused()
        compose.onNode(hasError(R.string.gift_idea_error_recipient_required)).assertIsNotFocused()
    }

    @Test
    fun `a missing recipient alone focuses its selector, without the keyboard`() {
        answer = setOf(GiftIdeaInputError.RECIPIENT_REQUIRED)
        compose.setContent { GiftiaryTheme { GiftIdeaEditorScreen(state = idea, actions = ideaActions) } }
        saveIdea()

        compose.onNode(hasError(R.string.gift_idea_error_recipient_required)).assertIsFocused().assertIsDisplayed()
        assertFalse(keyboardShown())
    }

    @Test
    fun `a bad estimate opens the closed details and is focused there`() {
        estimateError = PriceError.INVALID
        compose.setContent { GiftiaryTheme { GiftIdeaEditorScreen(state = idea, actions = ideaActions) } }
        saveIdea()

        compose.onNode(hasError(R.string.gift_error_price_invalid)).assertIsFocused().assertIsDisplayed()
        assertTrue(keyboardShown())
    }

    @Test
    fun `marking as given with a bad final price focuses the price, each time it is refused`() {
        var given by mutableStateOf(
            MarkGivenUiState(
                givenAt = LocalDate.of(2026, 10, 12),
                status = MarkGivenStatus.READY,
                ideaName = "Wireless headphones",
                recipientName = "Peter",
                price = "-1",
                estimate = Money(45000, "HUF"),
            ),
        )
        var reveals = 0
        compose.setContent {
            GiftiaryTheme {
                MarkGiftIdeaGivenScreen(
                    state = given,
                    onCancel = {},
                    onDateChange = {},
                    onPriceChange = {},
                    onConfirm = { given = given.copy(priceError = PriceError.NEGATIVE, revealFirstError = true) },
                    onFirstErrorRevealed = {
                        reveals++
                        given = given.copy(revealFirstError = false)
                    },
                )
            }
        }
        repeat(2) {
            compose.onNodeWithText(string(R.string.gift_idea_save_to_history)).performScrollTo().performClick()
            compose.waitForIdle()
            compose.onNode(hasError(R.string.gift_error_price_negative)).assertIsFocused().assertIsDisplayed()
        }
        assertEquals(2, reveals)
    }
}
